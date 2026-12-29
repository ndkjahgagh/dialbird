package com.dialbird.app.data.smb

import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.recording.SmbRecordingStorage
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Shared pure-JVM bounded loopback-only (`127.0.0.1`) HTTP/1.1 Range-streaming proxy serving
 * `plexsmb://` and `smb://` files chunk-by-chunk for `libmpv` or HTTP-only consumers across
 * Android and Desktop with bounded in-flight read-ahead buffering, per-route pooled SMB read
 * sessions, constant-time session token validation, active client socket tracking, and
 * concurrent stream backpressure.
 */
open class SmbLoopbackHttpProxy(
    private val readAheadBytes: Int = SmbReadAheadBuffer.DEFAULT_READ_AHEAD_BYTES,
    private val writeChunkBytes: Int = DEFAULT_WRITE_CHUNK_BYTES,
    private val maxConcurrentStreams: Int = DEFAULT_MAX_CONCURRENT_STREAMS,
    private val maxRegisteredRoutes: Int = DEFAULT_MAX_REGISTERED_ROUTES,
    private val sessionOpener: (SmbDvrConfig, String) -> SmbReadSession = ::openDefaultSmbReadSession,
    sessionIdleTtlMs: Long = SmbSessionPool.DEFAULT_IDLE_TTL_MS,
    private val startAcceptThread: (Thread) -> Unit = Thread::start,
    private val openRetryBackoffsMs: LongArray = DEFAULT_OPEN_RETRY_BACKOFFS_MS,
    closeExecutor: java.util.concurrent.Executor = java.util.concurrent.Executor { it.run() },
) : Closeable {

    init {
        require(readAheadBytes > 0) { "readAheadBytes must be positive" }
        require(writeChunkBytes > 0) { "writeChunkBytes must be positive" }
        require(maxConcurrentStreams > 0) { "maxConcurrentStreams must be positive" }
        require(maxRegisteredRoutes > 0) { "maxRegisteredRoutes must be positive" }
        require(openRetryBackoffsMs.isNotEmpty()) { "openRetryBackoffsMs must not be empty" }
    }

    data class ByteRangeSpec(
        val start: Long,
        val endInclusive: Long,
    )

    private data class RouteEntry(
        val configProvider: () -> SmbDvrConfig?,
        val relativePath: String,
        val expectedTargetId: String? = null,
        val validateConfigured: Boolean = false,
        val onResponseLength: ((Long) -> Unit)? = null,
    )

    private val lock = Any()
    private val proxyToken: String = randomHexToken(24)
    private val proxyTokenBytes: ByteArray = proxyToken.toByteArray(Charsets.US_ASCII)
    private val routes = LinkedHashMap<String, RouteEntry>()
    private val closed = AtomicBoolean(false)
    private val anyReadFailure = AtomicBoolean(false)
    private val streamPermits = Semaphore(maxConcurrentStreams)
    private val activeSockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
    private val socketsByRoute = ConcurrentHashMap<String, MutableSet<Socket>>()
    private val sessionPool = SmbSessionPool(
        sessionOpener = sessionOpener,
        idleTtlMs = sessionIdleTtlMs,
        closeExecutor = closeExecutor,
    )
    private val workerCounter = AtomicInteger(1)
    private val workerExecutor: ExecutorService = ThreadPoolExecutor(
        maxConcurrentStreams * 2,
        maxConcurrentStreams * 2 + 4,
        30L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(16),
        { r ->
            Thread(r, "dialbird-smb-proxy-worker-${workerCounter.getAndIncrement()}").apply { isDaemon = true }
        },
        ThreadPoolExecutor.AbortPolicy(),
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var boundPort: Int = 0

    @Volatile
    private var acceptThread: Thread? = null

    protected open fun onAcceptLoopStateChanged(socket: ServerSocket?, thread: Thread?) = Unit

    fun activeRouteCount(): Int = synchronized(lock) { routes.size }

    fun portOrZero(): Int = boundPort

    fun activeSocketCount(): Int = activeSockets.size

    fun availableStreamPermits(): Int = streamPermits.availablePermits()

    fun idlePooledSessionCount(): Int = sessionPool.idleSessionCount()

    /** Returns true and clears the flag if any SMB open/read failed or truncated prematurely (`M45`). */
    fun consumeAnyReadFailure(): Boolean = anyReadFailure.getAndSet(false)

    fun registerTarget(
        config: SmbDvrConfig,
        relativePath: String,
        fileName: String? = null,
    ): String? = registerRouteInternal(
        relativePath = relativePath,
        fileName = fileName,
        entry = RouteEntry(
            configProvider = { config },
            relativePath = "",
            expectedTargetId = null,
            validateConfigured = false,
        ),
    )

    /**
     * Registers a route whose [SmbDvrConfig] is resolved dynamically per request (e.g. from a
     * secret store for Desktop/DVR recordings), optionally validating [expectedTargetId].
     */
    fun registerDynamicTarget(
        relativePath: String,
        configProvider: () -> SmbDvrConfig?,
        fileName: String? = null,
        expectedTargetId: String? = null,
        onResponseLength: ((Long) -> Unit)? = null,
    ): String? = registerRouteInternal(
        relativePath = relativePath,
        fileName = fileName,
        entry = RouteEntry(
            configProvider = configProvider,
            relativePath = "",
            expectedTargetId = expectedTargetId?.takeIf { it.isNotBlank() },
            validateConfigured = true,
            onResponseLength = onResponseLength,
        ),
    )

    private fun registerRouteInternal(
        relativePath: String,
        fileName: String?,
        entry: RouteEntry,
    ): String? {
        if (closed.get()) return null
        val cleanRel = SmbRecordingStorage.sanitizeRelativeFilePath(relativePath) ?: return null
        val port = ensureStarted() ?: return null
        val routeId = randomHexToken(16)
        val routeKey = "$proxyToken/$routeId"
        val evictedKeys = ArrayList<String>()
        val finalEntry = entry.copy(relativePath = cleanRel)
        synchronized(lock) {
            if (closed.get()) return null
            while (routes.size >= maxRegisteredRoutes) {
                val eldestKey = routes.keys.firstOrNull() ?: break
                routes.remove(eldestKey)
                evictedKeys.add(eldestKey)
            }
            routes[routeKey] = finalEntry
        }
        for (evictedKey in evictedKeys) {
            closeRouteSocketsAndSessions(evictedKey)
        }
        val leafName = if (fileName != null) {
            sanitizeProxyFileName(fileName)
        } else {
            val ext = cleanRel.substringAfterLast('.', "").lowercase(Locale.US)
            val safeExt = if (ext.isEmpty() || ext.length > 8 || ext.any { !it.isLetterOrDigit() }) "mkv" else ext
            "stream.$safeExt"
        }
        return "http://127.0.0.1:$port/$routeKey/$leafName"
    }

    fun revokeUrl(urlString: String?) {
        val raw = urlString?.trim().orEmpty()
        if (raw.isEmpty()) return
        val afterHost = raw.substringAfter("://", "")
            .substringAfter('/', "")
            .substringBefore('?')
            .substringBefore('#')
        val segs = afterHost.split('/').filter { it.isNotEmpty() }
        if (segs.size < 2) return
        val key = "${segs[0]}/${segs[1]}"
        synchronized(lock) {
            routes.remove(key)
        }
        closeRouteSocketsAndSessions(key)
    }

    private fun closeRouteSocketsAndSessions(routeKey: String) {
        socketsByRoute.remove(routeKey)?.let { routeSockets ->
            // Weakly-consistent direct iteration avoids Kotlin's Collection.toList() size==1 race.
            for (sock in routeSockets) {
                routeSockets.remove(sock)
                activeSockets.remove(sock)
                runCatching { sock.close() }
            }
        }
        sessionPool.evictRoute(routeKey)
    }

    private fun ensureStarted(): Int? {
        val existing = boundPort
        if (existing > 0 && serverSocket?.isClosed == false) return existing
        synchronized(lock) {
            if (closed.get()) return null
            if (boundPort > 0 && serverSocket?.isClosed == false) return boundPort
            val ss = runCatching {
                ServerSocket(0, 16, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
            }.getOrNull() ?: return null
            serverSocket = ss
            boundPort = ss.localPort
            val t = Thread({ acceptLoop(ss) }, "dialbird-smb-proxy-accept").apply { isDaemon = true }
            acceptThread = t
            onAcceptLoopStateChanged(ss, t)
            startAcceptThread(t)
            return boundPort
        }
    }

    private fun acceptLoop(ss: ServerSocket) {
        try {
            acceptClients(ss)
        } finally {
            // The socket can also be found closed before accept() is reached, for example when this
            // thread is scheduled late, so every exit has to give up the port, not only a failed accept().
            synchronized(lock) {
                runCatching { ss.close() }
                if (serverSocket === ss) {
                    serverSocket = null
                    boundPort = 0
                    onAcceptLoopStateChanged(null, acceptThread)
                }
            }
        }
    }

    private fun acceptClients(ss: ServerSocket) {
        var consecutiveErrors = 0
        while (!closed.get() && !ss.isClosed) {
            val client = try {
                val accepted = ss.accept()
                consecutiveErrors = 0
                accepted
            } catch (_: IOException) {
                if (closed.get() || ss.isClosed) break
                consecutiveErrors++
                val backoffMs = minOf(MAX_ACCEPT_BACKOFF_MS, BASE_ACCEPT_BACKOFF_MS * consecutiveErrors)
                try {
                    Thread.sleep(backoffMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
                continue
            }
            activeSockets.add(client)
            if (closed.get()) {
                activeSockets.remove(client)
                runCatching { client.close() }
                break
            }
            try {
                workerExecutor.execute {
                    handleClient(client)
                }
            } catch (_: RejectedExecutionException) {
                activeSockets.remove(client)
                runCatching { client.close() }
            }
        }
    }

    private fun ownsRoute(key: String): Boolean = synchronized(lock) { !closed.get() && routes.containsKey(key) }

    private fun acquireLeaseWithRetry(
        routeKey: String,
        config: SmbDvrConfig,
        relativePath: String,
    ): SmbSessionPool.Lease? {
        for (delayMs in openRetryBackoffsMs) {
            if (!ownsRoute(routeKey)) return null
            if (delayMs > 0L) {
                try {
                    Thread.sleep(delayMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return null
                }
            }
            val lease = runCatching { sessionPool.acquire(routeKey, config, relativePath) { ownsRoute(routeKey) } }.getOrNull()
            if (lease != null) return lease
        }
        return null
    }

    private fun handleClient(socket: Socket) {
        var trackedRouteKey: String? = null
        try {
            socket.soTimeout = 10_000
            val input = BufferedInputStream(socket.getInputStream(), 8192)
            val headerBytes = ByteArray(MAX_HTTP_HEADER_BYTES)
            var headerLen = 0
            var headerTerminated = false
            while (headerLen < headerBytes.size) {
                val b = input.read()
                if (b < 0) break
                headerBytes[headerLen++] = b.toByte()
                if (headerLen >= 4 &&
                    headerBytes[headerLen - 4] == '\r'.code.toByte() &&
                    headerBytes[headerLen - 3] == '\n'.code.toByte() &&
                    headerBytes[headerLen - 2] == '\r'.code.toByte() &&
                    headerBytes[headerLen - 1] == '\n'.code.toByte()
                ) {
                    headerTerminated = true
                    break
                }
            }
            if (headerLen <= 0) return
            val out = socket.getOutputStream()
            if (!headerTerminated && headerLen >= headerBytes.size) {
                out.write(
                    "HTTP/1.1 431 Request Header Fields Too Large\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        .toByteArray(Charsets.US_ASCII),
                )
                out.flush()
                return
            }
            val rawHeader = String(headerBytes, 0, headerLen, Charsets.UTF_8)
            val lines = rawHeader.split("\r\n")
            val requestLineParts = lines.firstOrNull()?.split(' ').orEmpty()
            if (requestLineParts.size < 2) return
            val method = requestLineParts[0].uppercase(Locale.US)
            val reqPath = requestLineParts[1].substringBefore('?').trim('/')
            val segs = reqPath.split('/').filter { it.isNotEmpty() }
            val tokenValid = segs.size >= 2 &&
                MessageDigest.isEqual(proxyTokenBytes, segs[0].toByteArray(Charsets.US_ASCII))
            val routeKey = if (tokenValid) "${segs[0]}/${segs[1]}" else ""
            val entry = if (tokenValid) synchronized(lock) { routes[routeKey] } else null

            if (entry == null) {
                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                out.flush()
                return
            }
            socketsByRoute.compute(routeKey) { _, existing ->
                (existing ?: ConcurrentHashMap.newKeySet()).apply { add(socket) }
            }
            trackedRouteKey = routeKey
            // Close immediately if route was revoked or proxy closed concurrently with registration.
            val stillValid = !closed.get() && synchronized(lock) { routes.containsKey(routeKey) }
            if (!stillValid) {
                return
            }
            if (method != "GET" && method != "HEAD") {
                out.write("HTTP/1.1 405 Method Not Allowed\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                out.flush()
                return
            }

            val resolvedConfig = runCatching { entry.configProvider() }.getOrNull()
            val configUsable = resolvedConfig != null && (
                !entry.validateConfigured || (
                    resolvedConfig.isConfigured &&
                        (entry.expectedTargetId == null || SmbRecordingStorage.computeTargetId(resolvedConfig) == entry.expectedTargetId)
                    )
                )
            if (!configUsable || resolvedConfig == null) {
                out.write(
                    "HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        .toByteArray(Charsets.US_ASCII),
                )
                out.flush()
                return
            }

            if (!runCatching { streamPermits.tryAcquire(2_000L, TimeUnit.MILLISECONDS) }.getOrDefault(false)) {
                out.write(
                    "HTTP/1.1 503 Service Unavailable\r\nRetry-After: 1\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        .toByteArray(Charsets.US_ASCII),
                )
                out.flush()
                return
            }

            try {
                val rangeHeader = lines.firstOrNull { it.startsWith("Range:", ignoreCase = true) }
                    ?.substringAfter(':', "")
                    ?.trim()
                var lease = acquireLeaseWithRetry(routeKey, resolvedConfig, entry.relativePath) ?: run {
                    anyReadFailure.set(true)
                    out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    out.flush()
                    return
                }
                try {
                    val contentType = contentTypeForPath(entry.relativePath)
                    var fileSize = if (lease.reused) {
                        try {
                            lease.session.refreshFileLength().coerceAtLeast(0L)
                        } catch (_: Throwable) {
                            lease.markBroken()
                            if (closed.get()) {
                                anyReadFailure.set(true)
                                out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                                out.flush()
                                return
                            }
                            lease.close()
                            lease = try {
                                sessionPool.acquireFresh(routeKey, resolvedConfig, entry.relativePath) { ownsRoute(routeKey) }
                            } catch (_: Throwable) {
                                anyReadFailure.set(true)
                                out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                                out.flush()
                                return
                            }
                            lease.session.fileLength.coerceAtLeast(0L)
                        }
                    } else {
                        lease.session.fileLength.coerceAtLeast(0L)
                    }
                    var startOffset = 0L
                    var endInclusive = if (fileSize > 0L) fileSize - 1L else -1L
                    var isPartial = false
                    if (!rangeHeader.isNullOrBlank()) {
                        val parsedRange = parseByteRange(rangeHeader, fileSize)
                        if (parsedRange == null || (fileSize > 0L && parsedRange.start >= fileSize)) {
                            out.write(
                                "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$fileSize\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                    .toByteArray(Charsets.US_ASCII),
                            )
                            out.flush()
                            return
                        }
                        startOffset = parsedRange.start
                        endInclusive = parsedRange.endInclusive
                        isPartial = true
                    }

                    var contentLength = if (fileSize == 0L || endInclusive < startOffset) {
                        0L
                    } else {
                        endInclusive - startOffset + 1L
                    }

                    if (method == "HEAD" || contentLength <= 0L) {
                        writeResponseHeaders(out, isPartial, contentType, contentLength, startOffset, endInclusive, fileSize)
                        return
                    }

                    var effectiveReadAheadBytes = minOf(readAheadBytes.toLong(), contentLength).toInt().coerceAtLeast(1)
                    var readAhead = SmbReadAheadBuffer(effectiveReadAheadBytes)
                    var chunkBuf = ByteArray(minOf(writeChunkBytes.toLong(), contentLength).toInt().coerceAtLeast(1))

                    // Perform the initial SMB read BEFORE emitting HTTP 200/206 headers so a stale pooled
                    // session can be transparently replaced with a fresh session on first-read failure.
                    var firstChunkLen: Int
                    try {
                        val firstToRead = minOf(chunkBuf.size.toLong(), contentLength).toInt()
                        val firstRefill = false
                        val firstMaxFetch = minOf(readAhead.capacityBytes.toLong(), contentLength).toInt().coerceAtLeast(1)
                        firstChunkLen = readAhead.read(
                            fileOffset = startOffset,
                            dst = chunkBuf,
                            dstOffset = 0,
                            length = firstToRead,
                            refillToCapacity = firstRefill,
                            maxFetchBytes = firstMaxFetch,
                            allowShortFill = true,
                        ) { smbOff, dstBuf, dstOff, maxLen ->
                            lease.session.readAt(smbOff, dstBuf, dstOff, maxLen).also { if (it <= 0) throw java.io.EOFException("Premature SMB EOF") }
                        }
                    } catch (_: Throwable) {
                        lease.markBroken()
                        if (!lease.reused || closed.get()) {
                            anyReadFailure.set(true)
                            out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                            out.flush()
                            return
                        }
                        lease.close()
                        lease = try {
                            sessionPool.acquireFresh(routeKey, resolvedConfig, entry.relativePath) { ownsRoute(routeKey) }
                        } catch (_: Throwable) {
                            anyReadFailure.set(true)
                            out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                            out.flush()
                            return
                        }
                        fileSize = lease.session.fileLength.coerceAtLeast(0L)
                        if (!rangeHeader.isNullOrBlank()) {
                            val parsedRange = parseByteRange(rangeHeader, fileSize)
                            if (parsedRange == null || (fileSize > 0L && parsedRange.start >= fileSize)) {
                                out.write(
                                    "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$fileSize\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                        .toByteArray(Charsets.US_ASCII),
                                )
                                out.flush()
                                return
                            }
                            startOffset = parsedRange.start
                            endInclusive = parsedRange.endInclusive
                            isPartial = true
                        } else {
                            startOffset = 0L
                            endInclusive = if (fileSize > 0L) fileSize - 1L else -1L
                            isPartial = false
                        }
                        contentLength = if (fileSize == 0L || endInclusive < startOffset) 0L else endInclusive - startOffset + 1L
                        if (contentLength <= 0L) {
                            writeResponseHeaders(out, isPartial, contentType, 0L, startOffset, endInclusive, fileSize)
                            return
                        }
                        effectiveReadAheadBytes = minOf(readAheadBytes.toLong(), contentLength).toInt().coerceAtLeast(1)
                        readAhead = SmbReadAheadBuffer(effectiveReadAheadBytes)
                        chunkBuf = ByteArray(minOf(writeChunkBytes.toLong(), contentLength).toInt().coerceAtLeast(1))
                        firstChunkLen = try {
                            val firstToRead = minOf(chunkBuf.size.toLong(), contentLength).toInt()
                            val firstRefill = false
                            val firstMaxFetch = minOf(readAhead.capacityBytes.toLong(), contentLength).toInt().coerceAtLeast(1)
                            readAhead.read(
                                fileOffset = startOffset,
                                dst = chunkBuf,
                                dstOffset = 0,
                                length = firstToRead,
                                refillToCapacity = firstRefill,
                                maxFetchBytes = firstMaxFetch,
                                allowShortFill = true,
                            ) { smbOff, dstBuf, dstOff, maxLen ->
                                lease.session.readAt(smbOff, dstBuf, dstOff, maxLen).also { if (it <= 0) throw java.io.EOFException("Premature SMB EOF") }
                            }
                        } catch (_: Throwable) {
                            lease.markBroken()
                            anyReadFailure.set(true)
                            out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                            out.flush()
                            return
                        }
                    }

                    entry.onResponseLength?.invoke(fileSize)
                    writeResponseHeaders(out, isPartial, contentType, contentLength, startOffset, endInclusive, fileSize)
                    if (firstChunkLen <= 0) {
                        if (contentLength > 0L && !closed.get()) anyReadFailure.set(true)
                        return
                    }

                    out.write(chunkBuf, 0, firstChunkLen)
                    var pos = startOffset + firstChunkLen.toLong()
                    var remaining = contentLength - firstChunkLen.toLong()
                    while (remaining > 0L && !closed.get() && !lease.isBroken()) {
                        val toRead = minOf(chunkBuf.size.toLong(), remaining).toInt()
                        val refillToCapacity = remaining > writeChunkBytes.toLong()
                        val maxFetchBytes = minOf(readAhead.capacityBytes.toLong(), remaining).toInt().coerceAtLeast(1)
                        val n = try {
                            readAhead.read(
                                fileOffset = pos,
                                dst = chunkBuf,
                                dstOffset = 0,
                                length = toRead,
                                refillToCapacity = refillToCapacity,
                                maxFetchBytes = maxFetchBytes,
                            ) { smbOff, dstBuf, dstOff, maxLen ->
                                lease.session.readAt(smbOff, dstBuf, dstOff, maxLen).also { if (it <= 0) throw java.io.EOFException("Premature SMB EOF") }
                            }
                        } catch (readErr: Throwable) {
                            lease.markBroken()
                            anyReadFailure.set(true)
                            throw readErr
                        }
                        if (n <= 0) {
                            if (remaining > 0L && !closed.get()) anyReadFailure.set(true)
                            break
                        }
                        out.write(chunkBuf, 0, n)
                        pos += n.toLong()
                        remaining -= n.toLong()
                    }
                    out.flush()
                } finally {
                    runCatching { lease.close() }
                }
            } finally {
                streamPermits.release()
            }
        } catch (_: Throwable) {
            // Client disconnected or socket closed mid-stream.
        } finally {
            activeSockets.remove(socket)
            trackedRouteKey?.let { key ->
                socketsByRoute.computeIfPresent(key) { _, set ->
                    set.remove(socket)
                    if (set.isEmpty()) null else set
                }
            }
            runCatching { socket.close() }
        }
    }

    private fun writeResponseHeaders(
        out: OutputStream,
        isPartial: Boolean,
        contentType: String,
        contentLength: Long,
        startOffset: Long,
        endInclusive: Long,
        fileSize: Long,
    ) {
        val hdr = buildString {
            append(if (isPartial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Content-Length: ").append(contentLength).append("\r\n")
            if (isPartial && fileSize > 0L) {
                append("Content-Range: bytes ").append(startOffset).append('-').append(endInclusive)
                    .append('/').append(fileSize).append("\r\n")
            }
            append("Connection: close\r\n\r\n")
        }
        out.write(hdr.toByteArray(Charsets.US_ASCII))
        out.flush()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(lock) {
            routes.clear()
            boundPort = 0
            runCatching { serverSocket?.close() }
            serverSocket = null
            onAcceptLoopStateChanged(null, acceptThread)
        }
        socketsByRoute.clear()
        // Weakly-consistent direct iteration avoids Kotlin's Collection.toList() size==1 race
        // when a worker thread concurrently removes the last socket from activeSockets.
        for (sock in activeSockets) {
            activeSockets.remove(sock)
            runCatching { sock.close() }
        }
        runCatching { sessionPool.close() }
        runCatching { workerExecutor.shutdownNow() }
    }

    companion object {
        const val DEFAULT_WRITE_CHUNK_BYTES: Int = 256 * 1024
        const val DEFAULT_MAX_CONCURRENT_STREAMS: Int = 4
        const val DEFAULT_MAX_REGISTERED_ROUTES: Int = 16
        val DEFAULT_OPEN_RETRY_BACKOFFS_MS: LongArray = longArrayOf(0L)
        private const val MAX_HTTP_HEADER_BYTES: Int = 16 * 1024
        private const val BASE_ACCEPT_BACKOFF_MS: Long = 50L
        private const val MAX_ACCEPT_BACKOFF_MS: Long = 200L
        private val SAFE_NAME_CHARS_RE = Regex("""[^A-Za-z0-9._\-]""")
        private val RNG = SecureRandom()
        private val HEX = "0123456789abcdef".toCharArray()

        fun sanitizeProxyFileName(raw: String): String {
            val cleaned = raw.trim().substringAfterLast('/').substringAfterLast('\\')
                .replace(SAFE_NAME_CHARS_RE, "_")
                .trim('.')
                .take(80)
            return cleaned.ifBlank { "stream.bin" }
        }

        fun parseByteRange(header: String, fileSize: Long): ByteRangeSpec? {
            if (fileSize <= 0L) return null
            val lower = header.lowercase(Locale.US).trim()
            if (!lower.startsWith("bytes=")) return null
            val spec = lower.removePrefix("bytes=").substringBefore(',').trim()
            val dashIdx = spec.indexOf('-')
            if (dashIdx < 0) return null
            val left = spec.substring(0, dashIdx).trim()
            val right = spec.substring(dashIdx + 1).trim()
            if (left.isEmpty()) {
                val suffix = right.toLongOrNull() ?: return null
                if (suffix <= 0L || fileSize <= 0L) return null
                val start = (fileSize - suffix).coerceAtLeast(0L)
                return ByteRangeSpec(start = start, endInclusive = fileSize - 1L)
            }
            val start = left.toLongOrNull() ?: return null
            if (start < 0L) return null
            if (right.isEmpty()) {
                if (fileSize > 0L && start >= fileSize) return null
                val end = if (fileSize > 0L) fileSize - 1L else start
                return ByteRangeSpec(start = start, endInclusive = end)
            }
            val reqEnd = right.toLongOrNull() ?: return null
            if (reqEnd < start) return null
            if (fileSize > 0L && start >= fileSize) return null
            val clampedEnd = if (fileSize > 0L) minOf(reqEnd, fileSize - 1L) else reqEnd
            return ByteRangeSpec(start = start, endInclusive = clampedEnd)
        }

        fun contentTypeForPath(path: String): String = when (path.substringAfterLast('.', "").lowercase(Locale.US)) {
            "mkv" -> "video/x-matroska"
            "mp4", "m4v" -> "video/mp4"
            "mov" -> "video/quicktime"
            "webm" -> "video/webm"
            "avi" -> "video/x-msvideo"
            else -> "video/mp2t"
        }

        private fun randomHexToken(byteLen: Int): String {
            val bytes = ByteArray(byteLen)
            RNG.nextBytes(bytes)
            return buildString(byteLen * 2) {
                for (b in bytes) {
                    val v = b.toInt() and 0xFF
                    append(HEX[v ushr 4])
                    append(HEX[v and 0x0F])
                }
            }
        }
    }
}
