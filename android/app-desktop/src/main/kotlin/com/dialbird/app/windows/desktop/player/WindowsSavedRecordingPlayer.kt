package com.dialbird.app.windows.desktop.player

import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SmbDvrSecretStore
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.StreamFormat
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.SlotErrorEvent
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.ui.PlatformSavedRecordingPlayer
import com.dialbird.app.ui.SavedRecordingPlaybackState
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
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.File
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * `libmpv`-backed [PlatformSavedRecordingPlayer] supporting:
 * - Local multi-part `.ts` & `.m3u8` DVR playlists
 * - Cross-part seeking & total multipart timeline tracking
 * - Live chase-play polling (`isGrowingProvider`) while `dialbird-dvr-agent.exe` is writing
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
) : PlatformSavedRecordingPlayer {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val engine = LibMpvPlaybackEngine(paths = paths, cacheSubdirName = "mpv-saved-cache")
    private val slot = engine.acquireSlot(SAVED_SLOT_ID)
    val frameFlow: StateFlow<SlotRenderFrame?> = engine.frameFlow(SAVED_SLOT_ID)

    private val _state = MutableStateFlow(SavedRecordingPlaybackState())
    override val state: StateFlow<SavedRecordingPlaybackState> = _state.asStateFlow()

    private val rawUris = CopyOnWriteArrayList<String>()
    private val partDurations = ArrayList<Long>()
    private var currentPartIdx = 0
    private var pendingSeekMs: Long? = null
    private var wantPlay = true
    private var currentSpeed = 1.0f
    private var smbProxy: LocalhostSmbRangeProxy? = null
    private var pollJob: Job? = null
    private val released = AtomicBoolean(false)

    private val listener = object : PlaybackEngineListener {
        override fun onPlaybackStatusChanged(slotId: Int, status: SlotPlaybackStatus) {
            if (slotId != SAVED_SLOT_ID || released.get()) return
            when (status) {
                SlotPlaybackStatus.BUFFERING -> _state.update { it.copy(isBuffering = true, hasError = false) }
                SlotPlaybackStatus.READY -> {
                    _state.update { it.copy(isBuffering = false, isPlaying = wantPlay, isEnded = false, hasError = false) }
                }
                SlotPlaybackStatus.ENDED -> handlePartEnded()
                SlotPlaybackStatus.ERROR -> _state.update { it.copy(isPlaying = false, isBuffering = false, hasError = true) }
                SlotPlaybackStatus.IDLE -> Unit
            }
        }

        override fun onSlotError(slotId: Int, event: SlotErrorEvent) {
            if (slotId != SAVED_SLOT_ID) return
            _state.update { it.copy(isPlaying = false, isBuffering = false, hasError = true) }
        }
    }

    init {
        engine.addListener(listener)
        startPositionPoll()
    }

    fun updateViewportSize(widthPx: Int, heightPx: Int) {
        engine.setSurfaceViewportSize(SAVED_SLOT_ID, widthPx, heightPx)
    }

    override fun setMediaItems(uriStrings: List<String>, startPartIndex: Int, startPositionMs: Long) {
        rawUris.clear()
        rawUris.addAll(uriStrings)
        synchronized(partDurations) {
            partDurations.clear()
            repeat(uriStrings.size) { partDurations.add(0L) }
        }
        currentPartIdx = startPartIndex.coerceIn(0, (uriStrings.size - 1).coerceAtLeast(0))
        pendingSeekMs = startPositionMs.coerceAtLeast(0L)
        _state.update {
            it.copy(
                currentPartIndex = currentPartIdx,
                currentPositionMs = startPositionMs.coerceAtLeast(0L),
                partDurationsMs = List(uriStrings.size) { 0L },
                isEnded = false,
                hasError = false,
            )
        }
    }

    override fun appendMediaItems(uriStrings: List<String>) {
        if (uriStrings.isEmpty()) return
        val existingSet = rawUris.toHashSet()
        val novel = uriStrings.filter { it !in existingSet }
        if (novel.isEmpty()) return
        rawUris.addAll(novel)
        synchronized(partDurations) {
            repeat(novel.size) { partDurations.add(0L) }
            _state.update { it.copy(partDurationsMs = partDurations.toList()) }
        }
    }

    override fun prepareAndPlay() {
        wantPlay = true
        openPart(currentPartIdx, pendingSeekMs ?: 0L, autoPlay = true)
    }

    override fun play() {
        wantPlay = true
        slot.play()
        _state.update { it.copy(isPlaying = true, isEnded = false) }
    }

    override fun pause() {
        wantPlay = false
        slot.pause()
        _state.update { it.copy(isPlaying = false) }
    }

    override fun setPlayWhenReady(playWhenReady: Boolean) {
        wantPlay = playWhenReady
        slot.setPlayWhenReady(playWhenReady)
        _state.update { it.copy(isPlaying = playWhenReady) }
    }

    override fun seekTo(partIndex: Int, positionMs: Long) {
        val targetPart = partIndex.coerceIn(0, (rawUris.size - 1).coerceAtLeast(0))
        val targetPos = positionMs.coerceAtLeast(0L)
        if (targetPart != currentPartIdx) {
            currentPartIdx = targetPart
            openPart(targetPart, targetPos, autoPlay = wantPlay)
        } else {
            slot.seekTo(targetPos)
        }
        _state.update { it.copy(currentPartIndex = targetPart, currentPositionMs = targetPos) }
    }

    override fun setPlaybackSpeed(speed: Float) {
        currentSpeed = speed.coerceIn(0.25f, 4.0f)
        slot.setPlaybackSpeed(currentSpeed)
    }

    override fun release() {
        if (!released.compareAndSet(false, true)) return
        pollJob?.cancel()
        engine.removeListener(listener)
        runCatching { smbProxy?.close() }
        smbProxy = null
        engine.releaseAll()
        scope.cancel()
    }

    private fun handlePartEnded() {
        val nextIdx = currentPartIdx + 1
        if (nextIdx < rawUris.size) {
            currentPartIdx = nextIdx
            openPart(nextIdx, 0L, autoPlay = wantPlay)
            return
        }
        if (isGrowingProvider()) {
            // Live chase-play hit the current write tail; briefly re-sync so newly written bytes play seamlessly.
            val resumePos = slot.currentPositionMs() ?: _state.value.currentPositionMs
            scope.launch {
                delay(650L)
                if (!released.get() && wantPlay) {
                    openPart(currentPartIdx, resumePos, autoPlay = true)
                }
            }
            return
        }
        _state.update { it.copy(isPlaying = false, isBuffering = false, isEnded = true) }
    }

    private fun openPart(partIndex: Int, startPosMs: Long, autoPlay: Boolean) {
        val rawUri = rawUris.getOrNull(partIndex) ?: return
        scope.launch {
            val resolved = resolveUriForMpv(rawUri)
            val headers = if (allowedHttpOriginBaseUrl != null && resolved.url.startsWith(allowedHttpOriginBaseUrl)) {
                httpHeaders
            } else {
                emptyMap()
            }
            slot.open(
                request = ResolvedPlaybackRequest(
                    url = resolved.url,
                    userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
                    headers = headers,
                    allowPrivateLan = true,
                ),
                config = SlotPlaybackConfig(
                    isLive = false,
                    isMultiView = false,
                    forcedFormat = if (resolved.url.endsWith(".m3u8", ignoreCase = true)) StreamFormat.HLS else StreamFormat.AUTO,
                    playWhenReady = autoPlay,
                    startPositionMs = startPosMs.takeIf { it > 0L },
                    enableMediaSession = false,
                    engineConfig = PlayerEngineConfig(),
                ),
            )
            slot.setPlaybackSpeed(currentSpeed)
        }
    }

    private fun resolveUriForMpv(rawUri: String): ResolvedUri {
        if (rawUri.startsWith("smb://", ignoreCase = true)) {
            val rel = SmbRecordingStorage.parseSmbRelativePathString(rawUri)
                ?: smbRelativePath.takeIf { it.isNotBlank() }
            if (!rel.isNullOrBlank()) {
                val proxy = synchronized(this) {
                    smbProxy ?: LocalhostSmbRangeProxy(
                        smbSecretStore = smbSecretStore,
                        relativePath = rel,
                        expectedTargetId = expectedTargetId,
                    ).also {
                        it.start()
                        smbProxy = it
                    }
                }
                return ResolvedUri(proxy.streamUrl)
            }
        }
        if (rawUri.startsWith("file:", ignoreCase = true)) {
            val local = runCatching { File(URI(rawUri)).absolutePath }.getOrNull()
            if (!local.isNullOrBlank()) return ResolvedUri(local)
        }
        return ResolvedUri(rawUri)
    }

    private fun startPositionPoll() {
        pollJob = scope.launch {
            while (isActive && !released.get()) {
                val pos = slot.currentPositionMs()
                val dur = slot.durationMs()
                if (pos != null || dur != null) {
                    val snapshotParts = synchronized(partDurations) {
                        if (dur != null && dur > 0L && currentPartIdx in partDurations.indices) {
                            partDurations[currentPartIdx] = maxOf(partDurations[currentPartIdx], dur)
                        }
                        partDurations.toList()
                    }
                    _state.update { cur ->
                        cur.copy(
                            currentPartIndex = currentPartIdx,
                            currentPositionMs = pos ?: cur.currentPositionMs,
                            durationMs = dur ?: cur.durationMs,
                            partDurationsMs = snapshotParts,
                        )
                    }
                }
                delay(250L)
            }
        }
    }

    private data class ResolvedUri(val url: String)

    /**
     * Ephemeral `127.0.0.1` HTTP range server wrapping [SmbRecordingStorage.openReadSession]
     * with a per-session secret path token so `libmpv` seeks and chase-plays SMB recordings smoothly.
     */
    private class LocalhostSmbRangeProxy(
        private val smbSecretStore: SmbDvrSecretStore,
        private val relativePath: String,
        private val expectedTargetId: String,
    ) : Closeable {
        private val token = Base64.getUrlEncoder().withoutPadding().encodeToString(
            ByteArray(18).also(SecureRandom()::nextBytes),
        )
        private val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        private val pool = Executors.newCachedThreadPool { r ->
            Thread(r, "dialbird-smb-proxy").apply { isDaemon = true }
        }
        private val closed = AtomicBoolean(false)

        val streamUrl: String get() = "http://127.0.0.1:${socket.localPort}/$token/recording.ts"

        fun start() {
            pool.execute {
                while (!closed.get() && !socket.isClosed) {
                    val client = try {
                        socket.accept()
                    } catch (_: Throwable) {
                        break
                    }
                    pool.execute { serveClient(client) }
                }
            }
        }

        private fun serveClient(client: Socket) {
            client.use { sock ->
                val input = BufferedInputStream(sock.inputStream, 8192)
                val hdrLines = ArrayList<String>()
                val sb = StringBuilder()
                while (true) {
                    val b = input.read()
                    if (b < 0) return
                    val ch = b.toChar()
                    if (ch == '\n') {
                        val line = sb.toString().trimEnd('\r')
                        sb.clear()
                        if (line.isEmpty()) break
                        hdrLines.add(line)
                    } else {
                        sb.append(ch)
                    }
                }
                val reqParts = hdrLines.firstOrNull()?.split(' ') ?: return
                val method = reqParts.getOrNull(0).orEmpty()
                val target = reqParts.getOrNull(1).orEmpty()
                if (!target.startsWith("/$token/")) {
                    writeSimple(sock.getOutputStream(), 404, "Not Found")
                    return
                }
                val rangeHeader = hdrLines.drop(1)
                    .firstOrNull { it.startsWith("Range:", ignoreCase = true) }
                    ?.substringAfter(':')
                    ?.trim()

                val cfg = smbSecretStore.getSmbDvrConfig()
                val targetId = SmbRecordingStorage.computeTargetId(cfg)
                if (!cfg.isConfigured || (expectedTargetId.isNotBlank() && targetId != expectedTargetId)) {
                    writeSimple(sock.getOutputStream(), 503, "SMB Unavailable")
                    return
                }
                val session = runCatching { SmbRecordingStorage.openReadSession(cfg, relativePath) }.getOrNull()
                if (session == null) {
                    writeSimple(sock.getOutputStream(), 502, "SMB Open Failed")
                    return
                }
                session.use { handle ->
                    val total = handle.fileLength
                    val (start, end, partial) = parseRange(rangeHeader, total)
                    val out = sock.getOutputStream()
                    if (total > 0L && start >= total) {
                        out.write(
                            ("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$total\r\nConnection: close\r\n\r\n")
                                .toByteArray(Charsets.ISO_8859_1),
                        )
                        return
                    }
                    val len = if (total == 0L) 0L else (end - start + 1L)
                    val code = if (partial) 206 else 200
                    val reason = if (partial) "Partial Content" else "OK"
                    val rangeLine = if (partial) "Content-Range: bytes $start-$end/$total\r\n" else ""
                    out.write(
                        (
                            "HTTP/1.1 $code $reason\r\n" +
                                "Content-Type: video/mp2t\r\n" +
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
                            val n = handle.read(pos, buf, 0, minOf(remaining, buf.size.toLong()).toInt())
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            pos += n
                            remaining -= n
                        }
                    }
                    out.flush()
                }
            }
        }

        private fun parseRange(header: String?, total: Long): Triple<Long, Long, Boolean> {
            if (total <= 0L || header.isNullOrBlank() || !header.startsWith("bytes=", ignoreCase = true)) {
                return Triple(0L, (total - 1L).coerceAtLeast(0L), false)
            }
            val spec = header.substringAfter('=').substringBefore(',').trim()
            val s = spec.substringBefore('-').trim()
            val e = spec.substringAfter('-', "").trim()
            val start = if (s.isEmpty()) {
                (total - (e.toLongOrNull() ?: 0L)).coerceAtLeast(0L)
            } else {
                s.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
            }
            val end = if (s.isEmpty() || e.isEmpty()) total - 1L else (e.toLongOrNull() ?: (total - 1L)).coerceAtMost(total - 1L)
            return Triple(start, end.coerceAtLeast(start), true)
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
            pool.shutdownNow()
        }
    }

    companion object {
        private const val SAVED_SLOT_ID = 0
    }
}
