package com.dialbird.app.data.config

import com.dialbird.app.data.ingest.XtreamClient
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.jellyfin.JellyfinClient
import okio.Buffer
import kotlin.test.*

class ProviderSafety364Test {
    @Test fun numericAndQuotedWideProviderIdsStayDistinct() {
        val rows = """[{"stream_id":2147483648,"name":"A"},{"stream_id":"2147483649","name":"B"}]"""
        val movies = XtreamClient.parseVodStreams(Buffer().writeUtf8(rows), "s", "1", "Cinema").items
        val series = XtreamClient.parseSeriesList(
            Buffer().writeUtf8(rows.replace("stream_id", "series_id")), "s", "1", "Series"
        ).items
        val ids = listOf("2147483648", "2147483649")
        assertEquals(ids, movies.map { it.providerItemId })
        assertEquals(ids, series.map { it.providerItemId })
        assertTrue(movies.all { it.providerItemId in it.streamRef })
    }

    @Test fun emptyCatalogIsNotAProviderError() {
        for (body in listOf("""{"error":"refused"}""", """{"error":{"code":403}}""", "false")) {
            assertFails { XtreamClient.parseVodStreams(Buffer().writeUtf8(body), "s", "c", "title") }
            assertFails { XtreamClient.parseSeriesList(Buffer().writeUtf8(body), "s", "c", "title") }
        }
        assertTrue(XtreamClient.parseVodStreams(Buffer().writeUtf8("[]"), "s", "c", "title").items.isEmpty())
    }

    @Test fun subchannelsAndShiftedFeedsKeepTheirOwnIdentity() {
        fun key(t: String) = SmartChannelMapper.canonicalChannelIdentity(
            "id", t, "US Locals", "Local TV", "visible", "WABC", "ABC"
        ).first
        assertNotEquals(key("WABC-D1 ABC"), key("WABC-D2 ABC"))
        assertNotEquals(key("WABC ABC"), key("WABC-D2 ABC"))
        fun fallback(t: String) = SmartChannelMapper.normalizeCopyFallbackKey(t)
        assertNotEquals(fallback("ESPN+ HD"), fallback("ESPN HD"))
        assertNotEquals(fallback("BBC +1"), fallback("BBC 1"))
    }

    @Test fun simultaneousCollegeGamesRejectExplicitlyConflictingListings() {
        fun conflicting(text: String, league: String) =
            com.dialbird.app.sports.SportsChannelMatcher.hasConflictingSportOrGender(" $text ", league)
        val teams = "DUKE VS NORTH CAROLINA"
        assertTrue(conflicting("WOMENS BASKETBALL $teams", "ncaab"))
        assertTrue(conflicting("MENS BASKETBALL $teams", "ncaaw"))
        assertTrue(conflicting("BASEBALL $teams", "ncaab"))
        assertFalse(conflicting("MENS BASKETBALL $teams", "ncaab"))
        assertFalse(conflicting("WOMENS BASKETBALL $teams", "ncaaw"))
    }

    @Test fun jellyfinResolvesSubdirectoriesExactlyOnce() {
        val base = "https://media.example/jellyfin"
        for (path in listOf("Videos/a", "/Videos/a", "/jellyfin/Videos/a", "jellyfin/Videos/a", "$base/Videos/a")) {
            assertEquals("$base/Videos/a", JellyfinClient.resolveSafeSameOriginPath(base, path))
        }
        assertNull(JellyfinClient.resolveSafeSameOriginPath(base, "https://external.example/Videos/a"))
    }

    @Test fun jellyfinFallsThroughToACompatibleVersion() {
        val plan = JellyfinClient.parsePlaybackInfoResponse(
            "https://media.example/jellyfin", "abc",
            """{"MediaSources":[{"Id":"big","Bitrate":9000000},{"Id":"small","Bitrate":3000000}]}""",
            4000000, "", false,
        )
        assertEquals("small", plan.mediaSourceId)
    }
}
