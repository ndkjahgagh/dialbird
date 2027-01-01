package com.dialbird.app.vm.localmedia

import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.LocalMediaAssetEntity
import com.dialbird.app.data.db.LocalMediaRootEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.localmedia.LocalMediaEditionWithDetails
import com.dialbird.app.localmedia.LocalMediaOpenRequest
import com.dialbird.app.localmedia.LocalMediaRepository
import com.dialbird.app.localmedia.LocalMediaScanProgress
import com.dialbird.app.localmedia.LocalMediaScanner
import com.dialbird.app.localmedia.LocalPermissionStatus
import com.dialbird.app.localmedia.LocalRootScope
import com.dialbird.app.player.api.ExternalSubtitleConfig
import com.dialbird.app.vm.core.DomainController
import com.dialbird.app.vm.core.LocalMediaPlatform
import com.dialbird.app.vm.core.NoOpLocalMediaPlatform
import com.dialbird.app.vm.core.VmAtomicLong
import com.dialbird.app.vm.core.VmAtomicReference
import com.dialbird.app.vm.core.vmCurrentTimeMs
import com.dialbird.app.vm.core.vmIoDispatcher
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Immutable UI projection for the read-only user-owned Local Media library (G01).
 */
data class LocalMediaUiState(
    val roots: List<LocalMediaRootEntity> = emptyList(),
    val editions: List<LocalMediaEditionWithDetails> = emptyList(),
    val activeScan: LocalMediaScanProgress? = null,
    val lastCompletedScan: LocalMediaScanProgress? = null,
    val supportsFolderPicker: Boolean = true,
    val supportsSingleFilePicker: Boolean = true,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
)

/**
 * KMP domain controller orchestrating Dialbird's read-only user-owned Local Media library (G01).
 *
 * Guarantees:
 * - Works 100% signed out (requires no IPTV, Plex, or Jellyfin credentials).
 * - Opens a single file without importing its parent directory.
 * - Runs cancelable batch scans publishing live progress and skipped entries while preserving partial progress.
 * - Detects disconnected storage and rejects unrelated volumes on reconnect while preserving editions and resume state.
 * - Removes only catalog rows on [forgetRoot] (never deletes user files).
 * - Persists confirmed playback progress strictly to `local_media_progress` (zero remote outbox writes).
 * - Invalidates in-flight refreshes on profile switches so progress never leaks across profiles.
 */
class LocalMediaController(
    parent: CoroutineScope,
    private val dbProvider: () -> DialbirdDatabase,
    private val platform: LocalMediaPlatform = NoOpLocalMediaPlatform,
    private val ioDispatcher: CoroutineDispatcher = vmIoDispatcher,
    private val nowMs: () -> Long = { vmCurrentTimeMs() },
    initialProfileId: String = UserProfileEntity.DEFAULT_ID,
) : DomainController(parent) {

    private val repository: LocalMediaRepository by lazy {
        LocalMediaRepository(
            db = dbProvider(),
            platformFs = platform.platformFs,
            nowMs = nowMs,
        )
    }

    private val activeProfileIdRef = VmAtomicReference(normalizeProfileId(initialProfileId))
    private val refreshGen = VmAtomicLong(0L)

    private val scanLock = SynchronizedObject()
    private var activeScanJob: Job? = null
    private var activeScanRootId: String? = null
    private var activeScanSeq: Long = 0L

    private val profileLock = SynchronizedObject()
    private var profileRefreshJob: Job? = null
    private var profileEpoch: Long = 0L
    private var appliedRefreshGen: Long = 0L

    private val _state = MutableStateFlow(
        LocalMediaUiState(
            supportsFolderPicker = platform.supportsFolderPicker,
            supportsSingleFilePicker = platform.supportsSingleFilePicker,
        ),
    )
    val state: StateFlow<LocalMediaUiState> = _state.asStateFlow()

    val activeProfileId: String
        get() = activeProfileIdRef.get()

    /** Reloads roots, indexed editions, and profile-scoped confirmed progress for [profileId]. */
    suspend fun refresh(profileId: String = activeProfileIdRef.get()): LocalMediaUiState {
        val targetProfile = normalizeProfileId(profileId)
        val (epoch, gen) = synchronized(profileLock) {
            if (activeProfileIdRef.get() != targetProfile) {
                activeProfileIdRef.set(targetProfile)
                profileEpoch++
                appliedRefreshGen = 0L
            }
            profileEpoch to refreshGen.incrementAndGet()
        }
        return refreshForProfileIfCurrent(targetProfile, epoch, gen)
    }

    /**
     * Opens one local video file without enumerating or importing its parent directory.
     * Works completely signed out.
     */
    suspend fun openSingleFile(
        platformAccessRef: String,
        displayName: String? = null,
        profileId: String = activeProfileIdRef.get(),
    ): LocalMediaOpenRequest? {
        val targetProfile = normalizeProfileId(profileId)
        val trimmedRef = platformAccessRef.trim()
        if (trimmedRef.isEmpty()) {
            _state.update {
                it.copy(
                    statusMessage = null,
                    errorMessage = "No local file was selected",
                )
            }
            return null
        }

        val details = withContext(ioDispatcher) {
            repository.openSingleFile(
                platformAccessRef = trimmedRef,
                displayName = displayName,
                profileId = targetProfile,
            )
        }
        if (details == null) {
            _state.update {
                it.copy(
                    statusMessage = null,
                    errorMessage = "Selected local file could not be opened",
                )
            }
            return null
        }

        val openRequest = withContext(ioDispatcher) {
            repository.buildOpenRequest(
                profileId = targetProfile,
                editionId = details.edition.editionId,
            )
        }
        refreshIfProfileMatches(targetProfile)

        if (openRequest == null) {
            _state.update {
                it.copy(
                    statusMessage = null,
                    errorMessage = "Selected local file is currently unavailable",
                )
            }
            return null
        }

        _state.update {
            it.copy(
                statusMessage = "Opened ${details.edition.title}",
                errorMessage = null,
            )
        }
        return openRequest
    }

    /** Invokes the platform single-file picker (when supported) and opens the chosen video. */
    suspend fun pickAndOpenSingleFile(
        profileId: String = activeProfileIdRef.get(),
    ): LocalMediaOpenRequest? {
        if (!platform.supportsSingleFilePicker) {
            _state.update {
                it.copy(
                    statusMessage = null,
                    errorMessage = "Single-file picker is not available on this device",
                )
            }
            return null
        }
        val picked = platform.pickSingleFile() ?: return null
        return openSingleFile(
            platformAccessRef = picked.platformAccessRef,
            displayName = picked.displayName,
            profileId = profileId,
        )
    }

    /**
     * Registers a read-only library folder root and runs a cancelable batch scan publishing
     * live progress (`scannedCount`, `skippedCount`, `skippedEntries`).
     */
    suspend fun addLibraryRootAndScan(
        platformAccessRef: String,
        displayName: String,
        profileId: String = activeProfileIdRef.get(),
        batchSize: Int = LocalMediaScanner.DEFAULT_BATCH_SIZE,
    ): LocalMediaRootEntity {
        val targetProfile = normalizeProfileId(profileId)
        val root = withContext(ioDispatcher) {
            repository.addLibraryRoot(
                platformAccessRef = platformAccessRef,
                displayName = displayName,
            )
        }
        refreshIfProfileMatches(targetProfile)

        val scanJob = startScanRoot(
            rootId = root.rootId,
            profileId = targetProfile,
            batchSize = batchSize,
        )
        try {
            scanJob.join()
        } catch (ce: CancellationException) {
            scanJob.cancel()
            throw ce
        }
        return withContext(ioDispatcher) {
            repository.getRoot(root.rootId) ?: root
        }
    }

    /** Invokes the platform folder picker (when supported), registers the root, and scans it. */
    suspend fun pickAndAddLibraryRootAndScan(
        profileId: String = activeProfileIdRef.get(),
        batchSize: Int = LocalMediaScanner.DEFAULT_BATCH_SIZE,
    ): LocalMediaRootEntity? {
        if (!platform.supportsFolderPicker) {
            _state.update {
                it.copy(
                    statusMessage = null,
                    errorMessage = "Folder picker is not available on this device",
                )
            }
            return null
        }
        val picked = platform.pickFolder() ?: return null
        return addLibraryRootAndScan(
            platformAccessRef = picked.platformAccessRef,
            displayName = picked.displayName,
            profileId = profileId,
            batchSize = batchSize,
        )
    }

    /**
     * Launches a cancelable batch scan for [rootId], publishing live progress to [state]
     * and preserving partial results if [cancelActiveScan] is invoked mid-scan.
     */
    fun startScanRoot(
        rootId: String,
        profileId: String = activeProfileIdRef.get(),
        batchSize: Int = LocalMediaScanner.DEFAULT_BATCH_SIZE,
    ): Job {
        val targetProfile = normalizeProfileId(profileId)
        val (prevJob, mySeq) = synchronized(scanLock) {
            val prev = activeScanJob
            val seq = ++activeScanSeq
            activeScanRootId = rootId
            prev to seq
        }
        prevJob?.cancel()

        val job = scope.launch(ioDispatcher) {
            var latestProgress: LocalMediaScanProgress? = null
            try {
                val result = repository.scanner.scanRoot(
                    rootId = rootId,
                    batchSize = batchSize,
                ) { progress ->
                    latestProgress = progress
                    val isCurrent = synchronized(scanLock) { activeScanSeq == mySeq }
                    if (!isCurrent) return@scanRoot
                    if (progress.isRunning) {
                        _state.update { cur ->
                            cur.copy(
                                activeScan = progress,
                                errorMessage = null,
                            )
                        }
                    } else {
                        _state.update { cur ->
                            cur.copy(
                                activeScan = null,
                                lastCompletedScan = progress,
                                statusMessage = if (progress.errorMessage == null) {
                                    buildScanStatusMessage(progress)
                                } else {
                                    null
                                },
                                errorMessage = progress.errorMessage,
                            )
                        }
                    }
                }

                val isCurrent = synchronized(scanLock) { activeScanSeq == mySeq }
                if (isCurrent) {
                    refreshForCurrentProfile(fallbackProfileId = targetProfile)
                    _state.update { cur ->
                        cur.copy(
                            activeScan = null,
                            lastCompletedScan = result,
                            statusMessage = if (result.errorMessage == null) {
                                buildScanStatusMessage(result)
                            } else {
                                null
                            },
                            errorMessage = result.errorMessage,
                        )
                    }
                }
            } catch (ce: CancellationException) {
                val canceledProgress = (latestProgress ?: LocalMediaScanProgress(rootId = rootId)).copy(
                    isRunning = false,
                    isCanceled = true,
                    completed = false,
                )
                withContext(NonCancellable) {
                    val isCurrent = synchronized(scanLock) { activeScanSeq == mySeq }
                    if (isCurrent) {
                        if (scope.isActive) {
                            runCatching {
                                refreshForCurrentProfile(fallbackProfileId = targetProfile)
                            }
                        }
                        _state.update { cur ->
                            cur.copy(
                                activeScan = null,
                                lastCompletedScan = canceledProgress,
                                statusMessage = buildScanStatusMessage(canceledProgress),
                                errorMessage = null,
                            )
                        }
                    }
                }
                throw ce
            } finally {
                synchronized(scanLock) {
                    if (activeScanSeq == mySeq) {
                        activeScanJob = null
                        activeScanRootId = null
                    }
                }
            }
        }

        synchronized(scanLock) {
            if (activeScanSeq == mySeq) {
                activeScanJob = job
            }
        }
        return job
    }

    /** Cancels any active scan cleanly while preserving partial batch progress already indexed. */
    fun cancelActiveScan() {
        val job = synchronized(scanLock) { activeScanJob }
        if (job != null) {
            job.cancel()
        } else {
            _state.update { cur ->
                if (cur.activeScan != null) {
                    val canceled = cur.activeScan.copy(
                        isRunning = false,
                        isCanceled = true,
                        completed = false,
                    )
                    cur.copy(
                        activeScan = null,
                        lastCompletedScan = canceled,
                        statusMessage = buildScanStatusMessage(canceled),
                    )
                } else {
                    cur
                }
            }
        }
    }

    /** Marks a root disconnected/revoked in catalog state without removing editions or resume points. */
    suspend fun markRootDisconnected(
        rootId: String,
        status: LocalPermissionStatus = LocalPermissionStatus.DISCONNECTED,
        profileId: String = activeProfileIdRef.get(),
    ) {
        val targetProfile = normalizeProfileId(profileId)
        withContext(ioDispatcher) {
            repository.markRootDisconnected(rootId = rootId, status = status)
        }
        refreshIfProfileMatches(targetProfile)
    }

    /**
     * Rebinds [rootId] to [newPlatformAccessRef], verifies volume identity (surfacing a clear error
     * when an unrelated drive is attached), and rescans while preserving editions and resume points.
     */
    suspend fun reconnectRoot(
        rootId: String,
        newPlatformAccessRef: String,
        newDisplayName: String? = null,
        profileId: String = activeProfileIdRef.get(),
    ): Boolean {
        val targetProfile = normalizeProfileId(profileId)
        val trimmedRef = newPlatformAccessRef.trim()
        if (trimmedRef.isEmpty()) {
            _state.update {
                it.copy(
                    statusMessage = null,
                    errorMessage = "Select a valid storage location to reconnect",
                )
            }
            return false
        }

        val outcome = withContext(ioDispatcher) {
            val existing = repository.getRoot(rootId)
                ?: return@withContext ReconnectOutcome(
                    success = false,
                    errorMessage = "Local media folder not found",
                )

            val scope = LocalRootScope.fromString(existing.scope)
            val probe = try {
                platform.platformFs.probeRoot(trimmedRef, scope)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                repository.markRootDisconnected(rootId, LocalPermissionStatus.DISCONNECTED)
                return@withContext ReconnectOutcome(
                    success = false,
                    errorMessage = "Storage for ${existing.displayName} is unavailable",
                )
            }

            when (probe.permissionStatus) {
                LocalPermissionStatus.REVOKED -> {
                    repository.markRootDisconnected(rootId, LocalPermissionStatus.REVOKED)
                    return@withContext ReconnectOutcome(
                        success = false,
                        errorMessage = "Permission revoked for ${existing.displayName}; grant read access again to reconnect",
                    )
                }
                LocalPermissionStatus.DISCONNECTED -> {
                    repository.markRootDisconnected(rootId, LocalPermissionStatus.DISCONNECTED)
                    return@withContext ReconnectOutcome(
                        success = false,
                        errorMessage = "Storage for ${existing.displayName} is disconnected",
                    )
                }
                LocalPermissionStatus.GRANTED -> Unit
            }

            if (existing.volumeId.isNotBlank() &&
                probe.volumeId.isNotBlank() &&
                probe.volumeId != existing.volumeId
            ) {
                repository.markRootDisconnected(rootId, LocalPermissionStatus.DISCONNECTED)
                return@withContext ReconnectOutcome(
                    success = false,
                    errorMessage = "Unrelated storage volume mounted; reconnect the original drive for ${existing.displayName}",
                )
            }

            val reconnected = repository.reconnectRoot(
                rootId = rootId,
                newPlatformAccessRef = trimmedRef,
                newDisplayName = newDisplayName,
            )
            if (reconnected == null) {
                ReconnectOutcome(
                    success = false,
                    errorMessage = "Unable to reconnect ${existing.displayName}",
                )
            } else {
                ReconnectOutcome(
                    success = true,
                    statusMessage = "Reconnected ${reconnected.displayName}",
                )
            }
        }

        refreshIfProfileMatches(targetProfile)
        _state.update { cur ->
            cur.copy(
                statusMessage = outcome.statusMessage,
                errorMessage = outcome.errorMessage,
            )
        }
        return outcome.success
    }

    /**
     * Removes ONLY Dialbird's catalog rows for [rootId].
     * NEVER deletes or modifies any user files on disk.
     */
    suspend fun forgetRoot(
        rootId: String,
        profileId: String = activeProfileIdRef.get(),
        clearProgress: Boolean = false,
    ) {
        val targetProfile = normalizeProfileId(profileId)
        val scanToCancel = synchronized(scanLock) {
            if (activeScanRootId == rootId) activeScanJob else null
        }
        scanToCancel?.cancel()

        withContext(ioDispatcher) {
            repository.forgetRoot(rootId = rootId, clearProgress = clearProgress)
        }
        refreshIfProfileMatches(targetProfile)
        _state.update { cur ->
            cur.copy(
                statusMessage = "Removed from library (files on device were not deleted)",
                errorMessage = null,
            )
        }
    }

    /**
     * Persists confirmed local playback progress strictly to `local_media_progress`
     * (never writes to `plex_offline_progress_outbox` or any remote provider table).
     */
    suspend fun recordConfirmedLocalProgress(
        profileId: String,
        editionId: String,
        partAssetId: String,
        confirmedPartPositionMs: Long,
        knownTitlePositionMs: Long? = null,
        durationMs: Long = 0L,
        completed: Boolean = false,
    ) {
        val targetProfile = normalizeProfileId(profileId)
        withContext(ioDispatcher) {
            repository.saveConfirmedProgress(
                profileId = targetProfile,
                editionId = editionId,
                partAssetId = partAssetId,
                confirmedPartPositionMs = confirmedPartPositionMs,
                knownTitlePositionMs = knownTitlePositionMs,
                durationMs = durationMs,
                completed = completed,
            )
        }
        refreshIfProfileMatches(targetProfile)
    }

    /**
     * Validates live root permission, volume identity, and edition availability before playback.
     */
    suspend fun buildOpenRequest(
        profileId: String,
        editionId: String,
    ): LocalMediaOpenRequest? {
        val targetProfile = normalizeProfileId(profileId)
        val openRequest = withContext(ioDispatcher) {
            repository.buildOpenRequest(
                profileId = targetProfile,
                editionId = editionId,
            )
        }
        if (openRequest != null) {
            _state.update { cur -> cur.copy(errorMessage = null) }
            return openRequest
        }

        val details = withContext(ioDispatcher) {
            repository.getEditionWithDetails(targetProfile, editionId)
        }
        refreshIfProfileMatches(targetProfile)

        val reason = when {
            details == null -> "Local media item is no longer in the library"
            details.root.permissionStatus == LocalMediaRootEntity.STATUS_REVOKED ->
                "Permission revoked for ${details.root.displayName}; reconnect to play"
            details.root.permissionStatus != LocalMediaRootEntity.STATUS_GRANTED ->
                "${details.root.displayName} is disconnected; reconnect the original drive to play"
            details.edition.availabilityStatus == LocalMediaAssetEntity.AVAILABILITY_AMBIGUOUS ->
                "Ambiguous file match for ${details.edition.title}; resolve duplicate files before playing"
            else -> "${details.edition.title} is currently unavailable"
        }
        _state.update { cur ->
            cur.copy(
                statusMessage = null,
                errorMessage = reason,
            )
        }
        return null
    }

    /**
     * Resolves playable local sidecar [ExternalSubtitleConfig] entries for [tracks] under [rootId] (G01).
     * Never returns remote `http://`/`https://` URLs.
     */
    suspend fun resolveExternalSubtitleConfigs(
        rootId: String,
        tracks: List<com.dialbird.app.data.db.LocalMediaTrackEntity>,
    ): List<ExternalSubtitleConfig> {
        if (tracks.isEmpty()) return emptyList()
        return withContext(ioDispatcher) {
            val dao = dbProvider().localMediaDao()
            val root = dao.getRootById(rootId) ?: return@withContext emptyList()
            val assetsById = dao.getAssetsForRoot(rootId).associateBy { it.assetId }
            val out = ArrayList<ExternalSubtitleConfig>(tracks.size)
            for (track in tracks) {
                if (track.kind != com.dialbird.app.data.db.LocalMediaTrackEntity.KIND_SUBTITLE ||
                    !track.isExternal ||
                    track.parseStatus != "OK"
                ) {
                    continue
                }
                val asset = assetsById[track.sourceAssetId] ?: continue
                if (asset.availabilityStatus != LocalMediaAssetEntity.AVAILABILITY_AVAILABLE) continue
                val uri = platform.platformFs.resolvePlayableUri(root.platformAccessRef, asset)?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: continue
                if (uri.startsWith("http://", ignoreCase = true) || uri.startsWith("https://", ignoreCase = true)) {
                    continue
                }
                val ext = asset.fileName.substringAfterLast('.', "").lowercase()
                val mimeType = when (ext) {
                    "vtt", "webvtt" -> "text/vtt"
                    "ass", "ssa" -> "text/x-ssa"
                    "ttml", "dfxp", "xml" -> "application/ttml+xml"
                    else -> "application/x-subrip"
                }
                out.add(
                    ExternalSubtitleConfig(
                        url = uri,
                        mimeType = mimeType,
                        language = track.language,
                        label = track.label.ifBlank { asset.fileName },
                        isDefault = false,
                        isForced = track.isForced,
                        isHearingImpaired = track.isSdh,
                    ),
                )
            }
            out
        }
    }

    /**
     * Invalidates any in-flight refresh immediately, clears prior profile resume state from UI,
     * and reloads strictly for [newProfileId].
     */
    fun onProfileChanged(newProfileId: String) {
        val targetProfile = normalizeProfileId(newProfileId)
        val (isDifferentProfile, epoch, gen, prevJob) = synchronized(profileLock) {
            val different = activeProfileIdRef.get() != targetProfile
            activeProfileIdRef.set(targetProfile)
            if (different) {
                profileEpoch++
                appliedRefreshGen = 0L
            }
            val nextGen = refreshGen.incrementAndGet()
            val oldJob = profileRefreshJob
            ProfileChangeTicket(different, profileEpoch, nextGen, oldJob)
        }
        prevJob?.cancel()

        if (isDifferentProfile) {
            // Strip previous profile's progress synchronously so zero cross-profile state leaks while IO loads.
            _state.update { cur ->
                cur.copy(
                    editions = cur.editions.map { it.copy(progress = null) },
                    statusMessage = null,
                    errorMessage = null,
                )
            }
        }

        val nextJob = scope.launch {
            refreshForProfileIfCurrent(targetProfile, epoch, gen)
        }
        synchronized(profileLock) {
            if (profileEpoch == epoch && refreshGen.get() == gen) {
                profileRefreshJob = nextJob
            }
        }
    }

    override fun onCleared() {
        val scanJob = synchronized(scanLock) {
            activeScanSeq++
            val j = activeScanJob
            activeScanJob = null
            activeScanRootId = null
            j
        }
        scanJob?.cancel()
        val profJob = synchronized(profileLock) {
            val j = profileRefreshJob
            profileRefreshJob = null
            j
        }
        profJob?.cancel()
        super.onCleared()
    }

    /** Reloads roots, indexed editions, and progress strictly when [profileId] is still active (C-H2). */
    suspend fun refreshIfProfileMatches(profileId: String): LocalMediaUiState {
        val targetProfile = normalizeProfileId(profileId)
        val ticket = synchronized(profileLock) {
            if (activeProfileIdRef.get() != targetProfile) return _state.value
            profileEpoch to refreshGen.incrementAndGet()
        }
        return refreshForProfileIfCurrent(targetProfile, ticket.first, ticket.second)
    }

    private suspend fun refreshForCurrentProfile(fallbackProfileId: String) {
        val (currentProfile, epoch, gen) = synchronized(profileLock) {
            val current = activeProfileIdRef.get().ifBlank { fallbackProfileId }
            Triple(current, profileEpoch, refreshGen.incrementAndGet())
        }
        refreshForProfileIfCurrent(currentProfile, epoch, gen)
    }

    private suspend fun refreshForProfileIfCurrent(
        targetProfile: String,
        expectedProfileEpoch: Long,
        gen: Long,
    ): LocalMediaUiState {
        val (roots, editions) = withContext(ioDispatcher) {
            val loadedRoots = repository.listRoots()
            val loadedEditions = repository.listEditionsWithDetails(targetProfile)
            loadedRoots to loadedEditions
        }
        return synchronized(profileLock) {
            if (
                profileEpoch != expectedProfileEpoch ||
                activeProfileIdRef.get() != targetProfile ||
                gen < appliedRefreshGen
            ) {
                return@synchronized _state.value
            }
            appliedRefreshGen = gen
            _state.update { cur ->
                cur.copy(
                    roots = roots,
                    editions = editions,
                    supportsFolderPicker = platform.supportsFolderPicker,
                    supportsSingleFilePicker = platform.supportsSingleFilePicker,
                )
            }
            _state.value
        }
    }

    private fun normalizeProfileId(raw: String): String =
        raw.trim().ifBlank { UserProfileEntity.DEFAULT_ID }

    private fun buildScanStatusMessage(progress: LocalMediaScanProgress): String = when {
        progress.isCanceled ->
            "Scan canceled after ${progress.scannedCount} items (${progress.videoCount} videos, ${progress.skippedCount} skipped)"
        progress.completed && progress.skippedCount > 0 ->
            "Indexed ${progress.videoCount} videos (${progress.skippedCount} skipped)"
        progress.completed ->
            "Indexed ${progress.videoCount} videos"
        else ->
            "Scanned ${progress.scannedCount} items"
    }

    private data class ProfileChangeTicket(
        val isDifferentProfile: Boolean,
        val epoch: Long,
        val gen: Long,
        val prevJob: Job?,
    )

    private data class ReconnectOutcome(
        val success: Boolean,
        val statusMessage: String? = null,
        val errorMessage: String? = null,
    )
}
