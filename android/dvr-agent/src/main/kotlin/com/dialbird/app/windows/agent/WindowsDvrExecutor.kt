package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.vm.ExternalProfilePolicy
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.DesktopPlatformPaths
import com.dialbird.app.data.desktop.detectDesktopOs
import com.dialbird.app.data.ingest.DispatcharrFailoverPolicy
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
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
import com.sun.jna.Native
import com.sun.jna.win32.StdCallLibrary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.Closeable
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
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

    private val activeLiveCaptures = ConcurrentHashMap<String, LiveCapture>()

    /** Test seam: runs right before the claimed recording's stream is resolved (null in production). */
    internal var beforeResolveRequestForTest: (suspend () -> Unit)? = null

    fun stopRecordingCapture(recordingId: String) {
        activeLiveCaptures.remove(recordingId)?.also { capture ->
            globalLiveCaptures.remove(recordingId, capture)
            runCatching { capture.stop() }
        }
    }

    fun stopAllActiveCaptures() {
        for (id in activeLiveCaptures.keys.toList()) {
            stopRecordingCapture(id)
        }
    }

    private fun openDatabase(): DialbirdDatabase = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)

    private suspend fun resolveMatchedChannel(rec: Recording, db: DialbirdDatabase): ChannelEntity? {
        db.channelDao().getById(rec.channelId)?.let { return it }
        val enabled = db.channelDao().getAllEnabledChannels()
        if (enabled.isEmpty()) return null
        val feed = rec.feedKey.trim()
        if (feed.isNotEmpty()) {
            enabled.firstOrNull { it.canonicalKey == feed }?.let { return it }
        }
        val title = rec.channelTitle.trim()
        if (title.isNotEmpty()) {
            enabled.firstOrNull { it.title.trim().equals(title, ignoreCase = true) }?.let { return it }
            val normTarget = normalizeChannelTitle(title)
            if (normTarget.isNotEmpty()) {
                enabled.firstOrNull { normalizeChannelTitle(it.title) == normTarget }?.let { return it }
            }
        }
        return null
    }

    private data class ResolvedCaptureRequests(
        val primary: ResolvedPlaybackRequest,
        val backupProvider: () -> ResolvedPlaybackRequest?,
        val usesLoopback: Boolean,
    )

    private suspend fun resolveRequest(
        rec: Recording,
        db: DialbirdDatabase,
        creds: DesktopCredentialStore,
        prefs: WindowsPreferencesStore,
        captureSecrets: (SourceSecrets) -> Unit,
    ): ResolvedCaptureRequests? {
        val defaultUa = prefs.getString("default_user_agent").orEmpty()
        val channel = resolveMatchedChannel(rec, db)
        if (channel == null) {
            val fallback = WindowsRecordingStorage.readCompanionStreamFallback(paths, rec.id) ?: return null
            val url = fallback.streamUrl.trim()
            val loopbackOk = allowLoopbackStreams && StreamUrlResolver.isLoopbackHttpUrl(url)
            if (!loopbackOk && !StreamUrlResolver.isSafeHttpUrl(url)) {
                throw CaptureError("Companion stream URL failed safety validation.", RecordingDetailCodes.STREAM_ERROR)
            }
            val parsedHost = url.toParsedHttpUrlOrNull()?.host.orEmpty()
            val allowPrivateLan = loopbackOk || StreamUrlResolver.isPrivateLanHostString(parsedHost)
            val ua = StreamUrlResolver.sanitizeHeaderValue(fallback.userAgent)
                .ifBlank { StreamUrlResolver.sanitizeHeaderValue(defaultUa) }
                .ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
            val primary = ResolvedPlaybackRequest(
                url = url,
                userAgent = ua,
                allowPrivateLan = allowPrivateLan,
            )
            return ResolvedCaptureRequests(
                primary = primary,
                backupProvider = { null },
                usesLoopback = StreamUrlResolver.isLoopbackHttpUrl(primary.url),
            )
        }
        val effectiveSourceId = channel.sourceId
        val source = db.playlistSourceDao().getById(effectiveSourceId)
        if (source != null && !source.enabled) {
            throw CaptureError("Source is disabled.", RecordingDetailCodes.SOURCE_DISABLED)
        }
        val secretsCache = HashMap<String, SourceSecrets>()
        val secretsForSource: (String) -> SourceSecrets = { srcId ->
            secretsCache.getOrPut(srcId) { creds.getSecrets(srcId) }
        }
        val secrets = secretsForSource(effectiveSourceId).also(captureSecrets)
        val rawReq = StreamUrlResolver.resolveLivePlaybackAtDnsIndex(
            channel = channel,
            source = source,
            secrets = secrets,
            globalDefaultUserAgent = defaultUa,
            backupDnsIndex = 0,
        )
        val primary = if (allowLoopbackStreams && StreamUrlResolver.isLoopbackHttpUrl(rawReq.url)) {
            rawReq.copy(allowPrivateLan = true)
        } else {
            rawReq
        }

        val enabledSources = db.playlistSourceDao().getEnabled()
        val enabledById = enabledSources.associateBy { it.id }
        val sourceTypeBySourceId = enabledSources.associate { it.id to it.sourceType }
        val parental = ParentalControls(prefs.openParentalStore(paths))
        val policy = ExternalProfilePolicy.load(
            db,
            prefs.getString(ProfileController.PREF_ACTIVE_PROFILE_ID),
            parental,
        )
        val channelPrefsById = db.channelPrefDao().getAll().associateBy { it.channelId }
        val seenPeerIds = HashSet<String>().apply { add(channel.channelId) }
        val peers = ArrayList<Pair<ChannelEntity, PlaylistSourceEntity>>(4)

        val explicitId = channelPrefsById[channel.channelId]?.backupChannelId?.trim()
        if (!explicitId.isNullOrEmpty() && seenPeerIds.add(explicitId)) {
            val explicitCh = db.channelDao().getById(explicitId)
            val explicitSrc = explicitCh?.let { enabledById[it.sourceId] }
            if (explicitCh != null &&
                explicitSrc != null &&
                !DispatcharrFailoverPolicy.isRedundantHop(channel, explicitCh, sourceTypeBySourceId) &&
                policy.allowsChannel(explicitCh)
            ) {
                peers.add(explicitCh to explicitSrc)
            }
        }
        if (channel.canonicalKey.isNotBlank()) {
            val candidateIds = db.channelDao().getDedupRowsForEnabledSources()
                .asSequence()
                .filter {
                    it.channelId !in seenPeerIds &&
                        it.canonicalKey == channel.canonicalKey &&
                        it.sourceId != channel.sourceId
                }
                .map { it.channelId }
                .take(16)
                .toList()
            if (candidateIds.isNotEmpty()) {
                val candidatesById = db.channelDao().getByIds(candidateIds).associateBy { it.channelId }
                var addedCross = 0
                for (cid in candidateIds) {
                    if (addedCross >= 2) break
                    val peer = candidatesById[cid] ?: continue
                    val peerSrc = enabledById[peer.sourceId] ?: continue
                    if (!DispatcharrFailoverPolicy.isRedundantHop(channel, peer, sourceTypeBySourceId) &&
                        policy.allowsChannel(peer) &&
                        seenPeerIds.add(peer.channelId)
                    ) {
                        peers.add(peer to peerSrc)
                        addedCross++
                    }
                }
            }
        }

        val failoverSpecs = LiveCapture.buildOrderedDvrFailoverSpecs(
            primaryChannel = channel,
            primarySource = source,
            primarySecrets = secrets,
            primaryUrl = primary.url,
            peers = peers,
            secretsForSource = secretsForSource,
            globalDefaultUserAgent = defaultUa,
            allowLoopbackStreams = allowLoopbackStreams,
            primaryDnsIndex = 0,
        )
        val failoverQueue = ArrayDeque(failoverSpecs)
        val seenUrls = HashSet<String>().apply { add(primary.url) }
        val backupProvider: () -> ResolvedPlaybackRequest? = provider@{
            synchronized(failoverQueue) {
                while (failoverQueue.isNotEmpty()) {
                    val next = failoverQueue.removeFirst()
                    if (seenUrls.add(next.url)) {
                        return@provider next
                    }
                }
                null
            }
        }
        val usesLoopback = StreamUrlResolver.isLoopbackHttpUrl(primary.url) ||
            failoverSpecs.any { StreamUrlResolver.isLoopbackHttpUrl(it.url) }
        return ResolvedCaptureRequests(
            primary = primary,
            backupProvider = backupProvider,
            usesLoopback = usesLoopback,
        )
    }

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
            val sleepInhibitor = acquireSleepInhibitor(recordingId)
            val ownsDb = dbOverride == null
            val db = dbOverride ?: openDatabase()
            var shouldCleanupFallback = false
            var shouldCleanupCompletedTask = false
            try {
                val prefs = WindowsPreferencesStore(paths)
                val creds = DesktopCredentialStore(DesktopPlatformPaths.detect(paths.rootDir))
                val initial = db.recordingDao().find(recordingId)
                    ?: return@use ExecutionResult(false, "Missing", 0L, "Recording not found: $recordingId")

                if (initial.status != Recording.SCHEDULED) {
                    val isTerminalOrSkipped = initial.status in setOf(
                        Recording.COMPLETE,
                        Recording.FAILED,
                        Recording.DELETING,
                        Recording.PARTIAL,
                        Recording.SKIPPED,
                    )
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
                while (System.currentTimeMillis() < initial.startMs - 500L) {
                    val latest = dao.find(recordingId)
                        ?: run {
                            shouldCleanupFallback = true
                            shouldCleanupCompletedTask = true
                            return@use ExecutionResult(false, "Missing", 0L, "Cancelled before start")
                        }
                    if (latest.status != Recording.SCHEDULED) {
                        shouldCleanupFallback = latest.status in setOf(
                            Recording.COMPLETE,
                            Recording.FAILED,
                            Recording.PARTIAL,
                            Recording.SKIPPED,
                            Recording.DELETING,
                        )
                        shouldCleanupCompletedTask = shouldCleanupFallback
                        return@use ExecutionResult(false, latest.status, 0L, latest.detail)
                    }
                    val remaining = (initial.startMs - System.currentTimeMillis()).coerceIn(200L, 2_000L)
                    delay(remaining)
                }
                if (System.currentTimeMillis() >= initial.endMs) {
                    withContext(NonCancellable) {
                        if (resumed) {
                            DesktopRecordingRecovery.finalizeInterrupted(
                                rec = initial,
                                expected = Recording.SCHEDULED,
                                dao = dao,
                                paths = paths,
                                prefs = prefs,
                                smbConfigProvider = { creds.getSmbDvrConfig() },
                            )
                        } else {
                            dao.transitionWithCode(
                                id = recordingId,
                                expected = Recording.SCHEDULED,
                                next = Recording.FAILED,
                                detail = "",
                                detailCode = RecordingDetailCodes.MISSED_WINDOW,
                            )
                        }
                    }
                    shouldCleanupFallback = true
                    shouldCleanupCompletedTask = true
                    return@use ExecutionResult(false, Recording.FAILED, 0L, "Missed recording window")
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
                    if (current != null && current.status in setOf(
                            Recording.COMPLETE,
                            Recording.FAILED,
                            Recording.PARTIAL,
                            Recording.SKIPPED,
                            Recording.DELETING,
                        )
                    ) {
                        shouldCleanupFallback = true
                        shouldCleanupCompletedTask = true
                    }
                    return@use ExecutionResult(false, current?.status ?: "Missing", 0L, "Already claimed or cancelled")
                }

                val activeRec = dao.find(recordingId)
                    ?: return@use ExecutionResult(false, "Missing", 0L, "Recording removed")
                if (activeRec.status != Recording.ACTIVE) {
                    return@use ExecutionResult(false, activeRec.status, 0L, activeRec.detail)
                }
                var sourceSecrets = SourceSecrets()
                // A resumed recording that cannot continue keeps what was captured before the interruption.
                suspend fun keepResumedPartialIfAny(): Boolean = resumed &&
                    DesktopRecordingRecovery.hasRecoverableMedia(activeRec, paths, prefs) { creds.getSmbDvrConfig() } &&
                    DesktopRecordingRecovery.finalizeInterrupted(
                        rec = activeRec,
                        expected = Recording.ACTIVE,
                        dao = dao,
                        paths = paths,
                        prefs = prefs,
                        smbConfigProvider = { creds.getSmbDvrConfig() },
                        resumedBefore = true,
                    ) == 1
                val resolvedRequests = try {
                    beforeResolveRequestForTest?.invoke()
                    resolveRequest(activeRec, db, creds, prefs) { sourceSecrets = it }
                        ?: run {
                            val keptPartial = withContext(NonCancellable) {
                                keepResumedPartialIfAny() || run {
                                    dao.transitionWithCode(
                                        id = recordingId,
                                        expected = Recording.ACTIVE,
                                        next = Recording.FAILED,
                                        detail = "", // UI shows the localized STREAM_ERROR text (D-45)
                                        detailCode = RecordingDetailCodes.STREAM_ERROR,
                                    )
                                    false
                                }
                            }
                            shouldCleanupFallback = true
                            shouldCleanupCompletedTask = true
                            return@use ExecutionResult(
                                keptPartial,
                                if (keptPartial) Recording.PARTIAL else Recording.FAILED,
                                0L,
                                "Channel not found",
                            )
                        }
                } catch (c: CancellationException) {
                    withContext(NonCancellable) {
                        // A resumed recording stopped while its stream was being resolved still keeps the media
                        // captured before the interruption (PARTIAL) instead of being failed outright.
                        keepResumedPartialIfAny() || run {
                            dao.transitionWithCode(
                                id = recordingId,
                                expected = Recording.ACTIVE,
                                next = Recording.FAILED,
                                detail = "", // UI shows the localized STOPPED_BY_USER text (D-45)
                                detailCode = RecordingDetailCodes.STOPPED_BY_USER,
                            )
                            false
                        }
                    }
                    shouldCleanupFallback = true
                    shouldCleanupCompletedTask = true
                    throw c
                } catch (e: CaptureError) {
                    // Agent log / CLI only. These are the executor's own validation errors (not provider diagnostics),
                    // so the row keeps a blank detail and the UI shows the localized text for its code (D-45).
                    val detail = redactUrlAndSecrets(e.message ?: "Stream resolution failed.", sourceSecrets)
                    val keptPartial = withContext(NonCancellable) {
                        keepResumedPartialIfAny() || run {
                            dao.transitionWithCode(
                                id = recordingId,
                                expected = Recording.ACTIVE,
                                next = Recording.FAILED,
                                detail = "",
                                detailCode = e.detailCode ?: RecordingDetailCodes.STREAM_ERROR,
                            )
                            false
                        }
                    }
                    shouldCleanupFallback = true
                    shouldCleanupCompletedTask = true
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
                    WindowsRecordingStorage.candidateRecordingDirs(activeRec, paths, prefs).firstOrNull()
                        ?: WindowsRecordingStorage.resolveRecordingDir(activeRec, paths, prefs)
                } else {
                    WindowsRecordingStorage.resolveRecordingDir(activeRec, paths, prefs)
                }.apply { mkdirs() }
                // Resumed captures never overwrite the parts written before the interruption.
                val recDir = if (resumed) WindowsRecordingStorage.newCaptureDirectory(baseRecDir) else baseRecDir
                recDir.mkdirs()
                dao.updateSafDocumentUri(recordingId, baseRecDir.toURI().toString())

                // Android parity: a resumed run never reopens (and truncates) the NAS file of the first run; it
                // continues into a local session part. Resumed runs never open a NAS file at all, so a recording's
                // NAS part (if any) always precedes its local parts and playback can chain them in order (D-24).
                val smbConfig: SmbDvrConfig = if (resumed) SmbDvrConfig() else creds.getSmbDvrConfig()
                val priorSmbConfig: SmbDvrConfig = if (resumed) creds.getSmbDvrConfig() else smbConfig
                val smbHandleRef = AtomicReference<SmbWriteHandle?>(null)
                var smbTargetId: String? = null
                var smbRelativePath: String? = null
                val totalBytes = AtomicLong(0L)
                val failovers = AtomicLong(activeRec.failoverCount.toLong())
                val adMarkers = AtomicReference<List<AdBreakMarker>>(emptyList())
                val fallbackReason = AtomicReference<String?>(null)
                var captureNote = ""
                var captureError: Throwable? = null
                var wasCancelled = false

                try {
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

                    val httpClient: OkHttpClient = if (allowLoopbackStreams && resolvedRequests.usesLoopback) {
                        loopbackHttpClient
                    } else {
                        IptvHttpClient.sharedBaseClient
                    }

                    val capture = LiveCapture(
                        dir = recDir,
                        request = request,
                        endMs = activeRec.endMs,
                        client = httpClient,
                        outputStreamFactory = smbFactory,
                        onStorageFallback = { reason -> fallbackReason.set(reason) },
                        onBytesWritten = { total -> totalBytes.accumulateAndGet(total, ::maxOf) },
                        backupRequestProvider = backupProvider,
                        onBackupFailover = { count -> failovers.set(count.toLong()) },
                        onAdMarkersUpdated = { markers -> adMarkers.set(markers) },
                    )

                    ensureShutdownHookRegistered()
                    activeLiveCaptures[recordingId] = capture
                    globalLiveCaptures[recordingId] = capture
                    try {
                        coroutineScope {
                            val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
                                if (cause != null) {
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
                            } catch (t: Throwable) {
                                captureError = t
                            } finally {
                                cancelHandle?.dispose()
                                activeLiveCaptures.remove(recordingId, capture)
                                globalLiveCaptures.remove(recordingId, capture)
                                watcher.cancel()
                            }
                        }
                    } catch (_: CancellationException) {
                        wasCancelled = true
                    }
                } finally {
                    runCatching { smbHandleRef.getAndSet(null)?.close() }
                }

                val finalizedResult = withContext(NonCancellable) {
                    val latestAfter = dao.find(recordingId)
                    if (latestAfter == null || latestAfter.status == Recording.DELETING) {
                        WindowsRecordingStorage.deleteLocalMedia(activeRec, paths, prefs)
                        shouldCleanupFallback = true
                        shouldCleanupCompletedTask = true
                        return@withContext ExecutionResult(false, latestAfter?.status ?: "Deleted", 0L, "Deleted during capture")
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
                        WindowsRecordingStorage.hasLocalMediaParts(latestAfter, paths, prefs) ||
                        (resumed && DesktopRecordingRecovery.hasRecoverableMedia(latestAfter, paths, prefs) { priorSmbConfig })

                    // D-45: no transition stores English text. LiveCapture runs without a CaptureMessageResolver in the
                    // agent (no Compose resources here), so its diagnostics (CaptureError messages, the "part of the stream
                    // was unavailable" note, the storage fallback reason) are English: they map to detail codes the
                    // Recordings UI localizes, and the English text only reaches the agent log / ExecutionResult.
                    val captureFailure = captureError as? CaptureError
                    val captureDiagnostic = captureFailure?.message?.takeIf { it.isNotBlank() }
                    val storageFallback = fallbackReason.get()
                    val stoppedByUser = wasCancelled || latestAfter.detailCode == RecordingDetailCodes.STOPPED_BY_USER
                    val (nextStatus, detailCode, rawDiagnostic) = when {
                        !hasMedia -> {
                            val code = captureFailure?.detailCode ?: if (wasCancelled) {
                                RecordingDetailCodes.STOPPED_BY_USER
                            } else {
                                RecordingDetailCodes.STREAM_ERROR
                            }
                            Triple(Recording.FAILED, code, captureDiagnostic.orEmpty())
                        }
                        captureError != null || stoppedByUser || captureNote.isNotBlank() -> {
                            val code = when {
                                stoppedByUser -> RecordingDetailCodes.STOPPED_BY_USER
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
                            Triple(Recording.PARTIAL, RecordingDetailCodes.INTERRUPTED_RESUMED, "")
                        }
                        else -> {
                            Triple(Recording.COMPLETE, RecordingDetailCodes.COMPLETED, "")
                        }
                    }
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

                    if (smbBytes >= Recording.MIN_VALID_TS_BYTES && smbRelativePath != null && smbConfig.isConfigured) {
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

                    if (showToast && !wasCancelled) {
                        val toastTitle = when (nextStatus) {
                            Recording.COMPLETE -> "Dialbird DVR Saved"
                            Recording.PARTIAL -> "Dialbird DVR Saved (Partial)"
                            else -> "Dialbird DVR Failed"
                        }
                        val canShowTitle = runSuspendCatching {
                            val parental = ParentalControls(prefs.openParentalStore(paths))
                            ExternalProfilePolicy.load(db, prefs.getString(ProfileController.PREF_ACTIVE_PROFILE_ID), parental)
                                .allowsRecording(activeRec)
                        }.getOrDefault(false)
                        val toastBody = when {
                            !canShowTitle -> "Dialbird DVR"
                            diagnostic.isBlank() -> activeRec.title
                            else -> "${activeRec.title}: $diagnostic"
                        }
                        WindowsToastNotifier.notifyAsync(toastTitle, toastBody)
                    }

                    shouldCleanupFallback = true
                    shouldCleanupCompletedTask = true
                    ExecutionResult(
                        success = nextStatus == Recording.COMPLETE || nextStatus == Recording.PARTIAL,
                        finalStatus = nextStatus,
                        capturedBytes = recordedBytes,
                        // Agent logs still name the outcome when the stored detail is blank (localized in the UI).
                        detail = diagnostic.ifBlank { detailCode },
                    )
                }
                if (wasCancelled) {
                    throw CancellationException("Recording $recordingId cancelled")
                }
                finalizedResult
            } finally {
                withContext(NonCancellable) {
                    if (shouldCleanupFallback) {
                        WindowsRecordingStorage.deleteCompanionStreamFallback(paths, recordingId)
                    }
                    if (shouldCleanupCompletedTask) {
                        runCatching { cleanupCompletedTaskArtifact(scheduler, recordingId) }
                    }
                    runCatching { sleepInhibitor?.close() }
                    if (ownsDb) {
                        runCatching { db.close() }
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
        val dueIds = ArrayList<String>()
        val activeIds = LinkedHashSet<String>()
        val desiredSchedules = LinkedHashMap<String, Long>()
        val desiredEnds = HashMap<String, Long>()
        try {
            val now = System.currentTimeMillis()
            val dao = db.recordingDao()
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
            coroutineScope {
                for (id in dueIds) {
                    launch(Dispatchers.IO) {
                        executeRecording(id, showToast = showToast, scheduler = scheduler, dbOverride = dbOverride)
                    }
                }
            }
        }
        return dueIds
    }

    suspend fun findDueScheduledIds(dbOverride: DialbirdDatabase? = null): List<String> {
        val ownsDb = dbOverride == null
        val db = dbOverride ?: openDatabase()
        return try {
            val now = System.currentTimeMillis()
            db.recordingDao().pending()
                .filter { it.status == Recording.SCHEDULED && it.startMs <= now + 1_500L && it.endMs > now }
                .map { it.id }
        } finally {
            if (ownsDb) {
                runCatching { db.close() }
            }
        }
    }

    private interface Kernel32SleepLibrary : StdCallLibrary {
        fun SetThreadExecutionState(esFlags: Int): Int
    }

    companion object {
        /** ~1 s of retries before treating a held recording lock as a running capture (D-47). */
        val DEFAULT_LOCK_RETRY_DELAYS_MS: List<Long> = listOf(100L, 200L, 300L, 400L)

        /** How often a running capture re-reads its row for stop/delete requests from the GUI or LAN Companion. */
        const val WATCH_INTERVAL_MS = 1_200L

        /** Upper bound of the backoff between row reads while the database keeps failing (SQLITE_BUSY/locked). */
        const val WATCH_MAX_BACKOFF_MS = 10_000L

        /** Delay before the next row read after [consecutiveReadFailures] failed reads in a row. */
        internal fun watchDelayMs(consecutiveReadFailures: Int): Long {
            if (consecutiveReadFailures <= 0) return WATCH_INTERVAL_MS
            return (WATCH_INTERVAL_MS shl consecutiveReadFailures.coerceAtMost(4)).coerceAtMost(WATCH_MAX_BACKOFF_MS)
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

        private const val WIN_ES_SYSTEM_REQUIRED = 0x00000001
        private const val WIN_ES_CONTINUOUS = 0x80000000.toInt()

        private val NON_ALNUM_RE = Regex("[^a-z0-9]+")
        private val BASIC_AUTH_URL_RE = Regex("""(https?://)([^/@\s]+)@""", RegexOption.IGNORE_CASE)
        private val SENSITIVE_QUERY_PARAM_RE = Regex(
            """([?&](?:username|user|u|password|pass|pwd|token|tok|access_token|auth_token|auth|apikey|api_key|key|secret|mac|session|session_id|sessionid|sid|jwt|signature|sig|x-plex-token|x-emby-token|x-auth-token)=)([^&#\s"']+)""",
            RegexOption.IGNORE_CASE,
        )
        private val OPAQUE_PATH_TOKEN_RE = Regex(
            """(https?://[^\s"'?#]+?/)([A-Fa-f0-9]{16,}|(?=[^\s/]*[A-Za-z])(?=[^\s/]*\d)[A-Za-z0-9_\-]{16,})(?=/|\?|$)""",
            RegexOption.IGNORE_CASE,
        )

        private val loopbackHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectionPool(IptvHttpClient.sharedBaseClient.connectionPool)
                .dispatcher(IptvHttpClient.sharedBaseClient.dispatcher)
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .build()
        }

        private val globalLiveCaptures = ConcurrentHashMap<String, LiveCapture>()
        private val shutdownHookRegistered = AtomicBoolean(false)

        private fun ensureShutdownHookRegistered() {
            if (shutdownHookRegistered.compareAndSet(false, true)) {
                runCatching {
                    Runtime.getRuntime().addShutdownHook(
                        Thread({ shutdownAllActiveCaptures() }, "dialbird-dvr-process-cleanup"),
                    )
                }
            }
        }

        fun stopCaptureById(recordingId: String) {
            globalLiveCaptures.remove(recordingId)?.also { capture ->
                runCatching { capture.stop() }
            }
        }

        fun shutdownAllActiveCaptures() {
            for ((id, capture) in globalLiveCaptures.entries.toList()) {
                if (globalLiveCaptures.remove(id, capture)) {
                    runCatching { capture.stop() }
                }
            }
        }

        fun redactUrlAndSecrets(text: String, secrets: SourceSecrets? = null): String {
            if (text.isEmpty()) return ""
            var out = if (secrets != null) {
                StreamUrlResolver.redactSecretsForLog(text, secrets)
            } else {
                text
            }
            out = BASIC_AUTH_URL_RE.replace(out) { mr -> "${mr.groupValues[1]}***@" }
            out = SENSITIVE_QUERY_PARAM_RE.replace(out) { mr -> "${mr.groupValues[1]}***" }
            out = OPAQUE_PATH_TOKEN_RE.replace(out) { mr -> "${mr.groupValues[1]}***" }
            return XTREAM_CREDENTIAL_PATH.replace(out, "/[redacted]/")
        }

        private val XTREAM_CREDENTIAL_PATH = Regex("""(?i)/(?:live|movie|series|timeshift)/[^/\s]+/[^/\s]+/""")

        private fun acquireSleepInhibitor(recordingId: String): Closeable? = runCatching {
            when (detectDesktopOs()) {
                DesktopOs.WINDOWS -> {
                    val kernel32 = Native.load("kernel32", Kernel32SleepLibrary::class.java)
                    val ready = CountDownLatch(1)
                    val release = CountDownLatch(1)
                    val thread = Thread({
                        try {
                            kernel32.SetThreadExecutionState(WIN_ES_CONTINUOUS or WIN_ES_SYSTEM_REQUIRED)
                        } finally {
                            ready.countDown()
                        }
                        try {
                            release.await()
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                        } finally {
                            runCatching { kernel32.SetThreadExecutionState(WIN_ES_CONTINUOUS) }
                        }
                    }, "dialbird-sleep-inhibit-$recordingId").apply {
                        isDaemon = true
                        start()
                    }
                    try {
                        ready.await(500L, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                    Closeable {
                        release.countDown()
                        try {
                            thread.join(500L)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                        }
                    }
                }
                DesktopOs.LINUX -> {
                    val process = ProcessBuilder(
                        "systemd-inhibit",
                        "--what=idle:sleep",
                        "--who=Dialbird DVR",
                        "--why=DVR recording in progress",
                        "--mode=block",
                        "cat",
                    )
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start()
                    Closeable {
                        runCatching { process.outputStream.close() }
                        val exited = try {
                            process.waitFor(500L, TimeUnit.MILLISECONDS)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            false
                        }
                        if (!exited) {
                            runCatching { process.destroyForcibly() }
                        }
                        runCatching { process.inputStream.close() }
                        runCatching { process.errorStream.close() }
                    }
                }
                DesktopOs.MACOS -> {
                    val pid = ProcessHandle.current().pid().toString()
                    val process = ProcessBuilder("caffeinate", "-i", "-w", pid)
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start()
                    runCatching { process.outputStream.close() }
                    Closeable {
                        runCatching { process.destroy() }
                        val exited = try {
                            process.waitFor(500L, TimeUnit.MILLISECONDS)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            false
                        }
                        if (!exited) {
                            runCatching { process.destroyForcibly() }
                        }
                        runCatching { process.inputStream.close() }
                        runCatching { process.errorStream.close() }
                    }
                }
            }
        }.getOrNull()

        private fun normalizeChannelTitle(raw: String): String =
            raw.trim().lowercase(Locale.ROOT).replace(NON_ALNUM_RE, " ").trim()
    }
}
