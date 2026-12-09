package com.dialbird.app.windows.desktop.player

import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.ResolvedPlaybackRequest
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
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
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
    private val recordingId: String = "",
    private val prefs: PreferencesStore = WindowsPreferencesStore(paths),
) : PlatformSavedRecordingPlayer {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val engine = LibMpvPlaybackEngine(
        paths = paths,
        cacheSubdirName = "mpv-saved-cache",
        extraAllowedLocalRootsProvider = { listOf(WindowsRecordingStorage.resolveConfiguredRootDir(paths, prefs)) },
    )
    private val slot = engine.acquireSlot(SAVED_SLOT_ID)
    val frameFlow: StateFlow<SlotRenderFrame?> = engine.frameFlow(SAVED_SLOT_ID)
    val hdrWhiteLevelMetadataFlow: StateFlow<Bt2408WhiteLevelMetadata> =
        engine.hdrWhiteLevelMetadataFlow(SAVED_SLOT_ID)

    @Volatile
    private var activeEngineConfig: PlayerEngineConfig = PlayerEngineConfig()

    private val _state = MutableStateFlow(SavedRecordingPlaybackState())
    override val state: StateFlow<SavedRecordingPlaybackState> = _state.asStateFlow()

    private val rawUris = CopyOnWriteArrayList<String>()
    private val partDurations = ArrayList<Long>()
    @Volatile private var currentPartIdx = 0
    @Volatile private var pendingSeekMs: Long? = null
    @Volatile private var wantPlay = true
    @Volatile private var currentSpeed = 1.0f
    @Volatile private var openSeq = 0L
    @Volatile private var activePartGeneration = 0L
    private var smbProxy: LocalhostSmbRangeProxy? = null
    private val proxyLock = Any()
    private val jobLock = Any()
    private var pollJob: Job? = null
    private var chasePlayJob: Job? = null
    private var openJob: Job? = null
    private val released = AtomicBoolean(false)

    private val listener = object : PlaybackEngineListener {
        override fun onPlaybackStatusChanged(slotId: Int, status: SlotPlaybackStatus) {
            if (slotId != SAVED_SLOT_ID || released.get()) return
            when (status) {
                SlotPlaybackStatus.BUFFERING -> _state.update { it.copy(isBuffering = true, hasError = false) }
                SlotPlaybackStatus.READY -> {
                    _state.update { it.copy(isBuffering = false, isPlaying = wantPlay, isEnded = false, hasError = false) }
                }
                SlotPlaybackStatus.ENDED -> {
                    val isOpening = synchronized(jobLock) { openJob?.isActive == true }
                    if (!isOpening) {
                        handlePartEnded()
                    }
                }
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

    fun snapshotDiagnostics(): StreamDiagnosticsSnapshot = slot.snapshotDiagnostics()

    override fun setMediaItems(uriStrings: List<String>, startPartIndex: Int, startPositionMs: Long) {
        synchronized(jobLock) {
            cancelChasePlayAndOpenJobs()
            rawUris.clear()
            rawUris.addAll(uriStrings)
            synchronized(partDurations) {
                partDurations.clear()
                repeat(uriStrings.size) { partDurations.add(0L) }
            }
            openSeq++
            activePartGeneration = 0L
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
        if (released.get()) return
        cancelChasePlay()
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
        if (released.get()) return
        val targetPart = partIndex.coerceIn(0, (rawUris.size - 1).coerceAtLeast(0))
        val targetPos = positionMs.coerceAtLeast(0L)
        val switchPartOrOpening = synchronized(jobLock) {
            chasePlayJob?.cancel()
            chasePlayJob = null
            val needOpen = targetPart != currentPartIdx || openJob?.isActive == true
            currentPartIdx = targetPart
            pendingSeekMs = targetPos
            needOpen
        }
        if (switchPartOrOpening) {
            openPart(targetPart, targetPos, autoPlay = wantPlay)
        } else {
            pendingSeekMs = null
            slot.seekTo(targetPos)
        }
        _state.update { it.copy(currentPartIndex = targetPart, currentPositionMs = targetPos) }
    }

    override fun setPlaybackSpeed(speed: Float) {
        currentSpeed = speed.coerceIn(0.25f, 4.0f)
        slot.setPlaybackSpeed(currentSpeed)
    }

    private fun cancelChasePlay() {
        synchronized(jobLock) {
            chasePlayJob?.cancel()
            chasePlayJob = null
        }
    }

    private fun cancelChasePlayAndOpenJobs() {
        synchronized(jobLock) {
            chasePlayJob?.cancel()
            chasePlayJob = null
            openJob?.cancel()
            openJob = null
        }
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
        closeSmbProxy()
        engine.releaseAll()
        scope.cancel()
    }

    private fun measurePartBytes(rawUri: String?): Long {
        if (rawUri.isNullOrBlank()) return 0L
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
            val segBytes = parent.listFiles { f -> f.isFile && f.extension.equals("ts", ignoreCase = true) }
                ?.sumOf { it.length() } ?: 0L
            return file.length() + segBytes
        }
        return file.length()
    }

    private fun advancePart(): Int? = synchronized(jobLock) {
        (currentPartIdx + 1).takeIf { it in rawUris.indices }?.also { currentPartIdx = it }
    }

    private fun handlePartEnded() {
        if (released.get()) return
        cancelChasePlay()
        val nextIdx = advancePart()
        if (nextIdx != null) {
            openPart(nextIdx, 0L, autoPlay = wantPlay)
            return
        }
        if (isGrowingProvider()) {
            // Gate chase-play reload on actual file/part growth rather than polling blindly.
            val resumePos = slot.currentPositionMs() ?: _state.value.currentPositionMs
            val currentUri = rawUris.getOrNull(currentPartIdx)
            val baselineBytes = measurePartBytes(currentUri)
            synchronized(jobLock) {
                chasePlayJob?.cancel()
                if (released.get()) return
                chasePlayJob = scope.launch {
                    repeat(20) {
                        delay(500L)
                        if (!isActive || released.get() || !wantPlay) return@launch
                        val nextAvailable = advancePart()
                        if (nextAvailable != null) {
                            openPart(nextAvailable, 0L, autoPlay = true)
                            return@launch
                        }
                        val updatedBytes = measurePartBytes(currentUri)
                        if (updatedBytes > baselineBytes) {
                            openPart(currentPartIdx, resumePos, autoPlay = true)
                            return@launch
                        }
                        if (!isGrowingProvider()) {
                            _state.update { it.copy(isPlaying = false, isBuffering = false, isEnded = true) }
                            return@launch
                        }
                    }
                    if (isActive && !released.get()) {
                        _state.update { it.copy(isPlaying = false, isBuffering = false, isEnded = true) }
                    }
                }
            }
            return
        }
        _state.update { it.copy(isPlaying = false, isBuffering = false, isEnded = true) }
    }

    private fun openPart(partIndex: Int, startPosMs: Long, autoPlay: Boolean) {
        if (released.get()) return
        val rawUri = rawUris.getOrNull(partIndex) ?: return
        synchronized(jobLock) {
            chasePlayJob?.cancel()
            chasePlayJob = null
            openJob?.cancel()
            if (released.get()) return
            val mySeq = ++openSeq
            currentPartIdx = partIndex
            pendingSeekMs = startPosMs.takeIf { it > 0L }
            wantPlay = autoPlay
            openJob = scope.launch {
                if (!isActive || released.get() || openSeq != mySeq) {
                    if (released.get()) {
                        closeSmbProxy()
                        engine.releaseAll()
                    }
                    return@launch
                }
                val resolved = resolveUriForMpv(rawUri)
                if (!isActive || released.get() || openSeq != mySeq || resolved.url.isBlank()) {
                    if (released.get()) {
                        closeSmbProxy()
                        engine.releaseAll()
                    }
                    return@launch
                }
                val headers = if (matchesHttpOrigin(resolved.url, allowedHttpOriginBaseUrl)) {
                    httpHeaders
                } else {
                    emptyMap()
                }
                val (effectiveStartPos, effectivePlayWhenReady) = synchronized(jobLock) {
                    if (released.get() || openSeq != mySeq) return@launch
                    val start = pendingSeekMs ?: startPosMs
                    pendingSeekMs = null
                    activePartGeneration = mySeq
                    start to wantPlay
                }
                try {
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
                            playWhenReady = effectivePlayWhenReady,
                            startPositionMs = effectiveStartPos.takeIf { it > 0L },
                            enableMediaSession = false,
                            engineConfig = activeEngineConfig,
                        ),
                    )
                    if (!isActive || released.get() || openSeq != mySeq) {
                        if (released.get()) {
                            closeSmbProxy()
                            engine.releaseAll()
                        }
                        return@launch
                    }
                    slot.setPlaybackSpeed(currentSpeed)
                } finally {
                    if (released.get()) {
                        closeSmbProxy()
                        engine.releaseAll()
                    }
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
                        return ResolvedUri("")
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
                    return ResolvedUri("")
                }
                val targetUrl = proxy.registerTarget(recordingId, rel)
                if (released.get()) {
                    closeSmbProxy()
                    return ResolvedUri("")
                }
                return ResolvedUri(targetUrl)
            }
        }
        if (rawUri.startsWith("file:", ignoreCase = true)) {
            val local = runCatching { File(URI(rawUri)).absolutePath }.getOrNull()
            if (!local.isNullOrBlank()) return ResolvedUri(local)
        }
        return ResolvedUri(rawUri)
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
                        val snapshotParts = synchronized(partDurations) {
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

    private data class ResolvedUri(val url: String)

    /**
     * Ephemeral `127.0.0.1` HTTP range server wrapping [SmbRecordingStorage.openReadSession]
     * with a per-session secret path token and `(recordingId, relativePath)` keying so `libmpv`
     * seeks and plays multi-part SMB recordings smoothly.
     */
    private class LocalhostSmbRangeProxy(
        private val smbSecretStore: SmbDvrSecretStore,
        private val expectedTargetId: String,
    ) : Closeable {
        private val token = Base64.getUrlEncoder().withoutPadding().encodeToString(
            ByteArray(18).also(SecureRandom()::nextBytes),
        )
        private val tokenBytes = token.toByteArray(Charsets.US_ASCII)
        private val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        private val acceptExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
            Thread(r, "dialbird-smb-proxy-accept").apply { isDaemon = true }
        }
        private val pool = newSmbProxyWorkerPool()
        private val closed = AtomicBoolean(false)
        private val targets = ConcurrentHashMap<String, String>()

        fun registerTarget(recordingId: String, relativePath: String): String {
            if (closed.get()) return ""
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("$recordingId\u0000$relativePath".toByteArray(Charsets.UTF_8))
            val partKey = Base64.getUrlEncoder().withoutPadding().encodeToString(digest).take(22)
            targets[partKey] = relativePath
            return "http://127.0.0.1:${socket.localPort}/$token/$partKey/recording.ts"
        }

        fun start() {
            acceptExecutor.execute {
                while (!closed.get() && !socket.isClosed) {
                    val client = try {
                        socket.accept()
                    } catch (_: Throwable) {
                        break
                    }
                    try {
                        pool.execute { serveClient(client) }
                    } catch (_: Throwable) {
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
                    val relativePath = targets[partKey]
                    if (relativePath == null) {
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
                        val parsedRange = parseByteRange(rangeHeader, total)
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
            } catch (_: java.io.IOException) {
                // Client aborted range request (e.g. Broken pipe / Connection reset during seek).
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
            acceptExecutor.shutdownNow()
            pool.shutdownNow()
        }

        companion object {
            private const val MAX_PROXY_HEADER_BYTES = 16 * 1024
        }
    }

    companion object {
        private const val SAVED_SLOT_ID = 0
        internal const val SMB_PROXY_MAX_WORKERS = 8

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
