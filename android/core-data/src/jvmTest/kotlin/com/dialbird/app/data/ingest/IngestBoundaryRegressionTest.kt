package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.vod.IptvVodRepository
import com.dialbird.app.vod.VodKind
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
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

    private fun titlesOf(entries: String, end: String = "</tv>"): List<String> {
        val titles = mutableListOf<String>()
        XmltvStreamParser.parseAndStreamBatches(
            Buffer().writeUtf8("<tv>$entries$end"), "s", setOf("a"), 0, Long.MAX_VALUE,
        ) { batch -> batch.mapTo(titles) { it.title } }
        return titles
    }

    private fun entry(hour: Int, content: String, end: String = "</programme>") =
        "<programme channel=\"a\" start=\"202602021${hour}0000 +0000\" stop=\"202602021${hour}3000 +0000\">$content$end"

    @Test fun aDamagedGuideEntryCostsOnlyItself() {
        val good = entry(5, "<title>Good</title>")
        for (damaged in listOf(
            entry(1, "<title>Open"),
            entry(1, "<title>Stray</title></desc>"),
            entry(1, "<title>Never closed</title>", end = ""),
            entry(1, "<title>I <3 this</title>"),
            "<channel id=\"a\"><display-name>A",
        )) {
            assertEquals(listOf("Good"), titlesOf(damaged + good), damaged)
            assertEquals(listOf("Good"), titlesOf(good + damaged + entry(6, "")), damaged)
        }
        assertEquals(listOf("Good"), titlesOf(entry(1, "<title>Open").repeat(100) + good))
        assertFailsWith<java.io.IOException> { titlesOf(entry(1, "<title>Open").repeat(101) + good) }
        assertFailsWith<java.io.IOException> { titlesOf(good + entry(1, "<title>Cut off", end = ""), end = "") }
        assertFailsWith<java.io.IOException> { titlesOf(good + entry(1, "<title>Cut off", end = "")) }
    }

    @Test fun skippedTextEndsExactlyAtTheNextTag() {
        // Unwanted text and CDATA of every length around the 8192-character read buffer.
        val wanted = entry(5, "<title>Good</title>")
        for (length in 8_000..8_200) {
            val filler = "x".repeat(length)
            assertEquals(listOf("Good"), titlesOf("$filler &amp; ]$wanted"))
            assertEquals(listOf("Good"), titlesOf("<note><![CDATA[$filler]] ]>]]]></note>$wanted"))
        }
        assertEquals(listOf("A & B"), titlesOf(entry(1, "<title>A &amp; B</title><credits>x &bogus</credits>")))
        assertFailsWith<java.io.IOException> { titlesOf("<![CDATA[open]]", end = "") }
    }

    @Test fun okHttpCallDeadlineIsNotRetriedAsSocketAbort() {
        val error = java.io.InterruptedIOException("timeout").apply { initCause(java.net.SocketException("closed")) }
        assertEquals(SyncStringKey.ERR_PROVIDER_TIMEOUT, platformClassifySyncNetworkError(error))
        assertFalse(platformIsTransientSyncStreamAbort(error))
    }

    @Test fun lanM3uVodPreservesConfiguredOriginPostersAndStripsOtherLanHosts() = runBlocking {
        val host = "http://192.168.1.20:8000"
        val m3u = """
            #EXTM3U
            #EXTINF:-1 group-title="Movies" tvg-logo="$host/movie.png",LAN Movie (2026)
            $host/movies/film.mp4
            #EXTINF:-1 group-title="Movies" tvg-logo="http://192.168.1.21:8000/evil.png",Other LAN Movie (2026)
            $host/movies/other.mp4
            #EXTINF:-1 group-title="Series" tvg-logo="$host/series.png",LAN Show S01E01
            $host/series/ep1.mkv
            #EXTINF:-1 group-title="Series" tvg-logo="http://192.168.1.21:8000/evil-ep.png",Other LAN Show S01E01
            $host/series/other_ep1.mkv
        """.trimIndent()
        val okHttp = IptvHttpClient.createGuardedClient(defaultAllowPrivateLan = true)
            .newBuilder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(m3u.toResponseBody("application/x-mpegURL".toMediaType()))
                    .build()
            }
            .build()
        val repo = IptvVodRepository(httpClient = IptvHttpClient(okHttp))
        val source = PlaylistSourceEntity(
            id = "src-lan-vod",
            name = "LAN M3U",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = "KEEP_GROUPS",
            enabled = true,
        )
        val secrets = SourceSecrets(playlistUrl = "$host/vod.m3u")
        val movies = repo.getItemsAsync(source, secrets, VodKind.MOVIE, "Movies", "Movies", globalDefaultUserAgent = "DialbirdTest/1.0").items
        assertEquals(2, movies.size)
        assertEquals("$host/movie.png", movies.single { it.title.startsWith("LAN Movie") }.posterUrl)
        assertEquals("", movies.single { it.title.startsWith("Other LAN Movie") }.posterUrl)

        val series = repo.getItemsAsync(source, secrets, VodKind.SERIES, "Series", "Series", globalDefaultUserAgent = "DialbirdTest/1.0").items
        assertEquals(2, series.size)
        val lanShow = series.single { it.title == "LAN Show" }
        val otherShow = series.single { it.title == "Other LAN Show" }
        assertEquals("$host/series.png", lanShow.posterUrl)
        assertEquals("", otherShow.posterUrl)
        assertEquals("$host/series.png", repo.getDetailAsync(source, secrets, lanShow, "DialbirdTest/1.0").seasons.values.flatten().single().posterUrl)
        assertEquals("", repo.getDetailAsync(source, secrets, otherShow, "DialbirdTest/1.0").seasons.values.flatten().single().posterUrl)

        // Local file M3U has no HTTP LAN origin to pin, so LAN posters stay stripped even with allowPrivateLanForLocalPlaylist = true.
        val localRepo = IptvVodRepository.withLocalSourceOpener(
            localSourceOpener = { Buffer().writeUtf8(m3u) },
        )
        val localMovies = localRepo.getItemsAsync(
            source = source.copy(id = "src-local-vod"),
            secrets = SourceSecrets(playlistUrl = "file:///local/vod.m3u", allowPrivateLanForLocalPlaylist = true),
            kind = VodKind.MOVIE,
            categoryId = "Movies",
            categoryName = "Movies",
            globalDefaultUserAgent = "DialbirdTest/1.0",
        ).items
        assertTrue(localMovies.all { it.posterUrl.isEmpty() })
    }
}
