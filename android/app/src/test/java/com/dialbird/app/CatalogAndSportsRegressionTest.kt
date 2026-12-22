package com.dialbird.app

import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.ingest.SourceGroupFilter
import com.dialbird.app.data.mapping.MappedChannelCandidate
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.mapping.SportsReplayFilter
import com.dialbird.app.sports.FeedHealthStore
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.MyTeamConfig
import com.dialbird.app.sports.SportsChannelMatcher
import com.dialbird.app.sports.TeamCompetitor
import com.dialbird.app.sports.TeamLeagueConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CatalogAndSportsRegressionTest {

    @Test
    fun proCityOnlyName_doesNotCrossSportMatchUnrelatedTeam() {
        val nowSec = 1_760_000_000L
        val src = PlaylistSourceEntity(
            id = "src_sports",
            name = "Sports",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
            enabled = true,
        )
        val channels = SmartChannelMapper.buildChannelEntitiesForSource(
            source = src,
            candidates = listOf(
                MappedChannelCandidate(
                    streamRef = "https://iptv.example.com/ch/marlins",
                    tvgId = "marlins.us",
                    tvgName = "FanDuel Sports Miami",
                    title = "US| FanDuel Sports Miami",
                    rawGroup = "US Sports",
                    channelNumber = 10,
                    logoUrl = "",
                ),
            ),
            nowEpochSec = nowSec,
        )
        val epg = listOf(
            EpgProgramEntity(
                sourceId = src.id,
                tvgIdLower = "marlins.us",
                startEpochSec = nowSec - 600L,
                endEpochSec = nowSec + 7200L,
                title = "Miami Marlins vs Atlanta Braves",
                normBlob = SmartChannelMapper.normalizeSearchBlob("Miami Marlins Atlanta Braves"),
                isSpecificMatchup = true,
            ),
        )
        val idx = SportsChannelMatcher.CatalogIndex(
            channels = channels,
            sourcesById = mapOf(src.id to src),
            epgBySourceAndTvgIdLower = mapOf((src.id to "marlins.us") to epg),
            epgByTvgIdLower = mapOf("marlins.us" to epg),
            replays = emptyList(),
        )
        val heatGame = GameEventItem(
            gameId = "nba:5001",
            league = "nba",
            leagueLabel = "NBA",
            title = "Miami Heat at Boston Celtics",
            startTs = nowSec - 600L,
            statusName = "STATUS_IN_PROGRESS",
            statusDetail = "Q2 08:11",
            isLive = true,
            isCompleted = false,
            homeTeam = TeamCompetitor("2", "Boston Celtics", "Celtics", "BOS", "Boston", "Celtics"),
            awayTeam = TeamCompetitor("14", "Miami Heat", "Heat", "MIA", "Miami", "Heat"),
            broadcastNetworks = listOf("NBA TV"),
            myTeamKeys = listOf("nba:heat"),
        )
        val heatConfig = MyTeamConfig(
            key = "nba:heat",
            displayName = "Miami Heat",
            shortName = "Heat",
            badgeCode = "MIA",
            aliases = listOf("Miami Heat", "Heat", "Miami"),
            rsnKeywords = listOf("FanDuel Sports"),
            leagues = listOf(TeamLeagueConfig("nba", "basketball/nba", "14")),
        )
        val matcher = SportsChannelMatcher(listOf(heatConfig), emptyMap(), FeedHealthStore())
        assertEquals(channels, matcher.prefilterCandidateChannelsForGame(heatGame, idx))
        val matched = matcher.attachFeedsToGame(heatGame, idx, nowSec * 1000L)
        assertTrue(matched.feeds.none { it.carriageConfidence in setOf("confirmed_xmltv", "live_event") })
        val heatEpg = listOf(epg.single().copy(
            title = heatGame.title, normBlob = SmartChannelMapper.normalizeSearchBlob(heatGame.title),
        ))
        val control = SportsChannelMatcher.CatalogIndex(
            channels = channels, sourcesById = mapOf(src.id to src),
            epgBySourceAndTvgIdLower = mapOf((src.id to "marlins.us") to heatEpg),
            epgByTvgIdLower = mapOf("marlins.us" to heatEpg), replays = emptyList(),
        )
        assertTrue(matcher.attachFeedsToGame(heatGame, control, nowSec * 1000L)
            .feeds.any { it.carriageConfidence == "confirmed_xmltv" })
    }

    @Test
    fun smartChannelMapper_routesUsSportsGroupsIntoUsSportsBucket() {
        val src = PlaylistSourceEntity(
            id = "src_raw",
            name = "Raw",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            enabled = true,
        )
        val entities = SmartChannelMapper.buildChannelEntitiesForSource(
            source = src,
            candidates = listOf(
                MappedChannelCandidate("https://iptv.example.com/1", "nbcs.us", "NBC Sports", "NBC Sports Bay Area HD", "US| NBC SPORTS", 1, ""),
                MappedChannelCandidate("https://iptv.example.com/2", "yes.us", "YES Network", "YES Network HD", "US| YES NETWORK", 2, ""),
                MappedChannelCandidate("https://iptv.example.com/3", "fds.us", "FanDuel Sports", "FanDuel Sports Midwest", "US| FANDUEL SPORTS", 3, ""),
            ),
            nowEpochSec = 1_760_000_000L,
        )
        assertEquals(3, entities.size)
        assertTrue(entities.all { it.bucket == "US Sports" && it.visibility == "visible" })
    }

    @Test
    fun sportsReplayFilter_preservesProtectedSeriesAndMusicCityBowl_andDedupsByDate() {
        assertTrue(SportsReplayFilter.isSportsReplayCategory("NASCAR Cup Series Replays"))
        assertTrue(SportsReplayFilter.isSportsReplayCategory("World Series Replays"))
        assertTrue(SportsReplayFilter.isReplayItem("Sports Replays", "2026-12-30 Music City Bowl - Tennessee vs Iowa"))
        assertTrue(SportsReplayFilter.isReplayItem("NASCAR Replays", "NASCAR Cup Series Daytona 500 Race 2026-02-15"))
        assertFalse(SportsReplayFilter.isSportsReplayCategory("Action Movies"))
        assertFalse(SportsReplayFilter.isSportsReplayCategory("TV Series"))
        assertFalse(SportsReplayFilter.isSportsReplayCategory("Music Concerts"))

        val r1Old = SportsReplayEntity(
            replayId = "r1",
            sourceId = "s1",
            streamRef = "https://a.example/1",
            title = "Lakers vs Celtics 2026-11-10",
            categoryName = "NBA Replays",
            addedEpochSec = 1_762_732_800L,
        )
        val r1New = r1Old.copy(replayId = "r2", sourceId = "s2", addedEpochSec = 1_762_740_000L)
        val rOtherDate = r1Old.copy(replayId = "r3", title = "Lakers vs Celtics 2026-11-24", addedEpochSec = 1_763_942_400L)
        val deduped = SportsReplayFilter.deduplicateReplays(listOf(r1Old, r1New, rOtherDate), mapOf("s1" to 0, "s2" to 1))
        assertEquals(2, deduped.size)
        assertTrue(deduped.any { it.replayId == "r2" }) // newer addedEpochSec wins duplicate
        assertTrue(deduped.any { it.replayId == "r3" }) // different date preserved
    }

    @Test
    fun sourceGroupFilter_preservesUngroupedChannelsExplicitly() {
        val encoded = SourceGroupFilter.encodeAllowedGroups(listOf(SourceGroupFilter.UNGROUPED_LABEL))
        val keys = SourceGroupFilter.parseAllowedKeys(encoded)
        assertTrue(SourceGroupFilter.shouldInclude("", keys))
        assertTrue(SourceGroupFilter.shouldInclude("   ", keys))
        assertFalse(SourceGroupFilter.shouldInclude("US News", keys))
    }

    @Test
    fun m3uExtinfWhitespaceDurationAndReplayYearAndInvalidEpochDedup_regressions() {
        // Space after #EXTINF: must still detect finite duration (Hydrogen #13)
        val m3u = """
            #EXTM3U
            #EXTINF: 5400 group-title="NBA Replays",Lakers vs Celtics 2026-11-10
            https://vod.example.com/replays/game1.mp4
        """.trimIndent()
        val liveCands = mutableListOf<MappedChannelCandidate>()
        val ctx = com.dialbird.app.data.config.StreamUrlResolver.buildRedactionContext(
            "src_m3u",
            com.dialbird.app.data.config.SourceSecrets(),
        )
        val stats = com.dialbird.app.data.ingest.M3uStreamParser.parseStreaming(
            rawStream = m3u.byteInputStream(),
            redactionCtx = ctx,
            includeSportsReplayVod = true,
            onCandidate = { liveCands.add(it) },
        )
        assertTrue(liveCands.isEmpty())
        assertEquals(1, stats.discoveredReplays.size)

        // Undated replay with addedEpochSec in 1..86_400 must dedup into dated replay (Hydrogen #12)
        val dated = SportsReplayEntity(
            replayId = "rep_dated",
            sourceId = "s1",
            streamRef = "https://a.example/1",
            title = "Lakers vs Celtics 2026-11-10",
            categoryName = "NBA Replays",
            addedEpochSec = 1_762_732_800L,
        )
        val bogusSmallEpoch = dated.copy(
            replayId = "rep_bogus",
            sourceId = "s2",
            title = "Lakers vs Celtics",
            addedEpochSec = 120L,
        )
        val deduped = SportsReplayFilter.deduplicateReplays(listOf(dated, bogusSmallEpoch), mapOf("s1" to 0, "s2" to 1))
        assertEquals(1, deduped.size)
        assertEquals("rep_dated", deduped.single().replayId)

        // Replay with mismatched 4-digit year in title must be skipped even when addedEpochSec == 0 (Hydrogen #11)
        val game2026 = GameEventItem(
            gameId = "nba:2026",
            league = "nba",
            leagueLabel = "NBA",
            title = "Los Angeles Lakers at Boston Celtics",
            startTs = 1_794_355_200L, // 2026-11-11 UTC
            statusName = "STATUS_FINAL",
            statusDetail = "Final",
            isLive = false,
            isCompleted = true,
            homeTeam = TeamCompetitor("2", "Boston Celtics", "Celtics", "BOS", "Boston", "Celtics"),
            awayTeam = TeamCompetitor("13", "Los Angeles Lakers", "Lakers", "LAL", "Los Angeles", "Lakers"),
            broadcastNetworks = listOf("ESPN"),
        )
        val stale2024Replay = SportsReplayEntity(
            replayId = "rep_2024",
            sourceId = "s1",
            streamRef = "https://a.example/2024",
            title = "NBA 2024 Lakers vs Celtics Full Game",
            categoryName = "NBA Replays",
            normBlob = SmartChannelMapper.normalizeSearchBlob("NBA 2024 Lakers vs Celtics Full Game"),
            addedEpochSec = 0L,
        )
        val idx = SportsChannelMatcher.CatalogIndex(
            channels = emptyList(),
            sourcesById = emptyMap(),
            epgBySourceAndTvgIdLower = emptyMap(),
            epgByTvgIdLower = emptyMap(),
            replays = listOf(stale2024Replay),
        )
        val matched = SportsChannelMatcher(emptyList(), emptyMap(), FeedHealthStore())
            .attachFeedsToGame(game2026, idx, game2026.startTs * 1000L)
        assertEquals(null, matched.matchedReplay)
    }
}
