package com.dialbird.app.recording
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.*

class AuditDvrCasesHtml {
    @get:Rule val scratch=TemporaryFolder()

    @Test fun mislabeledMediaSurvivesAndJsonErrorRetriesBeforePublish() {
        val dir = scratch.newFolder()
        val playlist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:2
            #EXTINF:2.0,
            one.ts
            #EXTINF:2.0,
            two.ts
            #EXT-X-ENDLIST
        """.trimIndent().encodeToByteArray()
        val media = ByteArray(188 * 3).apply { for (i in indices step 188) this[i] = 0x47 }
        var attempts = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val (type, bytes) = when (chain.request().url.encodedPath) {
                "/index.m3u8" -> "application/vnd.apple.mpegurl" to playlist
                "/one.ts" -> "text/html" to media
                else -> "video/mp2t" to if (++attempts == 1) """{"error":"expired"}""".encodeToByteArray() else media
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", type).body(bytes.toResponseBody()).build()
        }.build()
        var clock = 10_000L
        var written = 0L
        val capture = LiveCapture(
            dir, ResolvedPlaybackRequest("https://test.invalid/index.m3u8", "test"), clock + 30_000L, client,
            onBytesWritten = { written = it }, reconnectOutageBudgetMs = 0L,
        ).apply {
            elapsedRealtimeClock = { clock }
            wallClock = { clock }
            sleepFn = { clock += it.coerceAtLeast(1L) }
        }
        capture.run()
        assertEquals(2, attempts)
        assertEquals(2L * media.size, written)
        assertContentEquals(media, dir.resolve("index-0.ts").readBytes())
        assertContentEquals(media, dir.resolve("index-1.ts").readBytes())
    }

    @Test fun htmlIsNotARecording() = assertRejectedDocument("")
    @Test fun paddedSignInPageIsNotARecording() = assertRejectedDocument("\uFEFF" + " ".repeat(1024))

    private fun assertRejectedDocument(padding: String) {
        val folder=scratch.newFolder()
        val manifest="""#EXTM3U
#EXT-X-TARGETDURATION:10
#EXT-X-MEDIA-SEQUENCE:10
#EXTINF:10.0,
a.ts
#EXT-X-ENDLIST
"""
        val html = padding + "<html><body>Sign in" + " ".repeat(64*1024) + "</body></html>"
        val client=OkHttpClient.Builder().addInterceptor { c ->
            val segment = c.request().url.encodedPath == "/a.ts"
            Response.Builder().request(c.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type",if(segment) "text/html" else "application/vnd.apple.mpegurl")
                .body((if(segment) html else manifest).toResponseBody()).build()
        }.build()
        var reported=0L
        val outcome = runCatching { LiveCapture(dir=folder,request=ResolvedPlaybackRequest("https://test.invalid/index.m3u8","test"),
                endMs=System.currentTimeMillis()+10000L,client=client,onBytesWritten={reported=it}).run() }
        assertTrue(outcome.isFailure || !outcome.getOrNull().isNullOrBlank())
        assertEquals(0L, reported)
        assertFalse(folder.resolve("index-0.ts").exists())
        assertFalse(folder.resolve("segment.tmp").exists())
    }
}
