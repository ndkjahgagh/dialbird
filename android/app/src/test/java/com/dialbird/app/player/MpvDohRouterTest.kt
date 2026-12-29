package com.dialbird.app.player

import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.playback.OriginBoundPlaybackProxy.ProxyFailureKind
import com.dialbird.app.player.api.ExternalSubtitleConfig
import com.dialbird.app.player.api.SlotPlaybackConfig
import okhttp3.Call
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory
import kotlin.concurrent.thread

class MpvDohRouterTest {
    private val main = ResolvedPlaybackRequest(
        url = "https://media.example.com/master.m3u8?fixture=hidden",
        userAgent = "ExamplePlayer",
        headers = mapOf("Authorization" to "Bearer fixture", "Cookie" to "session=fixture"),
    )
    private val subtitle = ExternalSubtitleConfig("https://media.example.com/en.vtt", "text/vtt")
    private val cdnSubtitle = subtitle.copy(url = "https://cdn.example.com/en.vtt")

    private val live = ResolvedPlaybackRequest(url = "http://live.example.com/live.ts", userAgent = "ExamplePlayer")

    @Test fun privatePlaybackDoesNotStartServer() {
        MpvDohRouter { error("No server expected") }.use { router ->
            listOf(
                "http://127.0.0.1:55555/private",
                "http://192.168.1.10/media",
                "https://192-168-1-10.example.plex.direct/movie",
                "http://nas.local/movie",
                "file:///fixture.ts",
                "udp://239.0.0.1:1234",
            ).forEach { url ->
                for (doh in listOf(false, true)) {
                    val request = main.copy(url = url, allowPrivateLan = true)
                    assertNull(url, router.register(request, emptyList(), dohEnabled = doh))
                }
            }
        }
    }

    @Test fun publicPlaybackIsRoutedWhenDohIsOff() {
        withLoopback { router, client, requests ->
            for (url in listOf(live.url, "https://93-12-20-30.example.plex.direct/live.ts")) {
                checkNotNull(router.register(live.copy(url = url), emptyList(), dohEnabled = false)).use { session ->
                    assertTrue(url, session.request.url.startsWith("http://127.0.0.1:"))
                    assertEquals(
                        "protocol_whitelist=[http,tcp,crypto,data],extension_picky=0",
                        session.demuxerOptions,
                    )
                    assertEquals("video", client.readLocal(session.request.url))
                }
            }
            // One provider request per open: registering must not probe.
            assertEquals(2, requests.size)
        }
    }

    @Test fun redirectsFromAPublicStreamToTheLanOrLoopbackAreBlocked() {
        withLoopback { router, client, requests ->
            for (path in listOf("to-lan.ts", "to-loopback.ts", "to-internal-name.ts")) {
                requests.clear()
                val request = live.copy(url = "http://live.example.com/$path")
                checkNotNull(router.register(request, emptyList(), dohEnabled = false)).use { session ->
                    assertEquals(path, 403, client.statusOf(session.request.url))
                    assertEquals(path, ProxyFailureKind.BLOCKED_BY_POLICY, session.lastFailure()?.proxyKind)
                }
                assertEquals(path, listOf("live.example.com"), requests.map { it.url.host })
            }
        }
    }

    @Test fun redirectingHlsSegmentIsBlocked() {
        withLoopback { router, client, requests ->
            val request = live.copy(url = "http://live.example.com/redirecting.m3u8")
            checkNotNull(router.register(request, emptyList(), dohEnabled = false)).use { session ->
                val segment = client.readLocal(session.request.url).lineSequence().first { it.startsWith("http") }
                assertEquals(403, client.statusOf(segment))
                assertEquals(setOf("live.example.com"), requests.map { it.url.host }.toSet())
            }
        }
    }

    @Test fun aDnsAnswerThatTurnsPrivateAfterRegistrationIsBlocked() {
        withLoopback { router, client, requests ->
            checkNotNull(router.register(live, emptyList(), dohEnabled = false)).use { session ->
                addresses["live.example.com"] = listOf(privateAddress)
                assertEquals(403, client.statusOf(session.request.url))
                assertEquals(ProxyFailureKind.BLOCKED_BY_POLICY, session.lastFailure()?.proxyKind)
                assertTrue(requests.isEmpty())
            }
        }
    }

    @Test fun publicNameOnTheLanStaysDirectOnlyForLanSources() {
        val request = live.copy(allowPrivateLan = true)
        withLoopback { router, _, _ ->
            addresses["live.example.com"] = listOf(privateAddress)
            assertNull(router.register(request, emptyList(), dohEnabled = false))
            assertNotNull(router.register(request, emptyList(), dohEnabled = true))
            assertNotNull(router.register(live, emptyList(), dohEnabled = false))
            addresses["live.example.com"] = listOf(privateAddress, publicAddress)
            assertNotNull(router.register(request, emptyList(), dohEnabled = false))
            addresses["live.example.com"] = emptyList()
            assertNotNull(router.register(request, emptyList(), dohEnabled = false))
        }
    }

    @Test fun publicSubtitleOfALanStreamIsRoutedOnItsOwn() {
        withLoopback { router, client, _ ->
            val request = live.copy(url = "http://192.168.1.10/live.ts", allowPrivateLan = true)
            checkNotNull(router.register(request, listOf(cdnSubtitle), dohEnabled = false)).use { session ->
                assertEquals(request.url, session.request.url)
                assertNull(session.demuxerOptions)
                assertEquals("WEBVTT", client.readLocal(session.subtitles.single().url))
            }
        }
    }

    @Test fun endlessStreamUsesOneConnectionThatClosesWithTheSession() {
        val connections = AtomicInteger()
        val upstreamClosed = CountDownLatch(1)
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { provider ->
            serveEndlessStreams(provider, connections, upstreamClosed)
            val upstream = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).dns(fakeDns)
                .socketFactory(connectingTo(provider.localSocketAddress)).build()
            val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build()
            try {
                MpvDohRouter(fakeDns) { MpvProxyFixture.withUpstream(upstream) }.use { router ->
                    val session = checkNotNull(router.register(live, emptyList(), dohEnabled = false))
                    client.newCall(Request.Builder().url(session.request.url).build()).execute().use { response ->
                        assertEquals(200, response.code)
                        assertEquals(-1L, response.body.contentLength())
                        response.body.source().skip(4L * 1024 * 1024)
                        // The player now stops reading, as a full cache or a pause does.
                        assertEquals(1L, upstreamClosed.count)
                        session.close()
                        assertTrue(upstreamClosed.await(5, TimeUnit.SECONDS))
                    }
                }
                assertEquals(1, connections.get())
            } finally {
                client.connectionPool.evictAll()
                upstream.connectionPool.evictAll()
            }
        }
    }

    @Test fun everyCallerOfCloseWaitsUntilAllUpstreamCallsAreCancelled() {
        val upstreamClosed = CountDownLatch(2)
        val firstCancelReached = CountDownLatch(1)
        val finishFirstCancel = CountDownLatch(1)
        val cancelled = AtomicInteger()
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { provider ->
            serveEndlessStreams(provider, AtomicInteger(), upstreamClosed)
            val upstream = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).dns(fakeDns)
                .socketFactory(connectingTo(provider.localSocketAddress))
                .eventListener(object : EventListener() {
                    override fun canceled(call: Call) {
                        if (cancelled.incrementAndGet() == 1) {
                            firstCancelReached.countDown()
                            finishFirstCancel.await(10, TimeUnit.SECONDS)
                        }
                    }
                }).build()
            val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build()
            try {
                MpvDohRouter(fakeDns) { MpvProxyFixture.withUpstream(upstream) }.use { router ->
                    // The provider below speaks plain HTTP.
                    val plainSubtitle = cdnSubtitle.copy(url = cdnSubtitle.url.replace("https://", "http://"))
                    val session = checkNotNull(router.register(live, listOf(plainSubtitle), dohEnabled = false))
                    val open = listOf(session.request.url, session.subtitles.single().url).map { url ->
                        client.newCall(Request.Builder().url(url).build()).execute().also { it.body.source().skip(1024) }
                    }
                    val first = thread(isDaemon = true) { session.close() }
                    assertTrue(firstCancelReached.await(5, TimeUnit.SECONDS))
                    val cancelledAtReturn = AtomicInteger(-1)
                    val secondReturned = CountDownLatch(1)
                    thread(isDaemon = true) {
                        session.close()
                        cancelledAtReturn.set(cancelled.get())
                        secondReturned.countDown()
                    }
                    assertFalse("The second caller overtook the cancellation", secondReturned.await(300, TimeUnit.MILLISECONDS))
                    finishFirstCancel.countDown()
                    assertTrue(secondReturned.await(5, TimeUnit.SECONDS))
                    assertEquals(2, cancelledAtReturn.get())
                    assertTrue(upstreamClosed.await(5, TimeUnit.SECONDS))
                    first.join(5_000)
                    assertFalse(first.isAlive)
                    open.forEach { runCatching { it.close() } }
                }
            } finally {
                finishFirstCancel.countDown()
                client.connectionPool.evictAll()
                upstream.connectionPool.evictAll()
            }
        }
    }

    @Test fun closingASessionClosesItsIdleProviderSocketAndLeavesOtherSlotsAlone() {
        val connections = AtomicInteger()
        val closed = ConcurrentHashMap(mapOf("/one.ts" to CountDownLatch(1), "/two.ts" to CountDownLatch(1)))
        val acceptedSockets = CopyOnWriteArrayList<Socket>()
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { provider ->
            thread(isDaemon = true) {
                while (true) {
                    val socket = try { provider.accept() } catch (_: IOException) { break }
                    acceptedSockets.add(socket)
                    connections.incrementAndGet()
                    thread(isDaemon = true) {
                        var path = ""
                        socket.use { sock ->
                            try {
                                val input = sock.getInputStream().bufferedReader()
                                while (true) {
                                    path = (input.readLine() ?: break).split(' ')[1]
                                    while (!input.readLine().isNullOrEmpty()) { /* drain headers */ }
                                    sock.getOutputStream().write(
                                        "HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nContent-Length: 5\r\n\r\nvideo".toByteArray(),
                                    )
                                }
                            } catch (_: IOException) {
                                // Closed by the proxy.
                            }
                        }
                        closed[path]?.countDown()
                    }
                }
            }
            val upstream = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).dns(fakeDns)
                .socketFactory(connectingTo(provider.localSocketAddress)).build()
            val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build()
            try {
                MpvDohRouter(fakeDns) { MpvProxyFixture.withUpstream(upstream) }.use { router ->
                    fun open(path: String) = checkNotNull(
                        router.register(live.copy(url = "http://live.example.com$path"), emptyList(), dohEnabled = false),
                    )
                    val one = open("/one.ts")
                    val two = open("/two.ts")
                    assertEquals("video", client.readLocal(one.request.url))
                    assertEquals("video", client.readLocal(two.request.url))
                    assertEquals(1L, closed.getValue("/one.ts").count)
                    one.close()
                    assertTrue("The idle socket outlived its session", closed.getValue("/one.ts").await(3, TimeUnit.SECONDS))
                    assertEquals("video", client.readLocal(two.request.url))
                    assertEquals("The other slot must keep its connection", 1L, closed.getValue("/two.ts").count)
                    assertEquals(2, connections.get())
                    two.close()
                    assertTrue(closed.getValue("/two.ts").await(3, TimeUnit.SECONDS))
                }
            } finally {
                acceptedSockets.forEach { runCatching { it.close() } }
                client.connectionPool.evictAll()
                upstream.connectionPool.evictAll()
            }
        }
    }

    @Test fun configuredRefererFollowsSegmentsAndRedirectsToAnotherHostWithoutCredentials() {
        val referer = "https://portal.example.com/watch?ch=12"
        val headers = main.headers + mapOf(
            "Referer" to referer,
            "Origin" to "https://portal.example.com",
            "X-Provider-Id" to "fixture",
        )
        withLoopback { router, client, requests ->
            checkNotNull(router.register(main.copy(headers = headers), emptyList(), dohEnabled = false)).use { session ->
                client.readLocal(session.request.url).lineSequence().filter { it.startsWith("http") }
                    .forEach { assertEquals("video", client.readLocal(it)) }
            }
            val redirected = main.copy(url = "https://media.example.com/to-cdn.ts", headers = headers)
            checkNotNull(router.register(redirected, emptyList(), dohEnabled = false)).use { session ->
                assertEquals("video", client.readLocal(session.request.url))
            }
            val (cdn, origin) = requests.partition { it.url.host == "cdn.example.com" }
            assertEquals(listOf("/second.ts", "/moved.ts"), cdn.map { it.url.encodedPath })
            for (request in cdn) {
                assertEquals(referer, request.header("Referer"))
                assertEquals("https://portal.example.com", request.header("Origin"))
                for (name in listOf("Authorization", "Cookie", "X-Provider-Id")) assertNull(name, request.header(name))
            }
            assertEquals(3, origin.size)
            for (request in origin) {
                assertEquals(referer, request.header("Referer"))
                assertEquals("Bearer fixture", request.header("Authorization"))
                assertEquals("fixture", request.header("X-Provider-Id"))
            }
        }
    }

    @Test fun refererWithCredentialsStaysAtItsOrigin() {
        withLoopback { router, client, requests ->
            for (referer in listOf(
                "https://viewer:fixture@portal.example.com/",
                "https://portal.example.com/watch?token=fixture",
                "https://portal.example.com/a1b2c3d4e5f6a7b8c9d0/watch",
            )) {
                requests.clear()
                val request = main.copy(headers = mapOf("Referrer" to referer))
                checkNotNull(router.register(request, emptyList(), dohEnabled = false)).use { session ->
                    client.readLocal(session.request.url).lineSequence().filter { it.startsWith("http") }
                        .forEach { client.readLocal(it) }
                }
                val (cdn, origin) = requests.partition { it.url.host == "cdn.example.com" }
                assertNull(referer, cdn.single().header("Referer"))
                assertNull(referer, cdn.single().header("Referrer"))
                assertEquals(listOf(referer, referer), origin.map { it.header("Referer") })
            }
        }
    }

    @Test fun redirectResolvedBeforeRoutingKeepsOnlyACredentialFreeReferer() {
        val seen = CopyOnWriteArrayList<Request>()
        val probe = OkHttpClient.Builder().dns(fakeDns).addInterceptor { chain ->
            val request = chain.request().also(seen::add)
            val target = redirects[request.url.encodedPath]
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(if (target != null) 302 else 200)
                .message("OK").apply { if (target != null) header("Location", target) }.body("".toResponseBody()).build()
        }.build()
        val original = main.copy(url = "https://media.example.com/to-cdn.ts")
        fun resolved(referer: String): ResolvedPlaybackRequest {
            val result = MpvStreamSecurity.resolveAuthenticatedRedirects(
                original.copy(headers = main.headers + ("Referer" to referer)),
                httpClient = probe,
            )
            return (result as MpvStreamSecurity.RedirectResolutionResult.Success).request
        }
        fun resolve(referer: String) = resolved(referer).headers
        assertEquals(mapOf("Referer" to "https://portal.example.com/"), resolve("https://portal.example.com/"))
        assertEquals("https://portal.example.com/", seen.last { it.url.host == "cdn.example.com" }.header("Referer"))
        val afterRedirect = MpvStreamSecurity.subtitleRequestAfterRedirects(original, resolved("https://portal.example.com/"))
        assertEquals(
            "The kept Referer must not reject subtitles of the first host",
            listOf(subtitle.url),
            MpvOptionsBuilder.validateExternalSubtitles(
                subtitles = listOf(subtitle),
                mainRequest = afterRedirect,
                mainIsVerifiedLocal = false,
                subtitleHttpClient = probe,
            ).map { it.url },
        )
        assertEquals(emptyMap<String, String>(), resolve("https://portal.example.com/?token=fixture"))
        assertNull(seen.last { it.url.host == "cdn.example.com" }.header("Referer"))
    }

    @Test fun routedDemuxerLimitsReplaceTheDirectOnesOnlyWhenTheMediaIsRouted() {
        fun options(request: ResolvedPlaybackRequest) =
            MpvOptionsBuilder.buildRuntimeMpvOptions(request = request, config = SlotPlaybackConfig(isLive = true))
        withLoopback { router, _, _ ->
            checkNotNull(router.register(main, emptyList(), dohEnabled = false)).use { session ->
                val merged = options(session.request)
                assertTrue("https" in merged.getValue("demuxer-lavf-o"))
                val before = LinkedHashMap(merged)
                session.applyDemuxerOptions(merged)
                assertEquals("protocol_whitelist=[http,tcp,crypto,data],extension_picky=0", merged["demuxer-lavf-o"])
                assertEquals(before - "demuxer-lavf-o", merged - "demuxer-lavf-o")
                assertTrue("The engine only applies and resets listed options", "demuxer-lavf-o" in MpvOptionsBuilder.RUNTIME_NETWORK_OPTION_KEYS)
                assertTrue("Provider credentials must stay in the proxy", merged.values.none { "fixture" in it })
            }
            val lan = live.copy(url = "http://192.168.1.10/live.ts", allowPrivateLan = true)
            checkNotNull(router.register(lan, listOf(cdnSubtitle), dohEnabled = false)).use { session ->
                val direct = options(session.request)
                val before = LinkedHashMap(direct)
                session.applyDemuxerOptions(direct)
                assertEquals(before, direct)
            }
        }
    }

    @Test fun hlsAndSidecarsKeepCredentialsAtOriginAndRevokeTogether() {
        withLoopback { router, client, requests ->
            val session = checkNotNull(router.register(main, listOf(subtitle, cdnSubtitle), dohEnabled = true))
            val root = session.request.url
            assertTrue(root.startsWith("http://127.0.0.1:"))
            assertFalse("hidden" in root)
            assertTrue(session.request.headers.isEmpty())
            val resources = client.readLocal(root).lineSequence().filter { it.startsWith("http") }.toList()
            assertEquals(2, resources.size)
            resources.forEach { url ->
                assertTrue(url.startsWith("http://127.0.0.1:"))
                assertEquals("video", client.readLocal(url, range = "bytes=0-4"))
            }
            assertEquals(2, session.subtitles.size)
            for (sub in session.subtitles) {
                assertTrue(sub.url.startsWith("http://127.0.0.1:"))
                assertEquals("WEBVTT", client.readLocal(sub.url))
            }
            assertEquals(5, requests.size)
            assertEquals(2, requests.count { it.header("Range") == "bytes=0-4" })
            assertEquals(2, requests.count { it.url.host == "cdn.example.com" })
            for (request in requests) {
                assertTrue(request.url.isHttps)
                if (request.url.host == "media.example.com") {
                    assertEquals("Bearer fixture", request.header("Authorization"))
                    assertEquals("session=fixture", request.header("Cookie"))
                } else {
                    assertNull(request.header("Authorization"))
                    assertNull(request.header("Cookie"))
                }
            }
            session.close()
            session.close()
            for (url in listOf(root) + session.subtitles.map { it.url }) {
                client.newCall(Request.Builder().url(url).build()).execute().use { assertFalse(it.isSuccessful) }
            }
            assertEquals(5, requests.size)
        }
    }

    @Test fun publicDashSegmentsUseTheSameProtectedSession() {
        withLoopback { router, client, requests ->
            val dash = main.copy(url = "https://media.example.com/main.mpd")
            checkNotNull(router.register(dash, emptyList(), dohEnabled = true)).use { session ->
                val manifest = client.readLocal(session.request.url)
                val media = manifest.substringAfter("media=\"").substringBefore('"').replace("&amp;", "&")
                assertTrue(media.startsWith("http://127.0.0.1:"))
                assertEquals("video", client.readLocal(media))
                assertEquals("/segment.m4s", requests.last().url.encodedPath)
                assertEquals("Bearer fixture", requests.last().header("Authorization"))
            }
        }
    }

    private fun serveEndlessStreams(provider: ServerSocket, connections: AtomicInteger, upstreamClosed: CountDownLatch) {
        thread(isDaemon = true) {
            while (true) {
                val socket = try { provider.accept() } catch (_: IOException) { break }
                connections.incrementAndGet()
                thread(isDaemon = true) {
                    socket.use { sock ->
                        try {
                            val out = sock.getOutputStream()
                            out.write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nConnection: close\r\n\r\n".toByteArray())
                            val packets = ByteArray(188 * 100) { if (it % 188 == 0) 0x47 else 0 }
                            while (true) out.write(packets)
                        } catch (_: IOException) {
                            upstreamClosed.countDown()
                        }
                    }
                }
            }
        }
    }

    // Actual loopback HTTP, with all upstream requests intercepted before opening a socket.
    private fun withLoopback(block: (MpvDohRouter, OkHttpClient, MutableList<Request>) -> Unit) {
        val requests = CopyOnWriteArrayList<Request>()
        val upstream = OkHttpClient.Builder().dns(fakeDns).addInterceptor { chain ->
            val request = chain.request()
            requests.add(request)
            redirects[request.url.encodedPath]?.let { target ->
                return@addInterceptor Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(302)
                    .message("Found").header("Location", target).body("".toResponseBody()).build()
            }
            val (type, body) = when (request.url.encodedPath) {
                "/master.m3u8" -> "application/vnd.apple.mpegurl" to
                    "#EXTM3U\n#EXTINF:5,\nfirst.ts\n#EXTINF:5,\nhttps://cdn.example.com/second.ts\n#EXT-X-ENDLIST\n"
                "/redirecting.m3u8" -> "application/vnd.apple.mpegurl" to "#EXTM3U\n#EXTINF:5,\nto-lan.ts\n"
                "/main.mpd" -> "application/dash+xml" to
                    """<MPD><Period><AdaptationSet><Representation><SegmentList><SegmentURL media="segment.m4s"/></SegmentList></Representation></AdaptationSet></Period></MPD>"""
                "/en.vtt" -> "text/vtt" to "WEBVTT"
                else -> "video/mp2t" to "video"
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", type).body(body.toResponseBody(type.toMediaType())).build()
        }.build()
        val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build()
        try {
            MpvDohRouter(fakeDns) { MpvProxyFixture.withUpstream(upstream) }.use {
                block(it, client, requests)
            }
        } finally {
            client.connectionPool.evictAll()
            upstream.connectionPool.evictAll()
        }
    }

    private val publicAddress = InetAddress.getByAddress(byteArrayOf(93, 12, 20, 30))
    private val privateAddress = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 5))
    private val addresses = ConcurrentHashMap(mapOf("internal.example.com" to listOf(privateAddress)))
    private val fakeDns = object : Dns {
        override fun lookup(hostname: String) = addresses[hostname] ?: listOf(publicAddress)
    }
    private val redirects = mapOf(
        "/to-lan.ts" to "http://192.168.1.1/reboot",
        "/to-loopback.ts" to "http://127.0.0.1:8080/admin",
        "/to-internal-name.ts" to "http://internal.example.com/admin",
        "/to-cdn.ts" to "https://cdn.example.com/moved.ts",
    )

    private fun connectingTo(target: SocketAddress) = object : SocketFactory() {
        override fun createSocket(): Socket = object : Socket() {
            override fun connect(endpoint: SocketAddress?, timeout: Int) = super.connect(target, timeout)
        }

        override fun createSocket(host: String?, port: Int): Socket = error("unused")
        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket = error("unused")
        override fun createSocket(host: InetAddress?, port: Int): Socket = error("unused")
        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
            error("unused")
    }

    private fun OkHttpClient.statusOf(url: String): Int {
        check(url.startsWith("http://127.0.0.1:"))
        return newCall(Request.Builder().url(url).build()).execute().use { it.code }
    }

    private fun OkHttpClient.readLocal(url: String, range: String? = null): String {
        check(url.startsWith("http://127.0.0.1:"))
        val request = Request.Builder().url(url)
        if (range != null) request.header("Range", range)
        return newCall(request.build()).execute().use {
            assertEquals(200, it.code)
            it.body.string()
        }
    }
}
