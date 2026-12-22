package com.dialbird.app.player

import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.player.api.ExternalSubtitleConfig
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.CopyOnWriteArrayList

class MpvDohRouterTest {
    private val main = ResolvedPlaybackRequest(
        url = "https://media.example.com/master.m3u8?fixture=hidden",
        userAgent = "ExamplePlayer",
        headers = mapOf("Authorization" to "Bearer fixture", "Cookie" to "session=fixture"),
    )
    private val subtitle = ExternalSubtitleConfig("https://media.example.com/en.vtt", "text/vtt")
    private val cdnSubtitle = subtitle.copy(url = "https://cdn.example.com/en.vtt")

    @Test fun disabledOrPrivatePlaybackDoesNotStartServer() {
        MpvDohRouter { error("No server expected") }.use { router ->
            assertNull(router.register(main, listOf(subtitle), enabled = false))
            listOf(
                "http://127.0.0.1:55555/private",
                "http://192.168.1.10/media",
                "https://192-168-1-10.example.plex.direct/movie",
                "http://nas.local/movie",
                "file:///fixture.ts",
                "udp://239.0.0.1:1234",
            ).forEach { url ->
                assertNull(url, router.register(main.copy(url = url), emptyList(), enabled = true))
            }
        }
    }

    @Test fun hlsAndSidecarsKeepCredentialsAtOriginAndRevokeTogether() {
        withLoopback { router, client, requests ->
            val session = checkNotNull(router.register(main, listOf(subtitle, cdnSubtitle), enabled = true))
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
            checkNotNull(router.register(dash, emptyList(), enabled = true)).use { session ->
                val manifest = client.readLocal(session.request.url)
                val media = manifest.substringAfter("media=\"").substringBefore('"').replace("&amp;", "&")
                assertTrue(media.startsWith("http://127.0.0.1:"))
                assertEquals("video", client.readLocal(media))
                assertEquals("/segment.m4s", requests.last().url.encodedPath)
                assertEquals("Bearer fixture", requests.last().header("Authorization"))
            }
        }
    }

    // Actual loopback HTTP, with all upstream requests intercepted before opening a socket.
    private fun withLoopback(block: (MpvDohRouter, OkHttpClient, List<Request>) -> Unit) {
        val requests = CopyOnWriteArrayList<Request>()
        val fakeDns = object : Dns {
            override fun lookup(hostname: String) = listOf(InetAddress.getByAddress(byteArrayOf(93, 12, 20, 30)))
        }
        val upstream = OkHttpClient.Builder().dns(fakeDns).addInterceptor { chain ->
            val request = chain.request()
            requests.add(request)
            val (type, body) = when (request.url.encodedPath) {
                "/master.m3u8" -> "application/vnd.apple.mpegurl" to
                    "#EXTM3U\n#EXTINF:5,\nfirst.ts\n#EXTINF:5,\nhttps://cdn.example.com/second.ts\n#EXT-X-ENDLIST\n"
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
            MpvDohRouter { MpvProxyFixture.withUpstream(upstream) }.use {
                block(it, client, requests)
            }
        } finally {
            client.connectionPool.evictAll()
            upstream.connectionPool.evictAll()
        }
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
