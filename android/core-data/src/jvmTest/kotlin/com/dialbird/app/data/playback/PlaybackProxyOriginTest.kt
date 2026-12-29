package com.dialbird.app.data.playback

import com.dialbird.app.closeForTest
import com.dialbird.app.data.config.PairingTls
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.util.Date
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackProxyOriginTest {
    // -------------------------------------------------------------------------
    // B080 + B081: OriginBoundPlaybackProxy DASH MPD rewriting & out-of-origin SSRF guards
    // -------------------------------------------------------------------------
    @Test
    fun originBoundPlaybackProxyRewritesDashManifestPreservesTokensAndBlocksUnsafeTargets() {
        val proxy = OriginBoundPlaybackProxy()
        try {
            val manifestBase = "https://203.0.113.20/vod/movie/manifest.mpd".toParsedHttpUrlOrNull()!!
            val session = OriginBoundPlaybackProxy.ProxySession(
                sessionId = "s-dash-1",
                allowedOrigin = OriginBoundPlaybackProxy.OriginKey.from(manifestBase),
                userAgent = "DialbirdDesktopTest/3.4.0",
                headers = mapOf("Authorization" to "Bearer secret"),
                allowPrivateLan = false,
                allowLoopback = false,
            )

            val mpd = """
                <?xml version="1.0" encoding="utf-8"?>
                <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static">
                  <Period>
                    <BaseURL>https://203.0.113.20/vod/movie/</BaseURL>
                    <AdaptationSet mimeType="video/mp4">
                      <SegmentTemplate initialization="init-${'$'}RepresentationID${'$'}.mp4" media="chunk-${'$'}RepresentationID${'$'}-${'$'}Number${'$'}.m4s" startNumber="1" />
                      <Representation id="1080p" bandwidth="4000000" />
                    </AdaptationSet>
                  </Period>
                </MPD>
            """.trimIndent()

            val rewritten = proxy.rewriteDashManifestForProxy(mpd, manifestBase, session)
            assertNotNull(rewritten)
            val body = rewritten!!
            assertTrue("Rewritten MPD must route BaseURL/SegmentTemplate through proxy", body.contains("http://127.0.0.1:${proxy.boundPort}/"))
            assertTrue("DASH template tokens must remain unmangled for libmpv", body.contains("\$RepresentationID\$") && body.contains("\$Number\$"))
            assertFalse("Raw origin URL should be replaced by proxy URL", body.contains("<BaseURL>https://203.0.113.20/vod/movie/</BaseURL>"))

            // Unsafe private-LAN / loopback / file URIs in a public MPD must be rejected/stripped
            val unsafeMpd = """
                <?xml version="1.0" encoding="utf-8"?>
                <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static">
                  <Period>
                    <BaseURL>file:///etc/passwd</BaseURL>
                    <AdaptationSet mimeType="video/mp4">
                      <SegmentTemplate initialization="http://169.254.169.254/init.mp4" media="http://192.168.1.50/seg-${'$'}Number${'$'}.m4s" startNumber="1" />
                    </AdaptationSet>
                  </Period>
                </MPD>
            """.trimIndent()
            val annotatedMpd = unsafeMpd.replace(
                "<Period>",
                """<Period xmlns:a="urn:example" a:href="unsupported:annotation" z="keep">""",
            )
            val blocked = proxy.rewriteDashManifestForProxy(annotatedMpd, manifestBase, session)
            assertNotNull(blocked)
            val sanitized = blocked!!
            assertFalse(sanitized.contains("unsupported:annotation"))
            assertTrue(sanitized.contains("z=\"keep\""))
            assertFalse("Blocked MPD must not proxy file://", sanitized.contains("file://"))
            assertFalse("Blocked MPD must not proxy 169.254.169.254", sanitized.contains("169.254.169.254"))
            assertFalse("Blocked MPD must not proxy private 192.168.1.50 from public origin", sanitized.contains("192.168.1.50"))
            assertFalse(sanitized.contains("http://127.0.0.1"))
        } finally {
            proxy.close()
        }
    }

    // -------------------------------------------------------------------------
    @Test
    fun proxyRejectsDoctypeBeforeServingDashManifest() {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/test.mpd") { exchange ->
            val body = "<!DOCTYPE MPD><MPD/>".toByteArray()
            exchange.responseHeaders.set("Content-Type", "application/dash+xml")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            OriginBoundPlaybackProxy().use { proxy ->
                val upstream = "http://127.0.0.1:${server.address.port}/test.mpd"
                val target = proxy.registerSession(upstream, "test", emptyMap(), allowPrivateLan = true)
                val conn = java.net.URI(target).toURL().openConnection() as java.net.HttpURLConnection
                try {
                    org.junit.Assert.assertEquals(502, conn.responseCode)
                } finally {
                    conn.disconnect()
                }
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun headReportsRepresentationMetadataWithoutParsingAbsentManifestBody() {
        val upstream = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        upstream.createContext("/") { exchange ->
            exchange.use {
                val contentType = when {
                    it.requestURI.path.endsWith(".mpd") -> "application/dash+xml"
                    it.requestURI.path.endsWith(".m3u8") -> "application/vnd.apple.mpegurl"
                    else -> "video/mp2t"
                }
                it.responseHeaders.set("Content-Type", contentType)
                it.responseHeaders.set("Content-Length", "321")
                it.sendResponseHeaders(if (it.requestMethod == "HEAD") 200 else 405, -1)
            }
        }
        upstream.start()
        try {
            OriginBoundPlaybackProxy().use { proxy ->
                for ((file, expectedSize) in listOf("live.mpd" to -1L, "live.m3u8" to -1L, "part.ts" to 321L)) {
                    val url = "http://127.0.0.1:${upstream.address.port}/$file"
                    val route = proxy.registerSession(url, "test", emptyMap(), allowPrivateLan = true)
                    val conn = java.net.URI(route).toURL().openConnection() as java.net.HttpURLConnection
                    try {
                        conn.requestMethod = "HEAD"
                        org.junit.Assert.assertEquals(200, conn.responseCode)
                        org.junit.Assert.assertEquals(expectedSize, conn.contentLengthLong)
                        conn.inputStream.use { org.junit.Assert.assertEquals(-1, it.read()) }
                    } finally {
                        conn.disconnect()
                    }
                }
            }
        } finally {
            upstream.stop(0)
        }
    }

    @Test
    fun proxyVerifiesRewrittenTlsOriginAgainstCertificateSubjectAlternativeName() {
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        val address = InetAddress.getByName("127.0.0.1")
        val certificateHost = "127.0.0.2"
        val now = System.currentTimeMillis()
        val cert = PairingTls.signSelfSignedIpSanCert(
            pair.private, pair.public.encoded, Date(now - 60_000L), Date(now + 3_600_000L),
            InetAddress.getByName(certificateHost),
        )
        val keys = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setKeyEntry("server", pair.private, charArrayOf(), arrayOf(cert))
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(keys, charArrayOf())
        }
        val trust = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setCertificateEntry("server", cert)
        }
        val tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(trust)
        }.trustManagers.filterIsInstance<X509TrustManager>().single()
        val tls = SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, arrayOf(tm), null) }
        val server = HttpsServer.create(InetSocketAddress(address, 0), 0).apply {
            httpsConfigurator = HttpsConfigurator(tls)
            createContext("/") { exchange -> exchange.use { it.sendResponseHeaders(200, -1L) } }
            start()
        }
        try {
            val client = OkHttpClient.Builder().sslSocketFactory(tls.socketFactory, tm).build()
            try {
                OriginBoundPlaybackProxy(client).use { proxy ->
                    val url = "https://127.0.0.1:${server.address.port}/part.ts"
                    for ((host, expected) in listOf(certificateHost to 200, "127.0.0.3" to 502)) {
                        val route = proxy.registerSession(url, "test", emptyMap(), allowPrivateLan = true, verifyHost = host)
                        val connection = java.net.URI(route).toURL().openConnection() as java.net.HttpURLConnection
                        try {
                            org.junit.Assert.assertEquals(expected, connection.responseCode)
                        } finally {
                            connection.disconnect()
                        }
                    }
                }
            } finally {
                client.closeForTest()
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun originBoundPlaybackProxyAcceptsEquivalentVerifiedPlexOriginAndRejectsMismatchedHosts() {
        val allowedIpUrl = "https://192.168.1.50:32400/library/parts/10/file.mkv".toParsedHttpUrlOrNull()!!
        val allowedOrigin = OriginBoundPlaybackProxy.OriginKey.from(allowedIpUrl)
        val verifyHost = "192-168-1-50.deadbeef12345678.plex.direct"
        val session = OriginBoundPlaybackProxy.ProxySession(
            sessionId = "plex-eq-1",
            allowedOrigin = allowedOrigin,
            userAgent = "DialbirdDesktopTest/3.4.0",
            headers = mapOf("X-Plex-Token" to "tok-1"),
            allowPrivateLan = true,
            allowLoopback = false,
            verifyHost = verifyHost,
        )

        val matchingRedirect = "https://192-168-1-50.deadbeef12345678.plex.direct:32400/library/parts/10/file.mkv".toParsedHttpUrlOrNull()!!
        val wrongIpPlexDirect = "https://192-168-1-99.deadbeef12345678.plex.direct:32400/library/parts/10/file.mkv".toParsedHttpUrlOrNull()!!
        val unverifiedOtherHost = "https://192.168.1.99:32400/library/parts/10/file.mkv".toParsedHttpUrlOrNull()!!

        assertTrue(OriginBoundPlaybackProxy.isAllowedUpstreamUrl(matchingRedirect, session))
        assertTrue(OriginBoundPlaybackProxy.shouldForwardAuthHeaders(allowedOrigin, matchingRedirect.toString(), verifyHost))

        assertFalse(OriginBoundPlaybackProxy.isAllowedUpstreamUrl(wrongIpPlexDirect, session))
        assertFalse(OriginBoundPlaybackProxy.shouldForwardAuthHeaders(allowedOrigin, wrongIpPlexDirect.toString(), verifyHost))
        assertFalse(OriginBoundPlaybackProxy.isAllowedUpstreamUrl(unverifiedOtherHost, session))
        assertFalse(OriginBoundPlaybackProxy.shouldForwardAuthHeaders(allowedOrigin, unverifiedOtherHost.toString(), verifyHost))
    }

    @Test
    fun originBoundProxyForwardsAuthSameOriginAndBlocksCrossPortLanRedirectsAndHls() {
        val originARecordedHeaders = CopyOnWriteArrayList<Pair<String, Map<String, String>>>()
        val originBRecordedHeaders = CopyOnWriteArrayList<Pair<String, Map<String, String>>>()
        val running = AtomicBoolean(true)

        val serverB = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val portB = serverB.localPort
        val serverA = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val portA = serverA.localPort

        val connPool = Executors.newCachedThreadPool { r ->
            Thread(r, "origin-proxy-test-conn").apply { isDaemon = true }
        }

        fun startHttpServer(
            socket: ServerSocket,
            handler: (path: String, headers: Map<String, String>) -> Triple<Int, String, String>,
        ): Thread = Thread {
            while (running.get() && !socket.isClosed) {
                val sock = runCatching { socket.accept() }.getOrNull() ?: break
                connPool.execute {
                    sock.use { client ->
                        client.soTimeout = 3_000
                        val reader = client.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        val reqLine = reader.readLine() ?: return@use
                        val path = reqLine.split(' ').getOrNull(1).orEmpty()
                        val hdrs = LinkedHashMap<String, String>()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            val idx = line.indexOf(':')
                            if (idx > 0) {
                                hdrs[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                            }
                        }
                        val (code, extraHdrs, body) = handler(path, hdrs)
                        val bodyBytes = body.toByteArray(Charsets.UTF_8)
                        val reason = when (code) {
                            200 -> "OK"
                            302 -> "Found"
                            else -> "Error"
                        }
                        val resp = buildString {
                            append("HTTP/1.1 $code $reason\r\n")
                            append("Content-Length: ${bodyBytes.size}\r\n")
                            append(extraHdrs)
                            append("Connection: close\r\n\r\n")
                        }
                        val out = client.getOutputStream()
                        out.write(resp.toByteArray(Charsets.ISO_8859_1))
                        out.write(bodyBytes)
                        out.flush()
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        val threadB = startHttpServer(serverB) { path, hdrs ->
            originBRecordedHeaders.add(path to hdrs)
            Triple(200, "Content-Type: video/mp2t\r\n", "CROSS_ORIGIN_SEGMENT")
        }
        val threadA = startHttpServer(serverA) { path, hdrs ->
            originARecordedHeaders.add(path to hdrs)
            when (path) {
                "/master.m3u8" -> {
                    val m3u8 = """
                        #EXTM3U
                        #EXT-X-KEY:METHOD=AES-128,URI="key.bin"
                        #EXT-X-MAP:URI="init.mp4"
                        #EXTINF:4.0,
                        same_seg.ts
                        #EXTINF:4.0,
                        http://127.0.0.1:$portB/cdn_seg.ts
                        #EXTINF:4.0,
                        file:///etc/passwd
                        #EXTINF:4.0,
                        lua:os.execute("id")
                    """.trimIndent()
                    Triple(200, "Content-Type: application/vnd.apple.mpegurl\r\n", m3u8)
                }
                "/redirect_to_b" -> {
                    Triple(302, "Location: http://127.0.0.1:$portB/redirected.ts\r\n", "")
                }
                else -> {
                    Triple(200, "Content-Type: application/octet-stream\r\n", "SAME_ORIGIN:$path")
                }
            }
        }

        val proxy = OriginBoundPlaybackProxy()
        val httpClient = OkHttpClient()
        try {
            // Pure origin normalization unit checks
            val httpDefaultOrigin = OriginBoundPlaybackProxy.OriginKey.fromUrl("http://Example.COM:80/live.m3u8")!!
            assertTrue(OriginBoundPlaybackProxy.shouldForwardAuthHeaders(httpDefaultOrigin, "http://example.com/other/seg.ts"))
            assertFalse(OriginBoundPlaybackProxy.shouldForwardAuthHeaders(httpDefaultOrigin, "https://example.com/other/seg.ts"))
            assertFalse(OriginBoundPlaybackProxy.shouldForwardAuthHeaders(httpDefaultOrigin, "http://example.com:8080/other/seg.ts"))
            assertFalse(OriginBoundPlaybackProxy.shouldForwardAuthHeaders(httpDefaultOrigin, "http://cdn.example.com/other/seg.ts"))

            val headers = mapOf(
                "Authorization" to "Bearer top-secret-token",
                "Cookie" to "sid=secret_cookie",
                "X-Plex-Token" to "plex-secret-xyz",
                "X-Custom-Trace" to "trace-123",
            )

            // 1. Fetch HLS playlist via proxy -> auth sent to Origin A; playlist rewritten & unsafe schemes stripped.
            val proxyMasterUrl = proxy.registerSession(
                targetUrl = "http://127.0.0.1:$portA/master.m3u8",
                userAgent = "DialbirdTest/3.4",
                headers = headers,
                allowPrivateLan = true,
            )
            val rewrittenPlaylist = httpClient.newCall(Request.Builder().url(proxyMasterUrl).build()).execute().use { resp ->
                assertEquals(200, resp.code)
                resp.body!!.string()
            }
            assertFalse("file:// must be stripped from rewritten playlist", rewrittenPlaylist.contains("file://"))
            assertFalse("lua: must be stripped from rewritten playlist", rewrittenPlaylist.contains("lua:"))

            // Fetch every rewritten proxy URL in the playlist (key.bin, init.mp4, same_seg.ts).
            val proxyFetchUrls = Regex("""http://127\.0\.0\.1:\d+/[^\s"]+""")
                .findAll(rewrittenPlaylist)
                .map { it.value }
                .toList()
            assertEquals("Expected key, init and same-origin segment", 3, proxyFetchUrls.size)
            for (u in proxyFetchUrls) {
                httpClient.newCall(Request.Builder().url(u).build()).execute().use { resp ->
                    assertEquals(200, resp.code)
                }
            }

            // Origin A received all auth headers on master + key + init + same_seg
            assertEquals(4, originARecordedHeaders.size)
            for ((path, reqHdrs) in originARecordedHeaders) {
                assertEquals("Bearer top-secret-token", reqHdrs["authorization"])
                assertEquals("sid=secret_cookie", reqHdrs["cookie"])
                assertEquals("plex-secret-xyz", reqHdrs["x-plex-token"])
                assertEquals("trace-123", reqHdrs["x-custom-trace"])
                assertEquals("DialbirdTest/3.4", reqHdrs["user-agent"])
            }

            assertTrue(originBRecordedHeaders.isEmpty())

            val proxyRedirectUrl = proxy.registerSession(
                targetUrl = "http://127.0.0.1:$portA/redirect_to_b",
                userAgent = "DialbirdTest/3.4",
                headers = headers,
                allowPrivateLan = true,
            )
            httpClient.newCall(Request.Builder().url(proxyRedirectUrl).build()).execute().use { resp ->
                assertEquals(403, resp.code)
            }
            assertTrue(originBRecordedHeaders.isEmpty())
        } finally {
            running.set(false)
            httpClient.closeForTest()
            proxy.close()
            runCatching { serverA.close() }
            runCatching { serverB.close() }
            runCatching { threadA.join(500L) }
            runCatching { threadB.join(500L) }
            connPool.shutdownNow()
            connPool.awaitTermination(2, TimeUnit.SECONDS)
        }
    }
}
