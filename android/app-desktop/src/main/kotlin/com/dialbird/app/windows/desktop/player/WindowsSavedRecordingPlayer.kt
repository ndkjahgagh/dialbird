package com.dialbird.app.windows.desktop.player

import com.dialbird.app.data.playback.OriginBoundPlaybackProxy
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SmbDvrSecretStore
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.StreamFormat
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.SlotErrorEvent
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.recording.SmbRecordingStorageBase
import com.dialbird.app.ui.PlatformSavedRecordingPlayer
import com.dialbird.app.ui.SavedRecordingPlaybackState
import com.dialbird.app.windows.agent.WindowsRecordingStorage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Logger

/**
 * Ephemeral `127.0.0.1` HTTP range server wrapping [SmbRecordingStorage.openReadSession]
 * with a per-session secret path token and `(recordingId, relativePath)` or direct
 * `(SmbDvrConfig, relativePath)` keying so `libmpv` seeks and plays multi-part SMB recordings
 * and non-Windows `plexsmb://` media smoothly.
 *
 * Resilient against transient `ServerSocket.accept()` [IOException]s (exponential backoff 50–200ms)
 * and tracks every active client [Socket] so [close] unblocks blocked reader threads immediately.
 */
internal class LocalhostSmbRangeProxy(
    private val smbSecretStore: SmbDvrSecretStore? = null,
    private val expectedTargetId: String = "",
    serverSocketFactory: () -> ServerSocket = { ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")) },
    private val readSessionOpener: (SmbDvrConfig, String) -> SmbRecordingStorageBase.ReadHandle =
        SmbRecordingStorage::openReadSession,
    private val acceptBackoffMsProvider: (Int) -> Long = { attempt -> minOf(200L, 50L * attempt) },
) : Closeable {

    private data class RegisteredSmbTarget(
        val relativePath: String,
        val explicitConfig: SmbDvrConfig? = null,
    )

    private val token = Base64.getUrlEncoder().withoutPadding().encodeToString(
        ByteArray(18).also(SecureRandom()::nextBytes),
    )
    private val tokenBytes = token.toByteArray(Charsets.US_ASCII)
    private val socket = serverSocketFactory()
    private val acceptExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dialbird-smb-proxy-accept").apply { isDaemon = true }
    }
    private val pool = WindowsSavedRecordingPlayer.newSmbProxyWorkerPool()
    private val closed = AtomicBoolean(false)
    private val targets = ConcurrentHashMap<String, RegisteredSmbTarget>()
    private val failedPartKeys = ConcurrentHashMap.newKeySet<String>()
    private val activeClients = ConcurrentHashMap.newKeySet<Socket>()

    val boundPort: Int get() = socket.localPort
    internal val activeClientCount: Int get() = activeClients.size

    /** M45: Returns true and clears the failure flag if any SMB read failed or truncated prematurely. */
    fun consumeAnyReadFailure(): Boolean {
        if (failedPartKeys.isEmpty()) return false
        failedPartKeys.clear()
        return true
    }

    fun registerTarget(recordingId: String, relativePath: String): String {
        if (closed.get()) return ""
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$recordingId\u0000$relativePath".toByteArray(Charsets.UTF_8))
        val partKey = Base64.getUrlEncoder().withoutPadding().encodeToString(digest).take(22)
        targets[partKey] = RegisteredSmbTarget(relativePath = relativePath, explicitConfig = null)
        return "http://127.0.0.1:${socket.localPort}/$token/$partKey/recording.ts"
    }

    fun registerDirectTarget(
        config: SmbDvrConfig,
        relativePath: String,
        fileName: String = "stream.mkv",
    ): String {
        if (closed.get()) return ""
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("${config.host}\u0000${config.share}\u0000$relativePath".toByteArray(Charsets.UTF_8))
        val partKey = Base64.getUrlEncoder().withoutPadding().encodeToString(digest).take(22)
        val safeName = sanitizeProxyFileName(fileName)
        targets[partKey] = RegisteredSmbTarget(relativePath = relativePath, explicitConfig = config)
        return "http://127.0.0.1:${socket.localPort}/$token/$partKey/$safeName"
    }

    fun unregisterTarget(proxyUrl: String) {
        val partKey = extractPartKey(proxyUrl) ?: return
        targets.remove(partKey)
    }

    private fun extractPartKey(proxyUrl: String): String? {
        val afterHost = proxyUrl.substringAfter("://", "").substringAfter('/', "")
        val segments = afterHost.substringBefore('?').trimStart('/').split('/')
        return segments.getOrNull(1)?.takeIf { it.isNotBlank() }
    }

    fun start() {
        acceptExecutor.execute {
            var consecutiveIoErrors = 0
            while (!closed.get() && !socket.isClosed) {
                val client = try {
                    socket.accept().also { consecutiveIoErrors = 0 }
                } catch (e: IOException) {
                    if (closed.get() || socket.isClosed) break
                    consecutiveIoErrors++
                    val backoffMs = acceptBackoffMsProvider(consecutiveIoErrors).coerceIn(1L, 500L)
                    log.warning("LocalhostSmbRangeProxy accept() transient IOException (attempt=$consecutiveIoErrors, backoff=${backoffMs}ms): ${e.message}")
                    try {
                        Thread.sleep(backoffMs)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                    continue
                } catch (_: Throwable) {
                    break
                }
                if (closed.get()) {
                    runCatching { client.close() }
                    break
                }
                activeClients.add(client)
                try {
                    pool.execute {
                        try {
                            serveClient(client)
                        } finally {
                            activeClients.remove(client)
                            runCatching { client.close() }
                        }
                    }
                } catch (_: Throwable) {
                    activeClients.remove(client)
                    runCatching { client.close() }
                }
            }
        }
    }

    private fun serveClient(client: Socket) {
        try {
            client.use { sock ->
                sock.soTimeout = 15_000
                val input = BufferedInputStream(sock.inputStream, 8192)
                val hdrLines = ArrayList<String>()
                val sb = StringBuilder()
                var headerBytes = 0
                var headerTerminated = false
                while (headerBytes < MAX_PROXY_HEADER_BYTES) {
                    val b = input.read()
                    if (b < 0) return
                    headerBytes++
                    val ch = b.toChar()
                    if (ch == '\n') {
                        val line = sb.toString().trimEnd('\r')
                        sb.clear()
                        if (line.isEmpty()) {
                            headerTerminated = true
                            break
                        }
                        hdrLines.add(line)
                    } else {
                        sb.append(ch)
                    }
                }
                if (!headerTerminated) {
                    writeSimple(sock.getOutputStream(), 431, "Request Header Fields Too Large")
                    return
                }
                val reqParts = hdrLines.firstOrNull()?.split(' ') ?: return
                val method = reqParts.getOrNull(0).orEmpty()
                val target = reqParts.getOrNull(1).orEmpty()
                val pathSegments = target.substringBefore('?').trimStart('/').split('/')
                if (pathSegments.size < 2 || !MessageDigest.isEqual(tokenBytes, pathSegments[0].toByteArray(Charsets.US_ASCII))) {
                    writeSimple(sock.getOutputStream(), 404, "Not Found")
                    return
                }
                val partKey = pathSegments[1]
                val registered = targets[partKey]
                if (registered == null) {
                    writeSimple(sock.getOutputStream(), 404, "Not Found")
                    return
                }
                val rangeHeader = hdrLines.drop(1)
                    .firstOrNull { it.startsWith("Range:", ignoreCase = true) }
                    ?.substringAfter(':')
                    ?.trim()

                val cfg: SmbDvrConfig
                if (registered.explicitConfig != null) {
                    cfg = registered.explicitConfig
                    if (!cfg.isConfigured) {
                        writeSimple(sock.getOutputStream(), 503, "SMB Unavailable")
                        return
                    }
                } else {
                    val store = smbSecretStore
                    if (store == null) {
                        writeSimple(sock.getOutputStream(), 503, "SMB Unavailable")
                        return
                    }
                    cfg = store.getSmbDvrConfig()
                    val targetId = SmbRecordingStorage.computeTargetId(cfg)
                    if (!cfg.isConfigured || (expectedTargetId.isNotBlank() && targetId != expectedTargetId)) {
                        writeSimple(sock.getOutputStream(), 503, "SMB Unavailable")
                        return
                    }
                }
                // M45: Retry transient SMB open failures briefly before returning 502 and recording a failure.
                var session: SmbRecordingStorageBase.ReadHandle? = null
                val openBackoffsMs = longArrayOf(0L, 200L, 500L)
                for (delayMs in openBackoffsMs) {
                    if (closed.get()) break
                    if (delayMs > 0L) {
                        runCatching { Thread.sleep(delayMs) }
                    }
                    session = runCatching { readSessionOpener(cfg, registered.relativePath) }.getOrNull()
                    if (session != null) break
                }
                if (session == null) {
                    failedPartKeys.add(partKey)
                    writeSimple(sock.getOutputStream(), 502, "SMB Open Failed")
                    return
                }
                session.use { handle ->
                    val total = handle.fileLength
                    val parsedRange = WindowsSavedRecordingPlayer.parseByteRange(rangeHeader, total)
                    val out = sock.getOutputStream()
                    if (parsedRange == null) {
                        out.write(
                            ("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$total\r\nConnection: close\r\n\r\n")
                                .toByteArray(Charsets.ISO_8859_1),
                        )
                        out.flush()
                        return
                    }
                    val (start, end, partial) = parsedRange
                    val len = if (total == 0L) 0L else (end - start + 1L)
                    val code = if (partial) 206 else 200
                    val reason = if (partial) "Partial Content" else "OK"
                    val rangeLine = if (partial) "Content-Range: bytes $start-$end/$total\r\n" else ""
                    val contentType = inferContentType(pathSegments.lastOrNull() ?: registered.relativePath)
                    out.write(
                        (
                            "HTTP/1.1 $code $reason\r\n" +
                                "Content-Type: $contentType\r\n" +
                                "Accept-Ranges: bytes\r\n" +
                                "Content-Length: $len\r\n" +
                                rangeLine +
                                "Connection: close\r\n\r\n"
                            ).toByteArray(Charsets.ISO_8859_1),
                    )
                    if (!method.equals("HEAD", ignoreCase = true) && len > 0L) {
                        val buf = ByteArray(64 * 1024)
                        var pos = start
                        var remaining = len
                        while (remaining > 0L && !closed.get()) {
                            val n = try {
                                handle.read(pos, buf, 0, minOf(remaining, buf.size.toLong()).toInt())
                            } catch (_: Exception) {
                                // M45: Catch SMBRuntimeException / IOException from SMB read separately from client socket writes.
                                failedPartKeys.add(partKey)
                                return
                            }
                            if (n <= 0) {
                                if (remaining > 0L && !closed.get()) {
                                    failedPartKeys.add(partKey)
                                }
                                break
                            }
                            out.write(buf, 0, n)
                            pos += n
                            remaining -= n
                        }
                    }
                    out.flush()
                }
            }
        } catch (_: IOException) {
            // Client aborted range request (e.g. Broken pipe / Connection reset during seek).
        } catch (_: Exception) {
            // Unexpected SMB/proxy error during request handling; ensure socket closes cleanly.
        }
    }

    private fun writeSimple(out: OutputStream, code: Int, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        out.write(
            (
                "HTTP/1.1 $code $text\r\n" +
                    "Content-Type: text/plain\r\n" +
                    "Content-Length: ${bytes.size}\r\n" +
                    "Connection: close\r\n\r\n"
                ).toByteArray(Charsets.ISO_8859_1),
        )
        out.write(bytes)
        out.flush()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { socket.close() }
        val openSockets = activeClients.toList()
        activeClients.clear()
        for (client in openSockets) {
            runCatching { client.close() }
        }
        acceptExecutor.shutdownNow()
        pool.shutdownNow()
    }

    companion object {
        private const val MAX_PROXY_HEADER_BYTES = 16 * 1024
        private val log: Logger = Logger.getLogger("com.dialbird.app.smb.proxy")
        private val SAFE_NAME_CHARS_RE = Regex("""[^A-Za-z0-9._\-]""")

        private fun sanitizeProxyFileName(raw: String): String {
            val cleaned = raw.trim().substringAfterLast('/').substringAfterLast('\\')
                .replace(SAFE_NAME_CHARS_RE, "_")
                .trim('.')
                .take(80)
            return cleaned.ifBlank { "stream.bin" }
        }

        private fun inferContentType(name: String): String = when (name.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
            "ts", "m2ts", "mts" -> "video/mp2t"
            "mkv" -> "video/x-matroska"
            "mp4", "m4v" -> "video/mp4"
            "webm" -> "video/webm"
            "avi" -> "video/x-msvideo"
            "mov" -> "video/quicktime"
            else -> "application/octet-stream"
        }
    }
}

/**
 * `libmpv`-backed [PlatformSavedRecordingPlayer] supporting:
 * - Local multi-part `.ts` & `.m3u8` DVR playlists
 * - Cross-part seeking & total multipart timeline tracking
 * - Live chase-play polling (`isGrowingProvider`) offloaded onto `Dispatchers.IO`
 * - Variable playback speed
 * - SMB NAS playback & seeking via an ephemeral `127.0.0.1` authenticated byte-range bridge
 */
class WindowsSavedRecordingPlayer(
    private val paths: WindowsPlatformPaths,
    private val smbSecretStore: SmbDvrSecretStore,
    private val smbRelativePath: String,
    private val expectedTargetId: String,
    private val isGrowingProvider: () -> Boolean,
    private val httpHeaders: Map<String, String>,
    private val allowedHttpOriginBaseUrl: String?,
    private val recordingId: String = "",
    prefs: PreferencesStore? = null,
    sharedPrefs: PreferencesStore? = null,
    private val sharedProxy: OriginBoundPlaybackProxy? = null,
    private val allowPrivateLan: Boolean? = null,
    private val engineConfigProvider: () -> PlayerEngineConfig = { PlayerEngineConfig() },
    private val onReleased: ((WindowsSavedRecordingPlayer) -> Unit)? = null,
) : PlatformSavedRecordingPlayer {

    private val effectivePrefs: PreferencesStore = sharedPrefs ?: prefs ?: WindowsPreferencesStore(paths)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    internal val engine = LibMpvPlaybackEngine(
        paths = paths,
        cacheSubdirName = "mpv-saved-cache",
        // Saved recordings do not need a redundant WinMM hotplug poller when the app already monitors endpoints.
        audioEndpointMonitor = null,
        extraAllowedLocalRootsProvider = { listOf(WindowsRecordingStorage.resolveConfiguredRootDir(paths, effectivePrefs)) },
        sharedPlaybackProxy = sharedProxy,
    )
    private val slot = engine.acquireSlot(SAVED_SLOT_ID)
    val frameFlow: StateFlow<SlotRenderFrame?> = engine.frameFlow(SAVED_SLOT_ID)
    val hdrWhiteLevelMetadataFlow: StateFlow<Bt2408WhiteLevelMetadata> =
        engine.hdrWhiteLevelMetadataFlow(SAVED_SLOT_ID)

    @Volatile
    private var activeEngineConfig: PlayerEngineConfig = engineConfigProvider().normalized()

    internal fun currentEngineConfigForTest(): PlayerEngineConfig = activeEngineConfig

    private val _state = MutableStateFlow(SavedRecordingPlaybackState())
    override val state: StateFlow<SavedRecordingPlaybackState> = _state.asStateFlow()

    // Guarded strictly by jobLock so setMediaItems, appendMediaItems, seekTo, advancePart, and openPart never race.
    private val rawUris = ArrayList<String>()
    private val partDurations = ArrayList<Long>()
    @Volatile private var currentPartIdx = 0
    @Volatile private var pendingSeekMs: Long? = null
    @Volatile private var wantPlay = true
    @Volatile private var partEnded = false
    @Volatile private var lastEndedResumePosMs = 0L
    @Volatile private var currentSpeed = 1.0f
    @Volatile private var currentVolumeFraction = 1.0f
    @Volatile private var currentMuted = false
    @Volatile private var openSeq = 0L
    @Volatile private var activePartGeneration = 0L
    // Capture length at open, before a fixed-length HTTP snapshot can fall behind the server.
    private var openedHttpBytes: Long? = null
    private var smbProxy: LocalhostSmbRangeProxy? = null
    private val proxyLock = Any()
    private val jobLock = Any()
    private var pollJob: Job? = null
    private var chasePlayJob: Job? = null
    private var openJob: Job? = null
    private val released = AtomicBoolean(false)

    /** Test-only hooks for deterministic non-blocking & concurrency tests without live native I/O. */
    @Volatile
    internal var partByteMeasurerForTest: ((String?) -> Long)? = null

    @Volatile
    internal var openPartObserverForTest: ((partIndex: Int, url: String, allowPrivateLan: Boolean) -> Unit)? = null

    private val listener = object : PlaybackEngineListener {
        override fun onPlaybackStatusChanged(slotId: Int, status: SlotPlaybackStatus) {
            if (slotId != SAVED_SLOT_ID || released.get()) return
            when (status) {
                SlotPlaybackStatus.BUFFERING -> _state.update { it.copy(isBuffering = true, playWhenReady = wantPlay, hasError = false) }
                SlotPlaybackStatus.READY -> {
                    _state.update { it.copy(isBuffering = false, isPlaying = wantPlay, playWhenReady = wantPlay, isEnded = false, hasError = false) }
                }
                SlotPlaybackStatus.ENDED -> {
                    val isOpening = synchronized(jobLock) { openJob?.isActive == true }
                    if (!isOpening) {
                        handlePartEnded()
                    }
                }
                SlotPlaybackStatus.ERROR -> _state.update { it.copy(isPlaying = false, playWhenReady = false, isBuffering = false, hasError = true) }
                SlotPlaybackStatus.IDLE -> Unit
            }
        }

        override fun onSlotError(slotId: Int, event: SlotErrorEvent) {
            if (slotId != SAVED_SLOT_ID) return
            _state.update { it.copy(isPlaying = false, playWhenReady = false, isBuffering = false, hasError = true) }
        }
    }

    init {
        engine.addListener(listener)
        startPositionPoll()
    }

    fun updateViewportSize(widthPx: Int, heightPx: Int) {
        engine.setSurfaceViewportSize(SAVED_SLOT_ID, widthPx, heightPx)
    }

    fun stepFrame(forward: Boolean = true) {
        engine.stepFrame(SAVED_SLOT_ID, forward)
    }

    fun updatePictureSettings(settings: DesktopPictureSettings) {
        engine.updatePictureSettings(SAVED_SLOT_ID, settings)
    }

    fun applyEngineConfig(config: PlayerEngineConfig) {
        activeEngineConfig = config
        engine.applyLiveSettings(SAVED_SLOT_ID, config, VideoAspectMode.FIT)
    }

    fun setAudioMatrixConfig(matrix: DesktopAudioMatrixConfig) {
        engine.setAudioMatrixConfig(matrix)
    }

    /** M246: Applies app media volume fraction to the saved-recording engine and active slot. */
    fun setVolume(fraction: Float) {
        val clamped = fraction.coerceIn(0f, 1f)
        currentVolumeFraction = clamped
        engine.setDefaultSlotVolume(clamped)
        engine.setSlotMute(SAVED_SLOT_ID, currentMuted || clamped <= 0.001f)
        slot.setVolume(clamped)
    }

    /** M246: Applies app mute state to the saved-recording slot while preserving stored volume. */
    fun setMuted(muted: Boolean) {
        currentMuted = muted
        engine.setSlotMute(SAVED_SLOT_ID, muted || currentVolumeFraction <= 0.001f)
        slot.setVolume(if (muted) 0f else currentVolumeFraction)
    }

    internal fun currentVolumeFractionForTest(): Float = currentVolumeFraction
    internal fun isMutedForTest(): Boolean = currentMuted

    fun snapshotDiagnostics(): StreamDiagnosticsSnapshot = slot.snapshotDiagnostics()

    override fun setMediaItems(uriStrings: List<String>, startPartIndex: Int, startPositionMs: Long) {
        synchronized(jobLock) {
            cancelChasePlayAndOpenJobsLocked()
            rawUris.clear()
            rawUris.addAll(uriStrings)
            partDurations.clear()
            repeat(uriStrings.size) { partDurations.add(0L) }
            openSeq++
            activePartGeneration = 0L
            openedHttpBytes = null
            partEnded = false
            lastEndedResumePosMs = 0L
            currentPartIdx = startPartIndex.coerceIn(0, (uriStrings.size - 1).coerceAtLeast(0))
            pendingSeekMs = startPositionMs.coerceAtLeast(0L)
            _state.update {
                it.copy(
                    currentPartIndex = currentPartIdx,
                    currentPositionMs = startPositionMs.coerceAtLeast(0L),
                    partDurationsMs = partDurations.toList(),
                    isEnded = false,
                    hasError = false,
                )
            }
        }
    }

    override fun appendMediaItems(uriStrings: List<String>) {
        if (uriStrings.isEmpty()) return
        synchronized(jobLock) {
            val existingSet = rawUris.toHashSet()
            val novel = uriStrings.filter { it !in existingSet }
            if (novel.isEmpty()) return
            rawUris.addAll(novel)
            repeat(novel.size) { partDurations.add(0L) }
            val snapshot = partDurations.toList()
            _state.update { it.copy(partDurationsMs = snapshot) }
        }
    }

    override fun prepareAndPlay() {
        if (released.get()) return
        val (partIdx, startPos) = synchronized(jobLock) {
            chasePlayJob?.cancel()
            chasePlayJob = null
            wantPlay = true
            currentPartIdx to (pendingSeekMs ?: 0L)
        }
        _state.update { it.copy(playWhenReady = true, isEnded = false, hasError = false) }
        openPart(partIdx, startPos, autoPlay = true)
    }

    override fun play() {
        val reopenTarget = synchronized(jobLock) {
            wantPlay = true
            if (partEnded) {
                partEnded = false
                val targetPos = pendingSeekMs ?: if (!_state.value.isEnded || isGrowingProvider()) lastEndedResumePosMs else 0L
                currentPartIdx to targetPos
            } else {
                null
            }
        }
        if (reopenTarget != null) {
            // M114/M115: mpv unloads at EOF (keep-open=no), so reopen instead of unpausing an idle handle.
            openPart(reopenTarget.first, reopenTarget.second, autoPlay = true)
        } else {
            slot.play()
        }
        _state.update { it.copy(isPlaying = true, playWhenReady = true, isEnded = false) }
    }

    override fun pause() {
        wantPlay = false
        slot.pause()
        _state.update { it.copy(isPlaying = false, playWhenReady = false) }
    }

    override fun setPlayWhenReady(playWhenReady: Boolean) {
        if (playWhenReady) {
            play()
            return
        }
        wantPlay = false
        slot.setPlayWhenReady(false)
        _state.update { it.copy(isPlaying = false, playWhenReady = false) }
    }

    override fun seekTo(partIndex: Int, positionMs: Long) {
        if (released.get()) return
        val targetPos = positionMs.coerceAtLeast(0L)
        val (targetPart, switchPartOrOpening) = synchronized(jobLock) {
            val clampedPart = partIndex.coerceIn(0, (rawUris.size - 1).coerceAtLeast(0))
            chasePlayJob?.cancel()
            chasePlayJob = null
            // M114: Reopen if mpv reached EOF and unloaded the final part.
            val needOpen = clampedPart != currentPartIdx || openJob?.isActive == true || partEnded
            partEnded = false
            currentPartIdx = clampedPart
            pendingSeekMs = targetPos
            clampedPart to needOpen
        }
        if (switchPartOrOpening) {
            openPart(targetPart, targetPos, autoPlay = wantPlay)
        } else {
            synchronized(jobLock) { pendingSeekMs = null }
            slot.seekTo(targetPos)
        }
        _state.update { it.copy(currentPartIndex = targetPart, currentPositionMs = targetPos) }
    }

    override fun setPlaybackSpeed(speed: Float) {
        currentSpeed = speed.coerceIn(0.25f, 4.0f)
        slot.setPlaybackSpeed(currentSpeed)
    }

    private fun cancelChasePlayAndOpenJobsLocked() {
        chasePlayJob?.cancel()
        chasePlayJob = null
        openJob?.cancel()
        openJob = null
    }

    private fun closeSmbProxy() {
        synchronized(proxyLock) {
            runCatching { smbProxy?.close() }
            smbProxy = null
        }
    }

    override fun release() {
        if (!released.compareAndSet(false, true)) return
        synchronized(jobLock) {
            openSeq++
            activePartGeneration = 0L
            chasePlayJob?.cancel()
            chasePlayJob = null
            openJob?.cancel()
            openJob = null
            pollJob?.cancel()
            pollJob = null
        }
        engine.removeListener(listener)
        onReleased?.invoke(this)
        closeSmbProxy()
        engine.shutdown()
        scope.cancel()
    }

    private fun measurePartBytes(rawUri: String?): Long {
        partByteMeasurerForTest?.let { return it(rawUri) }
        if (rawUri.isNullOrBlank()) return 0L
        if (rawUri.toHttpUrlOrNull() != null) {
            // Use the same pinned origin and header policy as playback, including
            // redirects. Only the process-local proxy receives the probe.
            return runCatching {
                val proxy = engine.sharedOrOwnedPlaybackProxy()
                val local = proxy.registerSession(
                    rawUri, StreamUrlResolver.DEFAULT_USER_AGENT,
                    if (matchesHttpOrigin(rawUri, allowedHttpOriginBaseUrl)) httpHeaders else emptyMap(),
                    resolveAllowPrivateLan(allowPrivateLan, rawUri, allowedHttpOriginBaseUrl),
                )
                try {
                    val probe = okhttp3.Request.Builder().url(local).head().build()
                    val length = sizeProbeClient.newCall(probe).execute().use { response ->
                        when {
                            response.isSuccessful -> response.header("Content-Length")?.toLongOrNull()
                            response.code == 405 || response.code == 501 -> null
                            else -> 0L
                        }
                    }
                    // Some archives do not implement HEAD. Never buffer a full 200 response
                    // or mistake a single byte returned by the range request for the file size.
                    length ?: sizeProbeClient.newCall(
                        probe.newBuilder().get().header("Range", "bytes=0-0").build(),
                    ).execute().use { response ->
                        when (response.code) {
                            206 -> response.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull() ?: 0L
                            200 -> response.header("Content-Length")?.toLongOrNull() ?: 0L
                            else -> 0L
                        }
                    }
                } finally {
                    proxy.unregisterSession(local)
                }
            }.getOrDefault(0L)
        }
        if (rawUri.startsWith("smb://", ignoreCase = true)) {
            val rel = SmbRecordingStorage.parseSmbRelativePathString(rawUri)
                ?: smbRelativePath.takeIf { it.isNotBlank() }
                ?: return 0L
            val cfg = smbSecretStore.getSmbDvrConfig()
            if (!cfg.isConfigured) return 0L
            return runCatching { SmbRecordingStorage.recordingByteSize(cfg, rel) }.getOrNull() ?: 0L
        }
        val file = runCatching {
            if (rawUri.startsWith("file:", ignoreCase = true)) File(URI(rawUri)) else File(rawUri)
        }.getOrNull() ?: return 0L
        if (!file.exists()) return 0L
        if (file.extension.equals("m3u8", ignoreCase = true)) {
            val parent = file.parentFile ?: return file.length()
            // M06: sum TS, fragmented MP4/M4S, and child M3U8 playlists so dual-track & fMP4 growth is detected.
            val segBytes = parent.listFiles { f ->
                f.isFile && f.extension.lowercase(java.util.Locale.ROOT) in setOf("ts", "m4s", "mp4", "m3u8")
            }?.sumOf { it.length() } ?: 0L
            return segBytes.coerceAtLeast(file.length())
        }
        return file.length()
    }

    private fun advancePartLocked(): Int? =
        (currentPartIdx + 1).takeIf { it in rawUris.indices }?.also { currentPartIdx = it }

    /**
     * Offloads all end-of-part SMB/disk inspection onto [scope] (`Dispatchers.IO`) so `libmpv`'s
     * playback listener callback thread never stalls on slow NAS or disk I/O.
     */
    internal fun handlePartEnded() {
        if (released.get()) return
        val resumePosSnapshot = slot.currentPositionMs() ?: _state.value.currentPositionMs
        val durationSnapshot = slot.durationMs() ?: _state.value.durationMs
        synchronized(jobLock) {
            chasePlayJob?.cancel()
            chasePlayJob = null
            if (released.get()) return
            val partIdxSnapshot = currentPartIdx
            val currentUri = rawUris.getOrNull(partIdxSnapshot)
            val isSmbPart = currentUri?.startsWith("smb://", ignoreCase = true) == true
            val proxyReadFailed = synchronized(proxyLock) { smbProxy?.consumeAnyReadFailure() == true }
            val prematureNonGrowingSmbEof = isSmbPart && !isGrowingProvider() && (
                proxyReadFailed ||
                    (durationSnapshot > 10_000L && resumePosSnapshot < durationSnapshot - 5_000L)
                )
            if (prematureNonGrowingSmbEof) {
                // M45: Treat mid-playback SMB read failure / premature truncation as an error, keeping
                // currentPositionMs intact instead of advancing parts or marking the recording watched.
                _state.update {
                    it.copy(
                        isPlaying = false,
                        playWhenReady = false,
                        isBuffering = false,
                        isEnded = false,
                        hasError = true,
                        currentPositionMs = resumePosSnapshot.coerceAtLeast(0L),
                    )
                }
                return
            }
            val nextIdx = advancePartLocked()
            if (nextIdx != null) {
                openPartLocked(nextIdx, 0L, autoPlay = wantPlay)
                return
            }
            // M114/M115: Mark unloaded EOF so Play, Start over, rewind, or scrub reopen cleanly.
            partEnded = true
            lastEndedResumePosMs = resumePosSnapshot.coerceAtLeast(0L)
            val expectedSeq = openSeq
            val isRemoteOrHttp = isSmbPart ||
                currentUri?.startsWith("http://", ignoreCase = true) == true ||
                currentUri?.startsWith("https://", ignoreCase = true) == true
            val httpSnapshot = openedHttpBytes
            val isHttp = isRemoteOrHttp && !isSmbPart
            chasePlayJob = scope.launch {
                if (!isActive || released.get()) return@launch
                if (!isGrowingProvider() && httpSnapshot == null) {
                    val stillCurrent = synchronized(jobLock) { !released.get() && openSeq == expectedSeq }
                    if (stillCurrent) {
                        _state.update { it.copy(isPlaying = false, playWhenReady = false, isBuffering = false, isEnded = true) }
                    }
                    return@launch
                }
                // Baseline byte measurement executes strictly on Dispatchers.IO, never the event thread.
                val waitStartedAtMs = System.nanoTime() / 1_000_000L
                var baselineBytes = httpSnapshot ?: measurePartBytes(currentUri)
                if (!isActive || released.get() || openSeq != expectedSeq) return@launch
                _state.update { it.copy(isBuffering = true, playWhenReady = wantPlay, isEnded = false) }
                var pollAttempt = 0
                // M06: wait with bounded backoff for as long as the recording is actively growing
                // instead of prematurely finalizing after 20x500ms (10s) during a transient NAS pause.
                while (isActive && !released.get() && wantPlay) {
                    val waitMs = when {
                        pollAttempt < 6 -> 500L
                        pollAttempt < 16 -> 1_000L
                        else -> 2_000L
                    }
                    pollAttempt++
                    delay(waitMs)
                    if (!isActive || released.get() || !wantPlay) return@launch
                    val nextAvailable = synchronized(jobLock) {
                        if (released.get() || openSeq != expectedSeq) null else advancePartLocked()
                    }
                    if (nextAvailable != null) {
                        openPart(nextAvailable, 0L, autoPlay = true)
                        return@launch
                    }
                    val updatedBytes = measurePartBytes(currentUri)
                    if (!isActive || released.get() || openSeq != expectedSeq || !wantPlay) return@launch
                    // A failed HEAD followed by a successful one is not evidence of growth.
                    if (isHttp && baselineBytes <= 0L) baselineBytes = updatedBytes
                    val stillGrowing = isGrowingProvider()
                    val elapsedWaitMs = (System.nanoTime() / 1_000_000L - waitStartedAtMs).coerceAtLeast(0L)
                    // M249: Batch live-edge growth for HTTP/SMB fixed-Content-Length sources before reopening.
                    if (shouldReopenGrowingPart(
                            baselineBytes = baselineBytes,
                            updatedBytes = updatedBytes,
                            resumePosMs = resumePosSnapshot,
                            elapsedWaitMs = elapsedWaitMs,
                            stillGrowing = stillGrowing,
                            requireCushion = isRemoteOrHttp,
                        )
                    ) {
                        synchronized(jobLock) {
                            if (!released.get() && openSeq == expectedSeq && isActive && wantPlay) {
                                openPartLocked(partIdxSnapshot, resumePosSnapshot, autoPlay = true)
                            }
                        }
                        return@launch
                    }
                    val snapshotExpired = isHttp && elapsedWaitMs >= HTTP_IDLE_LIMIT_MS
                    if (!stillGrowing || snapshotExpired) {
                        // Recheck tail bytes and parts one final time after capture transitions to terminal status.
                        val finalNext = synchronized(jobLock) {
                            if (released.get() || openSeq != expectedSeq) null else advancePartLocked()
                        }
                        if (finalNext != null) {
                            openPart(finalNext, 0L, autoPlay = true)
                            return@launch
                        }
                        if ((!isHttp || baselineBytes > 0L) && measurePartBytes(currentUri) > baselineBytes) {
                            synchronized(jobLock) {
                                if (!released.get() && openSeq == expectedSeq && isActive && wantPlay) {
                                    openPartLocked(partIdxSnapshot, resumePosSnapshot, autoPlay = true)
                                }
                            }
                            return@launch
                        }
                        synchronized(jobLock) {
                            if (released.get() || openSeq != expectedSeq || !isActive || !wantPlay) return@launch
                            // A stale active snapshot is retryable. Never report it as a completed watch.
                            val timedOut = snapshotExpired && stillGrowing
                            _state.update {
                                it.copy(isPlaying = false, playWhenReady = false, isBuffering = false,
                                    isEnded = !timedOut, hasError = timedOut)
                            }
                        }
                        return@launch
                    }
                }
            }
        }
    }

    private fun openPart(partIndex: Int, startPosMs: Long, autoPlay: Boolean) {
        if (released.get()) return
        synchronized(jobLock) {
            openPartLocked(partIndex, startPosMs, autoPlay)
        }
    }

    private fun openPartLocked(partIndex: Int, startPosMs: Long, autoPlay: Boolean) {
        if (released.get()) return
        val rawUri = rawUris.getOrNull(partIndex) ?: return
        chasePlayJob?.cancel()
        chasePlayJob = null
        val previousOpenJob = openJob
        previousOpenJob?.cancel()
        val mySeq = ++openSeq
        openedHttpBytes = null
        partEnded = false
        currentPartIdx = partIndex
        pendingSeekMs = startPosMs.takeIf { it > 0L }
        wantPlay = autoPlay
        _state.update { it.copy(playWhenReady = autoPlay) }
        openJob = scope.launch {
            // Wait for any cancelled prior openPart to unwind so rapid seeks/appends never overlap slot.open().
            previousOpenJob?.join()
            if (!isActive || released.get() || openSeq != mySeq) {
                if (released.get()) {
                    closeSmbProxy()
                    engine.shutdown()
                }
                return@launch
            }
            val resolved = resolveUriForMpv(rawUri)
            if (!isActive || released.get() || openSeq != mySeq || resolved.url.isBlank()) {
                if (released.get()) {
                    closeSmbProxy()
                    engine.shutdown()
                }
                return@launch
            }
            val headers = if (matchesHttpOrigin(resolved.url, allowedHttpOriginBaseUrl)) {
                httpHeaders
            } else {
                emptyMap()
            }
            val effectiveAllowPrivateLan = resolveAllowPrivateLan(
                explicitAllowPrivateLan = allowPrivateLan,
                resolvedUrl = resolved.url,
                allowedHttpOriginBaseUrl = allowedHttpOriginBaseUrl,
                isLocalSmbProxyUrl = resolved.isLocalSmbProxy,
            )
            val openedBytes = if (rawUri.toHttpUrlOrNull() != null && isGrowingProvider()) {
                measurePartBytes(rawUri).takeIf { it > 0L }
            } else null
            if (!isActive || released.get() || openSeq != mySeq) return@launch
            openPartObserverForTest?.invoke(partIndex, resolved.url, effectiveAllowPrivateLan)
            val (effectiveStartPos, effectivePlayWhenReady) = synchronized(jobLock) {
                if (released.get() || openSeq != mySeq) return@launch
                val start = pendingSeekMs ?: startPosMs
                pendingSeekMs = null
                activePartGeneration = mySeq
                openedHttpBytes = openedBytes
                start to wantPlay
            }
            val currentCfg = engineConfigProvider().normalized()
            activeEngineConfig = currentCfg
            try {
                slot.open(
                    request = ResolvedPlaybackRequest(
                        url = resolved.url,
                        userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
                        headers = headers,
                        allowPrivateLan = effectiveAllowPrivateLan,
                    ),
                    config = SlotPlaybackConfig(
                        isLive = false,
                        isMultiView = false,
                        forcedFormat = if (resolved.url.endsWith(".m3u8", ignoreCase = true)) StreamFormat.HLS else StreamFormat.AUTO,
                        playWhenReady = effectivePlayWhenReady,
                        startPositionMs = effectiveStartPos.takeIf { it > 0L },
                        enableMediaSession = false,
                        engineConfig = currentCfg,
                    ),
                )
                if (!isActive || released.get() || openSeq != mySeq) {
                    if (released.get()) {
                        closeSmbProxy()
                        engine.shutdown()
                    }
                    return@launch
                }
                slot.setPlaybackSpeed(currentSpeed)
                // A press between reading wantPlay and slot.open() reached the slot too early to count.
                if (wantPlay != effectivePlayWhenReady) slot.setPlayWhenReady(wantPlay)
            } finally {
                if (released.get()) {
                    closeSmbProxy()
                    engine.shutdown()
                }
            }
        }
    }

    private fun resolveUriForMpv(rawUri: String): ResolvedUri {
        if (rawUri.startsWith("smb://", ignoreCase = true)) {
            val rel = SmbRecordingStorage.parseSmbRelativePathString(rawUri)
                ?: smbRelativePath.takeIf { it.isNotBlank() }
            if (!rel.isNullOrBlank()) {
                val proxy = synchronized(proxyLock) {
                    if (released.get()) {
                        runCatching { smbProxy?.close() }
                        smbProxy = null
                        return ResolvedUri("", isLocalSmbProxy = false)
                    }
                    smbProxy ?: LocalhostSmbRangeProxy(
                        smbSecretStore = smbSecretStore,
                        expectedTargetId = expectedTargetId,
                    ).also {
                        it.start()
                        smbProxy = it
                    }
                }
                if (released.get()) {
                    closeSmbProxy()
                    return ResolvedUri("", isLocalSmbProxy = false)
                }
                val targetUrl = proxy.registerTarget(recordingId, rel)
                if (released.get()) {
                    closeSmbProxy()
                    return ResolvedUri("", isLocalSmbProxy = false)
                }
                return ResolvedUri(targetUrl, isLocalSmbProxy = true)
            }
        }
        if (rawUri.startsWith("file:", ignoreCase = true)) {
            val local = runCatching { File(URI(rawUri)).absolutePath }.getOrNull()
            if (!local.isNullOrBlank()) return ResolvedUri(local, isLocalSmbProxy = false)
        }
        return ResolvedUri(rawUri, isLocalSmbProxy = false)
    }

    private fun startPositionPoll() {
        val job = scope.launch {
            while (isActive && !released.get()) {
                val (isOpening, polledGen, polledPart) = synchronized(jobLock) {
                    Triple(openJob?.isActive == true, activePartGeneration, currentPartIdx)
                }
                if (!isOpening && polledGen > 0L) {
                    val pos = slot.currentPositionMs()
                    val dur = slot.durationMs()
                    if ((pos != null || dur != null) && polledGen == activePartGeneration && polledPart == currentPartIdx) {
                        val snapshotParts = synchronized(jobLock) {
                            if (dur != null && dur > 0L && polledPart in partDurations.indices) {
                                partDurations[polledPart] = maxOf(partDurations[polledPart], dur)
                            }
                            partDurations.toList()
                        }
                        _state.update { cur ->
                            cur.copy(
                                currentPartIndex = polledPart,
                                currentPositionMs = pos ?: cur.currentPositionMs,
                                durationMs = dur ?: cur.durationMs,
                                partDurationsMs = snapshotParts,
                            )
                        }
                    }
                }
                delay(250L)
            }
        }
        synchronized(jobLock) {
            if (released.get()) {
                job.cancel()
            } else {
                pollJob = job
            }
        }
    }

    private data class ResolvedUri(
        val url: String,
        val isLocalSmbProxy: Boolean,
    )

    companion object {
        private const val SAVED_SLOT_ID = 0
        internal const val SMB_PROXY_MAX_WORKERS = 8

        /**
         * Derives `allowPrivateLan` for saved recording opens instead of hardcoding `true`:
         * - Explicit caller override ([explicitAllowPrivateLan]) wins if provided.
         * - Loopback SMB range proxy URLs always need loopback/LAN access.
         * - HTTP(S) saved recordings permit private LAN ONLY when [allowedHttpOriginBaseUrl]
         *   matches the target origin AND is itself a private LAN or loopback origin; remote public
         *   HTTP recordings default to `false` so redirects cannot pivot into the private LAN.
         */
        internal fun resolveAllowPrivateLan(
            explicitAllowPrivateLan: Boolean?,
            resolvedUrl: String,
            allowedHttpOriginBaseUrl: String?,
            isLocalSmbProxyUrl: Boolean = false,
        ): Boolean {
            if (explicitAllowPrivateLan != null) return explicitAllowPrivateLan
            if (isLocalSmbProxyUrl) return true
            val trimmed = resolvedUrl.trim()
            val isHttp = trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true)
            if (!isHttp) return false
            val originUrl = allowedHttpOriginBaseUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return false
            if (!matchesHttpOrigin(trimmed, originUrl)) return false
            val parsedOrigin = originUrl.toHttpUrlOrNull() ?: return false
            return StreamUrlResolver.isPrivateLanHostString(parsedOrigin.host) ||
                OriginBoundPlaybackProxy.isLoopbackHostString(parsedOrigin.host)
        }

        /**
         * Worker pool for the SMB range proxy. core == max so a blocked full-file stream cannot starve the
         * second connection libavformat opens on seek (a ThreadPoolExecutor only grows past core once its
         * queue is full). Idle workers still time out; when all workers are busy and the queue is full,
         * [ThreadPoolExecutor.AbortPolicy] makes the accept loop close the client socket cleanly.
         */
        internal fun newSmbProxyWorkerPool(): ThreadPoolExecutor = ThreadPoolExecutor(
            SMB_PROXY_MAX_WORKERS,
            SMB_PROXY_MAX_WORKERS,
            30L,
            TimeUnit.SECONDS,
            LinkedBlockingQueue(64),
            { r -> Thread(r, "dialbird-smb-proxy").apply { isDaemon = true } },
            ThreadPoolExecutor.AbortPolicy(),
        ).apply { allowCoreThreadTimeOut(true) }

        /** M249: Pure cushion check so HTTP/SMB live-edge chase-play batches growth before reopening. */
        private const val HTTP_IDLE_LIMIT_MS = 60_000L
        private val sizeProbeClient by lazy {
            okhttp3.OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY)
                .followRedirects(false).followSslRedirects(false)
                .callTimeout(4L, TimeUnit.SECONDS).build()
        }

        internal const val CHASE_REOPEN_TARGET_BUFFER_MS: Long = 6_000L
        internal const val CHASE_REOPEN_MAX_HOLD_MS: Long = 10_000L
        internal const val CHASE_REOPEN_MIN_CUSHION_BYTES: Long = 64L * 1024L
        internal const val CHASE_REOPEN_MAX_CUSHION_BYTES: Long = 16L * 1024L * 1024L
        internal const val CHASE_REOPEN_DEFAULT_CUSHION_BYTES: Long = 512L * 1024L

        internal fun shouldReopenGrowingPart(
            baselineBytes: Long,
            updatedBytes: Long,
            resumePosMs: Long,
            elapsedWaitMs: Long,
            stillGrowing: Boolean,
            requireCushion: Boolean,
        ): Boolean {
            val delta = updatedBytes - baselineBytes
            if (delta <= 0L) return false
            if (!requireCushion || !stillGrowing || elapsedWaitMs >= CHASE_REOPEN_MAX_HOLD_MS) return true
            val estimatedCushion = if (baselineBytes > 0L && resumePosMs >= 1_000L) {
                val bytesPerMs = baselineBytes.toDouble() / resumePosMs.toDouble()
                (bytesPerMs * CHASE_REOPEN_TARGET_BUFFER_MS)
                    .toLong()
                    .coerceIn(CHASE_REOPEN_MIN_CUSHION_BYTES, CHASE_REOPEN_MAX_CUSHION_BYTES)
            } else {
                CHASE_REOPEN_DEFAULT_CUSHION_BYTES
            }
            return delta >= estimatedCushion
        }

        internal fun matchesHttpOrigin(targetUrl: String, allowedOriginBaseUrl: String?): Boolean {
            if (allowedOriginBaseUrl.isNullOrBlank()) return false
            val allowed = allowedOriginBaseUrl.trim().toHttpUrlOrNull() ?: return false
            val target = targetUrl.trim().toHttpUrlOrNull() ?: return false
            return allowed.scheme.equals(target.scheme, ignoreCase = true) &&
                allowed.host.equals(target.host, ignoreCase = true) &&
                allowed.port == target.port
        }

        internal fun parseByteRange(header: String?, total: Long): Triple<Long, Long, Boolean>? {
            if (header.isNullOrBlank() || !header.startsWith("bytes=", ignoreCase = true)) {
                return Triple(0L, (total - 1L).coerceAtLeast(0L), false)
            }
            if (total <= 0L) return null
            val spec = header.substringAfter('=').substringBefore(',').trim()
            if ('-' !in spec) return null
            val s = spec.substringBefore('-').trim()
            val e = spec.substringAfter('-', "").trim()
            if (s.isEmpty() && e.isEmpty()) return null
            val start: Long
            val end: Long
            if (s.isEmpty()) {
                val suffix = e.toLongOrNull() ?: return null
                if (suffix <= 0L) return null
                start = (total - suffix).coerceAtLeast(0L)
                end = total - 1L
            } else {
                val parsedStart = s.toLongOrNull() ?: return null
                if (parsedStart < 0L || parsedStart >= total) return null
                start = parsedStart
                if (e.isEmpty()) {
                    end = total - 1L
                } else {
                    val parsedEnd = e.toLongOrNull() ?: return null
                    if (parsedEnd < start) return null
                    end = parsedEnd.coerceAtMost(total - 1L)
                }
            }
            return Triple(start, end, true)
        }
    }
}
