package com.dialbird.app

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.ingest.M3uStreamParser
import com.dialbird.app.data.ingest.XmltvStreamParser
import com.dialbird.app.data.ingest.XtreamClient
import com.dialbird.app.data.mapping.SportsReplayFilter
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

class StreamingParsersTest {

    @Test
    fun m3uParsesQuotedCommasUnquotedAttrsPipeHeadersMultiEpgAndRedactsSecrets() {
        val m3u = """
            #EXTM3U x-tvg-url="https://epg.example.com/guide1.xml, https://epg.example.com/guide2.xml.gz"
            #EXTGRP:Ignored Group
            #EXTVLCOPT:http-user-agent=TiviMate/5.3
            #EXTINF:-1 tvg-id="wfaa.us" tvg-name="WFAA, Dallas (ABC)" group-title="Locals, North" tvg-chno=8 catchup="default" catchup-days="5" catchup-source="https://provider.example.com/catchup?token=SECRET_TOK_99&start={utc}&end={utcend}",WFAA 8 ABC, HD
            https://provider.example.com/live/ch_wfaa.m3u8?token=SECRET_TOK_99|User-Agent=CustomPlayer/2.1&Referer=https://ref.example.com
        """.trimIndent()

        val secrets = SourceSecrets(
            playlistUrl = "https://provider.example.com/playlist.m3u?token=SECRET_TOK_99",
        )
        val redactionCtx = StreamUrlResolver.buildRedactionContext("src_m3u", secrets)
        val parsed = M3uStreamParser.parse(Buffer().write(m3u.toByteArray(Charsets.UTF_8)), redactionCtx)

        assertEquals(
            listOf("https://epg.example.com/guide1.xml", "https://epg.example.com/guide2.xml.gz"),
            parsed.discoveredEpgUrls,
        )
        assertEquals(1, parsed.candidates.size)
        val c = parsed.candidates[0]
        assertEquals("WFAA 8 ABC, HD", c.title)
        assertEquals("Locals, North", c.rawGroup)
        assertEquals(8, c.channelNumber)
        assertEquals("CustomPlayer/2.1", c.streamUserAgent)
        assertEquals("https://ref.example.com", c.streamReferer)
        assertTrue(c.hasCatchup)
        assertEquals(5, c.catchupDays)
        assertFalse(c.streamRef.contains("SECRET_TOK_99"))
        assertTrue(c.streamRef.contains(StreamUrlResolver.PLACEHOLDER_TOKEN))
        assertFalse(c.catchupSource.contains("SECRET_TOK_99"))
        assertTrue(c.catchupSource.contains(StreamUrlResolver.PLACEHOLDER_TOKEN))
    }

    @Test
    fun xtreamParsesTimezoneAccountExpiryHoursToDaysArchiveAndFiltersReplays() {
        val authJson = """
            {"user_info":{"auth":1,"status":"Active","max_connections":"3","exp_date":"1893456000"},"server_info":{"timezone":"America/New_York"}}
        """.trimIndent()
        val acc = XtreamClient.parseAccountInfo(Buffer().write(authJson.toByteArray()))
        assertTrue(acc.active)
        assertEquals(3, acc.maxConnections)
        assertEquals(1893456000L, acc.expiryEpochSec)
        assertEquals("America/New_York", acc.serverTimezone)

        val expiredJson = """
            {"user_info":{"auth":1,"status":"Expired","max_connections":"1","exp_date":"1700000000"}}
        """.trimIndent()
        assertFalse(XtreamClient.parseAccountInfo(Buffer().write(expiredJson.toByteArray())).active)

        assertTrue(SportsReplayFilter.isSportsReplayCategory("NFL Game Replays"))
        assertTrue(SportsReplayFilter.isSportsReplayCategory("NBA Full Match Replays"))
        assertTrue(SportsReplayFilter.isSportsReplayCategory("UFC PPV Replays"))
        assertFalse(SportsReplayFilter.isSportsReplayCategory("2025 Action Movies"))
        assertFalse(SportsReplayFilter.isSportsReplayCategory("Sports Movies & Documentaries"))
        assertFalse(SportsReplayFilter.isSportsReplayCategory("4K TV Series"))
        assertFalse(SportsReplayFilter.isSportsReplayCategory("Comedy Specials"))

        val liveCats = mapOf("10" to "US| SPORTS NETWORK")
        val liveJson = """
            [{"stream_id":9001,"num":206,"name":"ESPN 60FPS","category_id":"10","epg_channel_id":"ESPN.us","tv_archive":1,"tv_archive_duration":72,"stream_icon":"https://cdn.example/espn.png"}]
        """.trimIndent()
        val live = XtreamClient.parseLiveStreams(Buffer().write(liveJson.toByteArray()), liveCats)
        assertEquals(1, live.size)
        assertEquals("xtream:live:9001.ts", live[0].streamRef)
        assertTrue(live[0].hasCatchup)
        assertEquals("xc", live[0].catchupType)
        // Hours (>=24) normalize to days cleanly: 72 hours -> 3 days
        assertEquals(3, live[0].catchupDays)

        val outReplays = mutableListOf<com.dialbird.app.data.db.SportsReplayEntity>()
        val seen = mutableSetOf<String>()
        val replayJson = """
            [{"stream_id":500,"name":"Alabama vs Tennessee Full Game Replay","container_extension":"mp4","added":"1750000100"}]
        """.trimIndent()
        XtreamClient.parseReplayVodStreams(
            source = Buffer().write(replayJson.toByteArray()),
            sourceId = "src_xt",
            categoryName = "NCAAF Game Replays",
            out = outReplays,
            seenIds = seen,
        )
        assertEquals(1, outReplays.size)
        assertEquals("xtream:vod:500.mp4", outReplays[0].streamRef)

        XtreamClient.parseReplayVodStreams(
            source = Buffer().write(replayJson.toByteArray()),
            sourceId = "src_xt",
            categoryName = "VOD | Recent Movies",
            out = outReplays,
            seenIds = seen,
        )
        assertEquals(1, outReplays.size)
    }

    @Test
    fun xmltvRepairsDoubleAndBareAmpersandsParses12DigitDatesAndDisplayNames() {
        val xml = """<?xml version="1.0" encoding="UTF-8"?>
<tv>
  <channel id="wfaa.us">
    <display-name>WFAA ABC 8</display-name>
  </channel>
  <programme start="20250615180000 +0000" stop="20250615210000 +0000" channel="wfaa.us">
    <title>SEC Live: Texas @ Arkansas & Pre-Game && Special</title>
    <sub-title>College Football</sub-title>
    <category>Sports</category>
    <live/>
  </programme>
  <programme start="202506151900 +0000" channel="WFAA ABC 8">
    <title>Nightly Highlights</title>
  </programme>
  <programme start="20250615180000 +0000" stop="20250615210000 +0000" channel="inactive.us">
    <title>Ignored Inactive Channel</title>
  </programme>
  <programme start="20250601000000 +0000" stop="20250601020000 +0000" channel="wfaa.us">
    <title>Expired Two Weeks Ago</title>
  </programme>
</tv>"""

        val gzBytes = ByteArrayOutputStream().use { bos ->
            GZIPOutputStream(bos).use { gz -> gz.write(xml.toByteArray(Charsets.UTF_8)) }
            bos.toByteArray()
        }

        val collected = mutableListOf<EpgProgramEntity>()
        val winStart = 1_749_859_200L // 2025-06-14T00:00:00Z
        val winEnd = 1_750_118_400L   // 2025-06-17T00:00:00Z

        val stats = XmltvStreamParser.parseAndStreamBatches(
            source = Buffer().write(gzBytes),
            sourceId = "src_m3u",
            activeTvgIdsLower = setOf("wfaa.us"),
            windowStartEpochSec = winStart,
            windowEndEpochSec = winEnd,
            displayNameToTvgIdLower = mapOf("wfaa abc 8" to "wfaa.us"),
            batchSize = 10,
        ) { batch ->
            collected.addAll(batch)
        }

        assertEquals(2, stats.programsKept)
        assertEquals(2, stats.programsSkipped)
        assertEquals(2, collected.size)

        val p0 = collected[0]
        assertEquals("wfaa.us", p0.tvgIdLower)
        assertTrue(p0.title.contains("& Pre-Game && Special"))
        assertTrue(p0.isLive)
        assertTrue(p0.isSpecificMatchup)

        // Second programme matched via <display-name>, 12-digit timestamp, and synthesized +60m stop fallback
        val p1 = collected[1]
        assertEquals("wfaa.us", p1.tvgIdLower)
        assertEquals("Nightly Highlights", p1.title)
        assertEquals(3_600L, p1.endEpochSec - p1.startEpochSec)
    }

    @Test
    fun m3uApostrophesVodExclusionOrphanResetAndXmltvCalendarSanitizerEdgeCasesWork() {
        val m3u = """
            #EXTM3U x-tvg-url="https://epg.example.com/main.xml"
            #EXTM3U x-tvg-url=""
            #EXTGRP:Stale Group
            #EXTVLCOPT:http-user-agent=StaleAgent
            #EXTVLCOPT:http-referrer=https://stale.example/
            https://cdn.example.com/orphan_no_extinf.ts
            #EXTINF:-1 tvg-id="espn.us" group-title="Sports",ESPN's 'Prime' Broadcast
            https://cdn.example.com/live/espn.ts
            #EXTINF:-1 group-title="Movies",Inception (2010)
            https://cdn.example.com/movie/u/p/100.mp4
            #EXTINF:-1 group-title="TV Series",Breaking Bad S01E01
            https://cdn.example.com/series/u/p/200.mkv
            #EXTINF:-1 group-title="NBA Replays",NBA 2025 Lakers vs Celtics Full Game Replay
            https://cdn.example.com/vod/replays/nba_game.mp4
        """.trimIndent()
        val ctx = StreamUrlResolver.buildRedactionContext("s1", SourceSecrets())
        val parsed = M3uStreamParser.parse(
            Buffer().write(m3u.toByteArray(Charsets.UTF_8)),
            ctx,
            includeSportsReplayVod = true,
        )
        assertEquals(listOf("https://epg.example.com/main.xml"), parsed.discoveredEpgUrls)
        assertEquals(1, parsed.candidates.size)
        assertEquals("ESPN's 'Prime' Broadcast", parsed.candidates[0].title)
        assertEquals("Sports", parsed.candidates[0].rawGroup)
        // Orphan directives were cleared when orphan URL was skipped; ESPN's entry must not inherit them
        assertEquals("", parsed.candidates[0].streamUserAgent)
        assertEquals("", parsed.candidates[0].streamReferer)
        // General movies & series dropped; sports replay retained separately
        assertEquals(1, parsed.discoveredReplays.size)
        assertTrue(parsed.discoveredReplays[0].title.contains("Lakers vs Celtics"))

        // Xtream auth requires user_info present & active
        assertFalse(
            XtreamClient.parseAccountInfo(Buffer().write("""{"server_info":{"timezone":"UTC"}}""".toByteArray())).active
        )
        assertFalse(
            XtreamClient.parseAccountInfo(Buffer().write("""{"user_info":{"auth":0,"status":"Active"}}""".toByteArray())).active
        )

        // XMLTV calendar, TZ bounds, CDATA, zero-padded entities, invalid refs, and multi-lang lock
        assertEquals(1_709_164_800L, XmltvStreamParser.parseXmltvTimestampOrNull("20240229000000z"))
        assertNull(XmltvStreamParser.parseXmltvTimestampOrNull("20250229000000 +0000"))
        assertNull(XmltvStreamParser.parseXmltvTimestampOrNull("20250615180000 +2500"))
        val utc = 1_750_010_400L // 2025-06-15 18:00:00 UTC
        for ((zone, hoursEast) in listOf(
            "" to 0.0, " +0000" to 0.0, "+0530" to 5.5, " -03:30" to -3.5, " est" to -5.0, " AEST" to 10.0, " ACST" to 9.5,
            " NZDT" to 13.0, " EEST" to 3.0, " JST" to 9.0, " Europe/Paris" to 2.0, " America/New_York" to -4.0, " Nowhere/Known" to 0.0,
        )) {
            assertEquals(zone, utc - (hoursEast * 3600).toLong(), XmltvStreamParser.parseXmltvTimestampOrNull("20250615180000$zone"))
        }
        assertEquals("winter time", 1_736_964_000L - 3600, XmltvStreamParser.parseXmltvTimestampOrNull("20250115180000 Europe/Paris"))
        assertEquals(utc, XmltvStreamParser.parseXmltvTimestampOrNull("202506151800"))
        for (bad in listOf("2025061518000", "202506151800000", "20250615180000 +05", "20250615180000 +05x0", "20250615180000 ?", "20250615240000")) {
            assertNull(bad, XmltvStreamParser.parseXmltvTimestampOrNull(bad))
        }

        val trickyXml = """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE tv SYSTEM "xmltv.dtd">
<tv>
  <programme start="20250615180000 +0000" stop="20250615200000 +0000" channel="ch1">
    <title lang="en"><![CDATA[AT&T & Shows]]> &#0000000038; &#0; && Live</title>
    <title lang="es">Programa Español Ignorado</title>
    <desc lang="en">English description</desc>
    <desc lang="fr">Description française ignorée</desc>
  </programme>
</tv>"""
        val out = mutableListOf<EpgProgramEntity>()
        val stats = XmltvStreamParser.parseAndStreamBatches(
            source = Buffer().write(trickyXml.toByteArray(Charsets.UTF_8)),
            sourceId = "s_xml",
            activeTvgIdsLower = setOf("ch1"),
            windowStartEpochSec = 1_749_859_200L,
            windowEndEpochSec = 1_750_118_400L,
        ) { out.addAll(it) }
        assertEquals(1, stats.programsKept)
        assertEquals("AT&T & Shows & && Live", out[0].title)
        assertEquals("English description", out[0].description)
    }
}
