package com.dialbird.app.windows.desktop

import com.dialbird.app.data.config.PairingTls
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.SlotErrorEvent
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.windows.desktop.player.LibMpvPlaybackEngine
import com.dialbird.app.windows.desktop.player.OriginBoundPlaybackProxy
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.util.Date
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import okhttp3.OkHttpClient
import java.util.concurrent.CopyOnWriteArrayList

class V340GoGreenDesktopTest {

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
            server.stop(0)
        }
    }

    // B085: LibMpvPlaybackEngine permits files inside extraAllowedLocalRootsProvider & blocks outside files
    // -------------------------------------------------------------------------
    @Test
    fun libMpvPlaybackEngineAllowsConfiguredExtraLocalRootAndBlocksArbitrarySibling() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-gogreen-b085-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val customDvrDir = File(tempDir, "custom-dvr-share").apply { mkdirs() }
        val customFile = File(customDvrDir, "allowed_rec.ts").apply { writeBytes(ByteArray(188) { 0x47 }) }
        val outsideDir = File(tempDir, "outside-secret").apply { mkdirs() }
        val outsideFile = File(outsideDir, "unauthorized.ts").apply { writeBytes(ByteArray(188) { 0x47 }) }

        val slotErrors = CopyOnWriteArrayList<SlotErrorEvent>()
        val engine = LibMpvPlaybackEngine(
            paths = paths,
            extraAllowedLocalRootsProvider = { listOf(customDvrDir) },
        )
        engine.addListener(
            object : PlaybackEngineListener {
                override fun onSlotError(slotId: Int, event: SlotErrorEvent) {
                    slotErrors.add(event)
                }
            },
        )
        try {
            val slot = engine.acquireSlot(0)
            engine.setSurfaceViewportSize(0, 640, 360)

            // 1. Arbitrary file outside recordingsDir/downloadsDir/extraAllowedLocalRootsProvider must be blocked at URL gate
            slot.open(
                request = ResolvedPlaybackRequest(
                    url = outsideFile.absolutePath,
                    userAgent = "DialbirdDesktopTest/3.4.0",
                ),
                config = SlotPlaybackConfig(channelId = "outside-test", isLive = false, playWhenReady = false),
            )
            kotlinx.coroutines.withTimeout(5_000L) {
                while (slotErrors.none { it.localizedMessage?.contains("Blocked playback URL scheme") == true }) {
                    kotlinx.coroutines.yield()
                }
            }
            assertTrue(
                "Outside file must be blocked with URL scheme error: $slotErrors",
                slotErrors.any { it.localizedMessage?.contains("Blocked playback URL scheme") == true },
            )

            // 2. File inside extraAllowedLocalRootsProvider passes the verified-local-file check
            slotErrors.clear()
            slot.open(
                request = ResolvedPlaybackRequest(
                    url = customFile.absolutePath,
                    userAgent = "DialbirdDesktopTest/3.4.0",
                ),
                config = SlotPlaybackConfig(channelId = "custom-dvr-test", isLive = false, playWhenReady = false),
            )
            assertFalse(
                "Custom DVR root file must NOT be rejected by the URL allowlist gate: ${engine.slots.value[0]?.errorMessage}",
                engine.slots.value[0]?.errorMessage?.contains("Blocked playback URL scheme") == true,
            )
            assertFalse(
                "Custom DVR root file must NOT be rejected by the URL allowlist gate: $slotErrors",
                slotErrors.any { it.localizedMessage?.contains("Blocked playback URL scheme") == true },
            )
        } finally {
            engine.releaseAll()
            tempDir.deleteRecursively()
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
}
