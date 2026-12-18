package com.dialbird.app.windows.desktop.player

import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Behavioral regression tests for bounded unread 302 redirect body draining (`B3`) in
 * [OriginBoundPlaybackProxy]: keeps HTTP/1.1 keep-alive sockets warm on small redirect bodies
 * while refusing to block or buffer oversized / slow / tarpit bodies.
 */
class OriginBoundPlaybackProxyRedirectDrainTest {

    private val localClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()

    @After
    fun tearDown() {
        localClient.dispatcher.executorService.shutdown()
        localClient.connectionPool.evictAll()
    }

    private fun buildRedirectResponse(
        method: String = "GET",
        code: Int = 302,
        declaredLength: Long,
        source: Source,
    ): Response {
        val req = Request.Builder()
            .url("https://example.invalid/live/channel1")
            .method(method, null)
            .build()
        val buffered: BufferedSource = source.buffer()
        val body = object : ResponseBody() {
            override fun contentType(): MediaType? = null
            override fun contentLength(): Long = declaredLength
            override fun source(): BufferedSource = buffered
        }
        return Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("Found")
            .header("Location", "https://cdn.example.invalid/live/channel1.ts")
            .body(body)
            .build()
    }

    private fun countingSource(
        totalBytes: Long,
        bytesReadOut: AtomicLong,
        timeout: Timeout = Timeout(),
        throwAfterBytes: Long? = null,
    ): Source = object : Source {
        private var remaining = totalBytes

        override fun read(sink: Buffer, byteCount: Long): Long {
            val failAt = throwAfterBytes
            if (failAt != null && bytesReadOut.get() >= failAt) {
                throw IOException("Simulated upstream read failure")
            }
            if (remaining <= 0L) return -1L
            val toWrite = minOf(byteCount, remaining, 1024L)
            sink.write(ByteArray(toWrite.toInt()) { 'a'.code.toByte() })
            remaining -= toWrite
            bytesReadOut.addAndGet(toWrite)
            return toWrite
        }

        override fun timeout(): Timeout = timeout

        override fun close() = Unit
    }

    @Test
    fun drainsSmallAndExactLimitRedirectBodiesToEof() {
        val emptyRead = AtomicLong()
        buildRedirectResponse(
            declaredLength = 0L,
            source = countingSource(0L, emptyRead),
        ).use { resp ->
            assertTrue(OriginBoundPlaybackProxy.drainBoundedRedirectBody(resp))
            assertEquals(0L, emptyRead.get())
        }

        val smallRead = AtomicLong()
        buildRedirectResponse(
            declaredLength = 180L,
            source = countingSource(180L, smallRead),
        ).use { resp ->
            assertTrue(OriginBoundPlaybackProxy.drainBoundedRedirectBody(resp))
            assertEquals(180L, smallRead.get())
        }

        val exactRead = AtomicLong()
        val exactLimit = OriginBoundPlaybackProxy.MAX_REDIRECT_DRAIN_BYTES.toLong()
        buildRedirectResponse(
            declaredLength = -1L,
            source = countingSource(exactLimit, exactRead),
        ).use { resp ->
            assertTrue(OriginBoundPlaybackProxy.drainBoundedRedirectBody(resp))
            assertEquals(exactLimit, exactRead.get())
        }
    }

    @Test
    fun stopsCleanlyOnOversizedDeclaredAndStreamingRedirectBodies() {
        val declaredOversized = OriginBoundPlaybackProxy.MAX_REDIRECT_DRAIN_BYTES.toLong() + 1L
        val declaredRead = AtomicLong()
        buildRedirectResponse(
            declaredLength = declaredOversized,
            source = countingSource(declaredOversized, declaredRead),
        ).use { resp ->
            assertFalse(OriginBoundPlaybackProxy.drainBoundedRedirectBody(resp))
            assertEquals("Declared oversized body must fail fast without reading", 0L, declaredRead.get())
        }

        val streamedRead = AtomicLong()
        buildRedirectResponse(
            declaredLength = -1L,
            source = countingSource(16L * 1024L, streamedRead),
        ).use { resp ->
            assertFalse(OriginBoundPlaybackProxy.drainBoundedRedirectBody(resp))
            assertTrue(
                "Must stop once body exceeds MAX_REDIRECT_DRAIN_BYTES (read=${streamedRead.get()})",
                streamedRead.get() in declaredOversized..declaredOversized + 2048L,
            )
            assertTrue("Must not drain the full 16 KiB body", streamedRead.get() < 16L * 1024L)
        }
    }

    @Test
    fun headRedirectSkipsDrainEvenWhenContentLengthExceedsLimit() {
        val bytesRead = AtomicLong()
        buildRedirectResponse(
            method = "HEAD",
            declaredLength = 64L * 1024L,
            source = countingSource(64L * 1024L, bytesRead),
        ).use { resp ->
            assertTrue(OriginBoundPlaybackProxy.drainBoundedRedirectBody(resp))
            assertEquals(0L, bytesRead.get())
        }
    }

    @Test
    fun deadlineExpiryAndIoErrorReturnFalseAndRestoreTimeout() {
        val timeoutNoDeadline = Timeout().timeout(30L, TimeUnit.SECONDS)
        val clockCalls = AtomicInteger(0)
        val deadlineRead = AtomicLong()
        buildRedirectResponse(
            declaredLength = -1L,
            source = countingSource(2048L, deadlineRead, timeout = timeoutNoDeadline),
        ).use { resp ->
            val ok = OriginBoundPlaybackProxy.drainBoundedRedirectBody(
                resp = resp,
                timeoutMs = 100L,
                nanoTime = {
                    if (clockCalls.getAndIncrement() == 0) 0L else TimeUnit.MILLISECONDS.toNanos(150L)
                },
            )
            assertFalse(ok)
            assertEquals(0L, deadlineRead.get())
            assertFalse("Must restore cleared deadline state", timeoutNoDeadline.hasDeadline())
            assertEquals(TimeUnit.SECONDS.toNanos(30L), timeoutNoDeadline.timeoutNanos())
        }

        val existingDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10L)
        val timeoutWithDeadline = Timeout()
            .timeout(30L, TimeUnit.SECONDS)
            .deadlineNanoTime(existingDeadline)
        val failingRead = AtomicLong()
        buildRedirectResponse(
            declaredLength = 2048L,
            source = countingSource(2048L, failingRead, timeout = timeoutWithDeadline, throwAfterBytes = 0L),
        ).use { resp ->
            assertFalse(OriginBoundPlaybackProxy.drainBoundedRedirectBody(resp))
            assertTrue("Must preserve pre-existing deadline", timeoutWithDeadline.hasDeadline())
            assertEquals(existingDeadline, timeoutWithDeadline.deadlineNanoTime())
            assertEquals(TimeUnit.SECONDS.toNanos(30L), timeoutWithDeadline.timeoutNanos())
        }
    }

    private class KeepAliveRedirectServer(
        private val onRequest: (path: String, socket: Socket) -> Boolean,
    ) : AutoCloseable {
        val server = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = server.localPort
        val acceptedConnections = AtomicInteger(0)
        private val running = AtomicBoolean(true)
        private val pool = Executors.newCachedThreadPool { r ->
            Thread(r, "proxy-redirect-drain-test").apply { isDaemon = true }
        }

        init {
            pool.execute {
                while (running.get() && !server.isClosed) {
                    val sock = runCatching { server.accept() }.getOrNull() ?: break
                    acceptedConnections.incrementAndGet()
                    pool.execute {
                        try {
                            sock.soTimeout = 10_000
                            val inp = sock.getInputStream()
                            while (running.get() && !sock.isClosed) {
                                val reqLine = readAsciiLine(inp) ?: break
                                if (reqLine.isEmpty()) break
                                var connectionClose = false
                                while (true) {
                                    val header = readAsciiLine(inp) ?: break
                                    if (header.isEmpty()) break
                                    if (header.startsWith("Connection:", ignoreCase = true) &&
                                        header.contains("close", ignoreCase = true)
                                    ) {
                                        connectionClose = true
                                    }
                                }
                                val path = reqLine.split(' ').getOrNull(1).orEmpty()
                                val keepOpen = onRequest(path, sock)
                                if (!keepOpen || connectionClose) break
                            }
                        } catch (_: IOException) {
                        } finally {
                            runCatching { sock.close() }
                        }
                    }
                }
            }
        }

        private fun readAsciiLine(inp: java.io.InputStream): String? {
            val sb = StringBuilder()
            while (true) {
                val b = inp.read()
                if (b < 0) return if (sb.isEmpty()) null else sb.toString()
                if (b == '\n'.code) return sb.toString()
                if (b != '\r'.code) sb.append(b.toChar())
            }
        }

        override fun close() {
            running.set(false)
            runCatching { server.close() }
            pool.shutdownNow()
        }
    }

    @Test
    fun realHttp11RedirectWithSmallBodyReusesKeepAliveSocket() {
        val smallBody = "redirecting".repeat(12).toByteArray(StandardCharsets.UTF_8)
        KeepAliveRedirectServer { path, sock ->
            val out = sock.getOutputStream()
            when (path) {
                "/start" -> {
                    val head = "HTTP/1.1 302 Found\r\n" +
                        "Location: http://127.0.0.1:${sock.localPort}/final\r\n" +
                        "Content-Type: text/plain\r\n" +
                        "Content-Length: ${smallBody.size}\r\n" +
                        "Connection: keep-alive\r\n\r\n"
                    out.write(head.toByteArray(StandardCharsets.ISO_8859_1))
                    out.write(smallBody)
                    out.flush()
                    true
                }
                "/final" -> {
                    val ok = "FINAL_OK".toByteArray(StandardCharsets.UTF_8)
                    val head = "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: text/plain\r\n" +
                        "Content-Length: ${ok.size}\r\n" +
                        "Connection: keep-alive\r\n\r\n"
                    out.write(head.toByteArray(StandardCharsets.ISO_8859_1))
                    out.write(ok)
                    out.flush()
                    true
                }
                else -> false
            }
        }.use { upstream ->
            OriginBoundPlaybackProxy().use { proxy ->
                val route = proxy.registerSession(
                    targetUrl = "http://127.0.0.1:${upstream.port}/start",
                    userAgent = "DialbirdTest/3.5.9",
                    headers = emptyMap(),
                    allowPrivateLan = true,
                )
                localClient.newCall(Request.Builder().url(route).build()).execute().use { resp ->
                    assertEquals(200, resp.code)
                    assertEquals("FINAL_OK", resp.body!!.string())
                }
                assertEquals(
                    "Small 302 body must be drained so HTTP/1.1 keep-alive socket is reused for the redirect hop",
                    1,
                    upstream.acceptedConnections.get(),
                )
            }
        }
    }

    @Test
    fun realHttp11OversizedAndTarpitRedirectBodiesDoNotStallFollow() {
        val releaseStalls = CountDownLatch(1)
        try {
            KeepAliveRedirectServer { path, sock ->
                val out = sock.getOutputStream()
                when (path) {
                    "/oversized" -> {
                        val head = "HTTP/1.1 302 Found\r\n" +
                            "Location: http://127.0.0.1:${sock.localPort}/final\r\n" +
                            "Content-Type: text/plain\r\n" +
                            "Content-Length: 16384\r\n" +
                            "Connection: keep-alive\r\n\r\n"
                        out.write(head.toByteArray(StandardCharsets.ISO_8859_1))
                        out.write(ByteArray(64) { 'x'.code.toByte() })
                        out.flush()
                        releaseStalls.await(10, TimeUnit.SECONDS)
                        false
                    }
                    "/tarpit" -> {
                        val head = "HTTP/1.1 302 Found\r\n" +
                            "Location: http://127.0.0.1:${sock.localPort}/final\r\n" +
                            "Content-Type: text/plain\r\n" +
                            "Content-Length: 200\r\n" +
                            "Connection: keep-alive\r\n\r\n"
                        out.write(head.toByteArray(StandardCharsets.ISO_8859_1))
                        out.write(ByteArray(10) { 'y'.code.toByte() })
                        out.flush()
                        releaseStalls.await(10, TimeUnit.SECONDS)
                        false
                    }
                    "/final" -> {
                        val ok = "FINAL_OK".toByteArray(StandardCharsets.UTF_8)
                        val head = "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: text/plain\r\n" +
                            "Content-Length: ${ok.size}\r\n" +
                            "Connection: close\r\n\r\n"
                        out.write(head.toByteArray(StandardCharsets.ISO_8859_1))
                        out.write(ok)
                        out.flush()
                        false
                    }
                    else -> false
                }
            }.use { upstream ->
                OriginBoundPlaybackProxy().use { proxy ->
                    val oversizedRoute = proxy.registerSession(
                        targetUrl = "http://127.0.0.1:${upstream.port}/oversized",
                        userAgent = "DialbirdTest/3.5.9",
                        headers = emptyMap(),
                        allowPrivateLan = true,
                    )
                    val t0 = System.nanoTime()
                    localClient.newCall(Request.Builder().url(oversizedRoute).build()).execute().use { resp ->
                        assertEquals(200, resp.code)
                        assertEquals("FINAL_OK", resp.body!!.string())
                    }
                    val oversizedElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
                    assertTrue("Oversized 302 body stalled follow (${oversizedElapsedMs}ms)", oversizedElapsedMs < 2_000L)

                    val tarpitRoute = proxy.registerSession(
                        targetUrl = "http://127.0.0.1:${upstream.port}/tarpit",
                        userAgent = "DialbirdTest/3.5.9",
                        headers = emptyMap(),
                        allowPrivateLan = true,
                    )
                    val t1 = System.nanoTime()
                    localClient.newCall(Request.Builder().url(tarpitRoute).build()).execute().use { resp ->
                        assertEquals(200, resp.code)
                        assertEquals("FINAL_OK", resp.body!!.string())
                    }
                    val tarpitElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t1)
                    assertTrue("Tarpit 302 body stalled follow (${tarpitElapsedMs}ms)", tarpitElapsedMs < 2_000L)
                }
            }
        } finally {
            releaseStalls.countDown()
        }
    }
}
