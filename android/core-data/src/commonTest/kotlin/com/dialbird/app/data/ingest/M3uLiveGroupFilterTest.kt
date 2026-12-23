package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.UrlRedactionContext
import com.dialbird.app.data.mapping.MappedChannelCandidate
import kotlinx.coroutines.test.runTest
import okio.Buffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class M3uLiveGroupFilterTest {
    private val context = UrlRedactionContext("selective-import")

    @Test
    fun rejectedLiveRowsSkipMetadataWorkAndDoNotLeakDirectives() = runTest {
        val playlist = """
            #EXTM3U tvg-shift="1" url-tvg="https://example.org/guide.xml"
            #EXTINF:-1 group-title="Other" tvg-logo="skip" tvg-chno="99",Other
            #EXTVLCOPT:http-cookie=sample=value
            #KODIPROP:inputstream.adaptive.license_type=com.widevine.alpha
            #KODIPROP:inputstream.adaptive.license_key=https://example.org/license
            http://example.org/other.ts
            #EXTINF:-1 tvg-logo="keep" tvg-chno="12" catchup-days="3",News
            #EXTGRP:US  News;Extra
            https://example.org/news.ts
        """.trimIndent()
        val rows = mutableListOf<MappedChannelCandidate>()
        val stats = M3uStreamParser.parseStreamingAsync(
            source = Buffer().writeUtf8(playlist),
            redactionCtx = context,
            logoSanitizer = {
                assertEquals("keep", it)
                it.orEmpty()
            },
            channelNumberParser = {
                assertEquals("12", it)
                it?.toInt()
            },
            acceptLiveGroup = { it == "US News" },
        ) { rows.add(it) }
        assertEquals(2, stats.parsedCount)
        assertEquals(1, stats.insecureLiveEntries)
        assertEquals(listOf("https://example.org/guide.xml"), stats.discoveredEpgUrls)
        assertFalse(stats.truncated)
        val row = rows.single()
        assertEquals(1, row.sortOrder)
        assertEquals(60, row.tvgShiftMinutes)
        assertEquals(3, row.catchupDays)
        assertEquals(12, row.channelNumber)
        assertEquals("keep", row.logoUrl)
        assertTrue(row.streamHeaders.isEmpty())
        assertTrue(row.drmLicenseRef.isEmpty())
    }

    @Test
    fun liveFiltersLeaveVodReplayDiscoveryIntact() = runTest {
        val playlist = """
            #EXTM3U
            #EXTINF:-1 group-title="Other",Other
            https://example.org/other.ts
            #EXTINF:7200 group-title="NBA Replays",Lakers vs Celtics (2025)
            https://example.org/movie/game.mp4
        """.trimIndent()
        val tested = mutableListOf<String>()
        val stats = M3uStreamParser.parseStreamingWithCommunityFallbackAsync(
            source = Buffer().writeUtf8(playlist),
            redactionCtx = context,
            includeSportsReplayVod = true,
            acceptLiveGroup = {
                tested.add(it)
                false
            },
        ) { error("Excluded channel emitted") }
        assertEquals(listOf("Other"), tested)
        assertEquals(1, stats.parsedCount)
        assertEquals("Lakers vs Celtics (2025)", stats.discoveredReplays.single().title)
    }

    @Test
    fun standardAndCommunityListsKeepTheSameOrderAndLimitWhenFiltered() = runTest {
        val m3u = """
            #EXTM3U
            #EXTINF:-1 group-title="Other",A
            https://example.org/a.ts
            #EXTINF:-1 group-title="News",B
            https://example.org/b.ts
            #EXTINF:-1 group-title="News",C
            https://example.org/c.ts
        """.trimIndent()
        val text = """
            Other,#genre#
            A,https://example.org/a.ts
            News,#genre#
            B,https://example.org/b.ts
            C,https://example.org/c.ts
        """.trimIndent()
        val json = """
            [{"group":"Other","name":"A","url":"https://example.org/a.ts"},
             {"group":"News","name":"B","url":"https://example.org/b.ts"},
             {"group":"News","name":"C","url":"https://example.org/c.ts"}]
        """.trimIndent()
        for (playlist in listOf(m3u, text, json)) {
            val all = mutableListOf<MappedChannelCandidate>()
            val baseline = M3uStreamParser.parseStreamingWithCommunityFallbackAsync(
                source = Buffer().writeUtf8(playlist),
                redactionCtx = context,
                maxEntries = 2,
            ) { all.add(it) }
            val filtered = mutableListOf<MappedChannelCandidate>()
            val stats = M3uStreamParser.parseStreamingWithCommunityFallbackAsync(
                source = Buffer().writeUtf8(playlist),
                redactionCtx = context,
                maxEntries = 2,
                acceptLiveGroup = { it == "News" },
            ) { filtered.add(it) }
            assertEquals(listOf("A", "B"), all.map { it.title })
            assertTrue(baseline.truncated)
            assertEquals(2, baseline.parsedCount)
            // The limit counts only the chosen groups, so choosing them makes room for the rest of the playlist.
            assertFalse(stats.truncated)
            assertEquals(3, stats.parsedCount)
            assertEquals(all.last(), filtered.first())
            assertEquals(listOf("B" to 1, "C" to 2), filtered.map { it.title to it.sortOrder })
        }
    }
}
