package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.desktop.DesktopPlatformPaths
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.recording.AdBreakMarker
import com.dialbird.app.recording.CaptureError
import com.dialbird.app.recording.CommercialSkipMarkers
import com.dialbird.app.recording.LiveCapture
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDetailCodes
import com.dialbird.app.recording.RecordingDiskSpacePolicy
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.recording.SmbSharedDvrIndex
import com.dialbird.app.recording.SmbSizeResult
import com.dialbird.app.recording.SmbWriteHandle
import com.dialbird.app.vm.ExternalProfilePolicy
import com.dialbird.app.vm.ProfileController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Headless DVR execution engine shared by CLI invocations (`--record`, `--recover`, `--daemon`)
 * and integration tests. Operates directly against Room KMP WAL (`dialbird.db`) and
 * `DesktopCredentialStore` with zero AWT/GUI or Compose dependencies.
 */
class WindowsDvrExecutor(
    val paths: WindowsPlatformPaths,
    val allowLoopbackStreams: Boolean = false,
    /**
     * D-47: GUI/recovery lock probes take the per-recording file lock for an instant. Retrying over ~1 s keeps a
     * starting `--record` run from mistaking such a probe for a running capture and silently skipping the slot.
     */
    private val lockRetryDelaysMs: List<Long> = DEFAULT_LOCK_RETRY_DELAYS_MS,
) {
    data class ExecutionResult(
        val success: Boolean,
        val finalStatus: String,
        val capturedBytes: Long,
        val detail: String,
    )

    enum class CaptureStopReason {
        NORMAL_END,
        USER_STOP,
        DAEMON_SHUTDOWN,
        EXTERNAL_CANCEL,
    }

    private val activeLiveCaptures = ConcurrentHashMap<String, LiveCapture>()
    private val activeStopReasons = ConcurrentHashMap<String, CaptureStopReason>()
    private val requestResolver = DvrStreamRequestResolver(paths, allowLoopbackStreams)

    /** Test seam: runs right before the claimed recording's stream is resolved (null in production). */
    internal var beforeResolveRequestForTest: (suspend () -> Unit)? = null

    /** Test seam: overrides the HTTP client used by [LiveCapture] (null in production). */
    internal var httpClientOverrideForTest: OkHttpClient? = null

    fun stopRecordingCapture(recordingId: String, reason: CaptureStopReason = CaptureStopReason.NORMAL_END) {
        activeStopReasons[recordingId] = reason
        activeLiveCaptures.remove(recordingId)?.also { capture ->
            globalLiveCaptures.remove(recordingId, capture)
            runCatching { capture.stop() }
        }
    }

    fun stopAllActiveCaptures(reason: CaptureStopReason = CaptureStopReason.DAEMON_SHUTDOWN) {
        for (id in activeLiveCaptures.keys.toList()) {
            stopRecordingCapture(id, reason)
        }
    }

    private fun openDatabase(): DialbirdDatabase = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)

    suspend fun executeRecording(
        recordingId: String,
        showToast: Boolean = true,
        scheduler: DesktopDvrScheduler = DesktopDvrSchedulers.forCurrentOs(paths),
        dbOverride: DialbirdDatabase? = null,
    ): ExecutionResult {
        paths.ensureDirectories()
        val recLock = when (val lockResult = acquireRecordingLockWithRetry(recordingId)) {
            is WindowsRecordingStorage.RecordingLockAcquireResult.Acquired -> lockResult.lock
            is WindowsRecordingStorage.RecordingLockAcquireResult.AlreadyHeld ->
                return ExecutionResult(true, Recording.ACTIVE, 0L, "Recording is already active.")
            is WindowsRecordingStorage.RecordingLockAcquireResult.InvalidId ->
                return ExecutionResult(false, "Invalid", 0L, "Invalid recording id: $recordingId")
            is WindowsRecordingStorage.RecordingLockAcquireResult.IoError ->
                return ExecutionResult(false, Recording.FAILED, 0L, "Lock I/O error: ${lockResult.message}")
        }
        return recLock.use {
            val sleepInhibitor = DvrSleepInhibitor.acquire(recordingId)
            val ownsDb = dbOverride == null
            val db = dbOverride ?: openDatabase()
            var shouldCleanupFallback = false
            var shouldCleanupCompletedTask = false
            var claimedActive = false
            var finalizedInDb = false
            var wasResumed = false
            var activePrefs: WindowsPreferencesStore? = null
            var activeCreds: DesktopCredentialStore? = null
            try {
                val prefs = WindowsPreferencesStore(paths).also { activePrefs = it }
                val creds = DesktopCredentialStore(DesktopPlatformPaths.detect(paths.rootDir)).also { activeCreds = it }
                val initial = db.recordingDao().find(recordingId)
                    ?: return@use ExecutionResult(false, "Missing", 0L, "Recording not found: $recordingId")

                if (initial.status != Recording.SCHEDULED) {
                    val isTerminalOrSkipped = initial.status in TERMINAL_OR_SKIPPED_STATUSES
                    shouldCleanupFallback = isTerminalOrSkipped
                    shouldCleanupCompletedTask = isTerminalOrSkipped
                    return@use ExecutionResult(
                        success = initial.status == Recording.COMPLETE,
                        finalStatus = initial.status,
                        capturedBytes = 0L,
                        detail = initial.detail.ifBlank {
                            "Recording is in ${initial.status} state; skipping execution."
                        },
                    )
                }

                val dao = db.recordingDao()
                // D-24: a capture interrupted by a crash/reboot was re-queued by recovery; continue it into a new part.
                val resumed = initial.detailCode == RecordingDetailCodes.INTERRUPTED_RESUMED
                wasResumed = resumed
                var currentRec = initial
                while (true) {
                    val latest = dao.find(recordingId)
                        ?: run {
                            shouldCleanupFallback = true
                            shouldCleanupCompletedTask = true
                            return@use ExecutionResult(false, "Missing", 0L, "Cancelled before start")
                        }
                    if (latest.status != Recording.SCHEDULED) {
                        shouldCleanupFallback = latest.status in TERMINAL_OR_SKIPPED_STATUSES
                        shouldCleanupCompletedTask = shouldCleanupFallback
                        return@use ExecutionResult(false, latest.status, 0L, latest.detail)
                    }
                    currentRec = latest
                    val nowLoop = System.currentTimeMillis()
                    if (nowLoop >= currentRec.startMs - 500L) break
                    val remaining = (currentRec.startMs - nowLoop).coerceIn(200L, 2_000L)
                    delay(remaining)
                }

                if (System.currentTimeMillis() >= currentRec.endMs) {
                    val missedResult = withContext(NonCancellable) {
                        if (resumed) {
                            val smbCfg = runCatching { creds.getSmbDvrConfig() }.getOrElse { SmbDvrConfig() }
                            DesktopRecordingRecovery.finalizeInterrupted(
                                rec = currentRec,
                                expected = Recording.SCHEDULED,
                                dao = dao,
                                paths = paths,
                                prefs = prefs,
                                smbConfigProvider = { smbCfg },
                            )
                            val postRow = dao.find(recordingId)
                            val finalStatus = postRow?.status ?: Recording.FAILED
                            if (finalStatus == Recording.PARTIAL) {
                                val existingLocal = WindowsRecordingStorage.localMediaBytes(postRow ?: currentRec, paths, prefs)
                                val existingSmb = postRow?.smbRelativePath?.takeIf { it.isNotBlank() && smbCfg.isConfigured }
                                    ?.let { rel -> runCatching { SmbRecordingStorage.recordingByteSize(smbCfg, rel) }.getOrNull() ?: 0L }
                                    ?: 0L
                                val existingBytes = maxOf(existingLocal, existingSmb)
                                ExecutionResult(
                                    success = true,
                                    finalStatus = Recording.PARTIAL,
                                    capturedBytes = existingBytes,
                                    detail = postRow?.detailCode ?: RecordingDetailCodes.INTERRUPTED_RESUMED,
                                )
                            } else {
                                ExecutionResult(false, finalStatus, 0L, "Missed recording window")
                            }
                        } else {
                            dao.transitionWithCode(
                                id = recordingId,
                                expected = Recording.SCHEDULED,
                                next = Recording.FAILED,
                                detail = "",
                                detailCode = RecordingDetailCodes.MISSED_WINDOW,
                            )
                            ExecutionResult(false, Recording.FAILED, 0L, "Missed recording window")
                        }
                    }
                    shouldCleanupFallback = true
                    shouldCleanupCompletedTask = true
                    return@use missedResult
                }
                // D-45: blank detail so the UI shows its localized status. A resumed run keeps INTERRUPTED_RESUMED
                // on its ACTIVE row so a second interruption (recovery finalizing this row) still reports it.
                val claimed = dao.transitionWithCode(
                    id = recordingId,
                    expected = Recording.SCHEDULED,
                    next = Recording.ACTIVE,
                    detail = "",
                    detailCode = if (resumed) RecordingDetailCodes.INTERRUPTED_RESUMED else RecordingDetailCodes.ACTIVE,
                )
                if (claimed == 0) {
                    val current = dao.find(recordingId)
                    if (current != null && current.status in TERMINAL_OR_SKIPPED_STATUSES) {
                        shouldCleanupFallback = true
                        shouldCleanupCompletedTask = true
                    }
                    return@use ExecutionResult(false, current?.status ?: "Missing", 0L, "Already claimed or cancelled")
                }
                claimedActive = true
                WindowsRecordingStorage.invalidateCachedLocalMediaBytes(recordingId)

                val activeRec = dao.find(recordingId)
                    ?: run {
                        finalizedInDb = true
                        return@use ExecutionResult(false, "Missing", 0L, "Recording removed")
                    }
                if (activeRec.status != Recording.ACTIVE) {
                    finalizedInDb = true
                    return@use ExecutionResult(false, activeRec.status, 0L, activeRec.detail)
                }
                var sourceSecrets = SourceSecrets()
                // A resumed recording that cannot continue keeps what was captured before the interruption.
                suspend fun keepResumedPartialIfAny(): Boolean = resumed &&
                    DesktopRecordingRecovery.keepResumedPartial(activeRec, dao, paths, prefs) { creds.getSmbDvrConfig() }

                suspend fun finalizeBeforeCapture(detailCode: String): Boolean {
                    val keptPartial = withContext(NonCancellable) {
                        keepResumedPartialIfAny() || run {
                            dao.transitionWithCode(
                                id = recordingId,
                                expected = Recording.ACTIVE,
                                next = Recording.FAILED,
                                detail = "", // UI shows the localized text for detailCode (D-45)
                                detailCode = detailCode,
                            )
                            false
                        }
                    }
                    finalizedInDb = true
                    shouldCleanupFallback = true
                    shouldCleanupCompletedTask = true
                    return keptPartial
                }

                val smbHandleRef = AtomicReference<SmbWriteHandle?>(null)
                val smbRelativePathRef = AtomicReference<String?>(null)
                val smbBytesWritten = AtomicLong(0L)
                val totalBytes = AtomicLong(0L)
                val failovers = AtomicLong(activeRec.failoverCount.toLong())
                val adMarkers = AtomicReference<List<AdBreakMarker>>(
                    if (resumed) CommercialSkipMarkers.decode(activeRec.adMarkersJson) else emptyList(),
                )
                val actualStartMs = System.currentTimeMillis()
                val currentPartIndex = if (resumed) {
                    val priorLocal = WindowsRecordingStorage.resolveLocalPlayableFiles(activeRec, paths, prefs).size
                    val priorSmb = if (!activeRec.smbRelativePath.isNullOrBlank()) 1 else 0
                    priorLocal + priorSmb
                } else {
                    0
                }
                val priorMarkersSnapshot = if (resumed) CommercialSkipMarkers.decode(activeRec.adMarkersJson) else emptyList()
                val fallbackReason = AtomicReference<String?>(null)
                var smbConfig = SmbDvrConfig()
                var priorSmbConfig = SmbDvrConfig()
                var recordingFolderFallback: String? = null
                var captureNote = ""
                var captureError: Throwable? = null
                var virtualMachineError: VirtualMachineError? = null
                var wasCancelled = false

                try {
                    val resolvedRequests = try {
                        beforeResolveRequestForTest?.invoke()
                        requestResolver.resolveRequest(activeRec, db, creds, prefs) { sourceSecrets = it }
                            ?: run {
                                val keptPartial = finalizeBeforeCapture(RecordingDetailCodes.STREAM_ERROR)
                                return@use ExecutionResult(
                                    keptPartial,
                                    if (keptPartial) Recording.PARTIAL else Recording.FAILED,
                                    0L,
                                    "Channel not found",
                                )
                            }
                    } catch (e: CaptureError) {
                        // Agent log / CLI only. These are the executor's own validation errors (not provider diagnostics),
                        // so the row keeps a blank detail and the UI shows the localized text for its code (D-45).
                        val detail = redactUrlAndSecrets(e.message ?: "Stream resolution failed.", sourceSecrets)
                        val keptPartial = finalizeBeforeCapture(e.detailCode ?: RecordingDetailCodes.STREAM_ERROR)
                        return@use ExecutionResult(
                            keptPartial,
                            if (keptPartial) Recording.PARTIAL else Recording.FAILED,
                            0L,
                            detail,
                        )
                    }

                    val request = resolvedRequests.primary
                    val backupProvider = resolvedRequests.backupProvider

                    val baseRecDir = if (resumed) {
                        // The row can point to one local capture directory. Keep the original
                        // location recoverable if its volume disappeared between sessions.
                        val original = WindowsRecordingStorage.parseLocalDirectoryPath(activeRec.safDocumentUri)
                        if (original != null && (!original.isDirectory || !original.canRead())) {
                            throw java.io.IOException("Prior recording volume unavailable")
                        }
                        WindowsRecordingStorage.candidateRecordingDirs(activeRec, paths, prefs).firstOrNull()
                            ?: WindowsRecordingStorage.resolveRecordingDir(activeRec, paths, prefs)
                    } else {
                        WindowsRecordingStorage.resolveRecordingDir(activeRec, paths, prefs) {
                            recordingFolderFallback = "Recording folder unavailable; saved to the default folder"
                        }
                    }.apply { mkdirs() }
                    // Resumed captures never overwrite the parts written before the interruption.
                    val recDir = if (resumed) WindowsRecordingStorage.newCaptureDirectory(baseRecDir) else baseRecDir
                    recDir.mkdirs()
                    dao.updateSafDocumentUri(recordingId, baseRecDir.toURI().toString())

                    // Android parity: a resumed run never reopens (and truncates) the NAS file of the first run; it
                    // continues into a local session part. Resumed runs never open a NAS file at all, so a recording's
                    // NAS part (if any) always precedes its local parts and playback can chain them in order (D-24).
                    smbConfig = if (resumed) SmbDvrConfig() else creds.getSmbDvrConfig()
                    priorSmbConfig = if (resumed) creds.getSmbDvrConfig() else smbConfig

                    // DVR-02: Open SMB output lazily inside outputStreamFactory so NAS files are only created
                    // when LiveCapture confirms single-track non-fragmented TS/HLS.
                    val smbFactory: (() -> java.io.OutputStream?)? = if (smbConfig.isConfigured) {
                        val safeName = WindowsRecordingStorage.buildSafeSmbFileName(activeRec)
                        val openedOnce = AtomicBoolean(false)
                        val capturedSmbConfig = smbConfig
                        val countingStreamRef = AtomicReference<java.io.OutputStream?>(null)
                        ({
                            if (!openedOnce.compareAndSet(false, true)) {
                                countingStreamRef.get()
                            } else {
                                val opened = runCatching {
                                    SmbRecordingStorage.openRecordingOutputStream(capturedSmbConfig, safeName)
                                }.onFailure { err ->
                                    fallbackReason.compareAndSet(null, "NAS unavailable: ${err.javaClass.simpleName}")
                                }.getOrNull()
                                if (opened != null) {
                                    smbHandleRef.set(opened)
                                    smbRelativePathRef.set(opened.relativePath)
                                    val targetId = SmbRecordingStorage.computeTargetId(capturedSmbConfig)
                                    runCatching {
                                        runBlocking {
                                            dao.updateSmbRelativePath(recordingId, opened.relativePath, targetId)
                                        }
                                    }.onFailure { failure ->
                                        System.err.println("DVR NAS path write failed: ${failure.javaClass.simpleName}")
                                    }
                                    CountingOutputStream(opened.outputStream, smbBytesWritten)
                                        .also { countingStreamRef.set(it) }
                                } else {
                                    fallbackReason.compareAndSet(null, "NAS unavailable")
                                    null
                                }
                            }
                        })
                    } else {
                        null
                    }

                    val httpClient: OkHttpClient = httpClientOverrideForTest
                        ?: if (allowLoopbackStreams && resolvedRequests.usesLoopback) {
                            loopbackHttpClient
                        } else {
                            IptvHttpClient.sharedBaseClient
                        }

                    val fanOut = MpegTsRingFanOut(streamKey = recordingId)
                    val capture = LiveCapture(
                        dir = recDir,
                        request = request,
                        endMs = activeRec.endMs,
                        client = httpClient,
                        outputStreamFactory = smbFactory,
                        onStorageFallback = { reason -> fallbackReason.set(reason) },
                        onBytesWritten = { total -> totalBytes.accumulateAndGet(total, ::maxOf) },
                        backupRequestProvider = backupProvider,
                        onBackupFailover = { count ->
                            resolvedRequests.backupAccepted()
                            failovers.set(count.toLong())
                        },
                        onAdMarkersUpdated = { markers ->
                            // M05: anchor markers from this capture session to its partIndex & relative media timeline.
                            val anchored = markers.map { m -> m.copy(partIndex = currentPartIndex) }
                            val merged = if (priorMarkersSnapshot.isEmpty()) {
                                anchored
                            } else {
                                priorMarkersSnapshot.filter { it.partIndex != currentPartIndex } + anchored
                            }
                            adMarkers.set(merged)
                        },
                        onTsChunk = { data, offset, length -> fanOut.write(data, offset, length) },
                        stopThresholdBytes = RecordingDiskSpacePolicy.DEFAULT_STOP_THRESHOLD_BYTES,
                        onDiskSpaceWarning = {
                            val toastStrings = DvrToastStrings.forLanguageTag(
                                prefs.getString(DvrToastStrings.PREF_APP_LANGUAGE_TAG),
                            )
                            WindowsToastNotifier.notifyAsync(
                                toastStrings.redactedBody,
                                toastStrings.lowSpaceWarning,
                            )
                        },
                    )

                    ensureShutdownHookRegistered()
                    activeLiveCaptures[recordingId] = capture
                    globalLiveCaptures[recordingId] = capture
                    globalFanOuts[recordingId] = fanOut
                    try {
                        coroutineScope {
                            val cancelHandle = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                                try {
                                    awaitCancellation()
                                } finally {
                                    capture.stop()
                                }
                            }
                            val watcher = launch(Dispatchers.IO) {
                                monitorRecordingRow(
                                    initialEndMs = activeRec.endMs,
                                    readRow = { dao.find(recordingId) },
                                    stopCapture = { capture.stop() },
                                )
                            }
                            try {
                                captureNote = withContext(Dispatchers.IO) {
                                    capture.run()
                                }
                            } catch (c: CancellationException) {
                                wasCancelled = true
                                capture.stop()
                                throw c
                            } catch (vme: VirtualMachineError) {
                                virtualMachineError = vme
                                captureError = vme
                                capture.stop()
                            } catch (t: Throwable) {
                                captureError = t
                            } finally {
                                cancelHandle.cancel()
                                activeLiveCaptures.remove(recordingId, capture)
                                globalLiveCaptures.remove(recordingId, capture)
                                if (globalFanOuts.remove(recordingId, fanOut)) {
                                    fanOut.close()
                                }
                                watcher.cancel()
                            }
                        }
                    } catch (_: CancellationException) {
                        wasCancelled = true
                    }
                } catch (c: CancellationException) {
                    withContext(NonCancellable) {
                        if (dao.find(recordingId)?.detailCode == RecordingDetailCodes.STOPPED_BY_USER) {
                            finalizeBeforeCapture(RecordingDetailCodes.STOPPED_BY_USER)
                        } else {
                            dao.transitionWithCode(
                                id = recordingId, expected = Recording.ACTIVE, next = Recording.SCHEDULED,
                                detail = "", detailCode = if (resumed) RecordingDetailCodes.INTERRUPTED_RESUMED else RecordingDetailCodes.SCHEDULED,
                            )
                            finalizedInDb = true
                        }
                    }
                    throw c
                } catch (t: Throwable) {
                    val keptPartial = finalizeBeforeCapture(RecordingDetailCodes.STREAM_ERROR)
                    if (t is VirtualMachineError) {
                        throw t
                    }
                    val detail = redactUrlAndSecrets(t.message ?: t.javaClass.simpleName, sourceSecrets)
                    return@use ExecutionResult(
                        keptPartial,
                        if (keptPartial) Recording.PARTIAL else Recording.FAILED,
                        0L,
                        detail,
                    )
                } finally {
                    runCatching { smbHandleRef.getAndSet(null)?.close() }
                }

                val smbRelativePath = smbRelativePathRef.get()
                val finalizedResult = withContext(NonCancellable) {
                    val latestAfter = dao.find(recordingId)
                    if (latestAfter == null || latestAfter.status == Recording.DELETING) {
                        WindowsRecordingStorage.deleteLocalMedia(activeRec, paths, prefs)
                        if (smbRelativePath != null && smbConfig.isConfigured) {
                            runCatching { SmbRecordingStorage.deleteRecordingResult(smbConfig, smbRelativePath) }
                            if (latestAfter != null) {
                                runSuspendCatching { dao.updateSmbRelativePath(recordingId, null, null) }
                            }
                        }
                        finalizedInDb = true
                        shouldCleanupFallback = true
                        shouldCleanupCompletedTask = true
                        return@withContext ExecutionResult(false, latestAfter?.status ?: "Deleted", 0L, "Deleted during capture")
                    }

                    val localBytes = WindowsRecordingStorage.localMediaBytes(latestAfter, paths, prefs)
                    val smbSizeRes = if (smbRelativePath != null && smbConfig.isConfigured) {
                        runCatching { SmbRecordingStorage.recordingSizeResult(smbConfig, smbRelativePath) }.getOrNull()
                    } else {
                        null
                    }
                    val smbBytes = (smbSizeRes as? SmbSizeResult.Found)?.bytes ?: 0L
                    val effectiveSmbRelativePath = if (smbRelativePath != null && smbConfig.isConfigured) {
                        val emptyOrAbsent = (smbSizeRes is SmbSizeResult.Found && smbSizeRes.bytes == 0L) ||
                            smbSizeRes is SmbSizeResult.NotFound ||
                            ((smbSizeRes == null || smbSizeRes is SmbSizeResult.Unreachable) && smbBytesWritten.get() == 0L)
                        if (emptyOrAbsent) {
                            if (smbSizeRes !is SmbSizeResult.NotFound) {
                                runCatching { SmbRecordingStorage.deleteRecordingResult(smbConfig, smbRelativePath) }
                            }
                            runSuspendCatching { dao.updateSmbRelativePath(recordingId, null, null) }
                            null
                        } else {
                            smbRelativePath
                        }
                    } else {
                        smbRelativePath
                    }
                    if (effectiveSmbRelativePath != null && smbConfig.isConfigured) {
                        dao.updateSmbRelativePath(recordingId, effectiveSmbRelativePath, SmbRecordingStorage.computeTargetId(smbConfig))
                    }
                    val recordedBytes = maxOf(totalBytes.get(), localBytes, smbBytes)

                    val markersJson = CommercialSkipMarkers.encode(adMarkers.get())
                    dao.updateCaptureMetadata(
                        id = recordingId,
                        adMarkersJson = markersJson,
                        failoverCount = failovers.get().toInt(),
                    )

                    val hasMedia = recordedBytes >= Recording.MIN_VALID_TS_BYTES ||
                        WindowsRecordingStorage.hasLocalMediaParts(latestAfter, paths, prefs) ||
                        (resumed && DesktopRecordingRecovery.checkRecoverableMedia(activeRec, paths, prefs) {
                            priorSmbConfig
                        } != DesktopRecordingRecovery.MediaCheck.ABSENT)

                    val stopReason = activeStopReasons.remove(recordingId)
                        ?: globalStopReasons.remove(recordingId)
                        ?: CaptureStopReason.NORMAL_END
                    val stoppedByUser = stopReason == CaptureStopReason.USER_STOP ||
                        latestAfter.detailCode == RecordingDetailCodes.STOPPED_BY_USER
                    val nowFinalizeMs = System.currentTimeMillis()
                    val startedLate = !resumed && (actualStartMs - activeRec.startMs > 60_000L)
                    val daemonShutdownMidWindow = (wasCancelled || stopReason == CaptureStopReason.DAEMON_SHUTDOWN) &&
                        !stoppedByUser && nowFinalizeMs < activeRec.endMs
                    val (nextStatus, detailCode, rawDiagnostic) = classifyCaptureOutcome(
                        hasMedia = hasMedia,
                        captureError = captureError,
                        stoppedByUser = stoppedByUser,
                        wasCancelled = wasCancelled,
                        captureNote = captureNote,
                        // The local folder only matters when the media did not end up on the NAS.
                        storageFallback = fallbackReason.get()
                            ?: recordingFolderFallback.takeIf { effectiveSmbRelativePath == null },
                        resumed = resumed,
                        daemonShutdownMidWindow = daemonShutdownMidWindow,
                        startedLate = startedLate,
                    )
                    // Agent log / toast / ExecutionResult only, never the DB row.
                    val diagnostic = redactUrlAndSecrets(rawDiagnostic, sourceSecrets)

                    if (latestAfter.status == Recording.ACTIVE) {
                        dao.transitionWithCode(
                            id = recordingId,
                            expected = Recording.ACTIVE,
                            next = nextStatus,
                            detail = "", // UI shows the localized text for detailCode (D-45)
                            detailCode = detailCode,
                        )
                    }
                    finalizedInDb = true
                    WindowsRecordingStorage.invalidateCachedLocalMediaBytes(recordingId)

                    if (smbBytes >= Recording.MIN_VALID_TS_BYTES && effectiveSmbRelativePath != null && smbConfig.isConfigured) {
                        dao.find(recordingId)?.let { finalized ->
                            runCatching { SmbSharedDvrIndex.publishRecording(smbConfig, finalized) }
                        }
                    } else if (resumed) {
                        // D-24: the resumed run wrote locally; peers still get the NAS part captured before the
                        // interruption, published with the NAS configuration that part belongs to.
                        val priorRel = activeRec.smbRelativePath?.takeIf { it.isNotBlank() }
                        if (priorRel != null && priorSmbConfig.isConfigured && activeRec.matchesSmbConfig(priorSmbConfig)) {
                            val priorBytes = runCatching { SmbRecordingStorage.recordingByteSize(priorSmbConfig, priorRel) }
                                .getOrNull() ?: 0L
                            if (priorBytes >= Recording.MIN_VALID_TS_BYTES) {
                                dao.find(recordingId)?.let { finalized ->
                                    runCatching { SmbSharedDvrIndex.publishRecording(priorSmbConfig, finalized) }
                                }
                            }
                        }
                    }

                    if (showToast && !wasCancelled && !daemonShutdownMidWindow && virtualMachineError == null) {
                        val toastStrings = DvrToastStrings.forLanguageTag(
                            prefs.getString(DvrToastStrings.PREF_APP_LANGUAGE_TAG),
                        )
                        val toastTitle = toastStrings.titleForStatus(nextStatus)
                        val canShowTitle = runSuspendCatching {
                            val parental = ParentalControls(prefs.openParentalStore(paths))
                            ExternalProfilePolicy.load(db, prefs.getString(ProfileController.PREF_ACTIVE_PROFILE_ID), parental)
                                .allowsRecording(activeRec)
                        }.getOrDefault(false)
                        val toastBody = when {
                            !canShowTitle -> toastStrings.redactedBody
                            diagnostic.isBlank() -> activeRec.title
                            else -> "${activeRec.title}: $diagnostic"
                        }
                        WindowsToastNotifier.notifyAsync(toastTitle, toastBody)
                    }

                    shouldCleanupFallback = !daemonShutdownMidWindow
                    shouldCleanupCompletedTask = !daemonShutdownMidWindow
                    ExecutionResult(
                        success = nextStatus == Recording.COMPLETE || nextStatus == Recording.PARTIAL,
                        finalStatus = nextStatus,
                        capturedBytes = recordedBytes,
                        // Agent logs still name the outcome when the stored detail is blank (localized in the UI).
                        detail = diagnostic.ifBlank { detailCode },
                    )
                }
                virtualMachineError?.let { throw it }
                if (wasCancelled) {
                    throw CancellationException("Recording $recordingId cancelled")
                }
                finalizedResult
            } finally {
                withContext(NonCancellable) {
                    if (claimedActive && !finalizedInDb) {
                        runSuspendCatching {
                            val dao = db.recordingDao()
                            val row = dao.find(recordingId)
                            if (row != null && row.status == Recording.ACTIVE) {
                                val p = activePrefs
                                val c = activeCreds
                                if (p != null && c != null) {
                                    DesktopRecordingRecovery.finalizeInterrupted(
                                        row, Recording.ACTIVE, dao, paths, p, { c.getSmbDvrConfig() }, resumedBefore = wasResumed,
                                    )
                                }
                            }
                        }
                        finalizedInDb = true
                        shouldCleanupFallback = true
                        shouldCleanupCompletedTask = true
                    }
                    if (shouldCleanupFallback) {
                        WindowsRecordingStorage.deleteCompanionStreamFallback(paths, recordingId)
                    }
                    runCatching { sleepInhibitor?.close() }
                    if (ownsDb) {
                        runCatching { db.close() }
                    }
                    if (shouldCleanupCompletedTask) {
                        runCatching { cleanupCompletedTaskArtifact(scheduler, recordingId) }
                    }
                }
            }
        }
    }

    private suspend fun acquireRecordingLockWithRetry(recordingId: String): WindowsRecordingStorage.RecordingLockAcquireResult {
        var result = WindowsRecordingStorage.acquireRecordingLock(paths, recordingId)
        for (delayMs in lockRetryDelaysMs) {
            if (result !is WindowsRecordingStorage.RecordingLockAcquireResult.AlreadyHeld) break
            delay(delayMs)
            result = WindowsRecordingStorage.acquireRecordingLock(paths, recordingId)
        }
        return result
    }

    private fun cleanupCompletedTaskArtifact(scheduler: DesktopDvrScheduler, recordingId: String) {
        when (scheduler) {
            is MacOsLaunchdScheduler -> {
                // Remove one-shot plist file on completion so launchd cannot re-trigger it annually.
                scheduler.cleanupCompletedRecordingPlist(recordingId)
            }
            is LinuxSystemdScheduler -> {
                // Remove timer unit without stopping the currently-finishing service unit itself.
                scheduler.cleanupCompletedRecordingUnits(recordingId)
            }
            else -> {
                scheduler.deleteRecordingTask(recordingId)
            }
        }
    }

    suspend fun recoverInterruptedAndReschedule(
        scheduler: DesktopDvrScheduler = DesktopDvrSchedulers.forCurrentOs(paths),
        showToast: Boolean = false,
        dbOverride: DialbirdDatabase? = null,
    ): List<String> {
        paths.ensureDirectories()
        val ownsDb = dbOverride == null
        val db = dbOverride ?: openDatabase()
        val prefs = WindowsPreferencesStore(paths)
        val creds = DesktopCredentialStore(DesktopPlatformPaths.detect(paths.rootDir))
        val dueIds = LinkedHashSet<String>()
        val activeIds = LinkedHashSet<String>()
        val desiredSchedules = LinkedHashMap<String, Long>()
        val desiredEnds = HashMap<String, Long>()
        try {
            val now = System.currentTimeMillis()
            val dao = db.recordingDao()
            // H02/H17: also recover recordings interrupted by daemon shutdown while their broadcast window is still open.
            DesktopRecordingRecovery.recoverDeleting(dao, paths, prefs) { creds.getSmbDvrConfig() }
            for (interrupted in dao.interruptedRecoverable(now)) {
                if (interrupted.endMs - now > DesktopRecordingRecovery.RESUME_MIN_REMAINING_MS &&
                    !WindowsRecordingStorage.isRecordingLockHeld(paths, interrupted.id)
                ) {
                    val moved = dao.transitionWithCode(
                        id = interrupted.id,
                        expected = Recording.PARTIAL,
                        next = Recording.SCHEDULED,
                        detail = "",
                        detailCode = RecordingDetailCodes.INTERRUPTED_RESUMED,
                    )
                    if (moved > 0) {
                        dueIds.add(interrupted.id)
                        activeIds.add(interrupted.id)
                    }
                }
            }
            val pending = dao.pending()
            val smbConfigProvider = { creds.getSmbDvrConfig() }
            for (rec in pending) {
                when (rec.status) {
                    Recording.ACTIVE -> {
                        when (
                            DesktopRecordingRecovery.recoverInterruptedActive(
                                rec = rec,
                                dao = dao,
                                paths = paths,
                                prefs = prefs,
                                smbConfigProvider = smbConfigProvider,
                                nowMs = now,
                            )
                        ) {
                            // Active capture is still running in another process; never abort or orphan-delete it.
                            DesktopRecordingRecovery.Outcome.STILL_RUNNING -> activeIds.add(rec.id)
                            // D-24: window still open, so capture the remainder into a new part (Android parity).
                            DesktopRecordingRecovery.Outcome.RESUME -> {
                                dueIds.add(rec.id)
                                activeIds.add(rec.id)
                            }
                            DesktopRecordingRecovery.Outcome.FINALIZED -> {
                                WindowsRecordingStorage.deleteCompanionStreamFallback(paths, rec.id)
                                runCatching { scheduler.deleteRecordingTask(rec.id) }
                            }
                            DesktopRecordingRecovery.Outcome.UNCHANGED -> activeIds.add(rec.id)
                        }
                    }
                    Recording.SCHEDULED -> {
                        if (rec.endMs <= now) {
                            if (rec.detailCode == RecordingDetailCodes.INTERRUPTED_RESUMED) {
                                DesktopRecordingRecovery.finalizeInterrupted(
                                    rec = rec,
                                    expected = Recording.SCHEDULED,
                                    dao = dao,
                                    paths = paths,
                                    prefs = prefs,
                                    smbConfigProvider = smbConfigProvider,
                                )
                            } else {
                                dao.transitionWithCode(
                                    id = rec.id,
                                    expected = Recording.SCHEDULED,
                                    next = Recording.FAILED,
                                    detail = "",
                                    detailCode = RecordingDetailCodes.MISSED_WINDOW,
                                )
                            }
                            WindowsRecordingStorage.deleteCompanionStreamFallback(paths, rec.id)
                            runCatching { scheduler.deleteRecordingTask(rec.id) }
                        } else if (rec.startMs <= now + 5_000L) {
                            dueIds.add(rec.id)
                            activeIds.add(rec.id)
                        } else {
                            desiredSchedules[rec.id] = rec.startMs
                            desiredEnds[rec.id] = rec.endMs
                        }
                    }
                }
            }
        } finally {
            if (ownsDb) {
                runCatching { db.close() }
            }
        }
        val retainedIds = activeIds + desiredSchedules.keys
        runCatching { WindowsRecordingStorage.pruneStaleRecordingLocks(paths, retainedIds) }
        runCatching { WindowsRecordingStorage.pruneStaleCompanionFallbacks(paths, retainedIds) }
        if (scheduler is MacOsLaunchdScheduler) {
            runCatching { scheduler.pruneStaleLaunchdLogs(retainedIds) }
        }
        runCatching {
            scheduler.reconcileRecordingTasks(
                desiredSchedules = desiredSchedules,
                activeRecordingIds = activeIds,
                wakeToRun = true,
                allowLoopback = allowLoopbackStreams,
                desiredEnds = desiredEnds,
            )
        }
        if (dueIds.isNotEmpty()) {
            supervisorScope {
                for (id in dueIds) {
                    launch(Dispatchers.IO) {
                        runSuspendCatching {
                            executeRecording(id, showToast = showToast, scheduler = scheduler, dbOverride = dbOverride)
                        }.onFailure { failure ->
                            if (failure is VirtualMachineError) throw failure
                            System.err.println("DVR recovery failed: ${failure.javaClass.simpleName}")
                        }
                    }
                }
            }
        }
        return dueIds.toList()
    }

    suspend fun findDueScheduledIds(dbOverride: DialbirdDatabase? = null): List<String> {
        val ownsDb = dbOverride == null
        val db = dbOverride ?: openDatabase()
        return try {
            val now = System.currentTimeMillis()
            val dao = db.recordingDao()
            val pending = dao.pending()
            if (pending.any { it.status == Recording.ACTIVE }) {
                val prefs = WindowsPreferencesStore(paths)
                val creds by lazy { DesktopCredentialStore(DesktopPlatformPaths.detect(paths.rootDir)) }
                for (row in pending) {
                    if (row.status != Recording.ACTIVE || row.id in activeLiveCaptures.keys) continue
                    runSuspendCatching {
                        DesktopRecordingRecovery.recoverInterruptedActive(
                            row, dao, paths, prefs, { creds.getSmbDvrConfig() }, now,
                        )
                    }.onFailure { System.err.println("DVR poll recovery failed: ${it.javaClass.simpleName}") }
                }
            }
            (if (pending.any { it.status == Recording.ACTIVE }) dao.pending() else pending)
                .filter {
                    it.status == Recording.SCHEDULED &&
                        it.startMs <= now + 1_500L &&
                        it.endMs > now &&
                        !DvrSchedulePlanner.isScheduleInProgress(it.id)
                }
                .map { it.id }
        } finally {
            if (ownsDb) {
                runCatching { db.close() }
            }
        }
    }

    companion object {
        /** ~1 s of retries before treating a held recording lock as a running capture (D-47). */
        val DEFAULT_LOCK_RETRY_DELAYS_MS: List<Long> = listOf(100L, 200L, 300L, 400L)

        /** How often a running capture re-reads its row for stop/delete requests from the GUI or LAN Companion. */
        const val WATCH_INTERVAL_MS = 1_200L

        /** Upper bound of the backoff between row reads while the database keeps failing (SQLITE_BUSY/locked). */
        const val WATCH_MAX_BACKOFF_MS = 10_000L

        private val TERMINAL_OR_SKIPPED_STATUSES = setOf(
            Recording.COMPLETE,
            Recording.FAILED,
            Recording.DELETING,
            Recording.PARTIAL,
            Recording.SKIPPED,
        )

        /** Delay before the next row read after [consecutiveReadFailures] failed reads in a row. */
        internal fun watchDelayMs(consecutiveReadFailures: Int): Long {
            if (consecutiveReadFailures <= 0) return WATCH_INTERVAL_MS
            return (WATCH_INTERVAL_MS shl consecutiveReadFailures.coerceAtMost(4)).coerceAtMost(WATCH_MAX_BACKOFF_MS)
        }

        /**
         * Classifies capture completion into `(status, detailCode, rawDiagnostic)` (D-45 & `VP2-OPS-02`).
         * A clean full-window capture that failed over from NAS to local storage is marked
         * `COMPLETE` with [RecordingDetailCodes.STORAGE_FALLBACK] (Android `RecordingService` parity).
         */
        internal fun classifyCaptureOutcome(
            hasMedia: Boolean,
            captureError: Throwable?,
            stoppedByUser: Boolean,
            wasCancelled: Boolean,
            captureNote: String,
            storageFallback: String?,
            resumed: Boolean,
            daemonShutdownMidWindow: Boolean = false,
            startedLate: Boolean = false,
        ): Triple<String, String, String> {
            val captureFailure = captureError as? CaptureError
            val captureDiagnostic = captureFailure?.message?.takeIf { it.isNotBlank() }
            return when {
                // Nothing captured yet and the window is still open: re-queue the row, since recovery never retries
                // FAILED rows. A capture that had already failed on its own keeps that verdict.
                !hasMedia && daemonShutdownMidWindow && !stoppedByUser && captureError == null -> {
                    val code = if (resumed) RecordingDetailCodes.INTERRUPTED_RESUMED else RecordingDetailCodes.SCHEDULED
                    Triple(Recording.SCHEDULED, code, "")
                }
                !hasMedia -> {
                    val code = captureFailure?.detailCode ?: when {
                        // M161: stoppedByUser takes precedence over daemonShutdownMidWindow so a user Stop
                        // (SIGTERM on Linux/macOS) is never mislabeled as an interruption.
                        stoppedByUser -> RecordingDetailCodes.STOPPED_BY_USER
                        wasCancelled || daemonShutdownMidWindow -> RecordingDetailCodes.INTERRUPTED
                        else -> RecordingDetailCodes.STREAM_ERROR
                    }
                    Triple(Recording.FAILED, code, captureDiagnostic.orEmpty())
                }
                stoppedByUser -> {
                    Triple(Recording.PARTIAL, RecordingDetailCodes.STOPPED_BY_USER, captureDiagnostic ?: captureNote.ifBlank { storageFallback.orEmpty() })
                }
                daemonShutdownMidWindow -> {
                    // H02: graceful daemon shutdown while window is open must stay PARTIAL (INTERRUPTED)
                    // so restart recovery appends a second part instead of permanently truncating as COMPLETE.
                    val code = if (resumed) RecordingDetailCodes.INTERRUPTED_RESUMED else RecordingDetailCodes.INTERRUPTED
                    Triple(Recording.PARTIAL, code, captureDiagnostic ?: storageFallback.orEmpty())
                }
                captureError != null || captureNote.isNotBlank() -> {
                    val code = when {
                        captureFailure != null -> captureFailure.detailCode ?: RecordingDetailCodes.STREAM_ERROR
                        captureNote.isNotBlank() -> RecordingDetailCodes.PARTIAL
                        storageFallback != null -> RecordingDetailCodes.STORAGE_FALLBACK
                        else -> RecordingDetailCodes.PARTIAL
                    }
                    val msg = captureDiagnostic ?: captureNote.ifBlank { storageFallback.orEmpty() }
                    Triple(Recording.PARTIAL, code, msg)
                }
                resumed -> {
                    // Part of the window was lost while no capture ran: never report it as complete.
                    Triple(Recording.PARTIAL, RecordingDetailCodes.INTERRUPTED_RESUMED, storageFallback.orEmpty())
                }
                startedLate -> {
                    // H02: Android parity — initial capture starting >60s after scheduled start is PARTIAL.
                    Triple(Recording.PARTIAL, RecordingDetailCodes.PARTIAL, storageFallback.orEmpty())
                }
                storageFallback != null -> {
                    // Clean NAS-to-local failover: full recording captured locally, surface STORAGE_FALLBACK.
                    Triple(Recording.COMPLETE, RecordingDetailCodes.STORAGE_FALLBACK, storageFallback)
                }
                else -> {
                    Triple(Recording.COMPLETE, RecordingDetailCodes.COMPLETED, "")
                }
            }
        }

        /**
         * Watches a running capture's row and calls [stopCapture] once the row is confirmed gone, is no longer
         * ACTIVE (DELETING, finalized elsewhere), carries a STOPPED_BY_USER request, or its window has ended.
         *
         * A failed read (e.g. SQLITE_BUSY while the GUI or another agent holds the write lock) says nothing about the
         * row, so it never stops the capture: the read is retried with backoff and the last known end time still
         * applies. Returns after [stopCapture] ran; cancellation of the caller ends the watch.
         */
        internal suspend fun monitorRecordingRow(
            initialEndMs: Long,
            readRow: suspend () -> Recording?,
            stopCapture: () -> Unit,
            nowMs: () -> Long = System::currentTimeMillis,
            sleep: suspend (Long) -> Unit = { delay(it) },
        ) {
            var knownEndMs = initialEndMs
            var consecutiveReadFailures = 0
            while (true) {
                sleep(watchDelayMs(consecutiveReadFailures))
                val read = runSuspendCatching { readRow() }
                if (read.isFailure) {
                    consecutiveReadFailures++
                    if (nowMs() >= knownEndMs) {
                        stopCapture()
                        return
                    }
                    continue
                }
                consecutiveReadFailures = 0
                val latest = read.getOrNull()
                if (latest == null ||
                    latest.status != Recording.ACTIVE ||
                    latest.detailCode == RecordingDetailCodes.STOPPED_BY_USER
                ) {
                    stopCapture()
                    return
                }
                knownEndMs = latest.endMs
                if (nowMs() >= knownEndMs) {
                    stopCapture()
                    return
                }
            }
        }

        private class CountingOutputStream(
            private val delegate: java.io.OutputStream,
            private val counter: AtomicLong,
        ) : java.io.OutputStream() {
            override fun write(b: Int) {
                delegate.write(b)
                counter.incrementAndGet()
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                delegate.write(b, off, len)
                if (len > 0) counter.addAndGet(len.toLong())
            }

            override fun flush() = delegate.flush()

            override fun close() = delegate.close()
        }

        internal val loopbackHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .proxy(java.net.Proxy.NO_PROXY)
                .connectionPool(IptvHttpClient.sharedBaseClient.connectionPool)
                .dispatcher(IptvHttpClient.sharedBaseClient.dispatcher)
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .addInterceptor { chain ->
                    val req = chain.request()
                    if (!StreamUrlResolver.isLoopbackHttpUrl(req.url.toString())) {
                        // Keep full SSRF, redirect, and credential guards intact for non-loopback requests.
                        IptvHttpClient.sharedBaseClient.newCall(req).execute()
                    } else {
                        chain.proceed(req)
                    }
                }
                .addNetworkInterceptor { chain ->
                    val peer = chain.connection()?.socket()?.inetAddress
                    if (peer != null && !peer.isLoopbackAddress) {
                        throw java.io.IOException("Loopback HTTP client refused non-loopback peer address")
                    }
                    chain.proceed(chain.request())
                }
                .build()
        }

        private val globalLiveCaptures = ConcurrentHashMap<String, LiveCapture>()
        private val globalFanOuts = ConcurrentHashMap<String, MpegTsRingFanOut>()

        internal data class LiveFanOutSubscription(
            val fanOut: MpegTsRingFanOut,
            val lease: MpegTsRingFanOut.LeaseKey,
            val subscriber: MpegTsRingFanOut.Subscriber,
        ) : java.io.Closeable {
            override fun close() {
                runCatching { subscriber.close() }
                runCatching { fanOut.releaseLease(lease) }
            }
        }

        internal fun subscribeActiveCapture(
            recordingId: String,
            owner: String,
            slotId: String,
        ): LiveFanOutSubscription? {
            val fanOut = globalFanOuts[recordingId] ?: return null
            val lease = fanOut.acquireLease(owner, slotId)
            val subscriber = fanOut.subscribe(includePrime = true)
            return LiveFanOutSubscription(fanOut, lease, subscriber)
        }
        private val globalStopReasons = ConcurrentHashMap<String, CaptureStopReason>()
        private val shutdownHookRegistered = AtomicBoolean(false)
        @Volatile
        private var activeRecordFinalizationLatch: java.util.concurrent.CountDownLatch? = null

        /** M161: Registers a finalization latch in `--record` mode so SIGTERM waits briefly for playlist/DB close. */
        internal fun registerRecordFinalizationLatch(latch: java.util.concurrent.CountDownLatch) {
            activeRecordFinalizationLatch = latch
            ensureShutdownHookRegistered()
        }

        internal fun clearRecordFinalizationLatch(latch: java.util.concurrent.CountDownLatch) {
            if (activeRecordFinalizationLatch === latch) {
                activeRecordFinalizationLatch = null
            }
        }

        private fun ensureShutdownHookRegistered() {
            if (shutdownHookRegistered.compareAndSet(false, true)) {
                runCatching {
                    Runtime.getRuntime().addShutdownHook(
                        Thread(
                            {
                                shutdownAllActiveCaptures()
                                runCatching {
                                    activeRecordFinalizationLatch?.await(5_000L, java.util.concurrent.TimeUnit.MILLISECONDS)
                                }
                            },
                            "dialbird-dvr-process-cleanup",
                        ),
                    )
                }
            }
        }

        fun stopCaptureById(recordingId: String, reason: CaptureStopReason = CaptureStopReason.NORMAL_END) {
            globalStopReasons[recordingId] = reason
            globalLiveCaptures.remove(recordingId)?.also { capture ->
                runCatching { capture.stop() }
            }
            globalFanOuts.remove(recordingId)?.also { fanOut ->
                runCatching { fanOut.close() }
            }
        }

        fun shutdownAllActiveCaptures() {
            for ((id, capture) in globalLiveCaptures.entries.toList()) {
                globalStopReasons[id] = CaptureStopReason.DAEMON_SHUTDOWN
                if (globalLiveCaptures.remove(id, capture)) {
                    runCatching { capture.stop() }
                }
                globalFanOuts.remove(id)?.also { fanOut ->
                    runCatching { fanOut.close() }
                }
            }
        }

        fun redactUrlAndSecrets(text: String, secrets: SourceSecrets? = null): String =
            DvrSecretRedactor.redactUrlAndSecrets(text, secrets)
    }
}
