package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.EpgProgramEntity
import kotlinx.coroutines.runBlocking
import okio.Buffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IngestBoundaryRegressionTest {
    @Test fun providerCategoryErrorsAndTitlesBeyondThePageLimit() {
        for (key in listOf("user_info", "error")) {
            assertFailsWith<java.io.IOException> {
                XtreamClient.parseCategoriesMap(Buffer().writeUtf8("""{"$key":{}}"""))
            }
        }
        fun catalog(field: String): Buffer = Buffer().writeUtf8(
            (1..2505).joinToString(prefix = "[", postfix = "]") {
                """{"name":"Name $it","$field":$it,"category_id":"42"}"""
            },
        )
        val movie = XtreamClient.parseVodStreams(catalog("stream_id"), "s", "42", "Film", maxItems = 5, wantedId = "2505")
        val series = XtreamClient.parseSeriesList(catalog("series_id"), "s", "42", "Show", maxItems = 5, wantedId = "2505")
        assertEquals("Name 2505", movie.items.single().title)
        assertEquals("Name 2505", series.items.single().title)
    }

    @Test fun mixedEncodingOversizeAndLanLogoScope() = runBlocking {
        val host = "http://192.168.1.20:8000"
        val ctx = StreamUrlResolver.buildRedactionContext("s", SourceSecrets(playlistUrl = "$host/list"))
        val playlist = Buffer().writeUtf8("#EXTM3U\n#EXTINF:-1,Bad\n" + "x".repeat(70_000) + "\r\n")
            .writeUtf8("""#EXTINF:-1 tvg-logo="$host/good.png",Caf""").writeByte(0xe9)
            .writeUtf8("\n$host/1\n")
            .writeUtf8("""#EXTINF:-1 tvg-logo="http://192.168.1.21:8000/bad.png",東京""")
            .writeUtf8("\n$host/2\n")
        val names = mutableListOf<String>()
        val logos = mutableListOf<String>()
        M3uStreamParser.parseStreamingWithCommunityFallbackAsync(
            playlist, ctx, allowPrivateLan = true, lanOrigin = XtreamClient.lanPinForUrl(host),
        ) {
            names.add(it.title)
            logos.add(it.logoUrl.orEmpty())
        }
        assertEquals(listOf("Café", "東京"), names)
        assertEquals(listOf("$host/good.png", ""), logos)
    }

    @Test fun openProgrammeUsesNextStartAndRatingIconIsNotArtwork() {
        val xml = """<tv>
            <programme channel="a" start="20260202130000 GMT"><title>First</title>
              <rating><icon src="https://example.com/r.png"/><value>G</value></rating>
              <star-rating><icon src="https://example.com/star.png"/></star-rating>
              <icon src="https://example.com/show.png"/></programme>
            <programme channel="b" start="20260202131000 UTC"><title>Other</title></programme>
            <programme channel="a" start="20260202133000 +0000"><title>Next</title></programme>
        </tv>"""
        val rows = mutableListOf<EpgProgramEntity>()
        XmltvStreamParser.parseAndStreamBatches(Buffer().writeUtf8(xml), "s", setOf("a", "b"), 0, Long.MAX_VALUE,
            batchSize = 1) { rows.addAll(it) }
        val first = rows.single { it.title == "First" }
        assertEquals(1800L, first.endEpochSec - first.startEpochSec)
        assertEquals("https://example.com/show.png", first.iconUrl)
        assertEquals(3, rows.size)
        assertTrue(rows.all { it.endEpochSec > it.startEpochSec })
        assertFailsWith<java.io.IOException> { XmlCharsetSniffer.resolveCharsetName("shift_jis") }
    }

    @Test fun okHttpCallDeadlineIsNotRetriedAsSocketAbort() {
        val error = java.io.InterruptedIOException("timeout").apply { initCause(java.net.SocketException("closed")) }
        assertEquals(SyncStringKey.ERR_PROVIDER_TIMEOUT, platformClassifySyncNetworkError(error))
        assertFalse(platformIsTransientSyncStreamAbort(error))
    }
}
