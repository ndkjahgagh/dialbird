package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.windows.WindowsCredentialStore
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.recording.AdBreakMarker
import com.dialbird.app.recording.CaptureError
import com.dialbird.app.recording.CommercialSkipMarkers
import com.dialbird.app.recording.LiveCapture
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDetailCodes
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.recording.SmbSharedDvrIndex
import com.dialbird.app.recording.SmbWriteHandle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Headless DVR execution engine shared by CLI invocations (`--record`, `--recover`, `--daemon`)
 * and integration tests. Operates directly against Room KMP WAL (`dialbird.db`) and DPAPI
 * `WindowsCredentialStore` with zero AWT/GUI or Compose dependencies.
 */
class WindowsDvrExecutor(
    val paths: WindowsPlatformPaths,
    val allowLoopbackStreams: Boolean = false,
) {
    data class ExecutionResult(
        val success: Boolean,
        val finalStatus: String,
        val capturedBytes: Long,
        val detail: String,
    )

    private fun openDatabase(): DialbirdDatabase = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)

    private fun resolveRequest(
        rec: Recording,
        db: DialbirdDatabase,
        creds: WindowsCredentialStore,
        prefs: WindowsPreferencesStore,
    ): Pair<ResolvedPlaybackRequest, (() -> ResolvedPlaybackRequest?)>? {
        val channel = kotlinx.coroutines.runBlocking { db.channelDao().getById(rec.channelId) } ?: return null
        val source = kotlinx.coroutines.runBlocking { db.playlistSourceDao().getById(rec.sourceId) }
        if (source != null && !source.enabled) {
            throw CaptureError("Source is disabled.", RecordingDetailCodes.SOURCE_DISABLED)
        }
        val secrets = creds.getSecrets(rec.sourceId)
        val defaultUa = prefs.getString("default_user_agent").orEmpty()
        val rawReq = StreamUrlResolver.resolveLivePlayback(
            channel = channel,
            source = source,
            secrets = secrets,
            globalDefaultUserAgent = defaultUa,
            useBackupDns = false,
        )
        val primary = if (allowLoopbackStreams && isLoopbackUrl(rawReq.url)) {
            rawReq.copy(allowPrivateLan = true)
        } else {
            rawReq
        }
        val backupProvider: () -> ResolvedPlaybackRequest? = provider@{
            if (source?.sourceType == SourceType.XTREAM.name && secrets.xtreamBackupBaseUrl.isNotBlank()) {
                StreamUrlResolver.resolveLivePlayback(
                    channel = channel,
                    source = source,
                    secrets = secrets,
                    globalDefaultUserAgent = defaultUa,
                    useBackupDns = true,
                ).takeIf { it.url != primary.url }
            } else {
                null
            }
        }
        return primary to backupProvider
    }

    suspend fun executeRecording(
        recordingId: String,
        showToast: Boolean = true,
    ): ExecutionResult {
        paths.ensureDirectories()
        val db = openDatabase()
        val prefs = WindowsPreferencesStore(paths)
        val creds = WindowsCredentialStore(paths)
        try {
            val initial = db.recordingDao().find(recordingId)
                ?: return ExecutionResult(false, "Missing", 0L, "Recording not found: $recordingId")

            if (initial.status in setOf(Recording.COMPLETE, Recording.FAILED, Recording.DELETING)) {
                return ExecutionResult(
                    success = initial.status == Recording.COMPLETE,
                    finalStatus = initial.status,
                    capturedBytes = 0L,
                    detail = initial.detail,
                )
            }

            val dao = db.recordingDao()
            if (initial.status == Recording.SCHEDULED) {
                while (System.currentTimeMillis() < initial.startMs - 500L) {
                    val latest = dao.find(recordingId)
                        ?: return ExecutionResult(false, "Missing", 0L, "Cancelled before start")
                    if (latest.status != Recording.SCHEDULED) {
                        return ExecutionResult(false, latest.status, 0L, latest.detail)
                    }
                    val remaining = (initial.startMs - System.currentTimeMillis()).coerceIn(200L, 2_000L)
                    delay(remaining)
                }
                if (System.currentTimeMillis() >= initial.endMs) {
                    dao.transitionWithCode(
                        id = recordingId,
                        expected = Recording.SCHEDULED,
                        next = Recording.FAILED,
                        detail = "Scheduled window already ended.",
                        detailCode = RecordingDetailCodes.MISSED_WINDOW,
                    )
                    return ExecutionResult(false, Recording.FAILED, 0L, "Missed recording window")
                }
                val claimed = dao.transitionWithCode(
                    id = recordingId,
                    expected = Recording.SCHEDULED,
                    next = Recording.ACTIVE,
                    detail = "Recording...",
                    detailCode = RecordingDetailCodes.ACTIVE,
                )
                if (claimed == 0) {
                    val current = dao.find(recordingId)
                    if (current == null || current.status != Recording.ACTIVE) {
                        return ExecutionResult(false, current?.status ?: "Missing", 0L, "Already claimed or cancelled")
                    }
                }
            }

            val activeRec = dao.find(recordingId)
                ?: return ExecutionResult(false, "Missing", 0L, "Recording removed")
            val (request, backupProvider) = try {
                resolveRequest(activeRec, db, creds, prefs)
                    ?: run {
                        dao.transitionWithCode(
                            id = recordingId,
                            expected = Recording.ACTIVE,
                            next = Recording.FAILED,
                            detail = "Channel not found.",
                            detailCode = RecordingDetailCodes.STREAM_ERROR,
                        )
                        return ExecutionResult(false, Recording.FAILED, 0L, "Channel not found")
                    }
            } catch (e: CaptureError) {
                dao.transitionWithCode(
                    id = recordingId,
                    expected = Recording.ACTIVE,
                    next = Recording.FAILED,
                    detail = e.message ?: "Stream resolution failed.",
                    detailCode = e.detailCode,
                )
                return ExecutionResult(false, Recording.FAILED, 0L, e.message ?: "Stream error")
            }

            val recDir = WindowsRecordingStorage.resolveRecordingDir(activeRec, paths, prefs).apply { mkdirs() }
            dao.updateSafDocumentUri(recordingId, recDir.toURI().toString())

            val smbConfig: SmbDvrConfig = creds.getSmbDvrConfig()
            val smbHandleRef = AtomicReference<SmbWriteHandle?>(null)
            var smbTargetId: String? = null
            var smbRelativePath: String? = null
            val smbFactory: (() -> java.io.OutputStream?)? = if (smbConfig.isConfigured) {
                val safeName = WindowsRecordingStorage.buildSafeSmbFileName(activeRec)
                val opened = runCatching { SmbRecordingStorage.openRecordingOutputStream(smbConfig, safeName) }.getOrNull()
                if (opened != null) {
                    smbHandleRef.set(opened)
                    smbRelativePath = opened.relativePath
                    smbTargetId = SmbRecordingStorage.computeTargetId(smbConfig)
                    dao.updateSmbRelativePath(recordingId, smbRelativePath, smbTargetId)
                    ({ opened.outputStream })
                } else {
                    null
                }
            } else {
                null
            }

            val httpClient: OkHttpClient = if (allowLoopbackStreams && isLoopbackUrl(request.url)) {
                OkHttpClient.Builder()
                    .connectTimeout(10, TimeUnit.SECONDS)
                    .readTimeout(20, TimeUnit.SECONDS)
                    .build()
            } else {
                IptvHttpClient.sharedBaseClient
            }

            val totalBytes = AtomicLong(0L)
            val failovers = AtomicLong(activeRec.failoverCount.toLong())
            val adMarkers = AtomicReference<List<AdBreakMarker>>(emptyList())
            val fallbackReason = AtomicReference<String?>(null)
            val capture = LiveCapture(
                dir = recDir,
                request = request,
                endMs = activeRec.endMs,
                client = httpClient,
                outputStreamFactory = smbFactory,
                onStorageFallback = { reason -> fallbackReason.set(reason) },
                onBytesWritten = { delta -> totalBytes.addAndGet(delta) },
                backupRequestProvider = backupProvider,
                onBackupFailover = { count -> failovers.set(count.toLong()) },
                onAdMarkersUpdated = { markers -> adMarkers.set(markers) },
            )

            var captureNote = ""
            var captureError: Throwable? = null
            coroutineScope {
                val watcher = launch(Dispatchers.IO) {
                    while (isActive) {
                        delay(1_200L)
                        val latest = runCatching { dao.find(recordingId) }.getOrNull()
                        if (latest == null ||
                            latest.status == Recording.DELETING ||
                            latest.status != Recording.ACTIVE
                        ) {
                            capture.stop()
                            break
                        }
                        if (System.currentTimeMillis() >= latest.endMs) {
                            capture.stop()
                            break
                        }
                    }
                }
                try {
                    captureNote = kotlinx.coroutines.withContext(Dispatchers.IO) {
                        capture.run()
                    }
                } catch (c: CancellationException) {
                    capture.stop()
                    throw c
                } catch (t: Throwable) {
                    captureError = t
                } finally {
                    watcher.cancel()
                    runCatching { smbHandleRef.getAndSet(null)?.close() }
                }
            }

            val latestAfter = dao.find(recordingId)
            if (latestAfter == null || latestAfter.status == Recording.DELETING) {
                WindowsRecordingStorage.deleteLocalMedia(activeRec, paths, prefs)
                return ExecutionResult(false, latestAfter?.status ?: "Deleted", 0L, "Deleted during capture")
            }

            val localBytes = WindowsRecordingStorage.localMediaBytes(latestAfter, paths, prefs)
            val smbBytes = if (smbRelativePath != null && smbConfig.isConfigured) {
                runCatching { SmbRecordingStorage.recordingByteSize(smbConfig, smbRelativePath) }.getOrNull() ?: 0L
            } else 0L
            val recordedBytes = maxOf(totalBytes.get(), localBytes, smbBytes)

            val markersJson = CommercialSkipMarkers.encode(adMarkers.get())
            dao.updateCaptureMetadata(
                id = recordingId,
                adMarkersJson = markersJson,
                failoverCount = failovers.get().toInt(),
            )

            val hasMedia = recordedBytes >= Recording.MIN_VALID_TS_BYTES ||
                WindowsRecordingStorage.hasLocalMediaParts(latestAfter, paths, prefs)

            val (nextStatus, detailCode, detailMsg) = when {
                !hasMedia -> {
                    val err = captureError
                    val code = (err as? CaptureError)?.detailCode ?: RecordingDetailCodes.STREAM_ERROR
                    val msg = err?.message ?: "No valid media was captured."
                    Triple(Recording.FAILED, code, msg)
                }
                captureError != null || captureNote.isNotBlank() || latestAfter.detailCode == RecordingDetailCodes.STOPPED_BY_USER -> {
                    val msg = captureError?.message
                        ?: captureNote.ifBlank { fallbackReason.get() ?: "Saved partial recording (${formatBytes(recordedBytes)})." }
                    Triple(Recording.PARTIAL, RecordingDetailCodes.PARTIAL, msg)
                }
                else -> {
                    Triple(Recording.COMPLETE, RecordingDetailCodes.COMPLETED, "Saved (${formatBytes(recordedBytes)})")
                }
            }

            if (latestAfter.status == Recording.ACTIVE) {
                dao.transitionWithCode(
                    id = recordingId,
                    expected = Recording.ACTIVE,
                    next = nextStatus,
                    detail = detailMsg,
                    detailCode = detailCode,
                )
            }

            if (hasMedia && smbRelativePath != null && smbConfig.isConfigured) {
                dao.find(recordingId)?.let { finalized ->
                    runCatching { SmbSharedDvrIndex.publishRecording(smbConfig, finalized) }
                }
            }

            if (showToast) {
                val toastTitle = when (nextStatus) {
                    Recording.COMPLETE -> "Dialbird DVR Saved"
                    Recording.PARTIAL -> "Dialbird DVR Saved (Partial)"
                    else -> "Dialbird DVR Failed"
                }
                WindowsToastNotifier.notifyAsync(toastTitle, "${activeRec.title}: $detailMsg")
            }

            return ExecutionResult(
                success = nextStatus == Recording.COMPLETE || nextStatus == Recording.PARTIAL,
                finalStatus = nextStatus,
                capturedBytes = recordedBytes,
                detail = detailMsg,
            )
        } finally {
            db.close()
        }
    }

    suspend fun recoverInterruptedAndReschedule(
        scheduler: WindowsTaskScheduler = WindowsTaskScheduler(paths),
        showToast: Boolean = false,
    ): List<String> {
        paths.ensureDirectories()
        val db = openDatabase()
        val prefs = WindowsPreferencesStore(paths)
        val creds = WindowsCredentialStore(paths)
        val dueIds = ArrayList<String>()
        try {
            val now = System.currentTimeMillis()
            val dao = db.recordingDao()
            val pending = dao.pending()
            for (rec in pending) {
                when (rec.status) {
                    Recording.ACTIVE -> {
                        val smbCfg = creds.getSmbDvrConfig()
                        val hasLocal = WindowsRecordingStorage.localMediaBytes(rec, paths, prefs) >= Recording.MIN_VALID_TS_BYTES
                        val hasSmb = rec.smbRelativePath?.let { rel ->
                            smbCfg.isConfigured && (runCatching { SmbRecordingStorage.recordingByteSize(smbCfg, rel) }.getOrNull() ?: 0L) >= Recording.MIN_VALID_TS_BYTES
                        } ?: false
                        if (hasLocal || hasSmb) {
                            dao.transitionWithCode(
                                id = rec.id,
                                expected = Recording.ACTIVE,
                                next = Recording.PARTIAL,
                                detail = "Recovered partial recording after restart.",
                                detailCode = RecordingDetailCodes.INTERRUPTED,
                            )
                        } else {
                            dao.transitionWithCode(
                                id = rec.id,
                                expected = Recording.ACTIVE,
                                next = Recording.FAILED,
                                detail = "Recording was interrupted before capturing media.",
                                detailCode = RecordingDetailCodes.INTERRUPTED,
                            )
                        }
                    }
                    Recording.SCHEDULED -> {
                        if (rec.endMs <= now) {
                            dao.transitionWithCode(
                                id = rec.id,
                                expected = Recording.SCHEDULED,
                                next = Recording.FAILED,
                                detail = "Scheduled recording window elapsed while PC was offline.",
                                detailCode = RecordingDetailCodes.MISSED_WINDOW,
                            )
                        } else if (rec.startMs <= now + 5_000L) {
                            dueIds.add(rec.id)
                        } else {
                            scheduler.scheduleRecordingTask(
                                recordingId = rec.id,
                                startEpochMs = rec.startMs,
                                allowLoopback = allowLoopbackStreams,
                            )
                        }
                    }
                }
            }
        } finally {
            db.close()
        }
        for (id in dueIds) {
            executeRecording(id, showToast = showToast)
        }
        return dueIds
    }

    suspend fun findDueScheduledIds(): List<String> {
        val db = openDatabase()
        return try {
            val now = System.currentTimeMillis()
            db.recordingDao().pending()
                .filter { it.status == Recording.SCHEDULED && it.startMs <= now + 1_500L && it.endMs > now }
                .map { it.id }
        } finally {
            db.close()
        }
    }

    companion object {
        private fun isLoopbackUrl(url: String): Boolean {
            val lower = url.lowercase()
            return lower.startsWith("http://127.0.0.1") ||
                lower.startsWith("https://127.0.0.1") ||
                lower.startsWith("http://localhost") ||
                lower.startsWith("https://localhost") ||
                lower.startsWith("http://[::1]")
        }

        private fun formatBytes(bytes: Long): String {
            if (bytes < 1024L) return "$bytes B"
            val kb = bytes / 1024.0
            if (kb < 1024.0) return String.format(java.util.Locale.US, "%.1f KB", kb)
            val mb = kb / 1024.0
            if (mb < 1024.0) return String.format(java.util.Locale.US, "%.1f MB", mb)
            return String.format(java.util.Locale.US, "%.2f GB", mb / 1024.0)
        }
    }
}
