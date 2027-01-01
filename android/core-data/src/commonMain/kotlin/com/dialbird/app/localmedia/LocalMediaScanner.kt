package com.dialbird.app.localmedia

import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.platformNormalizeNfc
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.LocalMediaAssetEntity
import com.dialbird.app.data.db.LocalMediaEditionEntity
import com.dialbird.app.data.db.LocalMediaRootEntity
import com.dialbird.app.data.db.LocalMediaTrackEntity
import com.dialbird.app.data.db.currentEpochMillis
import com.dialbird.app.data.db.runInWriteTransaction
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Resumable, cancelable, strictly read-only local library scanner (G01).
 *
 * Key invariants:
 * - Verifies root permission AND volume identity before touching indexed catalog rows.
 * - Rejects unrelated volumes mounted at the same path/drive letter without substituting assets or progress.
 * - Persists partial batch progress (`BATCH_SIZE = 64`) and never marks unscanned assets `MISSING` on cancellation.
 * - Reconciles renamed/reattached assets in strict priority order (`providerFileId` -> `relativePath` -> unique fingerprint),
 *   marking ambiguous collisions explicitly (`AMBIGUOUS`) rather than silently substituting a wrong file.
 * - Preserves `editionId`s across renames and disconnect/reconnect cycles so `local_media_progress` survives intact.
 */
class LocalMediaScanner(
    private val db: DialbirdDatabase,
    private val platformFs: LocalMediaPlatformFs,
    private val nowMs: () -> Long = { currentEpochMillis() },
) {
    private val rootLocksGuard = SynchronizedObject()
    private val rootLocks = HashMap<String, Mutex>()

    private fun mutexForRoot(rootId: String): Mutex = synchronized(rootLocksGuard) {
        rootLocks.getOrPut(rootId) { Mutex() }
    }

    suspend fun scanRoot(
        rootId: String,
        batchSize: Int = DEFAULT_BATCH_SIZE,
        onProgress: (LocalMediaScanProgress) -> Unit = {},
    ): LocalMediaScanProgress = mutexForRoot(rootId).withLock {
        scanRootLocked(
            rootId = rootId,
            batchSize = batchSize.coerceIn(1, MAX_BATCH_SIZE),
            onProgress = onProgress,
            candidateRoot = null,
        )
    }

    /**
     * Scans [rootId] against an unpersisted [candidateRoot] binding (used by `reconnectRoot`) so
     * the new `platformAccessRef` and `STATUS_GRANTED` are persisted only when `finalizeCompleteScan`
     * commits atomically — preventing process death mid-scan from stranding an unverified binding.
     */
    internal suspend fun scanRootWithDeferredRootUpdate(
        rootId: String,
        candidateRoot: LocalMediaRootEntity,
        batchSize: Int = DEFAULT_BATCH_SIZE,
        onProgress: (LocalMediaScanProgress) -> Unit = {},
    ): LocalMediaScanProgress = mutexForRoot(rootId).withLock {
        scanRootLocked(
            rootId = rootId,
            batchSize = batchSize.coerceIn(1, MAX_BATCH_SIZE),
            onProgress = onProgress,
            candidateRoot = candidateRoot,
        )
    }

    private suspend fun scanRootLocked(
        rootId: String,
        batchSize: Int,
        onProgress: (LocalMediaScanProgress) -> Unit,
        candidateRoot: LocalMediaRootEntity?,
    ): LocalMediaScanProgress {
        val dao = db.localMediaDao()
        val deferRootCommit = candidateRoot != null
        val initialRoot = candidateRoot ?: dao.getRootById(rootId)
            ?: return LocalMediaScanProgress(
                rootId = rootId,
                isRunning = false,
                completed = false,
                errorMessage = "Local library root not found",
            ).also(onProgress)

        val scope = LocalRootScope.fromString(initialRoot.scope)
        onProgress(LocalMediaScanProgress(rootId = rootId, isRunning = true))

        val probe = try {
            platformFs.probeRoot(initialRoot.platformAccessRef, scope)
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Throwable) {
            markRootUnavailableLocked(
                root = initialRoot,
                permissionStatus = LocalPermissionStatus.DISCONNECTED,
            )
            return LocalMediaScanProgress(
                rootId = rootId,
                isRunning = false,
                completed = false,
                errorMessage = err.message ?: "Failed to probe local storage",
            ).also(onProgress)
        }

        when (probe.permissionStatus) {
            LocalPermissionStatus.REVOKED -> {
                markRootUnavailableLocked(initialRoot, LocalPermissionStatus.REVOKED)
                return LocalMediaScanProgress(
                    rootId = rootId,
                    isRunning = false,
                    completed = false,
                    errorMessage = "Permission revoked for local media root",
                ).also(onProgress)
            }
            LocalPermissionStatus.DISCONNECTED -> {
                markRootUnavailableLocked(initialRoot, LocalPermissionStatus.DISCONNECTED)
                return LocalMediaScanProgress(
                    rootId = rootId,
                    isRunning = false,
                    completed = false,
                    errorMessage = "Local storage is disconnected",
                ).also(onProgress)
            }
            LocalPermissionStatus.GRANTED -> Unit
        }

        // G01 USB / removable-drive swap protection: never substitute an unrelated drive on the same path/letter.
        if (isVolumeMismatch(initialRoot.volumeId, probe.volumeId)) {
            markRootUnavailableLocked(initialRoot, LocalPermissionStatus.DISCONNECTED)
            return LocalMediaScanProgress(
                rootId = rootId,
                isRunning = false,
                completed = false,
                volumeMismatch = true,
                errorMessage = "Volume mismatch: different volume mounted at ${initialRoot.displayName}; expected ${initialRoot.volumeId.trim()}, found ${probe.volumeId.trim()}",
            ).also(onProgress)
        }

        val effectiveVolumeId = initialRoot.volumeId.trim()
        val activeRoot = initialRoot.copy(
            permissionStatus = LocalMediaRootEntity.STATUS_GRANTED,
            volumeId = effectiveVolumeId,
            displayName = initialRoot.displayName.ifBlank { probe.displayName.ifBlank { initialRoot.platformAccessRef } },
            updatedAtEpochMs = nowMs(),
        )
        if (!deferRootCommit) {
            dao.upsertRoot(activeRoot)
        }

        val existingAssets = dao.getAssetsForRoot(rootId)
        val existingEditions = dao.getEditionsForRoot(rootId)
        val existingTracksByEdition = HashMap<String, List<LocalMediaTrackEntity>>(existingEditions.size)
        for (ed in existingEditions) {
            existingTracksByEdition[ed.editionId] = dao.getTracksForEdition(ed.editionId)
        }

        val wasDisconnected = initialRoot.permissionStatus != LocalMediaRootEntity.STATUS_GRANTED ||
            initialRoot.lastCompleteScanEpochMs <= 0L

        val state = ScanWorkspace(
            root = activeRoot,
            wasDisconnected = wasDisconnected,
            existingAssets = existingAssets,
            existingEditions = existingEditions,
            existingTracksByEdition = existingTracksByEdition,
            deferRootCommit = deferRootCommit,
        )

        try {
            if (scope == LocalRootScope.SINGLE_FILE) {
                currentCoroutineContext().ensureActive()
                val single = platformFs.inspectSingleFile(activeRoot.platformAccessRef)
                if (single != null) {
                    processBatch(state = state, rawBatch = listOf(single))
                    persistTouchedDirectories(state = state, directories = state.lastBatchDirs)
                }
            } else {
                platformFs.enumerateDirectoryBatches(
                    platformAccessRef = activeRoot.platformAccessRef,
                    batchSize = batchSize,
                ) { batch ->
                    currentCoroutineContext().ensureActive()
                    processBatch(state = state, rawBatch = batch)
                    persistTouchedDirectories(state = state, directories = state.lastBatchDirs)
                    onProgress(
                        LocalMediaScanProgress(
                            rootId = rootId,
                            isRunning = true,
                            scannedCount = state.scannedCount,
                            videoCount = state.videoCount,
                            subtitleCount = state.subtitleCount,
                            skippedCount = state.skippedEntries.size,
                            skippedEntries = state.skippedEntries.toList(),
                            isCanceled = false,
                            completed = false,
                        ),
                    )
                    currentCoroutineContext().ensureActive()
                }
            }

            currentCoroutineContext().ensureActive()
            finalizeCompleteScan(state)

            val done = LocalMediaScanProgress(
                rootId = rootId,
                isRunning = false,
                scannedCount = state.scannedCount,
                videoCount = state.videoCount,
                subtitleCount = state.subtitleCount,
                skippedCount = state.skippedEntries.size,
                skippedEntries = state.skippedEntries.toList(),
                isCanceled = false,
                completed = true,
            )
            onProgress(done)
            return done
        } catch (ce: CancellationException) {
            val canceled = LocalMediaScanProgress(
                rootId = rootId,
                isRunning = false,
                scannedCount = state.scannedCount,
                videoCount = state.videoCount,
                subtitleCount = state.subtitleCount,
                skippedCount = state.skippedEntries.size,
                skippedEntries = state.skippedEntries.toList(),
                isCanceled = true,
                completed = false,
            )
            if (!deferRootCommit) {
                withContext(NonCancellable) {
                    dao.upsertRoot(
                        activeRoot.copy(
                            lastScanCount = state.scannedCount,
                            lastSkippedCount = state.skippedEntries.size,
                            updatedAtEpochMs = nowMs(),
                        ),
                    )
                }
            }
            onProgress(canceled)
            throw ce
        } catch (err: Throwable) {
            val failed = LocalMediaScanProgress(
                rootId = rootId,
                isRunning = false,
                scannedCount = state.scannedCount,
                videoCount = state.videoCount,
                subtitleCount = state.subtitleCount,
                skippedCount = state.skippedEntries.size,
                skippedEntries = state.skippedEntries.toList(),
                isCanceled = false,
                completed = false,
                errorMessage = err.message ?: "Local media scan failed",
            )
            onProgress(failed)
            return failed
        }
    }

    private suspend fun markRootUnavailableLocked(
        root: LocalMediaRootEntity,
        permissionStatus: LocalPermissionStatus,
    ) {
        val now = nowMs()
        val dao = db.localMediaDao()
        db.runInWriteTransaction {
            dao.updateRootPermissionStatus(root.rootId, permissionStatus.name, now)
            dao.updateAssetAvailabilityForRoot(root.rootId, LocalMediaAssetEntity.AVAILABILITY_DISCONNECTED, now)
            dao.updateEditionAvailabilityForRoot(root.rootId, LocalMediaAssetEntity.AVAILABILITY_DISCONNECTED, now)
        }
    }

    private suspend fun processBatch(
        state: ScanWorkspace,
        rawBatch: List<LocalMediaFsEntry>,
    ) {
        state.lastBatchDirs.clear()
        val mediaIncoming = ArrayList<IncomingMediaCandidate>(rawBatch.size)

        for (entry in rawBatch) {
            currentCoroutineContext().ensureActive()
            val normPath = platformNormalizeNfc(
                LocalMediaPathUtils.normalizeRelativePath(
                    entry.relativePath.ifBlank { entry.fileName },
                ),
            )
            val fileName = platformNormalizeNfc(entry.fileName.ifBlank { LocalMediaPathUtils.fileNameOf(normPath) })
            if (!entry.accessible) {
                state.skippedEntries.add(
                    LocalSkippedEntry(
                        relativePath = normPath.ifBlank { fileName },
                        reason = entry.inaccessibleReason.ifBlank { "Inaccessible" },
                    ),
                )
                continue
            }
            if (entry.isDirectory) continue
            state.scannedCount++
            val kind = LocalSubtitleMatcher.classifyMediaKind(fileName) ?: continue
            when (kind) {
                LocalMediaKind.VIDEO -> state.videoCount++
                LocalMediaKind.SUBTITLE -> state.subtitleCount++
            }

            val cachedExisting = findFastFingerprintReuseCandidate(state, entry.providerFileId, normPath, entry.sizeBytes, entry.modifiedEpochMs)
            val fingerprint = if (cachedExisting != null) {
                cachedExisting.contentFingerprint
            } else {
                try {
                    platformFs.computeLightweightFingerprint(
                        platformAccessRef = state.root.platformAccessRef,
                        relativePath = normPath,
                        providerFileId = entry.providerFileId,
                        sizeBytes = entry.sizeBytes,
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    ""
                }
            }

            val parentDir = LocalMediaPathUtils.parentDirectoryOf(normPath)
            mediaIncoming.add(
                IncomingMediaCandidate(
                    providerFileId = entry.providerFileId.trim(),
                    relativePath = normPath,
                    parentDir = parentDir,
                    parentDirLower = parentDir.lowercase(),
                    fileName = fileName,
                    fileNameLower = fileName.lowercase(),
                    sizeBytes = entry.sizeBytes.coerceAtLeast(0L),
                    modifiedEpochMs = entry.modifiedEpochMs,
                    mimeType = entry.mimeType,
                    mediaKind = kind,
                    contentFingerprint = fingerprint.trim(),
                ),
            )
            state.lastBatchDirs.add(parentDir)
        }

        if (mediaIncoming.isEmpty()) return

        // Register all candidates in this batch first so intra-batch collisions are detected before claiming existing IDs.
        for (cand in mediaIncoming) {
            state.registerIncoming(cand)
        }

        val now = nowMs()
        val batchAssetsToUpsert = LinkedHashMap<String, LocalMediaAssetEntity>()

        for (cand in mediaIncoming) {
            currentCoroutineContext().ensureActive()
            val resolution = reconcileCandidate(state, cand, now)
            for (asset in resolution.assetsToUpsert) {
                batchAssetsToUpsert[asset.assetId] = asset
                state.recordAsset(asset)
            }
        }

        if (batchAssetsToUpsert.isNotEmpty()) {
            db.localMediaDao().upsertAssets(batchAssetsToUpsert.values.toList())
        }
    }

    private fun findFastFingerprintReuseCandidate(
        state: ScanWorkspace,
        providerFileId: String,
        normPath: String,
        sizeBytes: Long,
        modifiedEpochMs: Long,
    ): LocalMediaAssetEntity? {
        if (state.wasDisconnected) return null
        val prov = providerFileId.trim()
        val candidate = when {
            prov.isNotEmpty() -> state.existingByProviderId[prov]?.singleOrNull()
            else -> state.existingByRelPath[normPath.lowercase()]?.singleOrNull()
        } ?: return null
        if (candidate.availabilityStatus != LocalMediaAssetEntity.AVAILABILITY_AVAILABLE) return null
        if (candidate.contentFingerprint.isBlank()) return null
        if (candidate.sizeBytes != sizeBytes || candidate.modifiedEpochMs != modifiedEpochMs) return null
        return candidate
    }

    private fun reconcileCandidate(
        state: ScanWorkspace,
        cand: IncomingMediaCandidate,
        now: Long,
    ): ReconcileStepResult {
        val upserts = ArrayList<LocalMediaAssetEntity>(3)

        // Check for duplicate providerFileId collision across incoming or existing assets.
        val hasUniqueProviderId = cand.providerFileId.isNotEmpty() &&
            state.incomingProviderCounts.getOrElse(cand.providerFileId) { 0 } == 1 &&
            (state.existingByProviderId[cand.providerFileId]?.size ?: 0) <= 1

        if (cand.providerFileId.isNotEmpty() && !hasUniqueProviderId) {
            val prevRecords = state.incomingByProviderId[cand.providerFileId].orEmpty()
            demoteCollidingRecords(state, prevRecords, now, upserts)
            val ambiguousAsset = createAmbiguousIncomingAsset(state, cand, now)
            cand.assignedAssetId = ambiguousAsset.assetId
            cand.matchMethod = MatchMethod.AMBIGUOUS
            upserts.add(ambiguousAsset)
            return ReconcileStepResult(upserts)
        }

        // Priority 1: Exact unique providerFileId match.
        if (hasUniqueProviderId) {
            val existingByProv = state.existingByProviderId[cand.providerFileId]?.singleOrNull()
            if (existingByProv != null && existingByProv.assetId !in state.claimedExistingIds) {
                state.claimedExistingIds.add(existingByProv.assetId)
                val updated = existingByProv.copy(
                    providerFileId = cand.providerFileId,
                    relativePath = cand.relativePath,
                    fileName = cand.fileName,
                    mimeType = cand.mimeType.ifBlank { existingByProv.mimeType },
                    sizeBytes = cand.sizeBytes,
                    modifiedEpochMs = cand.modifiedEpochMs,
                    contentFingerprint = cand.contentFingerprint.ifBlank { existingByProv.contentFingerprint },
                    availabilityStatus = LocalMediaAssetEntity.AVAILABILITY_AVAILABLE,
                    mediaKind = cand.mediaKind.name,
                    updatedAtEpochMs = now,
                )
                cand.assignedAssetId = updated.assetId
                cand.matchMethod = MatchMethod.PROVIDER_ID
                upserts.add(updated)
                return ReconcileStepResult(upserts)
            }
            // Unique new providerFileId (no existing asset matched): still check same-directory duplicate name collision
            // ONLY when no existing providerFileId distinguishes them; with a unique providerFileId, it is uniquely identified.
            val newAsset = LocalMediaAssetEntity(
                assetId = "lma:${PlatformCrypto.generateUuid()}",
                rootId = state.root.rootId,
                providerFileId = cand.providerFileId,
                relativePath = cand.relativePath,
                fileName = cand.fileName,
                mimeType = cand.mimeType,
                sizeBytes = cand.sizeBytes,
                modifiedEpochMs = cand.modifiedEpochMs,
                contentFingerprint = cand.contentFingerprint,
                availabilityStatus = LocalMediaAssetEntity.AVAILABILITY_AVAILABLE,
                mediaKind = cand.mediaKind.name,
                updatedAtEpochMs = now,
            )
            cand.assignedAssetId = newAsset.assetId
            cand.matchMethod = MatchMethod.NEW
            upserts.add(newAsset)
            return ReconcileStepResult(upserts)
        }

        // From here on, candidate has NO unique providerFileId.
        // Detect collisions on (1) same directory + same filename, (2) same non-blank fingerprint,
        // or (3) same filename across directories when fingerprints cannot disambiguate.
        val sameDirNameAll = state.incomingByDirAndFileName[cand.parentDirLower to cand.fileNameLower].orEmpty()
        val sameDirNameColliders = if (sameDirNameAll.size > 1) {
            sameDirNameAll.filter { it.providerFileId.isEmpty() }
        } else {
            emptyList()
        }
        val sameFpColliders = if (cand.contentFingerprint.isNotEmpty()) {
            state.incomingByFingerprint[cand.contentFingerprint].orEmpty()
                .filter { it.providerFileId.isEmpty() }
        } else {
            emptyList()
        }
        val sameNameBlankFpColliders = if (cand.contentFingerprint.isEmpty()) {
            state.incomingByFileName[cand.fileNameLower].orEmpty()
                .filter { it.providerFileId.isEmpty() && it.contentFingerprint.isEmpty() }
        } else {
            emptyList()
        }

        val hasIncomingCollision = sameDirNameAll.size > 1 ||
            sameFpColliders.size > 1 ||
            sameNameBlankFpColliders.size > 1

        if (hasIncomingCollision) {
            val allColliders = LinkedHashSet<IncomingMediaCandidate>().apply {
                if (sameDirNameAll.size > 1) addAll(sameDirNameColliders)
                if (sameFpColliders.size > 1) addAll(sameFpColliders)
                if (sameNameBlankFpColliders.size > 1) addAll(sameNameBlankFpColliders)
            }
            allColliders.remove(cand)
            demoteCollidingRecords(state, allColliders.toList(), now, upserts)
            if (cand.contentFingerprint.isNotEmpty()) {
                for (ex in state.existingByFingerprint[cand.contentFingerprint].orEmpty()) {
                    if (ex.assetId !in state.claimedExistingIds) {
                        state.ambiguousExistingIds.add(ex.assetId)
                        upserts.add(
                            ex.copy(
                                availabilityStatus = LocalMediaAssetEntity.AVAILABILITY_AMBIGUOUS,
                                updatedAtEpochMs = now,
                            ),
                        )
                    }
                }
            }
            val ambiguousAsset = createAmbiguousIncomingAsset(state, cand, now)
            cand.assignedAssetId = ambiguousAsset.assetId
            cand.matchMethod = MatchMethod.AMBIGUOUS
            upserts.add(ambiguousAsset)
            return ReconcileStepResult(upserts)
        }

        // Priority 2: Exact relativePath match (when unique among existing assets, not ambiguous on fingerprint,
        // and the original asset's fingerprint has not relocated to another incoming file in this scan).
        val existingAtPath = state.existingByRelPath[cand.relativePath.lowercase()]?.singleOrNull()
        if (existingAtPath != null && existingAtPath.assetId !in state.claimedExistingIds) {
            val fpConflictWithMultipleExisting = cand.contentFingerprint.isNotEmpty() &&
                (state.existingByFingerprint[cand.contentFingerprint]?.size ?: 0) > 1 &&
                existingAtPath.contentFingerprint != cand.contentFingerprint
            val originalFpRelocatedElsewhere = existingAtPath.contentFingerprint.isNotBlank() &&
                cand.contentFingerprint.isNotEmpty() &&
                existingAtPath.contentFingerprint != cand.contentFingerprint &&
                state.incomingByFingerprint[existingAtPath.contentFingerprint].orEmpty().any { it !== cand }
            if (!fpConflictWithMultipleExisting && !originalFpRelocatedElsewhere) {
                state.claimedExistingIds.add(existingAtPath.assetId)
                val updated = existingAtPath.copy(
                    relativePath = cand.relativePath,
                    fileName = cand.fileName,
                    mimeType = cand.mimeType.ifBlank { existingAtPath.mimeType },
                    sizeBytes = cand.sizeBytes,
                    modifiedEpochMs = cand.modifiedEpochMs,
                    contentFingerprint = cand.contentFingerprint.ifBlank { existingAtPath.contentFingerprint },
                    availabilityStatus = LocalMediaAssetEntity.AVAILABILITY_AVAILABLE,
                    mediaKind = cand.mediaKind.name,
                    updatedAtEpochMs = now,
                )
                cand.assignedAssetId = updated.assetId
                cand.matchMethod = MatchMethod.RELATIVE_PATH
                upserts.add(updated)
                return ReconcileStepResult(upserts)
            }
        }

        // Priority 3: Rename / reconnect match by (sizeBytes > 0 && contentFingerprint matches uniquely).
        if (cand.sizeBytes > 0L && cand.contentFingerprint.isNotEmpty()) {
            val matchingExistingByFp = state.existingByFingerprint[cand.contentFingerprint].orEmpty()
                .filter { it.mediaKind == cand.mediaKind.name }
            if (matchingExistingByFp.size == 1) {
                val matched = matchingExistingByFp.single()
                if (matched.assetId !in state.claimedExistingIds) {
                    state.claimedExistingIds.add(matched.assetId)
                    val updated = matched.copy(
                        relativePath = cand.relativePath,
                        fileName = cand.fileName,
                        mimeType = cand.mimeType.ifBlank { matched.mimeType },
                        sizeBytes = cand.sizeBytes,
                        modifiedEpochMs = cand.modifiedEpochMs,
                        contentFingerprint = cand.contentFingerprint,
                        availabilityStatus = LocalMediaAssetEntity.AVAILABILITY_AVAILABLE,
                        mediaKind = cand.mediaKind.name,
                        updatedAtEpochMs = now,
                    )
                    cand.assignedAssetId = updated.assetId
                    cand.claimedExistingOriginal = matched
                    cand.matchMethod = MatchMethod.FINGERPRINT
                    upserts.add(updated)
                    return ReconcileStepResult(upserts)
                }
            } else if (matchingExistingByFp.size > 1) {
                // Multiple existing assets shared this fingerprint: refuse silent substitution!
                for (ex in matchingExistingByFp) {
                    if (ex.assetId !in state.claimedExistingIds) {
                        state.ambiguousExistingIds.add(ex.assetId)
                        upserts.add(
                            ex.copy(
                                availabilityStatus = LocalMediaAssetEntity.AVAILABILITY_AMBIGUOUS,
                                updatedAtEpochMs = now,
                            ),
                        )
                    }
                }
                val ambiguousAsset = createAmbiguousIncomingAsset(state, cand, now)
                cand.assignedAssetId = ambiguousAsset.assetId
                cand.matchMethod = MatchMethod.AMBIGUOUS
                upserts.add(ambiguousAsset)
                return ReconcileStepResult(upserts)
            }
        }

        // Priority 4: Unmatched by providerId/path/fingerprint, check if filename collides with multiple existing assets
        // (e.g., two existing files named Movie.mkv without fingerprints) — do not guess!
        val existingSameNameUnclaimed = state.existingByFileName[cand.fileNameLower].orEmpty()
            .filter { it.assetId !in state.claimedExistingIds && it.mediaKind == cand.mediaKind.name }
        if (existingSameNameUnclaimed.size > 1 && cand.contentFingerprint.isEmpty()) {
            for (ex in existingSameNameUnclaimed) {
                state.ambiguousExistingIds.add(ex.assetId)
                upserts.add(
                    ex.copy(
                        availabilityStatus = LocalMediaAssetEntity.AVAILABILITY_AMBIGUOUS,
                        updatedAtEpochMs = now,
                    ),
                )
            }
            val ambiguousAsset = createAmbiguousIncomingAsset(state, cand, now)
            cand.assignedAssetId = ambiguousAsset.assetId
            cand.matchMethod = MatchMethod.AMBIGUOUS
            upserts.add(ambiguousAsset)
            return ReconcileStepResult(upserts)
        }

        // Brand-new unambiguous asset.
        val newAsset = LocalMediaAssetEntity(
            assetId = "lma:${PlatformCrypto.generateUuid()}",
            rootId = state.root.rootId,
            providerFileId = cand.providerFileId,
            relativePath = cand.relativePath,
            fileName = cand.fileName,
            mimeType = cand.mimeType,
            sizeBytes = cand.sizeBytes,
            modifiedEpochMs = cand.modifiedEpochMs,
            contentFingerprint = cand.contentFingerprint,
            availabilityStatus = LocalMediaAssetEntity.AVAILABILITY_AVAILABLE,
            mediaKind = cand.mediaKind.name,
            updatedAtEpochMs = now,
        )
        cand.assignedAssetId = newAsset.assetId
        cand.matchMethod = MatchMethod.NEW
        upserts.add(newAsset)
        return ReconcileStepResult(upserts)
    }

    /**
     * Demotes previously processed incoming candidates that collided with a later entry (even across batch boundaries).
     * If an earlier candidate had provisionally claimed an existing asset via fingerprint, restore the existing asset
     * to `AMBIGUOUS` (preserving its `assetId`/`editionId`/progress) and re-home the earlier candidate to a fresh
     * `AMBIGUOUS` asset ID so no wrong-file substitution occurs.
     */
    private fun demoteCollidingRecords(
        state: ScanWorkspace,
        colliders: List<IncomingMediaCandidate>,
        now: Long,
        upserts: MutableList<LocalMediaAssetEntity>,
    ) {
        for (prev in colliders) {
            val prevId = prev.assignedAssetId ?: continue
            val existingOriginal = prev.claimedExistingOriginal
            if (prev.matchMethod == MatchMethod.FINGERPRINT && existingOriginal != null) {
                state.claimedExistingIds.remove(existingOriginal.assetId)
                state.ambiguousExistingIds.add(existingOriginal.assetId)
                val restoredAmbiguous = existingOriginal.copy(
                    availabilityStatus = LocalMediaAssetEntity.AVAILABILITY_AMBIGUOUS,
                    updatedAtEpochMs = now,
                )
                upserts.add(restoredAmbiguous)
                prev.claimedExistingOriginal = null
                val detached = createAmbiguousIncomingAsset(state, prev, now)
                prev.assignedAssetId = detached.assetId
                prev.matchMethod = MatchMethod.AMBIGUOUS
                upserts.add(detached)
            } else {
                val cur = state.workingAssetsById[prevId]
                if (cur != null && cur.availabilityStatus != LocalMediaAssetEntity.AVAILABILITY_AMBIGUOUS) {
                    val demoted = cur.copy(
                        availabilityStatus = LocalMediaAssetEntity.AVAILABILITY_AMBIGUOUS,
                        updatedAtEpochMs = now,
                    )
                    prev.matchMethod = MatchMethod.AMBIGUOUS
                    upserts.add(demoted)
                }
            }
        }
    }

    private fun createAmbiguousIncomingAsset(
        state: ScanWorkspace,
        cand: IncomingMediaCandidate,
        now: Long,
    ): LocalMediaAssetEntity = LocalMediaAssetEntity(
        assetId = "lma:${PlatformCrypto.generateUuid()}",
        rootId = state.root.rootId,
        providerFileId = cand.providerFileId,
        relativePath = cand.relativePath,
        fileName = cand.fileName,
        mimeType = cand.mimeType,
        sizeBytes = cand.sizeBytes,
        modifiedEpochMs = cand.modifiedEpochMs,
        contentFingerprint = cand.contentFingerprint,
        availabilityStatus = LocalMediaAssetEntity.AVAILABILITY_AMBIGUOUS,
        mediaKind = cand.mediaKind.name,
        updatedAtEpochMs = now,
    )

    /**
     * Rebuilds editions and external subtitle tracks ONLY for directories touched in the current batch,
     * persisting partial progress immediately without deleting unscanned existing editions or assets.
     */
    private suspend fun persistTouchedDirectories(
        state: ScanWorkspace,
        directories: Set<String>,
    ) {
        if (directories.isEmpty()) return
        val now = nowMs()
        val editionsToUpsert = ArrayList<LocalMediaEditionEntity>()
        val tracksByEdition = LinkedHashMap<String, List<LocalMediaTrackEntity>>()

        for (dir in directories) {
            currentCoroutineContext().ensureActive()
            val dirAssets = state.assetsByDirectory[dir].orEmpty().mapNotNull { id ->
                state.workingAssetsById[id]?.takeUnless {
                    it.availabilityStatus == LocalMediaAssetEntity.AVAILABILITY_MISSING
                }
            }
            val (editions, tracksMap) = buildDirectoryEditionsAndTracks(state, dirAssets, now)
            editionsToUpsert.addAll(editions)
            tracksByEdition.putAll(tracksMap)
        }

        val dao = db.localMediaDao()
        db.runInWriteTransaction {
            if (editionsToUpsert.isNotEmpty()) {
                dao.upsertEditions(editionsToUpsert)
            }
            for ((editionId, tracks) in tracksByEdition) {
                dao.deleteTracksForEdition(editionId)
                if (tracks.isNotEmpty()) {
                    dao.upsertTracks(tracks)
                }
            }
            if (!state.deferRootCommit) {
                dao.upsertRoot(
                    state.root.copy(
                        lastScanCount = state.scannedCount,
                        lastSkippedCount = state.skippedEntries.size,
                        updatedAtEpochMs = now,
                    ),
                )
            }
        }
    }

    /**
     * Runs ONLY after a complete, non-canceled enumeration on the verified volume:
     * marks genuinely vanished assets `MISSING` (never deleting `local_media_progress`),
     * reconciles all editions & tracks cleanly, and records `lastCompleteScanEpochMs`.
     */
    private suspend fun finalizeCompleteScan(state: ScanWorkspace) {
        val now = nowMs()
        val assetUpdates = ArrayList<LocalMediaAssetEntity>()

        val skippedPaths = state.skippedEntries
            .map { LocalMediaPathUtils.normalizeRelativePath(it.relativePath) }
            .filterTo(HashSet()) { it.isNotEmpty() }

        // Mark unclaimed existing assets as MISSING unless flagged AMBIGUOUS or located beneath an inaccessible skipped path.
        for (existing in state.existingAssets) {
            if (existing.assetId in state.claimedExistingIds) continue
            val existingNormPath = LocalMediaPathUtils.normalizeRelativePath(existing.relativePath)
            var path = if (skippedPaths.isEmpty()) "" else existingNormPath
            while (path.isNotEmpty() && path !in skippedPaths) {
                path = path.substringBeforeLast('/', "")
            }
            val underSkippedPath = path.isNotEmpty()
            val targetStatus = when {
                existing.assetId in state.ambiguousExistingIds -> LocalMediaAssetEntity.AVAILABILITY_AMBIGUOUS
                underSkippedPath -> LocalMediaAssetEntity.AVAILABILITY_DISCONNECTED
                else -> LocalMediaAssetEntity.AVAILABILITY_MISSING
            }
            val updated = existing.copy(
                availabilityStatus = targetStatus,
                updatedAtEpochMs = now,
            )
            state.workingAssetsById[updated.assetId] = updated
            assetUpdates.add(updated)
        }

        // Rebuild editions across all active (non-MISSING) assets grouped by directory.
        val allNonMissingByDir = state.workingAssetsById.values
            .filter { it.availabilityStatus != LocalMediaAssetEntity.AVAILABILITY_MISSING }
            .groupBy { LocalMediaPathUtils.parentDirectoryOf(it.relativePath) }

        val finalEditionsById = LinkedHashMap<String, LocalMediaEditionEntity>()
        val finalTracks = ArrayList<LocalMediaTrackEntity>()

        // Reset runtime edition claims so complete-scan reconciliation assigns clean, non-duplicate IDs.
        state.resetEditionAssignment()

        for ((_, dirAssets) in allNonMissingByDir.entries.sortedBy { it.key }) {
            val (dirEditions, dirTracksMap) = buildDirectoryEditionsAndTracks(state, dirAssets, now)
            for (ed in dirEditions) {
                finalEditionsById[ed.editionId] = ed
            }
            for ((_, tracks) in dirTracksMap) {
                finalTracks.addAll(tracks)
            }
        }

        // Preserve any existing edition whose parts are now MISSING or AMBIGUOUS so user progress stays linked & visible.
        val activePartIds = finalEditionsById.values.flatMapTo(HashSet()) {
            LocalMultipartResolver.decodePartAssetIds(it.orderedPartAssetIdsJson)
        }
        for (existingEd in state.existingEditions) {
            if (existingEd.editionId in finalEditionsById) continue
            val partIds = LocalMultipartResolver.decodePartAssetIds(existingEd.orderedPartAssetIdsJson)
            val partAssets = partIds.mapNotNull { state.workingAssetsById[it] }
            // Skip obsolete editions whose parts were all absorbed into another active edition.
            val allPartsAbsorbed = partIds.isNotEmpty() && partIds.all { it in activePartIds }
            if (allPartsAbsorbed) continue

            val status = when {
                partAssets.any { it.availabilityStatus == LocalMediaAssetEntity.AVAILABILITY_AMBIGUOUS } ->
                    LocalMediaAssetEntity.AVAILABILITY_AMBIGUOUS
                partAssets.any { it.availabilityStatus == LocalMediaAssetEntity.AVAILABILITY_DISCONNECTED } ->
                    LocalMediaAssetEntity.AVAILABILITY_DISCONNECTED
                else -> LocalMediaAssetEntity.AVAILABILITY_MISSING
            }
            val confidence = if (status == LocalMediaAssetEntity.AVAILABILITY_AMBIGUOUS) {
                LocalMediaEditionEntity.CONFIDENCE_AMBIGUOUS
            } else {
                existingEd.matchConfidence
            }
            finalEditionsById[existingEd.editionId] = existingEd.copy(
                matchConfidence = confidence,
                availabilityStatus = status,
                updatedAtEpochMs = now,
            )
            // Keep existing tracks marked MISSING when their subtitle asset vanished.
            val prevTracks = state.existingTracksByEdition[existingEd.editionId].orEmpty()
            for (t in prevTracks) {
                finalTracks.add(t.copy(parseStatus = "MISSING"))
            }
        }

        val dao = db.localMediaDao()
        db.runInWriteTransaction {
            if (assetUpdates.isNotEmpty()) {
                dao.upsertAssets(assetUpdates)
            }
            dao.deleteTracksForRoot(state.root.rootId)
            dao.deleteEditionsForRoot(state.root.rootId)
            if (finalEditionsById.isNotEmpty()) {
                dao.upsertEditions(finalEditionsById.values.toList())
            }
            if (finalTracks.isNotEmpty()) {
                dao.upsertTracks(finalTracks)
            }
            dao.upsertRoot(
                state.root.copy(
                    permissionStatus = LocalMediaRootEntity.STATUS_GRANTED,
                    lastCompleteScanEpochMs = now,
                    lastScanCount = state.scannedCount,
                    lastSkippedCount = state.skippedEntries.size,
                    updatedAtEpochMs = now,
                ),
            )
        }
    }

    private fun buildDirectoryEditionsAndTracks(
        state: ScanWorkspace,
        dirAssets: List<LocalMediaAssetEntity>,
        now: Long,
    ): Pair<List<LocalMediaEditionEntity>, Map<String, List<LocalMediaTrackEntity>>> {
        val videos = dirAssets.filter { it.mediaKind == LocalMediaAssetEntity.KIND_VIDEO }
        val availableSubs = dirAssets.filter {
            it.mediaKind == LocalMediaAssetEntity.KIND_SUBTITLE &&
                it.availabilityStatus == LocalMediaAssetEntity.AVAILABILITY_AVAILABLE
        }
        if (videos.isEmpty()) return emptyList<LocalMediaEditionEntity>() to emptyMap()

        val videosById = videos.associateBy { it.assetId }
        val sanitizedVideos = videos.map { video ->
            val stripped = LocalMediaExternalIdParser.stripExternalIdTokensFromFileName(video.fileName)
            if (stripped == video.fileName) video else video.copy(fileName = stripped)
        }
        val resolvedEditions = LocalMultipartResolver.resolveDirectoryEditions(sanitizedVideos)
        val builtEditions = ArrayList<LocalMediaEditionEntity>(resolvedEditions.size)
        val editionIdByVideoAssetId = HashMap<String, String>(videos.size)

        for (resolved in resolvedEditions) {
            val partIds = resolved.orderedParts.map { it.assetId }
            val assigned = state.assignEditionId(partIds)
            val prevEdition = state.existingEditionsById[assigned]
            val originalParts = partIds.mapNotNull { videosById[it] }
            val hasIdConflict = LocalMediaExternalIdParser.hasConflictingExternalIds(originalParts)
            val externalIds = if (hasIdConflict) emptyMap() else LocalMediaExternalIdParser.extractExternalIdsForParts(originalParts)
            val effectiveConfidence = if (hasIdConflict) LocalMediaEditionEntity.CONFIDENCE_AMBIGUOUS else resolved.matchConfidence
            val entity = LocalMediaEditionEntity(
                editionId = assigned,
                rootId = state.root.rootId,
                workGroupKey = resolved.workGroupKey,
                title = resolved.title,
                cutLabel = resolved.cutLabel,
                year = resolved.year,
                durationMs = prevEdition?.durationMs ?: 0L,
                orderedPartAssetIdsJson = LocalMultipartResolver.encodePartAssetIds(partIds),
                matchConfidence = effectiveConfidence,
                availabilityStatus = resolved.availabilityStatus,
                updatedAtEpochMs = now,
                externalIdsJson = encodeExternalIdsJson(externalIds),
            )
            builtEditions.add(entity)
            for (pid in partIds) {
                editionIdByVideoAssetId[pid] = entity.editionId
            }
        }

        val matches = LocalSubtitleMatcher.matchSingleDirectory(videos, availableSubs)
        val tracksByEdition = LinkedHashMap<String, LinkedHashMap<String, LocalMediaTrackEntity>>()
        for (ed in builtEditions) {
            tracksByEdition[ed.editionId] = LinkedHashMap()
        }
        for (match in matches) {
            val editionId = editionIdByVideoAssetId[match.videoAssetId] ?: continue
            val map = tracksByEdition.getOrPut(editionId) { LinkedHashMap() }
            val track = LocalSubtitleMatcher.toTrackEntity(editionId, match)
            val existingTrack = map[track.trackId]
            map[track.trackId] = if (existingTrack == null) {
                track
            } else {
                existingTrack.copy(isAmbiguous = existingTrack.isAmbiguous || track.isAmbiguous)
            }
        }

        // Preserve any previously attached external track whose subtitle asset became MISSING during this scan.
        for (ed in builtEditions) {
            val map = tracksByEdition.getOrPut(ed.editionId) { LinkedHashMap() }
            val priorTracks = state.existingTracksByEdition[ed.editionId].orEmpty()
            for (prior in priorTracks) {
                if (prior.trackId in map) continue
                val subAsset = state.workingAssetsById[prior.sourceAssetId]
                if (subAsset != null && subAsset.availabilityStatus == LocalMediaAssetEntity.AVAILABILITY_MISSING) {
                    map[prior.trackId] = prior.copy(parseStatus = "MISSING")
                }
            }
        }

        return builtEditions to tracksByEdition.mapValues { (_, m) -> m.values.toList() }
    }

    private enum class MatchMethod {
        PROVIDER_ID,
        RELATIVE_PATH,
        FINGERPRINT,
        NEW,
        AMBIGUOUS,
    }

    private class IncomingMediaCandidate(
        val providerFileId: String,
        val relativePath: String,
        val parentDir: String,
        val parentDirLower: String,
        val fileName: String,
        val fileNameLower: String,
        val sizeBytes: Long,
        val modifiedEpochMs: Long,
        val mimeType: String,
        val mediaKind: LocalMediaKind,
        val contentFingerprint: String,
        var assignedAssetId: String? = null,
        var claimedExistingOriginal: LocalMediaAssetEntity? = null,
        var matchMethod: MatchMethod = MatchMethod.NEW,
    )

    private data class ReconcileStepResult(
        val assetsToUpsert: List<LocalMediaAssetEntity>,
    )

    private class ScanWorkspace(
        val root: LocalMediaRootEntity,
        val wasDisconnected: Boolean,
        val existingAssets: List<LocalMediaAssetEntity>,
        val existingEditions: List<LocalMediaEditionEntity>,
        val existingTracksByEdition: Map<String, List<LocalMediaTrackEntity>>,
        val deferRootCommit: Boolean = false,
    ) {
        val existingByProviderId: Map<String, List<LocalMediaAssetEntity>> =
            existingAssets.filter { it.providerFileId.isNotBlank() }.groupBy { it.providerFileId.trim() }
        val existingByRelPath: Map<String, List<LocalMediaAssetEntity>> =
            existingAssets.groupBy { platformNormalizeNfc(LocalMediaPathUtils.normalizeRelativePath(it.relativePath)).lowercase() }
        val existingByFingerprint: Map<String, List<LocalMediaAssetEntity>> =
            existingAssets.filter { it.sizeBytes > 0L && it.contentFingerprint.isNotBlank() }
                .groupBy { it.contentFingerprint.trim() }
        val existingByFileName: Map<String, List<LocalMediaAssetEntity>> =
            existingAssets.groupBy { platformNormalizeNfc(it.fileName).lowercase() }

        val existingEditionsById: Map<String, LocalMediaEditionEntity> =
            existingEditions.associateBy { it.editionId }
        private val existingEditionParts: List<Pair<String, List<String>>> =
            existingEditions.map { it.editionId to LocalMultipartResolver.decodePartAssetIds(it.orderedPartAssetIdsJson) }

        // Only editions sharing a part can match. Preserve the original order for overlap ties.
        private val editionIndicesByPart = buildMap<String, MutableList<Int>> {
            existingEditionParts.forEachIndexed { index, (_, parts) ->
                for (id in parts) getOrPut(id) { ArrayList() }.add(index)
            }
        }

        val workingAssetsById: LinkedHashMap<String, LocalMediaAssetEntity> =
            LinkedHashMap<String, LocalMediaAssetEntity>(existingAssets.size).apply {
                for (a in existingAssets) put(a.assetId, a)
            }

        val assetsByDirectory = HashMap<String, MutableSet<String>>()

        init {
            for (asset in existingAssets) {
                val dir = LocalMediaPathUtils.parentDirectoryOf(asset.relativePath)
                assetsByDirectory.getOrPut(dir) { LinkedHashSet() }.add(asset.assetId)
            }
        }

        fun recordAsset(asset: LocalMediaAssetEntity) {
            val prior = workingAssetsById.put(asset.assetId, asset)
            val dir = LocalMediaPathUtils.parentDirectoryOf(asset.relativePath)
            if (prior != null && prior.relativePath != asset.relativePath) {
                val oldDir = LocalMediaPathUtils.parentDirectoryOf(prior.relativePath)
                if (oldDir != dir) {
                    assetsByDirectory[oldDir]?.remove(asset.assetId)
                    lastBatchDirs.add(oldDir)
                }
            }
            assetsByDirectory.getOrPut(dir) { LinkedHashSet() }.add(asset.assetId)
            lastBatchDirs.add(dir)
        }

        val claimedExistingIds = HashSet<String>()
        val ambiguousExistingIds = HashSet<String>()
        val skippedEntries = ArrayList<LocalSkippedEntry>()
        val lastBatchDirs = LinkedHashSet<String>()

        val incomingProviderCounts = HashMap<String, Int>()
        val incomingByProviderId = HashMap<String, MutableList<IncomingMediaCandidate>>()
        val incomingByDirAndFileName = HashMap<Pair<String, String>, MutableList<IncomingMediaCandidate>>()
        val incomingByFingerprint = HashMap<String, MutableList<IncomingMediaCandidate>>()
        val incomingByFileName = HashMap<String, MutableList<IncomingMediaCandidate>>()

        var scannedCount: Int = 0
        var videoCount: Int = 0
        var subtitleCount: Int = 0

        private val assignedEditionIdsThisPass = HashSet<String>()
        private val mintedEditionByPartKey = HashMap<List<String>, String>()

        fun registerIncoming(cand: IncomingMediaCandidate) {
            if (cand.providerFileId.isNotEmpty()) {
                incomingProviderCounts[cand.providerFileId] = (incomingProviderCounts[cand.providerFileId] ?: 0) + 1
                incomingByProviderId.getOrPut(cand.providerFileId) { ArrayList() }.add(cand)
            }
            incomingByDirAndFileName.getOrPut(cand.parentDirLower to cand.fileNameLower) { ArrayList() }.add(cand)
            if (cand.contentFingerprint.isNotEmpty()) {
                incomingByFingerprint.getOrPut(cand.contentFingerprint) { ArrayList() }.add(cand)
            }
            incomingByFileName.getOrPut(cand.fileNameLower) { ArrayList() }.add(cand)
        }

        fun resetEditionAssignment() {
            assignedEditionIdsThisPass.clear()
        }

        fun assignEditionId(partIds: List<String>): String {
            val candidates = if (partIds.size == 1) {
                editionIndicesByPart[partIds.first()].orEmpty()
            } else {
                partIds.flatMap { editionIndicesByPart[it].orEmpty() }.distinct().sorted()
            }.map { existingEditionParts[it] }
            // 1. Exact ordered part match against existing persisted editions (preserves progress across rename/reconnect).
            val exact = candidates.firstOrNull { (edId, parts) ->
                edId !in assignedEditionIdsThisPass && parts == partIds
            }
            if (exact != null) {
                assignedEditionIdsThisPass.add(exact.first)
                mintedEditionByPartKey[partIds] = exact.first
                return exact.first
            }

            // 2. Same part set (reordered).
            val partSet = partIds.toSet()
            val sameSet = candidates.firstOrNull { (edId, parts) ->
                edId !in assignedEditionIdsThisPass && parts.isNotEmpty() && parts.toSet() == partSet
            }
            if (sameSet != null) {
                assignedEditionIdsThisPass.add(sameSet.first)
                mintedEditionByPartKey[partIds] = sameSet.first
                return sameSet.first
            }

            // 3. Best overlapping existing edition (e.g., single-part grew into verified multipart stack).
            var bestOverlapId: String? = null
            var bestOverlapCount = 0
            for ((edId, parts) in candidates) {
                if (edId in assignedEditionIdsThisPass) continue
                val overlap = parts.count { it in partSet }
                if (overlap > bestOverlapCount) {
                    bestOverlapCount = overlap
                    bestOverlapId = edId
                }
            }
            if (bestOverlapId != null) {
                assignedEditionIdsThisPass.add(bestOverlapId)
                mintedEditionByPartKey[partIds] = bestOverlapId
                return bestOverlapId
            }

            // 4. Reuse ID already minted in an earlier batch of this same scan.
            val prevMinted = mintedEditionByPartKey[partIds]
            if (prevMinted != null && prevMinted !in assignedEditionIdsThisPass) {
                assignedEditionIdsThisPass.add(prevMinted)
                return prevMinted
            }

            val fresh = "lme:${PlatformCrypto.generateUuid()}"
            assignedEditionIdsThisPass.add(fresh)
            mintedEditionByPartKey[partIds] = fresh
            return fresh
        }
    }

    companion object {
        const val DEFAULT_BATCH_SIZE: Int = 64
        private const val MAX_BATCH_SIZE: Int = 256
    }
}

/**
 * Pure-Kotlin parser and stripper for standard media-library external ID tags
 * (`{imdb-tt...}`, `[imdb-tt...]`, `[imdbid-tt...]`, `(imdb-tt...)`, `{tmdb-...}`, `[tmdb-...]`,
 * `[tmdbid-...]`, `{tvdb-...}`, `[tvdb-...]`, `[tvdbid-...]`) in filenames and immediate parent
 * directory names (G02).
 */
object LocalMediaExternalIdParser {
    private val EXTERNAL_ID_TOKEN_RE = Regex(
        """(?:\{\s*(imdb(?:id)?|tmdb(?:id)?|tvdb(?:id)?)\s*[-=:]\s*([A-Za-z0-9]+)\s*\}|\[\s*(imdb(?:id)?|tmdb(?:id)?|tvdb(?:id)?)\s*[-=:]\s*([A-Za-z0-9]+)\s*\]|\(\s*(imdb(?:id)?|tmdb(?:id)?|tvdb(?:id)?)\s*[-=:]\s*([A-Za-z0-9]+)\s*\))""",
        RegexOption.IGNORE_CASE,
    )
    private val IMDB_VALUE_RE = Regex("""^tt\d+$""", RegexOption.IGNORE_CASE)
    private val NUMERIC_ID_RE = Regex("""^[1-9]\d*$""")
    private val MULTI_SPACE_RE = Regex("""\s+""")
    private val REPEATED_DASH_RE = Regex("""\s*-\s+-\s*""")
    private val DOT_SPACE_DOT_RE = Regex("""\.\s+\.""")
    private val TRAILING_DOT_SPACE_RE = Regex("""\.\s+$""")

    /** Parses valid external ID tags from a single filename or directory segment. */
    fun parseTagsFromSegment(segment: String): Map<String, String> {
        if (segment.isBlank()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (match in EXTERNAL_ID_TOKEN_RE.findAll(segment)) {
            val pair = extractValidKeyValue(match) ?: continue
            out[pair.first] = pair.second
        }
        return out
    }

    /**
     * Extracts external IDs from both the immediate parent directory name (derived from [relativePath],
     * or [fallbackAccessRef] for single-file opens when [relativePath] has no directory component)
     * and [fileName]. Filename tags override parent-directory tags for the same provider key.
     */
    fun extractExternalIds(
        fileName: String,
        relativePath: String = "",
        fallbackAccessRef: String = "",
    ): Map<String, String> {
        val merged = LinkedHashMap<String, String>()
        val parentDirName = immediateParentDirName(relativePath = relativePath, fallbackAccessRef = fallbackAccessRef)
        if (parentDirName.isNotEmpty()) {
            merged.putAll(parseTagsFromSegment(parentDirName))
        }
        merged.putAll(parseTagsFromSegment(fileName))
        if (merged.isEmpty()) return emptyMap()
        return merged.entries
            .sortedBy { it.key }
            .associate { it.key to it.value }
    }

    /** Returns true when two video parts of the same edition declare conflicting IDs for any provider key. */
    fun hasConflictingExternalIds(parts: List<LocalMediaAssetEntity>): Boolean {
        if (parts.size < 2) return false
        val seen = HashMap<String, String>()
        for (part in parts) {
            for ((k, v) in parseTagsFromSegment(part.fileName)) {
                val prev = seen[k]
                if (prev != null && prev != v) return true
                seen[k] = v
            }
        }
        return false
    }

    /** Extracts and merges external IDs across all ordered video parts belonging to one edition. */
    fun extractExternalIdsForParts(parts: List<LocalMediaAssetEntity>): Map<String, String> {
        if (parts.isEmpty()) return emptyMap()
        val merged = LinkedHashMap<String, String>()
        val firstParent = immediateParentDirName(relativePath = parts.first().relativePath)
        if (firstParent.isNotEmpty()) {
            merged.putAll(parseTagsFromSegment(firstParent))
        }
        // Apply filename tags from parts (earlier part wins on duplicate provider key, while overriding parent folder).
        val fromFilenames = LinkedHashMap<String, String>()
        for (part in parts) {
            for ((k, v) in parseTagsFromSegment(part.fileName)) {
                if (k !in fromFilenames) fromFilenames[k] = v
            }
        }
        merged.putAll(fromFilenames)
        if (merged.isEmpty()) return emptyMap()
        return merged.entries
            .sortedBy { it.key }
            .associate { it.key to it.value }
    }

    /**
     * Removes valid external-ID tokens from [fileName] (preserving its file extension) so display title,
     * release year, cut label, and multipart suffixes parse cleanly without trailing tag artifacts.
     */
    fun stripExternalIdTokensFromFileName(fileName: String): String {
        val trimmed = fileName.trim()
        if (trimmed.isEmpty()) return fileName
        val ext = LocalMediaPathUtils.extensionOf(trimmed)
        val stem = LocalMediaPathUtils.stemOf(trimmed).ifBlank { trimmed }

        val validRanges = ArrayList<IntRange>()
        for (match in EXTERNAL_ID_TOKEN_RE.findAll(stem)) {
            if (extractValidKeyValue(match) != null) {
                validRanges.add(match.range)
            }
        }
        if (validRanges.isEmpty()) return fileName

        val sb = StringBuilder(stem.length)
        var cursor = 0
        for (range in validRanges) {
            if (range.first > cursor) {
                sb.append(stem, cursor, range.first)
            }
            sb.append(' ')
            cursor = range.last + 1
        }
        if (cursor < stem.length) {
            sb.append(stem, cursor, stem.length)
        }

        val cleanedStem = sb.toString()
            .replace(MULTI_SPACE_RE, " ")
            .replace(DOT_SPACE_DOT_RE, ".")
            .replace(TRAILING_DOT_SPACE_RE, "")
            .replace(REPEATED_DASH_RE, " - ")
            .trim()
            .trimStart(' ', '-', '_', '.')
            .trimEnd(' ', '-', '_', '.')
            .trim()
        if (cleanedStem.isEmpty()) return fileName
        return if (ext.isNotEmpty()) "$cleanedStem.$ext" else cleanedStem
    }

    private fun extractValidKeyValue(match: MatchResult): Pair<String, String>? {
        val (rawKey, rawVal) = when {
            match.groupValues[1].isNotEmpty() -> match.groupValues[1] to match.groupValues[2]
            match.groupValues[3].isNotEmpty() -> match.groupValues[3] to match.groupValues[4]
            match.groupValues[5].isNotEmpty() -> match.groupValues[5] to match.groupValues[6]
            else -> return null
        }
        val provider = when (rawKey.lowercase()) {
            "imdb", "imdbid" -> "imdb"
            "tmdb", "tmdbid" -> "tmdb"
            "tvdb", "tvdbid" -> "tvdb"
            else -> return null
        }
        val value = when (provider) {
            "imdb" -> rawVal.lowercase().takeIf { IMDB_VALUE_RE.matches(it) }
            "tmdb", "tvdb" -> rawVal.takeIf { NUMERIC_ID_RE.matches(it) }
            else -> null
        } ?: return null
        return provider to value
    }

    private fun immediateParentDirName(
        relativePath: String,
        fallbackAccessRef: String = "",
    ): String {
        val relParent = LocalMediaPathUtils.parentDirectoryOf(relativePath)
        if (relParent.isNotEmpty()) {
            return LocalMediaPathUtils.fileNameOf(relParent)
        }
        if (fallbackAccessRef.isBlank()) return ""
        val cleanedRef = fallbackAccessRef
            .trim()
            .substringBefore('?')
            .substringBefore('#')
            .let { raw -> if ("://" in raw) raw.substringAfter("://") else raw }
            .let(::safeDecodePercentAscii)
        val refParent = LocalMediaPathUtils.parentDirectoryOf(cleanedRef)
        return if (refParent.isNotEmpty()) LocalMediaPathUtils.fileNameOf(refParent) else ""
    }

    private fun safeDecodePercentAscii(raw: String): String {
        if ('%' !in raw) return raw
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            if (raw[i] == '%' && i + 2 < raw.length) {
                val hi = raw[i + 1].digitToIntOrNull(16)
                val lo = raw[i + 2].digitToIntOrNull(16)
                if (hi != null && lo != null) {
                    val code = (hi shl 4) or lo
                    if (code in 0x20..0x7E) {
                        sb.append(code.toChar())
                        i += 3
                        continue
                    }
                }
            }
            sb.append(raw[i])
            i++
        }
        return sb.toString()
    }
}
