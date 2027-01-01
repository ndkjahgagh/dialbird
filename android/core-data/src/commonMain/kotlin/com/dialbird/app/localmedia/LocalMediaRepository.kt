package com.dialbird.app.localmedia

import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.LocalMediaAssetEntity
import com.dialbird.app.data.db.LocalMediaEditionEntity
import com.dialbird.app.data.db.LocalMediaProgressEntity
import com.dialbird.app.data.db.LocalMediaRootEntity
import com.dialbird.app.data.db.LocalMediaTrackEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.currentEpochMillis
import com.dialbird.app.data.db.runInWriteTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

/**
 * High-level KMP repository for Dialbird's read-only user-owned local media library (G01).
 *
 * Guarantees:
 * - Strictly read-only on user storage: performs ZERO filesystem write or delete operations.
 * - Works completely signed-out without any IPTV, Plex, or Jellyfin account.
 * - Keeps local playback progress strictly inside `local_media_progress` (never queues to remote outboxes).
 * - Preserves editions and profile-scoped resume state across file renames, drive disconnects, and reconnects,
 *   while refusing silent substitution when an unrelated volume is mounted at the same path/drive letter.
 */
class LocalMediaRepository(
    private val db: DialbirdDatabase,
    private val platformFs: LocalMediaPlatformFs,
    private val nowMs: () -> Long = { currentEpochMillis() },
) {
    val scanner: LocalMediaScanner = LocalMediaScanner(db = db, platformFs = platformFs, nowMs = nowMs)

    fun observeRoots(): Flow<List<LocalMediaRootEntity>> = db.localMediaDao().observeAllRoots()

    fun observeEditions(): Flow<List<LocalMediaEditionEntity>> = db.localMediaDao().observeAllEditions()

    fun observeProgressForProfile(profileId: String): Flow<List<LocalMediaProgressEntity>> =
        db.localMediaDao().observeProgressForProfile(profileId)

    suspend fun listRoots(): List<LocalMediaRootEntity> = db.localMediaDao().getAllRoots()

    suspend fun getRoot(rootId: String): LocalMediaRootEntity? = db.localMediaDao().getRootById(rootId)

    /**
     * Opens a single local video file (`scope = SINGLE_FILE`) WITHOUT enumerating or importing its parent directory.
     * Creates or updates its single-file root, asset, and edition so immediate playback and resume work while signed out.
     */
    suspend fun openSingleFile(
        platformAccessRef: String,
        displayName: String? = null,
        profileId: String = UserProfileEntity.DEFAULT_ID,
    ): LocalMediaEditionWithDetails? {
        val trimmedRef = platformAccessRef.trim()
        if (trimmedRef.isEmpty()) return null

        val probe = try {
            platformFs.probeRoot(trimmedRef, LocalRootScope.SINGLE_FILE)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            return null
        }
        if (probe.permissionStatus != LocalPermissionStatus.GRANTED) return null

        val entry = try {
            platformFs.inspectSingleFile(trimmedRef)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            return null
        } ?: return null

        if (!entry.accessible || entry.isDirectory) return null
        val fileName = entry.fileName.ifBlank { LocalMediaPathUtils.fileNameOf(entry.relativePath) }
        if (!LocalSubtitleMatcher.isVideoFileName(fileName)) return null

        val normRelPath = LocalMediaPathUtils.normalizeRelativePath(entry.relativePath.ifBlank { fileName })
        val fingerprint = try {
            platformFs.computeLightweightFingerprint(
                platformAccessRef = trimmedRef,
                relativePath = normRelPath,
                providerFileId = entry.providerFileId,
                sizeBytes = entry.sizeBytes,
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            ""
        }

        val dao = db.localMediaDao()
        val now = nowMs()

        val existingRoot = dao.getAllRoots().firstOrNull { root ->
            root.scope == LocalMediaRootEntity.SCOPE_SINGLE_FILE &&
                root.deviceId == platformFs.deviceId &&
                root.platformAccessRef == trimmedRef &&
                !isVolumeMismatch(root.volumeId, probe.volumeId)
        }

        val rootId = existingRoot?.rootId ?: "lmr:${PlatformCrypto.generateUuid()}"
        val resolvedName = displayName?.takeIf { it.isNotBlank() }
            ?: probe.displayName.takeIf { it.isNotBlank() }
            ?: fileName
        val rootEntity = LocalMediaRootEntity(
            rootId = rootId,
            deviceId = platformFs.deviceId,
            platformAccessRef = trimmedRef,
            displayName = resolvedName,
            scope = LocalMediaRootEntity.SCOPE_SINGLE_FILE,
            permissionStatus = LocalMediaRootEntity.STATUS_GRANTED,
            volumeId = existingRoot?.volumeId?.trim() ?: probe.volumeId.trim(),
            lastCompleteScanEpochMs = now,
            lastScanCount = 1,
            lastSkippedCount = 0,
            createdAtEpochMs = existingRoot?.createdAtEpochMs ?: now,
            updatedAtEpochMs = now,
        )

        val existingAsset = if (existingRoot != null) {
            dao.getAssetsForRoot(rootId).firstOrNull { it.mediaKind == LocalMediaAssetEntity.KIND_VIDEO }
        } else {
            null
        }
        val assetId = existingAsset?.assetId ?: "lma:${PlatformCrypto.generateUuid()}"
        val assetEntity = LocalMediaAssetEntity(
            assetId = assetId,
            rootId = rootId,
            providerFileId = entry.providerFileId.trim(),
            relativePath = normRelPath,
            fileName = fileName,
            mimeType = entry.mimeType,
            sizeBytes = entry.sizeBytes.coerceAtLeast(0L),
            modifiedEpochMs = entry.modifiedEpochMs,
            contentFingerprint = fingerprint.trim().ifBlank { existingAsset?.contentFingerprint.orEmpty() },
            availabilityStatus = LocalMediaAssetEntity.AVAILABILITY_AVAILABLE,
            mediaKind = LocalMediaAssetEntity.KIND_VIDEO,
            updatedAtEpochMs = now,
        )

        val existingEdition = if (existingRoot != null) {
            dao.getEditionsForRoot(rootId).firstOrNull()
        } else {
            null
        }
        val strippedFileName = LocalMediaExternalIdParser.stripExternalIdTokensFromFileName(fileName)
        val parsed = LocalMultipartResolver.parseVideoIdentity(strippedFileName)
        val externalIds = LocalMediaExternalIdParser.extractExternalIds(
            fileName = fileName,
            relativePath = normRelPath,
            fallbackAccessRef = trimmedRef,
        )
        val editionId = existingEdition?.editionId ?: "lme:${PlatformCrypto.generateUuid()}"
        val editionEntity = LocalMediaEditionEntity(
            editionId = editionId,
            rootId = rootId,
            workGroupKey = parsed.normalizedWorkKey,
            title = parsed.title,
            cutLabel = parsed.cutLabel,
            year = parsed.year,
            durationMs = existingEdition?.durationMs ?: 0L,
            orderedPartAssetIdsJson = LocalMultipartResolver.encodePartAssetIds(listOf(assetId)),
            matchConfidence = LocalMediaEditionEntity.CONFIDENCE_EXACT,
            availabilityStatus = LocalMediaAssetEntity.AVAILABILITY_AVAILABLE,
            updatedAtEpochMs = now,
            externalIdsJson = encodeExternalIdsJson(externalIds),
        )

        db.runInWriteTransaction {
            dao.upsertRoot(rootEntity)
            dao.upsertAssets(listOf(assetEntity))
            dao.upsertEditions(listOf(editionEntity))
        }

        val tracks = dao.getTracksForEdition(editionId)
        val progress = dao.getProgress(profileId, editionId)
        return LocalMediaEditionWithDetails(
            root = rootEntity,
            edition = editionEntity,
            parts = listOf(assetEntity),
            tracks = tracks,
            progress = progress,
            externalIds = decodeExternalIdsJson(editionEntity.externalIdsJson),
        )
    }

    /** Registers a user-granted directory root (`scope = DIRECTORY`) along with its observed volume identity. */
    suspend fun addLibraryRoot(
        platformAccessRef: String,
        displayName: String,
    ): LocalMediaRootEntity {
        val trimmedRef = platformAccessRef.trim()
        val probe = try {
            platformFs.probeRoot(trimmedRef, LocalRootScope.DIRECTORY)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            LocalRootProbeResult(permissionStatus = LocalPermissionStatus.DISCONNECTED)
        }
        val dao = db.localMediaDao()
        val now = nowMs()

        val existing = dao.getAllRoots().firstOrNull { root ->
            root.scope == LocalMediaRootEntity.SCOPE_DIRECTORY &&
                root.deviceId == platformFs.deviceId &&
                root.platformAccessRef == trimmedRef &&
                !isVolumeMismatch(root.volumeId, probe.volumeId)
        }

        val entity = if (existing != null) {
            existing.copy(
                displayName = displayName.trim().ifBlank { existing.displayName },
                permissionStatus = probe.permissionStatus.name,
                volumeId = existing.volumeId.trim(),
                updatedAtEpochMs = now,
            )
        } else {
            LocalMediaRootEntity(
                rootId = "lmr:${PlatformCrypto.generateUuid()}",
                deviceId = platformFs.deviceId,
                platformAccessRef = trimmedRef,
                displayName = displayName.trim().ifBlank { probe.displayName.ifBlank { trimmedRef } },
                scope = LocalMediaRootEntity.SCOPE_DIRECTORY,
                permissionStatus = probe.permissionStatus.name,
                volumeId = probe.volumeId.trim(),
                createdAtEpochMs = now,
                updatedAtEpochMs = now,
            )
        }
        dao.upsertRoot(entity)
        return entity
    }

    /** Runs a resumable, cancelable batch scan for [rootId]. */
    suspend fun scanRoot(
        rootId: String,
        onProgress: (LocalMediaScanProgress) -> Unit = {},
    ): LocalMediaScanProgress = scanner.scanRoot(rootId = rootId, onProgress = onProgress)

    /**
     * Marks a root (and its indexed assets & editions) as `DISCONNECTED` or `REVOKED`
     * while preserving all catalog editions and profile-scoped resume state.
     */
    suspend fun markRootDisconnected(
        rootId: String,
        status: LocalPermissionStatus = LocalPermissionStatus.DISCONNECTED,
    ) {
        val dao = db.localMediaDao()
        val now = nowMs()
        db.runInWriteTransaction {
            dao.updateRootPermissionStatus(rootId, status.name, now)
            dao.updateAssetAvailabilityForRoot(rootId, LocalMediaAssetEntity.AVAILABILITY_DISCONNECTED, now)
            dao.updateEditionAvailabilityForRoot(rootId, LocalMediaAssetEntity.AVAILABILITY_DISCONNECTED, now)
        }
    }

    /**
     * Rebinds [rootId] to [newPlatformAccessRef] (e.g., new drive letter, new mount path, or renewed SAF grant),
     * rejecting unrelated volumes whose `volumeId` does not match, and rescans while preserving editions & progress.
     *
     * Returns the updated [LocalMediaRootEntity] on success, or `null` if the root does not exist,
     * cannot be accessed, or points to an unrelated volume.
     */
    suspend fun reconnectRoot(
        rootId: String,
        newPlatformAccessRef: String,
        newDisplayName: String? = null,
    ): LocalMediaRootEntity? {
        val dao = db.localMediaDao()
        val existing = dao.getRootById(rootId) ?: return null
        val trimmedRef = newPlatformAccessRef.trim()
        if (trimmedRef.isEmpty()) return null

        val scope = LocalRootScope.fromString(existing.scope)
        val probe = try {
            platformFs.probeRoot(trimmedRef, scope)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            markRootDisconnected(rootId, LocalPermissionStatus.DISCONNECTED)
            return null
        }

        if (probe.permissionStatus != LocalPermissionStatus.GRANTED) {
            markRootDisconnected(rootId, probe.permissionStatus)
            return null
        }

        // Reject unrelated drives mounted at the new or existing path (case-insensitive volume identity check).
        if (isVolumeMismatch(existing.volumeId, probe.volumeId)) {
            markRootDisconnected(rootId, LocalPermissionStatus.DISCONNECTED)
            return null
        }

        val now = nowMs()
        val updated = existing.copy(
            platformAccessRef = trimmedRef,
            displayName = newDisplayName?.trim()?.takeIf { it.isNotEmpty() } ?: existing.displayName,
            permissionStatus = LocalMediaRootEntity.STATUS_GRANTED,
            volumeId = existing.volumeId.trim().ifBlank { probe.volumeId.trim() },
            updatedAtEpochMs = now,
        )
        // Defer persisting the candidate binding until finalizeCompleteScan succeeds so process death
        // mid-scan can never leave an unverified platformAccessRef marked STATUS_GRANTED.
        val scanResult = try {
            scanner.scanRootWithDeferredRootUpdate(
                rootId = rootId,
                candidateRoot = updated.copy(permissionStatus = existing.permissionStatus),
            )
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                runCatching {
                    dao.upsertRoot(
                        existing.copy(
                            permissionStatus = LocalMediaRootEntity.STATUS_DISCONNECTED,
                            updatedAtEpochMs = nowMs(),
                        ),
                    )
                }
            }
            throw ce
        } catch (_: Exception) {
            withContext(NonCancellable) {
                runCatching {
                    dao.upsertRoot(
                        existing.copy(
                            permissionStatus = LocalMediaRootEntity.STATUS_DISCONNECTED,
                            updatedAtEpochMs = nowMs(),
                        ),
                    )
                }
            }
            return null
        }
        if (!scanResult.completed) {
            withContext(NonCancellable) {
                dao.upsertRoot(
                    existing.copy(
                        permissionStatus = LocalMediaRootEntity.STATUS_DISCONNECTED,
                        updatedAtEpochMs = nowMs(),
                    ),
                )
            }
            return null
        }
        return dao.getRootById(rootId)
    }

    /**
     * Removes ONLY Dialbird's catalog rows (`tracks`, `editions`, `assets`, `root`) from Room.
     * NEVER touches or deletes any user files on disk.
     */
    suspend fun forgetRoot(
        rootId: String,
        clearProgress: Boolean = false,
    ) {
        val dao = db.localMediaDao()
        db.runInWriteTransaction {
            if (clearProgress) {
                val editions = dao.getEditionsForRoot(rootId)
                for (ed in editions) {
                    dao.deleteProgressForEdition(ed.editionId)
                }
            }
            dao.deleteTracksForRoot(rootId)
            dao.deleteEditionsForRoot(rootId)
            dao.deleteAssetsForRoot(rootId)
            dao.deleteRootById(rootId)
        }
    }

    /**
     * Persists confirmed local playback progress strictly to `local_media_progress`.
     * NEVER writes to `plex_offline_progress_outbox` or any remote provider table.
     */
    suspend fun saveConfirmedProgress(
        profileId: String,
        editionId: String,
        partAssetId: String,
        confirmedPartPositionMs: Long,
        knownTitlePositionMs: Long? = null,
        durationMs: Long = 0L,
        completed: Boolean = false,
    ) {
        val dao = db.localMediaDao()
        val now = nowMs()
        db.runInWriteTransaction {
            val existing = dao.getProgress(profileId, editionId)
            val safePos = confirmedPartPositionMs.coerceAtLeast(0L)
            val safeDuration = if (durationMs > 0L) durationMs else (existing?.durationMs ?: 0L)
            val nextRevision = (existing?.localRevision ?: 0L) + 1L
            dao.upsertProgress(
                LocalMediaProgressEntity(
                    profileId = profileId,
                    editionId = editionId,
                    partAssetId = partAssetId,
                    confirmedPartPositionMs = safePos,
                    knownTitlePositionMs = knownTitlePositionMs?.coerceAtLeast(0L),
                    durationMs = safeDuration,
                    completed = completed,
                    localRevision = nextRevision,
                    updatedAtEpochMs = now,
                ),
            )
            // Keep edition duration hydrated when newly confirmed by player.
            if (durationMs > 0L) {
                val edition = dao.getEditionById(editionId)
                if (edition != null && edition.durationMs != durationMs) {
                    dao.upsertEditions(listOf(edition.copy(durationMs = durationMs, updatedAtEpochMs = now)))
                }
            }
        }
    }

    suspend fun getEditionWithDetails(
        profileId: String,
        editionId: String,
    ): LocalMediaEditionWithDetails? {
        val dao = db.localMediaDao()
        val edition = dao.getEditionById(editionId) ?: return null
        val root = dao.getRootById(edition.rootId) ?: return null
        val assetsById = dao.getAssetsForRoot(root.rootId).associateBy { it.assetId }
        val orderedParts = LocalMultipartResolver.decodePartAssetIds(edition.orderedPartAssetIdsJson)
            .mapNotNull { assetsById[it] }
        val tracks = dao.getTracksForEdition(edition.editionId)
        val progress = dao.getProgress(profileId, edition.editionId)
        return LocalMediaEditionWithDetails(
            root = root,
            edition = edition,
            parts = orderedParts,
            tracks = tracks,
            progress = progress,
            externalIds = decodeExternalIdsJson(edition.externalIdsJson),
        )
    }

    suspend fun listEditionsWithDetails(profileId: String): List<LocalMediaEditionWithDetails> {
        val dao = db.localMediaDao()
        val rootsById = dao.getAllRoots().associateBy { it.rootId }
        if (rootsById.isEmpty()) return emptyList()
        val editions = dao.getAllEditions()
        if (editions.isEmpty()) return emptyList()
        val progressByEditionId = dao.getAllProgressForProfile(profileId).associateBy { it.editionId }
        val assetsByRootId = HashMap<String, Map<String, LocalMediaAssetEntity>>(rootsById.size)
        for (rootId in rootsById.keys) {
            assetsByRootId[rootId] = dao.getAssetsForRoot(rootId).associateBy { it.assetId }
        }
        val out = ArrayList<LocalMediaEditionWithDetails>(editions.size)
        for (edition in editions) {
            val root = rootsById[edition.rootId] ?: continue
            val assetMap = assetsByRootId[root.rootId].orEmpty()
            val parts = LocalMultipartResolver.decodePartAssetIds(edition.orderedPartAssetIdsJson)
                .mapNotNull { assetMap[it] }
            val tracks = dao.getTracksForEdition(edition.editionId)
            out.add(
                LocalMediaEditionWithDetails(
                    root = root,
                    edition = edition,
                    parts = parts,
                    tracks = tracks,
                    progress = progressByEditionId[edition.editionId],
                    externalIds = decodeExternalIdsJson(edition.externalIdsJson),
                ),
            )
        }
        return out
    }

    /**
     * Resolves a validated read-only [LocalMediaOpenRequest] for [editionId], enforcing live root permission
     * and volume identity verification (rejecting unrelated drives mounted at the same path).
     */
    suspend fun resolvePlaybackRequest(
        editionId: String,
        profileId: String = UserProfileEntity.DEFAULT_ID,
    ): LocalMediaOpenRequest? = buildOpenRequest(profileId = profileId, editionId = editionId)

    /**
     * Builds a validated read-only [LocalMediaOpenRequest] for [editionId], verifying live root permission,
     * volume identity, asset availability, and playable URI resolution before permitting playback.
     */
    suspend fun buildOpenRequest(
        profileId: String,
        editionId: String,
    ): LocalMediaOpenRequest? {
        val dao = db.localMediaDao()
        val edition = dao.getEditionById(editionId) ?: return null
        val root = dao.getRootById(edition.rootId) ?: return null

        // Live root permission & volume verification before opening any local file.
        val scope = LocalRootScope.fromString(root.scope)
        val probe = try {
            platformFs.probeRoot(root.platformAccessRef, scope)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            markRootDisconnected(root.rootId, LocalPermissionStatus.DISCONNECTED)
            return null
        }

        if (probe.permissionStatus != LocalPermissionStatus.GRANTED) {
            markRootDisconnected(root.rootId, probe.permissionStatus)
            return null
        }
        if (isVolumeMismatch(root.volumeId, probe.volumeId)) {
            markRootDisconnected(root.rootId, LocalPermissionStatus.DISCONNECTED)
            return null
        }

        if (edition.availabilityStatus != LocalMediaAssetEntity.AVAILABILITY_AVAILABLE) {
            return null
        }

        val assetsById = dao.getAssetsForRoot(root.rootId).associateBy { it.assetId }
        val partIds = LocalMultipartResolver.decodePartAssetIds(edition.orderedPartAssetIdsJson)
        if (partIds.isEmpty()) return null

        val partAccessRefs = ArrayList<String>(partIds.size)
        for (pid in partIds) {
            val partAsset = assetsById[pid] ?: return null
            if (partAsset.availabilityStatus != LocalMediaAssetEntity.AVAILABILITY_AVAILABLE) return null
            val uri = platformFs.resolvePlayableUri(root.platformAccessRef, partAsset)
                ?.takeIf { it.isNotBlank() }
                ?: return null
            partAccessRefs.add(uri)
        }

        val tracks = dao.getTracksForEdition(edition.editionId)
        val externalSubtitles = tracks.filter { track ->
            track.kind == LocalMediaTrackEntity.KIND_SUBTITLE &&
                track.isExternal &&
                track.parseStatus == "OK" &&
                assetsById[track.sourceAssetId]?.let { subAsset ->
                    subAsset.availabilityStatus == LocalMediaAssetEntity.AVAILABILITY_AVAILABLE &&
                        !platformFs.resolvePlayableUri(root.platformAccessRef, subAsset).isNullOrBlank()
                } == true
        }

        val progress = dao.getProgress(profileId, edition.editionId)
        val canResume = progress != null &&
            !progress.completed &&
            progress.partAssetId in partIds &&
            progress.confirmedPartPositionMs > 0L

        val resumePartId = if (canResume) progress!!.partAssetId else partIds.first()
        val resumePosMs = if (canResume) progress!!.confirmedPartPositionMs else 0L
        val effectiveDurationMs = when {
            edition.durationMs > 0L -> edition.durationMs
            (progress?.durationMs ?: 0L) > 0L -> progress!!.durationMs
            else -> 0L
        }

        return LocalMediaOpenRequest(
            rootId = root.rootId,
            editionId = edition.editionId,
            partAssetIds = partIds,
            partAccessRefs = partAccessRefs,
            title = edition.title,
            cutLabel = edition.cutLabel,
            externalSubtitles = externalSubtitles,
            resumePartAssetId = resumePartId,
            resumePartPositionMs = resumePosMs,
            durationMs = effectiveDurationMs,
        )
    }
}
