package com.dialbird.app.recording

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class HlsTracksTest {
    @Test fun externalAudioAndFragmentByteRangesAreSelfContained() {
        val dir = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.resolve(UUID.randomUUID().toString())
        val master = """#EXTM3U
            |#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="one",NAME="Stereo",DEFAULT=YES,URI="https://audio.example/a.m3u8"
            |#EXT-X-STREAM-INF:BANDWIDTH=240000,AUDIO="one",CODECS="avc1.42e01e,mp4a.40.2"
            |video.m3u8
        """.trimMargin()
        val media = """#EXTM3U
            |#EXT-X-VERSION:7
            |#EXT-X-TARGETDURATION:2
            |#EXT-X-MAP:URI="fragments.mp4",BYTERANGE="4@0"
            |#EXTINF:2,
            |#EXT-X-BYTERANGE:4@4
            |fragments.mp4
            |#EXT-X-DISCONTINUITY
            |#EXTINF:2,
            |#EXT-X-BYTERANGE:4@8
            |fragments.mp4
            |#EXT-X-ENDLIST
        """.trimMargin()
        val requests = mutableListOf<String>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            assertEquals(if (req.url.host == "audio.example") null else "fixture", req.header("X-Provider-Key"))
            val path = req.url.encodedPath
            val range = req.header("Range")
            requests += "$path $range"
            val data = when (path) {
                "/master.m3u8" -> master
                "/video.m3u8", "/a.m3u8" -> media
                "/fragments.mp4" -> when (range) {
                    "bytes=0-3" -> "init"
                    "bytes=4-7" -> "seg1"
                    "bytes=8-11" -> "seg2"
                    else -> error("Wrong range $range")
                }
                else -> error("Wrong URL $path")
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(if (range == null) 200 else 206)
                .apply { if (range != null) header("Content-Range", "bytes " + range.removePrefix("bytes=") + "/12") }
                .message("fixture").body(data.toResponseBody()).build()
        }.build()
        try {
            LiveCapture(dir, ResolvedPlaybackRequest("https://video.example/master.m3u8", "Dialbird",
                headers = mapOf("X-Provider-Key" to "fixture")), System.currentTimeMillis()+30_000, http).run()
            val index = dir.resolve("index.m3u8").readText()
            assertTrue(index.contains("audio.m3u8"))
            assertTrue(index.contains("video.m3u8"))
            for (track in listOf("audio", "video")) {
                val list = dir.resolve("$track.m3u8").readText()
                assertTrue(list.contains("#EXT-X-MAP"))
                assertTrue(list.contains("#EXT-X-DISCONTINUITY"))
                assertFalse(list.contains("http"))
                assertEquals("init", dir.resolve("$track-init-0.mp4").readText())
                assertEquals("seg1", dir.resolve("$track-0.m4s").readText())
                assertEquals("seg2", dir.resolve("$track-1.m4s").readText())
            }
            assertEquals(2, requests.count { it == "/fragments.mp4 bytes=0-3" })
        } finally { dir.deleteRecursively() }
    }
}
