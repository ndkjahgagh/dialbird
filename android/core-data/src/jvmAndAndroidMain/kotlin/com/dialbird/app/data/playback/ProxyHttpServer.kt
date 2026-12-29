package com.dialbird.app.data.playback

import java.io.BufferedInputStream
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionHandler
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level
import java.util.logging.Logger

/**
 * Resilient loopback HTTP/1.1 server for [OriginBoundPlaybackProxy].
 *
 * Hardening properties (`VP1-DSK-08`, `VP2-DSK-07`):
 * - Transient `IOException`s in `accept()` are logged and retried with bounded backoff (50–200 ms)
 *   while the server is open rather than permanently terminating the accept loop.
 * - Saturated worker rejections write an immediate minimal `503 Service Unavailable` response and
 *   close the socket WITHOUT reading/draining client request bytes on the accept thread.
 * - All accepted client sockets are tracked in a concurrent set and forcibly closed on [close] to
 *   unblock reader/writer threads immediately.
 * - Supports HTTP/1.1 persistent keep-alive (with `Content-Length` or `Transfer-Encoding: chunked`)
 *   to eliminate `TIME_WAIT` socket churn in 4-tile Multi-View.
 */
internal class ProxyHttpServer(
    workerThreadLimit: Int = MAX_WORKER_THREADS,
    private val keepAliveIdleTimeoutMs: Int = DEFAULT_KEEP_ALIVE_IDLE_TIMEOUT_MS,
    serverSocketFactory: (() -> ServerSocket)? = null,
    private val requestHandler: (ParsedHttpRequest, OutputStream) -> RequestOutcome,
) : Closeable {

    internal data class ParsedHttpRequest(
        val method: String,
        val target: String,
        val httpVersion: String,
        val headerLines: List<String>,
        val isHttp11OrHigher: Boolean,
        val clientAllowsKeepAlive: Boolean,
    ) {
        fun headerValue(name: String): String? {
            val prefix = "$name:"
            return headerLines.drop(1)
                .firstOrNull { it.startsWith(prefix, ignoreCase = true) }
                ?.substringAfter(':')
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        }
    }

    internal data class RequestOutcome(
        val keepAlive: Boolean,
        val sessionId: String? = null,
    )

    private val closed = AtomicBoolean(false)
    private var started = false
    private val serverSocket: ServerSocket = serverSocketFactory?.invoke()
        ?: ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
    private val activeClientSockets = ConcurrentHashMap.newKeySet<Socket>()
    private val idleKeepAliveSockets = ConcurrentHashMap<Socket, String>()

    private val acceptExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dialbird-mpv-proxy-accept").apply { isDaemon = true }
    }

    // Bounded single-thread graceful teardown helper for 503-rejected sockets so the accept thread
    // never blocks on client reads while still allowing legitimate HTTP clients (e.g. OkHttp on Windows)
    // to read the flushed 503 response + FIN without Winsock sending a TCP RST for unread request bytes.
    private val rejectCloserExecutor: ThreadPoolExecutor = ThreadPoolExecutor(
        0,
        1,
        5L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(MAX_PENDING_REJECT_CLOSES),
        { r -> Thread(r, "dialbird-mpv-proxy-reject-close").apply { isDaemon = true } },
        RejectedExecutionHandler { task, _ ->
            (task as? RejectCloseTask)?.socket?.let(::untrackAndCloseSocket)
        },
    )

    private inner class RejectCloseTask(val socket: Socket) : Runnable {
        override fun run() {
            try {
                if (!closed.get() && !socket.isClosed) {
                    runCatching {
                        socket.soTimeout = SATURATED_DRAIN_TIMEOUT_MS
                        val inp = socket.getInputStream()
                        val buf = ByteArray(1024)
                        var drained = 0
                        while (!closed.get() && drained < MAX_SATURATED_DRAIN_BYTES) {
                            val n = inp.read(buf)
                            if (n <= 0) break
                            drained += n
                        }
                    }
                }
            } finally {
                untrackAndCloseSocket(socket)
            }
        }
    }

    // Direct hand-off (SynchronousQueue): every accepted connection gets its own worker immediately,
    // up to workerThreadLimit, preventing long-lived progressive streams from starving new opens and
    // HLS/DASH segment fetches.
    private val workerExecutor: ThreadPoolExecutor = ThreadPoolExecutor(
        minOf(CORE_WORKER_THREADS, workerThreadLimit.coerceAtLeast(1)),
        workerThreadLimit.coerceAtLeast(1),
        30L,
        TimeUnit.SECONDS,
        SynchronousQueue(),
        { r -> Thread(r, "dialbird-mpv-proxy-worker").apply { isDaemon = true } },
        RejectedExecutionHandler { task, executor ->
            val sock = (task as? ClientTask)?.socket ?: return@RejectedExecutionHandler
            if (closed.get() || executor.isShutdown) {
                untrackAndCloseSocket(sock)
            } else {
                rejectSaturatedClient(sock)
            }
        },
    ).apply { allowCoreThreadTimeOut(true) }

    private inner class ClientTask(val socket: Socket) : Runnable {
        override fun run() = handleClient(socket)
    }

    val boundPort: Int get() = serverSocket.localPort
    val activeWorkerCount: Int get() = workerExecutor.activeCount
    val maxWorkerThreads: Int get() = workerExecutor.maximumPoolSize
    val activeClientSocketCount: Int get() = activeClientSockets.size
    val isClosed: Boolean get() = closed.get()

    @Synchronized
    fun start() {
        if (closed.get() || started) return
        acceptExecutor.execute { acceptLoop() }
        started = true
    }

    /** Closes idle keep-alive sockets whose last request served [sessionId] so their workers exit promptly. */
    fun closeIdleSocketsForSession(sessionId: String) {
        val iterator = idleKeepAliveSockets.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.value == sessionId) {
                val sock = entry.key
                if (idleKeepAliveSockets.remove(sock, sessionId)) {
                    runCatching { sock.close() }
                }
            }
        }
    }

    private fun acceptLoop() {
        var consecutiveErrors = 0
        while (!closed.get() && !serverSocket.isClosed) {
            val client = try {
                val accepted = serverSocket.accept()
                consecutiveErrors = 0
                accepted
            } catch (e: IOException) {
                if (closed.get() || serverSocket.isClosed) break
                consecutiveErrors++
                val backoffMs = minOf(MAX_ACCEPT_BACKOFF_MS, BASE_ACCEPT_BACKOFF_MS * consecutiveErrors)
                log.log(
                    Level.WARNING,
                    "Playback proxy accept() transient I/O error (retry in ${backoffMs}ms): ${e.message}",
                )
                try {
                    Thread.sleep(backoffMs)
                } catch (_: InterruptedException) {
                    if (closed.get() || serverSocket.isClosed) break
                }
                continue
            } catch (t: Throwable) {
                if (closed.get() || serverSocket.isClosed) break
                consecutiveErrors++
                val backoffMs = minOf(MAX_ACCEPT_BACKOFF_MS, BASE_ACCEPT_BACKOFF_MS * consecutiveErrors)
                log.log(
                    Level.WARNING,
                    "Playback proxy accept() unexpected error (retry in ${backoffMs}ms): ${t.javaClass.simpleName}",
                )
                runCatching { Thread.sleep(backoffMs) }
                continue
            }

            activeClientSockets.add(client)
            if (closed.get()) {
                untrackAndCloseSocket(client)
                break
            }
            try {
                workerExecutor.execute(ClientTask(client))
            } catch (_: Throwable) {
                untrackAndCloseSocket(client)
            }
        }
    }

    /**
     * Immediately rejects a connection when all worker threads are busy without blocking on client
     * request reads on the accept thread (preventing Slowloris stalls). Performs a non-blocking peek
     * of already-buffered bytes, flushes `503 Service Unavailable` + half-close FIN, and hands final
     * socket close to the bounded [rejectCloserExecutor] so TCP clients cleanly receive the 503.
     */
    private fun rejectSaturatedClient(sock: Socket) {
        var handoffScheduled = false
        try {
            runCatching {
                sock.soTimeout = SATURATED_WRITE_TIMEOUT_MS
                sock.tcpNoDelay = true
                // Non-blocking drain of any request bytes already buffered in the kernel before writing 503.
                runCatching {
                    val inp = sock.getInputStream()
                    val buf = ByteArray(1024)
                    var drained = 0
                    while (drained < MAX_SATURATED_DRAIN_BYTES) {
                        val avail = inp.available()
                        if (avail <= 0) break
                        val toRead = minOf(buf.size, avail, MAX_SATURATED_DRAIN_BYTES - drained)
                        val n = inp.read(buf, 0, toRead)
                        if (n <= 0) break
                        drained += n
                    }
                }
                val out = sock.getOutputStream()
                out.write(SATURATED_503_RESPONSE)
                out.flush()
                runCatching { sock.shutdownOutput() }
            }
            if (!closed.get() && !rejectCloserExecutor.isShutdown) {
                runCatching {
                    rejectCloserExecutor.execute(RejectCloseTask(sock))
                    handoffScheduled = true
                }
            }
        } finally {
            if (!handoffScheduled) {
                untrackAndCloseSocket(sock)
            }
        }
    }

    private fun untrackAndCloseSocket(sock: Socket) {
        idleKeepAliveSockets.remove(sock)
        activeClientSockets.remove(sock)
        runCatching { sock.close() }
    }

    private fun handleClient(client: Socket) {
        try {
            client.tcpNoDelay = true
            val input = BufferedInputStream(client.inputStream, 8192)
            val output = client.getOutputStream()
            var requestsServed = 0
            var lastSessionId: String? = null

            while (!closed.get() && !client.isClosed && requestsServed < MAX_REQUESTS_PER_CONNECTION) {
                val isKeepAliveFollowUp = requestsServed > 0
                client.soTimeout = if (isKeepAliveFollowUp) keepAliveIdleTimeoutMs else ACTIVE_SOCKET_TIMEOUT_MS
                if (isKeepAliveFollowUp && lastSessionId != null) {
                    idleKeepAliveSockets[client] = lastSessionId
                }

                val parsed = try {
                    readHttpRequestHead(
                        input = input,
                        socket = client,
                        isFollowUp = isKeepAliveFollowUp,
                    )
                } catch (_: SocketTimeoutException) {
                    // Normal idle timeout on a keep-alive connection (or silent client on first request).
                    return
                } finally {
                    idleKeepAliveSockets.remove(client)
                }

                if (parsed == null) {
                    // Clean EOF before next request.
                    return
                }
                if (parsed is HeadReadResult.TooLarge) {
                    writePlainError(output, 431, "Request Header Fields Too Large", keepAlive = false)
                    return
                }
                if (parsed is HeadReadResult.Malformed) {
                    writePlainError(output, 400, "Bad Request", keepAlive = false)
                    return
                }

                val request = (parsed as HeadReadResult.Ok).request
                client.soTimeout = ACTIVE_SOCKET_TIMEOUT_MS
                val canReuseAfterThis = request.clientAllowsKeepAlive &&
                    (requestsServed + 1) < MAX_REQUESTS_PER_CONNECTION &&
                    !closed.get()
                val effectiveRequest = if (canReuseAfterThis == request.clientAllowsKeepAlive) {
                    request
                } else {
                    request.copy(clientAllowsKeepAlive = false)
                }

                val outcome = requestHandler(effectiveRequest, output)
                requestsServed++
                if (outcome.sessionId != null) {
                    lastSessionId = outcome.sessionId
                }
                if (!outcome.keepAlive || !canReuseAfterThis || closed.get()) {
                    return
                }
            }
        } catch (_: IOException) {
            // Client aborted HTTP connection mid-transfer (e.g. seek/close) or server closed socket.
        } finally {
            untrackAndCloseSocket(client)
        }
    }

    private sealed interface HeadReadResult {
        data class Ok(val request: ParsedHttpRequest) : HeadReadResult
        data object TooLarge : HeadReadResult
        data object Malformed : HeadReadResult
    }

    private fun readHttpRequestHead(
        input: BufferedInputStream,
        socket: Socket,
        isFollowUp: Boolean,
    ): HeadReadResult? {
        val headerLines = ArrayList<String>()
        val lineBuf = StringBuilder()
        var totalBytes = 0
        var leadingEmptyLines = 0
        var terminated = false
        while (totalBytes < MAX_HEADER_BYTES) {
            val b = input.read()
            if (b < 0) {
                return if (totalBytes == 0) null else HeadReadResult.Malformed
            }
            if (totalBytes == 0 && isFollowUp) {
                idleKeepAliveSockets.remove(socket)
                socket.soTimeout = ACTIVE_SOCKET_TIMEOUT_MS
            }
            totalBytes++
            val ch = b.toChar()
            if (ch == '\n') {
                val line = lineBuf.toString().trimEnd('\r')
                lineBuf.clear()
                if (line.isEmpty()) {
                    if (headerLines.isEmpty()) {
                        // RFC 9112 §2.2: tolerate at most a small bounded count of leading empty lines.
                        if (++leadingEmptyLines > MAX_LEADING_EMPTY_LINES) {
                            return HeadReadResult.Malformed
                        }
                        continue
                    }
                    terminated = true
                    break
                }
                headerLines.add(line)
            } else {
                lineBuf.append(ch)
            }
        }
        if (!terminated || headerLines.isEmpty()) {
            return HeadReadResult.TooLarge
        }
        val reqParts = headerLines.first().split(' ')
        if (reqParts.size < 2) {
            return HeadReadResult.Malformed
        }
        val method = reqParts[0].uppercase(Locale.ROOT)
        val target = reqParts[1]
        val httpVersion = reqParts.getOrNull(2)?.uppercase(Locale.ROOT).orEmpty()
        val isHttp11OrHigher = httpVersion == "HTTP/1.1" ||
            (httpVersion.startsWith("HTTP/1.") && (httpVersion.substringAfter("HTTP/1.").toIntOrNull() ?: 0) >= 1)

        var sawClose = false
        var sawKeepAlive = false
        var hasUnexpectedBodyFraming = false
        for (i in 1 until headerLines.size) {
            val line = headerLines[i]
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val name = line.substring(0, colon).trim()
            val value = line.substring(colon + 1).trim()
            if (name.equals("Connection", ignoreCase = true)) {
                for (tok in value.split(',')) {
                    val clean = tok.trim().lowercase(Locale.ROOT)
                    if (clean == "close") sawClose = true
                    if (clean == "keep-alive") sawKeepAlive = true
                }
            } else if (name.equals("Transfer-Encoding", ignoreCase = true)) {
                hasUnexpectedBodyFraming = true
            } else if (name.equals("Content-Length", ignoreCase = true)) {
                val len = value.toLongOrNull()
                if (len == null || len != 0L) {
                    hasUnexpectedBodyFraming = true
                }
            }
        }
        val clientAllowsKeepAlive = !hasUnexpectedBodyFraming && !sawClose &&
            (isHttp11OrHigher || sawKeepAlive)

        return HeadReadResult.Ok(
            ParsedHttpRequest(
                method = method,
                target = target,
                httpVersion = httpVersion,
                headerLines = headerLines,
                isHttp11OrHigher = isHttp11OrHigher,
                clientAllowsKeepAlive = clientAllowsKeepAlive,
            ),
        )
    }

    @Synchronized
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { serverSocket.close() }
        idleKeepAliveSockets.clear()
        // Iterate the concurrent set directly. A worker can remove the last client between
        // toList() checking size == 1 and calling next(). Late accepts close themselves.
        for (socket in activeClientSockets) untrackAndCloseSocket(socket)
        acceptExecutor.shutdownNow()
        workerExecutor.shutdownNow()
        rejectCloserExecutor.shutdownNow()
    }

    companion object {
        internal const val CORE_WORKER_THREADS = 4
        internal const val MAX_WORKER_THREADS = 64
        internal const val MAX_HEADER_BYTES = 32 * 1024
        private const val MAX_LEADING_EMPTY_LINES = 2
        internal const val ACTIVE_SOCKET_TIMEOUT_MS = 30_000
        internal const val DEFAULT_KEEP_ALIVE_IDLE_TIMEOUT_MS = 2_000
        internal const val MAX_REQUESTS_PER_CONNECTION = 256
        private const val SATURATED_WRITE_TIMEOUT_MS = 250
        private const val SATURATED_DRAIN_TIMEOUT_MS = 250
        private const val MAX_SATURATED_DRAIN_BYTES = 8 * 1024
        private const val MAX_PENDING_REJECT_CLOSES = 64
        private const val BASE_ACCEPT_BACKOFF_MS = 50L
        private const val MAX_ACCEPT_BACKOFF_MS = 200L
        private val log: Logger = Logger.getLogger("com.dialbird.app.proxy")

        private val SATURATED_503_RESPONSE: ByteArray = (
            "HTTP/1.1 503 Service Unavailable\r\n" +
                "Content-Type: text/plain; charset=utf-8\r\n" +
                "Content-Length: 0\r\n" +
                "Retry-After: 1\r\n" +
                "Connection: close\r\n\r\n"
            ).toByteArray(StandardCharsets.ISO_8859_1)

        private val FINAL_CHUNK_BYTES = "0\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1)

        internal fun writeHttpHeaders(
            output: OutputStream,
            code: Int,
            reason: String,
            contentType: String,
            contentLength: Long,
            extraHeaders: String,
            keepAlive: Boolean = false,
            chunked: Boolean = false,
            keepAliveTimeoutSeconds: Int = (DEFAULT_KEEP_ALIVE_IDLE_TIMEOUT_MS / 1000).coerceAtLeast(1),
        ) {
            val cleanReason = stripPlaybackHeaderControls(reason).ifBlank { "OK" }
            val cleanCt = stripPlaybackHeaderControls(contentType).ifBlank { "application/octet-stream" }
            val framingLine = when {
                chunked -> "Transfer-Encoding: chunked\r\n"
                contentLength >= 0L -> "Content-Length: $contentLength\r\n"
                else -> ""
            }
            val connectionLines = if (keepAlive) {
                "Connection: keep-alive\r\nKeep-Alive: timeout=$keepAliveTimeoutSeconds, max=$MAX_REQUESTS_PER_CONNECTION\r\n"
            } else {
                "Connection: close\r\n"
            }
            val hdr = "HTTP/1.1 $code $cleanReason\r\n" +
                "Content-Type: $cleanCt\r\n" +
                framingLine +
                extraHeaders +
                connectionLines +
                "\r\n"
            output.write(hdr.toByteArray(StandardCharsets.ISO_8859_1))
        }

        internal const val CHUNK_HEADROOM = 10

        internal fun writeChunk(output: OutputStream, buf: ByteArray, offset: Int, length: Int) {
            if (length <= 0) return
            // The caller leaves room around the payload for framing. Only the
            // digits and CRLF change between reads, even for long-running streams.
            require(offset >= CHUNK_HEADROOM && length <= buf.size - offset - 2)
            var pos = offset
            buf[--pos] = '\n'.code.toByte()
            buf[--pos] = '\r'.code.toByte()
            var value = length
            while (value > 0) {
                buf[--pos] = "0123456789abcdef"[value and 15].code.toByte()
                value = value ushr 4
            }
            buf[offset + length] = '\r'.code.toByte()
            buf[offset + length + 1] = '\n'.code.toByte()
            output.write(buf, pos, offset - pos + length + 2)
        }

        internal fun writeFinalChunk(output: OutputStream) {
            output.write(FINAL_CHUNK_BYTES)
        }

        internal fun writePlainError(
            output: OutputStream,
            code: Int,
            text: String,
            keepAlive: Boolean = false,
            headOnly: Boolean = false,
        ) {
            val bytes = text.toByteArray(StandardCharsets.UTF_8)
            writeHttpHeaders(
                output = output,
                code = code,
                reason = text,
                contentType = "text/plain; charset=utf-8",
                contentLength = bytes.size.toLong(),
                extraHeaders = "",
                keepAlive = keepAlive,
                chunked = false,
            )
            if (!headOnly) output.write(bytes)
            output.flush()
        }
    }
}
