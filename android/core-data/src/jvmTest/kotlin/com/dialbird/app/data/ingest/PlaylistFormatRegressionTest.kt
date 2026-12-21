package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.CatchupTemplateEngine
import com.dialbird.app.data.config.UrlRedactionContext
import com.dialbird.app.data.mapping.MappedChannelCandidate
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.TimeZone
import okio.Buffer
import kotlin.test.Test
import kotlin.test.assertEquals

class PlaylistFormatRegressionTest {
    private val context = UrlRedactionContext("fixture")

    private fun parse(text: String) = runBlocking {
        val rows = mutableListOf<MappedChannelCandidate>()
        M3uStreamParser.parseStreamingWithCommunityFallbackAsync(Buffer().writeUtf8(text), context) {
            rows.add(it)
        }
        rows
    }

    @Test
    fun bomAndMalformedRowsDoNotDiscardValidUnicodeStations() {
        val first = """{"name":"東京","url":"https://example.org/a.ts"}"""
        val last = """{"title":"Café","urls":[{},null,"https://example.org/b.ts"]}"""
        val expected = parse("[$first,$last]")
        assertEquals(listOf("東京", "Café"), expected.map { it.title })
        assertEquals(expected, parse("\uFEFF[$first,$last]"))
        val bad = """{"name":{},"url":"https://example.org/bad.ts"},null,{"name":"Bad","url":[]}"""
        assertEquals(expected, parse("[$first,$bad,$last]"))
        assertEquals("東京", parse("\uFEFF東京,#genre#\nTest,https://example.org/a.ts").single().rawGroup)
    }

    @Test
    fun communityRequestsKeepOnlyApprovedHeadersSeparateFromUrl() {
        val url = "https://example.org/a.ts"
        val entry = "$url|User-Agent=Fixture%20Player&Referer=https://example.org/&Cookie=test=1&Origin=https://example.org"
        val expected = parse("#EXTM3U\n#EXTINF:-1,Test\n$entry").single()
        assertEquals("Fixture Player", expected.streamUserAgent)
        assertEquals("https://example.org/", expected.streamReferer)
        assertEquals(mapOf("Cookie" to "test=1", "Origin" to "https://example.org"), expected.streamHeaders)
        val text = "News,#genre#\nTest,$entry"
        val json = """[{"name":"Test","url":"$entry"}]"""
        for (playlist in listOf(text, json)) {
            val channel = parse(playlist).single()
            assertEquals(url, channel.streamRef)
            assertEquals(expected.streamUserAgent, channel.streamUserAgent)
            assertEquals(expected.streamReferer, channel.streamReferer)
            assertEquals(expected.streamHeaders, channel.streamHeaders)
        }
        assertEquals(emptyMap(), parse("News,#genre#\nTest,$url|Host=example.net").single().streamHeaders)
        assertEquals(emptyList(), parse("News,#genre#\nTest,http://127.0.0.1/a.ts|User-Agent=Fixture"))
    }

    @Test
    fun specialsAndSeasonOneKeepDistinctEpisodeNumbers() {
        val catalog = M3uStreamParser.parseVodOnDemand(
            """
            #EXTM3U
            #EXTINF:-1,Show S00E01
            https://example.org/series/a.mp4
            #EXTINF:-1,Show S01E01
            https://example.org/series/b.mp4
            """.trimIndent(),
            context,
        )
        val seasons = catalog.seriesEpisodesById.values.single()
        assertEquals(2, catalog.totalItemCount)
        assertEquals(setOf(0, 1), seasons.keys)
        for ((season, episodes) in seasons) {
            assertEquals(season, episodes.single().seasonNumber)
            assertEquals(1, episodes.single().episodeNumber)
        }
    }

    @Test
    fun uppercaseCalendarTokensPreserveQuotedLiteralsAndSingleLetterFormats() {
        val start = 1_718_461_845L
        val expanded = CatchupTemplateEngine.applyCatchupTemplate(
            template = "https://example.org/\${utc:YYYY-MM-DD'T'HH:mm:ss}/{end:yyyy-MM-dd'T'HH:mm:ss}/{utc:YmdHMS}",
            startSec = start, endSec = start + 3600, durationSec = 3600,
            durationMin = 60, nowSec = start + 7200, tz = TimeZone.UTC,
        )
        assertEquals("https://example.org/2024-06-15T14:30:45/2024-06-15T15:30:45/20240615143045", expanded)
    }
}
