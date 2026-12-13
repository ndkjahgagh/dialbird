package com.dialbird.app.windows.desktop.player

import com.dialbird.app.data.ingest.CredentialTransportException
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.player.PlaybackErrorCode
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * v3.4.3 regressions for the Desktop offscreen video surfaces and the libmpv origin-bound proxy:
 * D-29 (anamorphic display size), D-53 (worker starvation / upstream cancel), D-54 (proxy-made vs upstream
 * errors, Retry-After) and D-56 (HLS sniffing, #EXTINF consistency).
 */
class V343DesktopProxySurfacesTest {
    private class Upstream(
        val handler: (path: String, socket: Socket) -> Unit,
    ) : AutoCloseable {
        val server = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = server.localPort
        private val running = AtomicBoolean(true)
        private val pool = Executors.newCachedThreadPool { r -> Thread(r, "v343-upstream").apply { isDaemon = true } }
        val openSockets = CopyOnWriteArrayList<Socket>()

        init {
            pool.execute {
                while (running.get() && !server.isClosed) {
                    val sock = runCatching { server.accept() }.getOrNull() ?: break
                    openSockets.add(sock)
                    pool.execute {
                        try {
                            sock.soTimeout = 15_000
                            val reader = sock.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                            val reqLine = reader.readLine() ?: return@execute
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                            handler(reqLine.split(' ').getOrNull(1).orEmpty(), sock)
                        } catch (_: IOException) {
                        } finally {
                            runCatching { sock.close() }
                            openSockets.remove(sock)
                        }
                    }
                }
            }
        }

        override fun close() {
            running.set(false)
            runCatching { server.close() }
            openSockets.forEach { runCatching { it.close() } }
            pool.shutdownNow()
        }
    }

    private fun respond(sock: Socket, code: Int, headers: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $code X\r\nContent-Length: ${bytes.size}\r\n${headers}Connection: close\r\n\r\n"
        sock.getOutputStream().apply {
            write(head.toByteArray(Charsets.ISO_8859_1))
            write(bytes)
            flush()
        }
    }

    private lateinit var proxy: OriginBoundPlaybackProxy
    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()

    @Before
    fun setUp() {
        proxy = OriginBoundPlaybackProxy()
    }

    @After
    fun tearDown() {
        proxy.close()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    private fun register(url: String): String = proxy.registerSession(
        targetUrl = url,
        userAgent = "DialbirdTest/3.4.3",
        headers = emptyMap(),
        allowPrivateLan = true,
    )

    // ---------------------------------------------------------------- D-29

    @Test
    fun anamorphicStorageSizeIsStretchedToTheDisplayAspect() {
        // 720x576 DVB SD flagged 16:9 -> 1024x576 square-pixel frame.
        assertEquals(1024 to 576, LibMpvPlaybackEngine.computeDisplayVideoSize(720, 576, 16f / 9f))
        // 1440x1080 HDV flagged 16:9 -> 1920x1080.
        assertEquals(1920 to 1080, LibMpvPlaybackEngine.computeDisplayVideoSize(1440, 1080, 16f / 9f))
        // 720x576 flagged 4:3 -> 768x576; a DAR narrower than storage keeps the width and grows the height.
        assertEquals(768 to 576, LibMpvPlaybackEngine.computeDisplayVideoSize(720, 576, 4f / 3f))
        assertEquals(1920 to 1440, LibMpvPlaybackEngine.computeDisplayVideoSize(1920, 1080, 4f / 3f))
        // Square-pixel content is untouched; mpv's dwidth/dheight win when known.
        assertEquals(1920 to 1080, LibMpvPlaybackEngine.computeDisplayVideoSize(1920, 1080, 16f / 9f))
        assertEquals(1024 to 576, LibMpvPlaybackEngine.computeDisplayVideoSize(720, 576, 1.25f, dwidth = 1024, dheight = 576))
        // Missing/garbage aspect falls back to the storage size.
        assertEquals(720 to 576, LibMpvPlaybackEngine.computeDisplayVideoSize(720, 576, null))
        assertEquals(720 to 576, LibMpvPlaybackEngine.computeDisplayVideoSize(720, 576, Float.NaN))
    }

    @Test
    fun offscreenRenderTargetKeepsTheDisplayAspectInPreviewAndMultiView() {
        val (dw, dh) = LibMpvPlaybackEngine.computeDisplayVideoSize(720, 576, 16f / 9f)
        for (isMultiView in listOf(false, true)) {
            for ((vw, vh) in listOf(1280 to 720, 480 to 270, 640 to 640, 3840 to 2160)) {
                val (tw, th) = LibMpvPlaybackEngine.computeRenderTargetSize(vw, vh, dw, dh, isMultiView)
                val ratio = tw.toFloat() / th.toFloat()
                assertTrue(
                    "render target ${tw}x$th (viewport ${vw}x$vh, mv=$isMultiView) must be ~16:9, was $ratio",
                    abs(ratio - 16f / 9f) < 0.03f,
                )
                assertTrue(tw <= maxOf(vw, 160) && th <= maxOf(vh, 90))
            }
        }
        // Before the fix the FBO used the 5:4 storage ratio.
        val (sw, sh) = LibMpvPlaybackEngine.computeRenderTargetSize(1280, 720, 720, 576, isMultiView = false)
        assertTrue(abs(sw.toFloat() / sh - 1.25f) < 0.02f)
    }

    // ---------------------------------------------------------------- D-53

    @Test
    fun stalledProgressiveStreamsDoNotStarveNewRequestsAndAreCancelledOnUnregister() {
        val stallRelease = CountDownLatch(1)
        val stalledStarted = AtomicInteger(0)
        Upstream { path, sock ->
            if (path.startsWith("/stall")) {
                val out = sock.getOutputStream()
                out.write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nConnection: close\r\n\r\n".toByteArray())
                out.write(ByteArray(8 * 1024) { 0x47 })
                out.flush()
                stalledStarted.incrementAndGet()
                stallRelease.await(20, TimeUnit.SECONDS)
            } else {
                respond(sock, 200, "Content-Type: video/mp2t\r\n", "FAST")
            }
        }.use { upstream ->
            try {
                assertTrue(proxy.maxWorkerThreads >= 32)
                val stallUrl = register("http://127.0.0.1:${upstream.port}/stall")
                val stalledCount = 20 // more than the old 16 core workers
                val readers = Executors.newFixedThreadPool(stalledCount)
                val sockets = CopyOnWriteArrayList<Socket>()
                repeat(stalledCount) {
                    readers.execute {
                        runCatching {
                            val u = stallUrl.toParsedHttpUrlOrNull()!!
                            val s = Socket("127.0.0.1", u.port)
                            sockets.add(s)
                            val path = stallUrl.substringAfter("127.0.0.1:${u.port}")
                            s.getOutputStream().write("GET $path HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray())
                            s.getOutputStream().flush()
                            s.getInputStream().read(ByteArray(1024))
                        }
                    }
                }
                val deadline = System.currentTimeMillis() + 10_000
                while (stalledStarted.get() < stalledCount && System.currentTimeMillis() < deadline) Thread.sleep(25)
                assertEquals(stalledCount, stalledStarted.get())
                assertEquals(stalledCount, proxy.activeCallCount(stallUrl))

                // A new open must be served immediately instead of queueing behind the stalled workers.
                val fastUrl = register("http://127.0.0.1:${upstream.port}/fast")
                val t0 = System.nanoTime()
                client.newCall(Request.Builder().url(fastUrl).build()).execute().use { resp ->
                    assertEquals(200, resp.code)
                    assertEquals("FAST", resp.body!!.string())
                }
                assertTrue("fast request took too long", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0) < 3_000)

                // Closing the session cancels its in-flight upstream calls and frees the workers.
                proxy.unregisterSession(stallUrl)
                assertEquals(0, proxy.activeCallCount(stallUrl))
                val freeDeadline = System.currentTimeMillis() + 5_000
                while (proxy.activeWorkerCount > 0 && System.currentTimeMillis() < freeDeadline) Thread.sleep(25)
                assertEquals("stalled workers must be released after unregister", 0, proxy.activeWorkerCount)
                sockets.forEach { runCatching { it.close() } }
                readers.shutdownNow()
            } finally {
                stallRelease.countDown()
            }
        }
    }

    // ---------------------------------------------------------------- D-54

    @Test
    fun emptySuccessIsVisibleAtHeaderArrivalWithoutConsumingTheBody() {
        Upstream { path, sock ->
            val code = path.substringAfter('/').substringBefore('.').toInt()
            respond(sock, code, "Content-Type: video/mp2t\r\n", "")
        }.use { upstream ->
            val base = "http://127.0.0.1:" + upstream.port
            for (path in listOf("200.ts", "200.m3u8", "403.ts", "429.ts")) {
                val route = register("$base/$path")
                val code = path.substringBefore('.').toInt()
                client.newCall(Request.Builder().url(route).build()).execute().use { reply ->
                    // Like libmpv, decide immediately when Content-Length is zero. Do not await EOF.
                    assertEquals(code, reply.code)
                    assertEquals("0", reply.header("Content-Length"))
                    assertEquals(path, code == 200, proxy.emptyHttpResponse(route))
                    assertEquals(0L, proxy.mediaBytesRead(route))
                    assertEquals(code.takeIf { it >= 400 }, proxy.lastFailureForSession(route)?.httpStatus)
                }
            }
            val probe = register("$base/200.ts")
            client.newCall(Request.Builder().url(probe).head().build()).execute().use {
                assertEquals(200, it.code)
                assertFalse(proxy.emptyHttpResponse(probe))
            }
        }
    }

    @Test
    fun proxyMadeFailuresAreRecordedSeparatelyFromUpstreamErrorsAndRetryAfterIsForwarded() {
        Upstream { path, sock ->
            when {
                path.startsWith("/limited") -> respond(sock, 429, "Retry-After: 120\r\nContent-Type: text/plain\r\n", "slow down")
                path.startsWith("/redirect") ->
                    respond(sock, 302, "Location: http://127.0.0.1:1/elsewhere.ts\r\n", "")
                else -> respond(sock, 200, "Content-Type: video/mp2t\r\n", "OK")
            }
        }.use { upstream ->
            // Upstream 429: real provider status, Retry-After relayed to mpv and recorded for the engine.
            val limited = register("http://127.0.0.1:${upstream.port}/limited")
            client.newCall(Request.Builder().url(limited).build()).execute().use { resp ->
                assertEquals(429, resp.code)
                assertEquals("120", resp.header("Retry-After"))
            }
            val upstreamFailure = proxy.lastFailureForSession(limited)
            assertEquals(OriginBoundPlaybackProxy.SessionFailure(null, 429, "120"), upstreamFailure)
            val rl = attributeProxiedPlaybackError(logHttpCode = 429, proxyFailure = upstreamFailure)
            assertEquals(429, rl.httpStatusCode)
            assertEquals("120", rl.retryAfterHeader)
            assertNull(rl.transportErrorMessage)

            // Redirect to another loopback origin: blocked by the proxy's origin/zone policy, not a provider 403.
            val redirect = register("http://127.0.0.1:${upstream.port}/redirect")
            client.newCall(Request.Builder().url(redirect).build()).execute().use { resp ->
                assertEquals(403, resp.code)
            }
            val blocked = proxy.lastFailureForSession(redirect)
            assertEquals(OriginBoundPlaybackProxy.ProxyFailureKind.BLOCKED_BY_POLICY, blocked?.proxyKind)
            val blockedAttr = attributeProxiedPlaybackError(logHttpCode = 403, proxyFailure = blocked)
            assertEquals(PlaybackErrorCode.TRANSPORT_BLOCKED, blockedAttr.errorCode)
            assertNull(blockedAttr.httpStatusCode)
            assertEquals("", blockedAttr.transportErrorMessage)
            assertTrue(blockedAttr.isBlockedByNetworkPolicy)

            // A later success clears the session's failure record.
            val ok = register("http://127.0.0.1:${upstream.port}/ok")
            client.newCall(Request.Builder().url(ok).build()).execute().use { assertEquals(200, it.code) }
            assertNull(proxy.lastFailureForSession(ok))
        }

        // Connection refused: proxy-made 502 is reported as a network failure (no HTTP status), not SERVER.
        val deadPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val refused = register("http://127.0.0.1:$deadPort/live.ts")
        client.newCall(Request.Builder().url(refused).build()).execute().use { assertEquals(502, it.code) }
        val unreachable = proxy.lastFailureForSession(refused)
        assertEquals(OriginBoundPlaybackProxy.ProxyFailureKind.UPSTREAM_UNREACHABLE, unreachable?.proxyKind)
        val netAttr = attributeProxiedPlaybackError(logHttpCode = 502, proxyFailure = unreachable)
        assertEquals(PlaybackErrorCode.UNAVAILABLE, netAttr.errorCode)
        assertNull(netAttr.httpStatusCode)
        assertNull(netAttr.transportErrorMessage)

        proxy.unregisterSession(refused)
        assertNull(proxy.lastFailureForSession(refused))
    }

    @Test
    fun failureAttributionAndRetryAfterSanitising() {
        // No proxy record: the mpv log status is used as-is.
        assertEquals(404, attributeProxiedPlaybackError(404, null).httpStatusCode)
        // A different status in the log belongs to another response; do not override it.
        val other = OriginBoundPlaybackProxy.SessionFailure(OriginBoundPlaybackProxy.ProxyFailureKind.BLOCKED_BY_POLICY, 403)
        assertEquals(404, attributeProxiedPlaybackError(404, other).httpStatusCode)
        // HTTPS downgrade keeps the existing "ask for an HTTPS URL" transport message (no policy flag).
        val downgrade = attributeProxiedPlaybackError(
            null,
            OriginBoundPlaybackProxy.SessionFailure(OriginBoundPlaybackProxy.ProxyFailureKind.BLOCKED_HTTPS_DOWNGRADE, 403),
        )
        assertEquals(PlaybackErrorCode.TRANSPORT_BLOCKED, downgrade.errorCode)
        assertEquals("", downgrade.transportErrorMessage)
        assertFalse(downgrade.isBlockedByNetworkPolicy)
        // Upstream status without a parseable mpv log line still reaches the store.
        assertEquals(
            503,
            attributeProxiedPlaybackError(null, OriginBoundPlaybackProxy.SessionFailure(null, 503, "30")).httpStatusCode,
        )

        assertEquals(
            OriginBoundPlaybackProxy.ProxyFailureKind.BLOCKED_HTTPS_DOWNGRADE,
            OriginBoundPlaybackProxy.classifyUpstreamCallFailure(IOException("wrap", CredentialTransportException(true))),
        )
        assertEquals(
            OriginBoundPlaybackProxy.ProxyFailureKind.BLOCKED_BY_POLICY,
            OriginBoundPlaybackProxy.classifyUpstreamCallFailure(IOException("Blocked public-origin socket connection to private LAN IP")),
        )
        assertEquals(
            OriginBoundPlaybackProxy.ProxyFailureKind.UPSTREAM_UNREACHABLE,
            OriginBoundPlaybackProxy.classifyUpstreamCallFailure(java.net.ConnectException("Connection refused")),
        )

        assertEquals("120", OriginBoundPlaybackProxy.sanitizeRetryAfter(" 120 "))
        assertEquals("Wed, 21 Oct 2026 07:28:00 GMT", OriginBoundPlaybackProxy.sanitizeRetryAfter("Wed, 21 Oct 2026 07:28:00 GMT"))
        assertNull(OriginBoundPlaybackProxy.sanitizeRetryAfter("120\r\nSet-Cookie: x=y"))
        assertNull(OriginBoundPlaybackProxy.sanitizeRetryAfter("<script>"))
        assertNull(OriginBoundPlaybackProxy.sanitizeRetryAfter("9".repeat(100)))
        assertNull(OriginBoundPlaybackProxy.sanitizeRetryAfter(null))
    }

    // ---------------------------------------------------------------- D-56

    @Test
    fun hlsServedAsTextPlainFromExtensionlessUrlIsSniffedAndRewritten() {
        val segmentHits = AtomicInteger(0)
        Upstream { path, sock ->
            when {
                path.startsWith("/play/5") -> respond(
                    sock,
                    200,
                    "Content-Type: text/plain\r\n",
                    "﻿\n#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXTINF:4.0,\nseg1.ts\n#EXTINF:4.0,\n/hls/seg2.ts\n",
                )
                path.startsWith("/play/seg1.ts") || path.startsWith("/hls/seg2.ts") -> {
                    segmentHits.incrementAndGet()
                    respond(sock, 200, "Content-Type: application/octet-stream\r\n", "SEGMENT")
                }
                path.startsWith("/nonstd") -> respond(
                    sock,
                    200,
                    "Content-Type: application/mpegurl; charset=ISO-8859-1\r\n",
                    "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXTINF:4.0,\nseg1.ts\n",
                )
                path.startsWith("/binary") -> respond(sock, 200, "Content-Type: application/octet-stream\r\n", "NOT A PLAYLIST")
                else -> respond(sock, 404, "", "missing")
            }
        }.use { upstream ->
            val playlistProxyUrl = register("http://127.0.0.1:${upstream.port}/play/5?token=abc")
            val rewritten = client.newCall(Request.Builder().url(playlistProxyUrl).build()).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals(
                    "sniffed HLS must be served with the exact canonical HLS MIME type for FFmpeg's probe",
                    "application/vnd.apple.mpegurl",
                    resp.header("Content-Type"),
                )
                resp.body!!.string()
            }
            assertFalse("relative segment must not stay relative", rewritten.lines().any { it.trim() == "seg1.ts" })
            assertTrue("BOM must not become a URI line", rewritten.startsWith("\n#EXTM3U") || rewritten.startsWith("#EXTM3U"))
            val proxied = Regex("""http://127\.0\.0\.1:\d+/[^\s"]+""").findAll(rewritten).map { it.value }.toList()
            assertEquals(2, proxied.size)
            for (u in proxied) {
                client.newCall(Request.Builder().url(u).build()).execute().use { resp ->
                    assertEquals(200, resp.code)
                    assertEquals("SEGMENT", resp.body!!.string())
                }
            }
            assertEquals(2, segmentHits.get())

            // A non-standard upstream HLS type (application/mpegurl + charset) is normalized to the canonical one.
            val nonStandard = register("http://127.0.0.1:${upstream.port}/nonstd/list")
            client.newCall(Request.Builder().url(nonStandard).build()).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("application/vnd.apple.mpegurl", resp.header("Content-Type"))
                assertTrue(resp.body!!.string().contains("#EXTM3U"))
            }

            // Non-playlist bodies pass through unchanged.
            val binary = register("http://127.0.0.1:${upstream.port}/binary")
            client.newCall(Request.Builder().url(binary).build()).execute().use { resp ->
                assertEquals("NOT A PLAYLIST", resp.body!!.string())
                assertEquals("application/octet-stream", resp.header("Content-Type"))
            }
        }
    }

    @Test
    fun droppedPlaylistUrisAlsoDropTheirEntryTags() {
        val base = "http://192.168.1.50:8080/live/index.m3u8".toParsedHttpUrlOrNull()!!
        val session = OriginBoundPlaybackProxy.ProxySession(
            sessionId = "s-extinf",
            allowedOrigin = OriginBoundPlaybackProxy.OriginKey.from(base),
            userAgent = "DialbirdTest/3.4.3",
            headers = emptyMap(),
            allowPrivateLan = true,
            allowLoopback = false,
        )
        val media = """
            #EXTM3U
            #EXT-X-TARGETDURATION:4
            #EXT-X-KEY:METHOD=NONE
            #EXTINF:4.0,
            seg1.ts
            #EXTINF:4.0,
            #EXT-X-BYTERANGE:1000@0
            file:///etc/passwd
            #EXTINF:5.0,
            seg3.ts
        """.trimIndent()
        val out = proxy.rewriteHlsPlaylistForProxy(media, base, session).lines()
        assertEquals(2, out.count { it.startsWith("#EXTINF") })
        assertFalse(out.any { it.startsWith("#EXT-X-BYTERANGE") })
        assertTrue("non-entry tags are kept", out.contains("#EXT-X-KEY:METHOD=NONE"))
        // Every remaining #EXTINF is immediately followed by its own (proxied) URI.
        out.forEachIndexed { i, line ->
            if (line.startsWith("#EXTINF")) assertTrue(out[i + 1].startsWith("http://127.0.0.1:"))
        }
        assertTrue(out.last().startsWith("http://127.0.0.1:"))
        assertNotNull(out.firstOrNull { it == "#EXTINF:5.0," })

        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=1000
            lua:os.execute("id")
            #EXT-X-STREAM-INF:BANDWIDTH=2000
            hi/index.m3u8
        """.trimIndent()
        val masterOut = proxy.rewriteHlsPlaylistForProxy(master, base, session).lines()
        assertEquals(listOf("#EXT-X-STREAM-INF:BANDWIDTH=2000"), masterOut.filter { it.startsWith("#EXT-X-STREAM-INF") })
        assertTrue(OriginBoundPlaybackProxy.looksLikeHlsPlaylistText("﻿  \r\n#EXTM3U\n"))
        assertFalse(OriginBoundPlaybackProxy.looksLikeHlsPlaylistText("<MPD>"))
    }
}
