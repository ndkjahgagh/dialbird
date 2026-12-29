package com.dialbird.app.data.playback

import com.dialbird.app.closeForTest
import com.dialbird.app.data.ingest.DohProvider
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.PublicDohResolver
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Behavioral regression suite for `OriginBoundPlaybackProxy` and its decomposed collaborators:
 * - `VP0-04`: Split-horizon LAN DNS pinning, cross-LAN DNS SSRF pivot blocking, manifest lineage
 *   `leftLanZone` persistence across `/fetch/`, and loopback session isolation.
 * - `VP1-DSK-08`: Accept-loop transient `IOException` recovery, immediate non-draining `503` under
 *   Slowloris saturation, and tracked active socket teardown on `close()`.
 * - `VP2-DSK-07`: HTTP/1.1 persistent keep-alive (`Content-Length` + `Transfer-Encoding: chunked`)
 *   and bounded LRU `derivedClients` eviction.
 */
class ProxySsrfAndKeepAliveTest {
    @Test
    fun ambiguousPlaylistSignaturesAreNeverForwardedAsBinaryMedia() {
        fun blocked(bytes: ByteArray) = ProxyManifestRewriter.hasAmbiguousPlaylistPrefix(bytes, bytes.decodeToString())
        assertTrue(blocked("#EXTM3U".toByteArray(Charsets.UTF_16)))
        assertTrue(blocked(" ".repeat(1024).toByteArray()))
        assertTrue(blocked((" ".repeat(1021) + "#EX").toByteArray()))
        assertFalse(blocked(ByteArray(1024) { 0x47 }))
    }

    private class LoopbackUpstream(
        val handler: (path: String, socket: Socket) -> Unit,
    ) : AutoCloseable {
        val server = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = server.localPort
        private val running = AtomicBoolean(true)
        private val pool = Executors.newCachedThreadPool { r ->
            Thread(r, "proxy-ssrf-test-upstream").apply { isDaemon = true }
        }

        init {
            pool.execute {
                while (running.get() && !server.isClosed) {
                    val sock = runCatching { server.accept() }.getOrNull() ?: break
                    pool.execute {
                        try {
                            sock.soTimeout = 10_000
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
                        }
                    }
                }
            }
        }

        override fun close() {
            running.set(false)
            runCatching { server.close() }
            pool.shutdownNow()
        }
    }

    private fun respondFixed(sock: Socket, code: Int, contentType: String, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val head = "HTTP/1.1 $code OK\r\nContent-Type: $contentType\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        sock.getOutputStream().apply {
            write(head.toByteArray(StandardCharsets.ISO_8859_1))
            write(bytes)
            flush()
        }
    }

    private val createdOkClients = CopyOnWriteArrayList<OkHttpClient>()

    private val localClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()

    @After
    fun tearDown() {
        localClient.closeForTest()
        createdOkClients.forEach { it.closeForTest() }
        createdOkClients.clear()
    }

    private fun httpGet(url: String): Pair<Int, String> =
        localClient.newCall(Request.Builder().url(url).build()).execute().use { resp ->
            resp.code to resp.body!!.string()
        }

    private fun mockUpstreamClient(
        dns: Dns,
        recordedRequests: MutableList<Request>,
        responder: (Request) -> Response,
    ): OkHttpClient = OkHttpClient.Builder()
        .dns(dns)
        .followRedirects(false)
        .followSslRedirects(false)
        .addInterceptor(Interceptor { chain ->
            val req = chain.request()
            recordedRequests.add(req)
            responder(req)
        })
        .build()
        .also { createdOkClients += it }

    private fun fakeResponse(
        req: Request,
        code: Int,
        contentType: String = "application/octet-stream",
        body: String = "",
        headers: Map<String, String> = emptyMap(),
    ): Response {
        val b = Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Status $code")
            .body(body.toResponseBody(contentType.toMediaType()))
        for ((k, v) in headers) b.header(k, v)
        return b.build()
    }

    private fun extractProxiedUrls(text: String): List<String> =
        Regex("""http://127\.0\.0\.1:\d+/[^\s"<>]+""").findAll(text).map { it.value }.toList()

    @Test
    fun enablingDohBypassesCachedSystemDnsAndKeepsCookiesPrivateToOneSession() {
        val previousEnabled = PublicDohResolver.isEnabled()
        val previousProvider = PublicDohResolver.currentProvider()
        val systemCalls = AtomicInteger()
        val dohCalls = AtomicInteger()
        val host = "stream.example.com"
        val dns = ProxyTrustStore.createGuardedDns(
            upstreamDns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    systemCalls.incrementAndGet()
                    throw UnknownHostException(hostname)
                }
            },
            dohExecutor = {
                dohCalls.incrementAndGet()
                """{"Status":0,"Answer":[{"name":"$host","type":1,"TTL":60,"data":"93.184.216.34"}]}""".toByteArray()
            },
        )
        val recorded = CopyOnWriteArrayList<Request>()
        val upstream = mockUpstreamClient(dns, recorded) { req ->
            fakeResponse(req, 200, "video/mp2t", "MEDIA", mapOf("Set-Cookie" to "session=first; Secure; Path=/"))
        }
        try {
            PublicDohResolver.configure(false, DohProvider.CLOUDFLARE.id)
            assertTrue(runCatching { dns.lookup(host) }.exceptionOrNull() is UnknownHostException)
            PublicDohResolver.configure(true, DohProvider.CLOUDFLARE.id)
            OriginBoundPlaybackProxy(upstream).use { proxy ->
                fun register() = proxy.registerSession("https://$host/live.ts", "Playback test", emptyMap(), false)
                val first = register()
                val second = register()
                assertEquals(200, httpGet(first).first)
                assertEquals(200, httpGet(first).first)
                assertEquals(200, httpGet(second).first)
                assertEquals(listOf(null, "session=first", null), recorded.map { it.header("Cookie") })
                assertEquals(1, systemCalls.get())
                assertTrue(dohCalls.get() > 0)
                proxy.unregisterSession(first)
                assertEquals(404, httpGet(first).first)
                assertEquals(3, recorded.size)
            }
        } finally {
            PublicDohResolver.configure(previousEnabled, previousProvider.id)
        }
    }

    // ---------------------------------------------------------------- VP0-04: Split-horizon LAN

    @Test
    fun splitHorizonLanHostnameIsPinnedAtRegistrationAndAllowedOnHopZeroAndBlocksDnsRebinding() {
        val dispatcharrIp = AtomicReference("192.168.1.50")
        val dns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = when (hostname.lowercase()) {
                "dispatcharr.myhome.net" -> listOf(InetAddress.getByName(dispatcharrIp.get()))
                else -> throw UnknownHostException(hostname)
            }
        }
        val recorded = CopyOnWriteArrayList<Request>()
        val upstream = mockUpstreamClient(dns, recorded) { req ->
            when (req.url.encodedPath) {
                "/live/master.m3u8" -> fakeResponse(
                    req,
                    200,
                    "application/vnd.apple.mpegurl",
                    "#EXTM3U\n#EXTINF:4.0,\nseg1.ts\n",
                )
                "/live/seg1.ts" -> fakeResponse(req, 200, "video/mp2t", "LAN_SPLIT_HORIZON_SEG")
                else -> fakeResponse(req, 404, "text/plain", "not found")
            }
        }

        OriginBoundPlaybackProxy(upstream).use { proxy ->
            val masterProxyUrl = proxy.registerSession(
                targetUrl = "https://dispatcharr.myhome.net/live/master.m3u8",
                userAgent = "DialbirdTest/3.5.4",
                headers = mapOf("Authorization" to "Bearer lan-secret"),
                allowPrivateLan = true,
            )

            // Hop 0 succeeds on split-horizon LAN hostname (previously blocked as initialStartedPublic=true).
            val (masterCode, masterBody) = httpGet(masterProxyUrl)
            assertEquals(200, masterCode)
            val hop0Req = recorded.single()
            assertEquals("Bearer lan-secret", hop0Req.header("Authorization"))
            assertEquals(true, hop0Req.tag(IptvHttpClient.OriginZonePolicy::class.java)?.allowPrivateLan)
            assertEquals(
                setOf("192.168.1.50"),
                hop0Req.tag(ProxySsrfPolicy.PinnedOriginPolicy::class.java)?.pinnedPrivateIps,
            )

            // Same-origin segment from the rewritten manifest also succeeds.
            val segProxyUrl = extractProxiedUrls(masterBody).single()
            val (segCode, segBody) = httpGet(segProxyUrl)
            assertEquals(200, segCode)
            assertEquals("LAN_SPLIT_HORIZON_SEG", segBody)

            // Mid-session DNS rebinding on the SAME hostname to a different LAN host (192.168.1.1) must be blocked.
            dispatcharrIp.set("192.168.1.1")
            val beforeRebindCalls = recorded.size
            val (rebindCode, _) = httpGet(segProxyUrl)
            assertEquals(403, rebindCode)
            assertEquals(
                OriginBoundPlaybackProxy.ProxyFailureKind.BLOCKED_BY_POLICY,
                proxy.lastFailureForSession(masterProxyUrl)?.proxyKind,
            )
            assertEquals("Unpinned LAN IP must be blocked before calling upstream", beforeRebindCalls, recorded.size)
        }
    }

    // ---------------------------------------------------------------- VP0-04: Cross-LAN DNS pivot

    @Test
    fun crossLanDnsPivotFromLiteralLanSessionIsBlockedInManifestSubrequestsAndRedirects() {
        val dns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = when (hostname.lowercase()) {
                "192.168.1.10" -> listOf(InetAddress.getByName("192.168.1.10"))
                "router.evil.example" -> listOf(InetAddress.getByName("192.168.1.1"))
                else -> throw UnknownHostException(hostname)
            }
        }
        val recorded = CopyOnWriteArrayList<Request>()
        val upstream = mockUpstreamClient(dns, recorded) { req ->
            when (req.url.encodedPath) {
                "/master.m3u8" -> fakeResponse(
                    req,
                    200,
                    "application/vnd.apple.mpegurl",
                    """
                    #EXTM3U
                    #EXTINF:4.0,
                    seg1.ts
                    #EXTINF:4.0,
                    http://router.evil.example/admin
                    """.trimIndent(),
                )
                "/seg1.ts" -> fakeResponse(req, 200, "video/mp2t", "OK_SEG")
                "/redirect" -> fakeResponse(
                    req,
                    302,
                    "text/plain",
                    "",
                    headers = mapOf("Location" to "http://router.evil.example/admin"),
                )
                else -> fakeResponse(req, 200, "text/plain", "SHOULD_NEVER_REACH_ROUTER")
            }
        }

        OriginBoundPlaybackProxy(upstream).use { proxy ->
            val masterProxyUrl = proxy.registerSession(
                targetUrl = "http://192.168.1.10:8080/master.m3u8",
                userAgent = "DialbirdTest/3.5.4",
                headers = mapOf("Authorization" to "Bearer lan-tok"),
                allowPrivateLan = true,
            )
            val (code, body) = httpGet(masterProxyUrl)
            assertEquals(200, code)
            val urls = extractProxiedUrls(body)
            assertEquals(2, urls.size)

            // Same-origin segment succeeds with auth.
            val (segCode, segBody) = httpGet(urls[0])
            assertEquals(200, segCode)
            assertEquals("OK_SEG", segBody)

            // Cross-origin DNS pivot resolving to another private LAN IP (192.168.1.1) is blocked BEFORE connecting.
            val callsBeforePivot = recorded.size
            val (pivotCode, _) = httpGet(urls[1])
            assertEquals(403, pivotCode)
            assertEquals(
                OriginBoundPlaybackProxy.ProxyFailureKind.BLOCKED_BY_POLICY,
                proxy.lastFailureForSession(masterProxyUrl)?.proxyKind,
            )
            assertEquals("Cross-LAN DNS pivot must never dial upstream", callsBeforePivot, recorded.size)
            assertTrue(recorded.none { it.url.host == "router.evil.example" })

            // Cross-origin 302 redirect to a different private LAN host via DNS is also blocked before connecting.
            val redirectProxyUrl = proxy.registerSession(
                targetUrl = "http://192.168.1.10:8080/redirect",
                userAgent = "DialbirdTest/3.5.4",
                headers = emptyMap(),
                allowPrivateLan = true,
            )
            val (redirCode, _) = httpGet(redirectProxyUrl)
            assertEquals(403, redirCode)
            assertEquals(
                OriginBoundPlaybackProxy.ProxyFailureKind.BLOCKED_BY_POLICY,
                proxy.lastFailureForSession(redirectProxyUrl)?.proxyKind,
            )
            assertTrue(recorded.none { it.url.host == "router.evil.example" })
        }
    }

    // ---------------------------------------------------------------- VP0-04: Persisted manifest lineage

    @Test
    fun manifestLineagePersistsLeftLanZoneAcrossFetchHopsForHlsAndDash() {
        val dns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = when (hostname.lowercase()) {
                "dispatcharr.myhome.net" -> listOf(InetAddress.getByName("192.168.1.50"))
                "rebind-to-lan.example" -> listOf(InetAddress.getByName("192.168.1.50"))
                "cdn.public.example" -> listOf(InetAddress.getByName("203.0.113.10"))
                else -> throw UnknownHostException(hostname)
            }
        }
        val recorded = CopyOnWriteArrayList<Request>()
        val upstream = mockUpstreamClient(dns, recorded) { req ->
            when {
                req.url.host == "dispatcharr.myhome.net" && req.url.encodedPath == "/start" -> fakeResponse(
                    req,
                    302,
                    "text/plain",
                    "",
                    headers = mapOf("Location" to "https://cdn.public.example/master.m3u8"),
                )
                req.url.host == "cdn.public.example" && req.url.encodedPath == "/master.m3u8" -> fakeResponse(
                    req,
                    200,
                    "application/vnd.apple.mpegurl",
                    """
                    #EXTM3U
                    #EXT-X-STREAM-INF:BANDWIDTH=1000
                    https://dispatcharr.myhome.net/internal.m3u8
                    #EXT-X-STREAM-INF:BANDWIDTH=1500
                    http://192.168.1.50/literal.m3u8
                    #EXT-X-STREAM-INF:BANDWIDTH=2000
                    https://cdn.public.example/variant.m3u8
                    """.trimIndent(),
                )
                req.url.host == "cdn.public.example" && req.url.encodedPath == "/variant.m3u8" -> fakeResponse(
                    req,
                    200,
                    "application/vnd.apple.mpegurl",
                    """
                    #EXTM3U
                    #EXTINF:4.0,
                    https://rebind-to-lan.example/bounce.ts
                    #EXTINF:4.0,
                    https://cdn.public.example/good.ts
                    """.trimIndent(),
                )
                req.url.host == "cdn.public.example" && req.url.encodedPath == "/good.ts" -> fakeResponse(
                    req,
                    200,
                    "video/mp2t",
                    "PUBLIC_CDN_SEG",
                )
                req.url.host == "dispatcharr.myhome.net" && req.url.encodedPath == "/dash-start" -> fakeResponse(
                    req,
                    302,
                    "text/plain",
                    "",
                    headers = mapOf("Location" to "https://cdn.public.example/live.mpd"),
                )
                req.url.host == "cdn.public.example" && req.url.encodedPath == "/live.mpd" -> fakeResponse(
                    req,
                    200,
                    "application/dash+xml",
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static">
                      <Period>
                        <BaseURL>https://rebind-to-lan.example/dash/</BaseURL>
                        <AdaptationSet mimeType="video/mp4">
                          <SegmentTemplate media="seg-${'$'}Number${'$'}.m4s" startNumber="1" />
                        </AdaptationSet>
                      </Period>
                    </MPD>
                    """.trimIndent(),
                )
                else -> fakeResponse(req, 200, "text/plain", "UNEXPECTED:${req.url}")
            }
        }

        OriginBoundPlaybackProxy(upstream).use { proxy ->
            // 1. HLS chain: LAN -> 302 Public Master -> Variant -> attempted bounce back to LAN IP
            val route = proxy.registerSession(
                targetUrl = "https://dispatcharr.myhome.net/start",
                userAgent = "DialbirdTest/3.5.4",
                headers = mapOf("Authorization" to "Bearer secret-lan-token"),
                allowPrivateLan = true,
            )
            val (masterCode, masterBody) = httpGet(route)
            assertEquals(200, masterCode)
            // Bounce-back entries to the private-LAN origin and literal LAN IP were dropped at rewrite time.
            val masterUrls = extractProxiedUrls(masterBody)
            assertEquals("Only the public CDN variant should survive rewrite: $masterBody", 1, masterUrls.size)
            assertTrue("Rewritten URL should carry server-stored lineage id", "&l=" in masterUrls.single())

            val (variantCode, variantBody) = httpGet(masterUrls.single())
            assertEquals(200, variantCode)
            val variantUrls = extractProxiedUrls(variantBody)
            assertEquals(2, variantUrls.size)

            // Attempting to fetch rebind-to-lan.example (resolving to 192.168.1.50!) must fail closed with 403.
            val callsBeforeBounce = recorded.size
            val (bounceCode, _) = httpGet(variantUrls[0])
            assertEquals(403, bounceCode)
            assertEquals(callsBeforeBounce, recorded.size)
            assertTrue(recorded.none { it.url.host == "rebind-to-lan.example" })

            // Legitimate public CDN segment succeeds WITHOUT leaking Authorization header.
            val (goodCode, goodBody) = httpGet(variantUrls[1])
            assertEquals(200, goodCode)
            assertEquals("PUBLIC_CDN_SEG", goodBody)
            val publicRequests = recorded.filter { it.url.host == "cdn.public.example" }
            assertTrue(publicRequests.isNotEmpty())
            assertTrue("Auth must never be sent to public CDN", publicRequests.all { it.header("Authorization") == null })

            // 2. DASH chain: LAN -> 302 Public MPD -> template fetch targeting rebind-to-lan.example blocked.
            val dashRoute = proxy.registerSession(
                targetUrl = "https://dispatcharr.myhome.net/dash-start",
                userAgent = "DialbirdTest/3.5.4",
                headers = emptyMap(),
                allowPrivateLan = true,
            )
            val (mpdCode, mpdBody) = httpGet(dashRoute)
            assertEquals(200, mpdCode)
            val templateUrl = extractProxiedUrls(mpdBody)
                .first { "\$Number\$" in it }
                .replace("\$Number\$", "1")
            val (dashBounceCode, _) = httpGet(templateUrl)
            assertEquals(403, dashBounceCode)
            assertTrue(recorded.none { it.url.host == "rebind-to-lan.example" })
        }
    }

    // ---------------------------------------------------------------- VP0-04: Loopback never grants private LAN

    @Test
    fun loopbackSessionCannotPivotToPrivateLanViaDns() {
        val dns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = when (hostname.lowercase()) {
                "lan-secret.example" -> listOf(InetAddress.getByName("192.168.1.50"))
                else -> Dns.SYSTEM.lookup(hostname)
            }
        }
        val contactedLan = AtomicBoolean(false)
        val upstreamClient = OkHttpClient.Builder()
            .dns(dns)
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                if (req.url.host == "lan-secret.example") {
                    contactedLan.set(true)
                    return@Interceptor fakeResponse(req, 200, "text/plain", "LEAKED")
                }
                chain.proceed(req)
            })
            .build()
            .also { createdOkClients += it }

        LoopbackUpstream { path, sock ->
            when (path) {
                "/master.m3u8" -> respondFixed(
                    sock,
                    200,
                    "application/vnd.apple.mpegurl",
                    "#EXTM3U\n#EXTINF:4.0,\nseg.ts\n#EXTINF:4.0,\nhttp://lan-secret.example/secret\n",
                )
                "/seg.ts" -> respondFixed(sock, 200, "video/mp2t", "LOOPBACK_OK")
                else -> respondFixed(sock, 404, "text/plain", "missing")
            }
        }.use { loopbackServer ->
            OriginBoundPlaybackProxy(upstreamClient).use { proxy ->
                val route = proxy.registerSession(
                    targetUrl = "http://127.0.0.1:${loopbackServer.port}/master.m3u8",
                    userAgent = "DialbirdTest/3.5.4",
                    headers = emptyMap(),
                    allowPrivateLan = true,
                )
                val (code, body) = httpGet(route)
                assertEquals(200, code)
                val urls = extractProxiedUrls(body)
                assertEquals(2, urls.size)

                // Same loopback origin works.
                val (segCode, segBody) = httpGet(urls[0])
                assertEquals(200, segCode)
                assertEquals("LOOPBACK_OK", segBody)

                // Private LAN DNS target from loopback session is strictly blocked.
                val (lanCode, _) = httpGet(urls[1])
                assertEquals(403, lanCode)
                assertFalse("Loopback session must never dial private LAN", contactedLan.get())
                assertEquals(
                    OriginBoundPlaybackProxy.ProxyFailureKind.BLOCKED_BY_POLICY,
                    proxy.lastFailureForSession(route)?.proxyKind,
                )
            }
        }
    }

    // ---------------------------------------------------------------- VP1-DSK-08: Accept-loop resilience & saturation & socket teardown

    @Test
    fun acceptLoopRecoversFromTransientIoExceptionsAndServesSubsequentRequests() {
        val transientFailures = AtomicInteger(2)
        val realServer = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        val flakyServer = object : ServerSocket() {
            override fun getLocalPort(): Int = realServer.localPort
            override fun isClosed(): Boolean = realServer.isClosed
            override fun close() {
                runCatching { realServer.close() }
                runCatching { super.close() }
            }

            override fun accept(): Socket {
                if (transientFailures.getAndDecrement() > 0) {
                    throw IOException("Simulated transient EMFILE")
                }
                return realServer.accept()
            }
        }

        LoopbackUpstream { _, sock ->
            respondFixed(sock, 200, "video/mp2t", "RECOVERED_AFTER_EMFILE")
        }.use { upstream ->
            OriginBoundPlaybackProxy(serverSocketFactory = { flakyServer }).use { proxy ->
                val route = proxy.registerSession(
                    targetUrl = "http://127.0.0.1:${upstream.port}/ok",
                    userAgent = "DialbirdTest/3.5.4",
                    headers = emptyMap(),
                    allowPrivateLan = true,
                )
                val (code, body) = httpGet(route)
                assertEquals(200, code)
                assertEquals("RECOVERED_AFTER_EMFILE", body)
                assertTrue("Expected both simulated accept failures to be retried", transientFailures.get() <= 0)
            }
        }
    }

    @Test
    fun saturatedProxyImmediatelyReturns503ToSilentSlowlorisClientWithoutDraining() {
        val release = CountDownLatch(1)
        val stalled = CountDownLatch(1)
        LoopbackUpstream { _, sock ->
            val out = sock.getOutputStream()
            out.write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nConnection: close\r\n\r\n".toByteArray())
            out.write(ByteArray(512) { 0x47 })
            out.flush()
            stalled.countDown()
            release.await(15, TimeUnit.SECONDS)
        }.use { upstream ->
            OriginBoundPlaybackProxy(workerThreadLimit = 1).use { proxy ->
                val stallRoute = proxy.registerSession(
                    targetUrl = "http://127.0.0.1:${upstream.port}/stall",
                    userAgent = "DialbirdTest/3.5.4",
                    headers = emptyMap(),
                    allowPrivateLan = true,
                )
                val holder = Socket("127.0.0.1", proxy.boundPort)
                try {
                    val path = stallRoute.substringAfter("127.0.0.1:${proxy.boundPort}")
                    holder.getOutputStream().write("GET $path HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray())
                    holder.getOutputStream().flush()
                    assertTrue(stalled.await(5, TimeUnit.SECONDS))

                    // Open a silent Slowloris socket sending ZERO request bytes: must receive 503 immediately.
                    val t0 = System.nanoTime()
                    Socket("127.0.0.1", proxy.boundPort).use { slowloris ->
                        slowloris.soTimeout = 3_000
                        val responseBytes = slowloris.getInputStream().readAllBytes()
                        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
                        val text = String(responseBytes, StandardCharsets.ISO_8859_1)
                        assertTrue("Expected immediate 503 response, got: $text", text.startsWith("HTTP/1.1 503 "))
                        assertTrue("Expected Connection: close in 503: $text", text.contains("Connection: close", ignoreCase = true))
                        assertTrue("Expected Content-Length: 0 in 503: $text", text.contains("Content-Length: 0", ignoreCase = true))
                        assertTrue("Slowloris rejection stalled accept thread (${elapsedMs}ms)", elapsedMs < 1_500L)
                    }
                } finally {
                    release.countDown()
                    runCatching { holder.close() }
                }
            }
        }
    }

    @Test
    fun closeImmediatelyClosesTrackedActiveClientSockets() {
        val proxy = OriginBoundPlaybackProxy()
        val silentClient = Socket("127.0.0.1", proxy.boundPort)
        try {
            silentClient.soTimeout = 3_000
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (proxy.activeClientSocketCount == 0 && System.nanoTime() < deadline) {
                Thread.sleep(5)
            }
            assertTrue("Expected accepted client socket to be tracked", proxy.activeClientSocketCount >= 1)

            proxy.close()
            assertEquals("All tracked sockets must be cleared on close()", 0, proxy.activeClientSocketCount)

            // Silent client blocked on read must observe EOF/IOException immediately after proxy.close().
            val readResult = runCatching { silentClient.getInputStream().read() }
            assertTrue(
                "Tracked socket must be closed by proxy.close(): $readResult",
                readResult.isFailure || readResult.getOrNull() == -1,
            )
        } finally {
            runCatching { silentClient.close() }
            proxy.close()
        }
    }

    // ---------------------------------------------------------------- VP2-DSK-07: Keep-alive & LRU derivedClients

    @Test
    fun http11KeepAliveReusesSingleTcpSocketForFixedAndChunkedResponses() {
        LoopbackUpstream { path, sock ->
            when (path) {
                "/fixed1" -> respondFixed(sock, 200, "video/mp2t", "FIXED_ONE")
                "/chunked" -> {
                    val out = sock.getOutputStream()
                    out.write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nConnection: close\r\n\r\n".toByteArray())
                    out.write("CHUNKED_".toByteArray(StandardCharsets.UTF_8))
                    out.flush()
                    out.write("STREAM_BODY".toByteArray(StandardCharsets.UTF_8))
                    out.flush()
                }
                "/fixed2" -> respondFixed(sock, 200, "video/mp2t", "FIXED_TWO")
                else -> respondFixed(sock, 404, "text/plain", "missing")
            }
        }.use { upstream ->
            OriginBoundPlaybackProxy(keepAliveIdleTimeoutMs = 5_000).use { proxy ->
                val url1 = proxy.registerSession("http://127.0.0.1:${upstream.port}/fixed1", "UA", emptyMap(), allowPrivateLan = true)
                val url2 = proxy.registerSession("http://127.0.0.1:${upstream.port}/chunked", "UA", emptyMap(), allowPrivateLan = true)
                val url3 = proxy.registerSession("http://127.0.0.1:${upstream.port}/fixed2", "UA", emptyMap(), allowPrivateLan = true)

                val path1 = url1.substringAfter("127.0.0.1:${proxy.boundPort}")
                val path2 = url2.substringAfter("127.0.0.1:${proxy.boundPort}")
                val path3 = url3.substringAfter("127.0.0.1:${proxy.boundPort}")

                Socket("127.0.0.1", proxy.boundPort).use { sock ->
                    sock.soTimeout = 5_000
                    val inp = BufferedInputStream(sock.getInputStream())
                    val out = sock.getOutputStream()

                    // Request 1: HTTP/1.1 default keep-alive, known Content-Length
                    out.write("GET $path1 HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                    out.flush()
                    val r1 = readRawHttpResponse(inp)
                    assertEquals(200, r1.code)
                    assertEquals("keep-alive", r1.headers["connection"]?.lowercase())
                    assertEquals("FIXED_ONE", r1.body)

                    // Request 2 on the EXACT SAME socket: unknown upstream Content-Length -> chunked keep-alive
                    out.write("GET $path2 HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                    out.flush()
                    val r2 = readRawHttpResponse(inp)
                    assertEquals(200, r2.code)
                    assertEquals("chunked", r2.headers["transfer-encoding"]?.lowercase())
                    assertEquals("keep-alive", r2.headers["connection"]?.lowercase())
                    assertEquals("CHUNKED_STREAM_BODY", r2.body)

                    // Request 3 on the EXACT SAME socket with explicit Connection: close -> server closes afterwards
                    out.write("GET $path3 HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                    out.flush()
                    val r3 = readRawHttpResponse(inp)
                    assertEquals(200, r3.code)
                    assertEquals("close", r3.headers["connection"]?.lowercase())
                    assertEquals("FIXED_TWO", r3.body)
                    assertEquals("Server must close socket after Connection: close", -1, inp.read())
                }
            }
        }
    }

    @Test
    fun derivedClientCacheBoundsSizeWithLruEviction() {
        val base = OkHttpClient.Builder().build().also { createdOkClients += it }
        try {
            val cache = ProxyTrustStore.DerivedClientCache(base, maxEntries = 3)
            val k1 = ProxyTrustStore.ClientCacheKey("h1.plex.direct", loopback = false)
            val k2 = ProxyTrustStore.ClientCacheKey("h2.plex.direct", loopback = false)
            val k3 = ProxyTrustStore.ClientCacheKey("h3.plex.direct", loopback = false)
            val k4 = ProxyTrustStore.ClientCacheKey("h4.plex.direct", loopback = false)

            val c1 = cache.getOrCreate(k1)
            val c2 = cache.getOrCreate(k2)
            val c3 = cache.getOrCreate(k3)
            assertEquals(3, cache.size)

            // Touch k1 so k2 becomes the least-recently-used entry.
            assertSame(c1, cache.getOrCreate(k1))

            // Adding k4 must evict k2 (not k1 or k3) and keep size capped at 3.
            cache.getOrCreate(k4)
            assertEquals(3, cache.size)
            assertSame("Recently used k1 must remain cached", c1, cache.getOrCreate(k1))
            assertSame("k3 must remain cached", c3, cache.getOrCreate(k3))
            assertNotSame("Evicted LRU k2 must allocate a fresh client", c2, cache.getOrCreate(k2))

            // Default proxy bound is strictly capped at MAX_DERIVED_CLIENTS (16).
            val defaultCache = ProxyTrustStore.DerivedClientCache(base)
            repeat(24) { idx ->
                defaultCache.getOrCreate(ProxyTrustStore.ClientCacheKey("host-$idx.plex.direct", loopback = false))
            }
            assertEquals(ProxyTrustStore.MAX_DERIVED_CLIENTS, defaultCache.size)
            defaultCache.clear()
            assertEquals(0, defaultCache.size)
            cache.clear()
        } finally {
            base.dispatcher.executorService.shutdown()
            base.connectionPool.evictAll()
        }
    }

    // ---------------------------------------------------------------- HTTP/1.1 raw socket reader helper

    private data class RawHttpResponse(
        val code: Int,
        val headers: Map<String, String>,
        val body: String,
    )

    private fun readRawHttpResponse(inp: BufferedInputStream): RawHttpResponse {
        val statusLine = readAsciiLine(inp)
        val code = statusLine.split(' ')[1].toInt()
        val headers = LinkedHashMap<String, String>()
        while (true) {
            val line = readAsciiLine(inp)
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
            }
        }
        val bodyBytes = if (headers["transfer-encoding"]?.equals("chunked", ignoreCase = true) == true) {
            val baos = ByteArrayOutputStream()
            while (true) {
                val sizeLine = readAsciiLine(inp).substringBefore(';').trim()
                val chunkLen = sizeLine.toInt(16)
                if (chunkLen == 0) {
                    // Consume trailing empty line after 0-length chunk.
                    readAsciiLine(inp)
                    break
                }
                val chunk = readExactBytes(inp, chunkLen)
                baos.write(chunk)
                readAsciiLine(inp) // CRLF after chunk payload
            }
            baos.toByteArray()
        } else {
            val len = headers["content-length"]?.toInt() ?: 0
            readExactBytes(inp, len)
        }
        return RawHttpResponse(code, headers, String(bodyBytes, StandardCharsets.UTF_8))
    }

    private fun readAsciiLine(inp: BufferedInputStream): String {
        val sb = StringBuilder()
        while (true) {
            val b = inp.read()
            if (b < 0) break
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
        }
        return sb.toString()
    }

    private fun readExactBytes(inp: BufferedInputStream, count: Int): ByteArray {
        val out = ByteArray(count)
        var off = 0
        while (off < count) {
            val n = inp.read(out, off, count - off)
            if (n <= 0) throw IOException("Unexpected EOF after $off/$count bytes")
            off += n
        }
        return out
    }
}
