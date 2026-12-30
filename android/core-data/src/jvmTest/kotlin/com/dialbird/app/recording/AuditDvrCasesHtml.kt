package com.dialbird.app.recording
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.*

class AuditDvrCasesHtml {
    @get:Rule val scratch=TemporaryFolder()
    @Test fun htmlIsNotARecording() {
        val folder=scratch.newFolder()
        val manifest="""#EXTM3U
#EXT-X-TARGETDURATION:10
#EXT-X-MEDIA-SEQUENCE:10
#EXTINF:10.0,
a.ts
#EXT-X-ENDLIST
"""
        val html = "<html><body>Sign in" + " ".repeat(64*1024) + "</body></html>"
        val client=OkHttpClient.Builder().addInterceptor { c ->
            val segment = c.request().url.encodedPath == "/a.ts"
            Response.Builder().request(c.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type",if(segment) "text/html" else "application/vnd.apple.mpegurl")
                .body((if(segment) html else manifest).toResponseBody()).build()
        }.build()
        var reported=0L
        val result=runCatching { LiveCapture(dir=folder,request=ResolvedPlaybackRequest("https://test.invalid/index.m3u8","test"),
                endMs=System.currentTimeMillis()+10000L,client=client,onBytesWritten={reported=it}).run() }
        assertFalse(result.isSuccess && result.getOrNull().isNullOrBlank() && reported>=Recording.MIN_VALID_TS_BYTES,
            "No warning and $reported bytes of HTML counted as recorded media. Files "+folder.listFiles()?.map { it.name })
    }
}
