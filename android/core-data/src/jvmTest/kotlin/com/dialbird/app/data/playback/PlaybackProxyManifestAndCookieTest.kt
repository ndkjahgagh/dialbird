package com.dialbird.app.data.playback

import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackProxyManifestAndCookieTest {
    @Test
    fun m226_playbackProxyCookieJarPersistsSameOriginAndBlocksCrossOriginOrInsecureLeaks() {
        val jar = ProxyTrustStore.PlaybackProxyCookieJar(maxCookies = 16)
        val originA = "https://cdn-a.example.com/hls/master.m3u8".toHttpUrl()
        val segmentA = "https://cdn-a.example.com/hls/seg001.ts".toHttpUrl()
        val insecureA = "http://cdn-a.example.com/hls/seg001.ts".toHttpUrl()
        val originB = "https://cdn-b.example.com/hls/seg001.ts".toHttpUrl()

        val sessionCookie = Cookie.parse(originA, "hdntl=tok123; Path=/hls; Secure; HttpOnly")!!
        jar.saveFromResponse(originA, listOf(sessionCookie))

        val loadedA = jar.loadForRequest(segmentA)
        assertEquals(1, loadedA.size)
        assertEquals("hdntl", loadedA.single().name)
        assertEquals("tok123", loadedA.single().value)

        assertTrue("Secure cookie must not leak over HTTP", jar.loadForRequest(insecureA).isEmpty())
        assertTrue("Cookie must not leak to different origin", jar.loadForRequest(originB).isEmpty())

        val sibling = "https://cdn-a.example.com:8443/hls/seg001.ts".toHttpUrl()
        val domainCookie = Cookie.parse(originA, "token=A; Domain=example.com; Path=/")!!
        jar.saveFromResponse(originA, listOf(domainCookie))
        assertTrue(jar.loadForRequest(sibling).isEmpty())
        assertTrue(jar.loadForRequest(originB).isEmpty())
        assertTrue(jar.loadForRequest(insecureA).isEmpty())
        jar.saveFromResponse(originB, listOf(Cookie.parse(originB, "token=B; Domain=example.com; Path=/")!!))
        assertEquals("A", jar.loadForRequest(segmentA).single { it.name == "token" }.value)
        assertEquals("B", jar.loadForRequest(originB).single().value)
        jar.clear()
        assertTrue(jar.loadForRequest(segmentA).isEmpty())
    }

    @Test
    fun dashSharedTemplateUsesEachRepresentationBase() {
        val session = OriginBoundPlaybackProxy.ProxySession(
            sessionId = "s1", allowedOrigin = OriginBoundPlaybackProxy.OriginKey.fromUrl("https://media.example.com/")!!,
            userAgent = "Test", headers = emptyMap(), allowPrivateLan = false, allowLoopback = false,
        )
        val rewrite = ProxyManifestRewriter(
            buildQueryFetchUrl = { _, url, _ -> "proxy:$url" },
            buildDashTemplateFetchUrl = { _, base, suffix, _ -> "proxy:$base$suffix" },
            onManifestTarget = { _, _ -> },
        )
        val manifest = """<MPD><Period><AdaptationSet>
            <SegmentTemplate media="seg-${'$'}Number${'$'}.m4s" initialization="start.mp4" duration="1"/>
            <Representation id="a"><BaseURL>low/</BaseURL></Representation>
            <Representation id="b"><BaseURL>high/</BaseURL></Representation>
        </AdaptationSet></Period></MPD>"""
        val result = requireNotNull(rewrite.rewriteDashManifestForProxy(
            manifest, "https://media.example.com/video/index.mpd".toParsedHttpUrlOrNull()!!, session,
        ))
        for (dir in listOf("low", "high")) {
            assertTrue(result.contains("/video/$dir/seg-"))
            assertTrue(result.contains("/video/$dir/start.mp4"))
        }
    }

    @Test
    fun m03_plsRewrittenAndBlockedMpvPlaylistsDetected() {
        val session = OriginBoundPlaybackProxy.ProxySession(
            sessionId = "s1",
            allowedOrigin = OriginBoundPlaybackProxy.OriginKey.fromUrl("http://radio.example.com:80/")!!,
            userAgent = "Dialbird/Test",
            headers = emptyMap(),
            allowPrivateLan = false,
            allowLoopback = false,
        )
        val rewriter = ProxyManifestRewriter(
            buildQueryFetchUrl = { sid, url, _ -> "http://127.0.0.1:9999/tok/fetch?s=$sid&u=$url" },
            buildDashTemplateFetchUrl = { _, _, _, _ -> error("unused") },
            onManifestTarget = { _, _ -> },
        )
        val pls = """
            [playlist]
            File1=http://radio.example.com/live.mp3
            File2=http://192.168.1.1/admin
            Title1=Good Radio
            NumberOfEntries=2
        """.trimIndent()
        val rewritten = rewriter.rewritePlsPlaylistForProxy(
            manifestText = pls,
            playlistBaseUrl = "http://radio.example.com/stream.pls".toParsedHttpUrlOrNull()!!,
            session = session,
        )
        assertNotNull(rewritten)
        val out = rewritten!!
        assertTrue("http://127.0.0.1:9999/tok/fetch?s=s1&u=http://radio.example.com/live.mp3" in out)
        assertFalse("192.168.1.1" in out)
        assertTrue("NumberOfEntries=1" in out)

        assertTrue(ProxyManifestRewriter.looksLikeBlockedMpvPlaylistText("[reference]\nRef1=http://192.168.1.1/x"))
        assertTrue(ProxyManifestRewriter.looksLikeBlockedMpvPlaylistText("[InternetShortcut]\nURL=http://192.168.1.1/x"))
        assertTrue(ProxyManifestRewriter.looksLikeBlockedMpvPlaylistText("# mpv EDL v0\nhttp://192.168.1.1/x"))
        assertTrue(
            ProxyManifestRewriter.looksLikeHeaderlessPlaylistText(
                "http://192.168.1.1/stream\n".toByteArray(),
                "http://192.168.1.1/stream\n",
            ),
        )
        assertFalse(
            ProxyManifestRewriter.looksLikeHeaderlessPlaylistText(
                byteArrayOf(0x47, 0x40, 0x00, 0x10),
                "G@\u0000\u0010",
            ),
        )
    }

    @Test
    fun m226_mergeCookieHeadersPreservesConfiguredAndAppendsSessionCookies() {
        val url = "https://cdn.example.com/live/master.m3u8".toHttpUrl()
        val c1 = Cookie.parse(url, "hdntl=fromJar; Path=/live; Secure")!!
        val c2 = Cookie.parse(url, "sid=overrideAttempt; Path=/live; Secure")!!
        val merged = OriginBoundPlaybackProxy.mergeCookieHeaders("sid=configured; foo=bar", listOf(c1, c2))
        assertEquals("sid=configured; foo=bar; hdntl=fromJar", merged)
    }
}
