package com.dialbird.app

import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.mapping.MappedChannelCandidate
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.sports.FeedHealthStore
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.GameScorecardPolicy
import com.dialbird.app.sports.MyTeamConfig
import com.dialbird.app.sports.PrimaryActionKind
import com.dialbird.app.sports.SportsChannelMatcher
import com.dialbird.app.sports.SportsConfigLoader
import com.dialbird.app.sports.TeamCompetitor
import com.dialbird.app.sports.TeamLeagueConfig
import com.dialbird.app.sports.selectHealthyFeedIndex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

class SportsChannelMatcherTest {

    private fun testSource() = PlaylistSourceEntity(
        id = "src_test",
        name = "Test M3U",
        sourceType = SourceType.M3U_PLAYLIST.name,
        classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
        priority = 0,
        maxConnections = 1,
        enabled = true,
    )

    private fun alabamaTeam() = MyTeamConfig(
        key = "alabama",
        displayName = "Alabama Crimson Tide",
        shortName = "Alabama",
        badgeCode = "ALA",
        aliases = listOf("Alabama", "Crimson Tide", "Bama"),
        homeDmaCities = listOf("BIRMINGHAM"),
        homeDmaCallSigns = mapOf("ABC" to listOf("WBMA", "WAAY"), "CBS" to listOf("WIAT")),
        leagues = listOf(TeamLeagueConfig("cfb", "football/college-football", "333")),
    )

    @Test
    fun matchesXmltvHomeDmaHealthAndDateAwareVodReplay() {
        val src = testSource()
        val nowSec = 1_750_000_000L
        val nowMs = nowSec * 1000L

        val channels = mapCatalog(
            source = src,
            candidates = listOf(
                MappedChannelCandidate(
                    streamRef = "https://iptv.example.com/ch/abc_wfaa",
                    tvgId = "WFAA.us",
                    tvgName = "WFAA ABC 8",
                    title = "WFAA ABC 8 Dallas",
                    rawGroup = "Local TV",
                    channelNumber = 8,
                    logoUrl = "",
                    hasCatchup = true,
                    catchupType = "xc",
                    catchupDays = 7,
                ),
                MappedChannelCandidate(
                    streamRef = "https://iptv.example.com/ch/wbma",
                    tvgId = "WBMA.us",
                    tvgName = "WBMA ABC 33/40 Birmingham",
                    title = "WBMA ABC Birmingham",
                    rawGroup = "US Local TV",
                    channelNumber = 33,
                    logoUrl = "",
                    hasCatchup = true,
                    catchupType = "xc",
                    catchupDays = 7,
                ),
            ),
            nowEpochSec = nowSec,
        )

        val wbma = channels.first { it.callSign == "WBMA" }
        val wfaa = channels.first { it.callSign == "WFAA" }

        val epg = listOf(
            EpgProgramEntity(
                sourceId = src.id,
                tvgIdLower = "wfaa.us",
                startEpochSec = nowSec - 1800L,
                endEpochSec = nowSec + 5400L,
                title = "Alabama @ Tennessee",
                normBlob = SmartChannelMapper.normalizeSearchBlob("Alabama Tennessee"),
                isSpecificMatchup = true,
            ),
        )
        val idx = SportsChannelMatcher.CatalogIndex(
            channels = channels,
            sourcesById = mapOf(src.id to src),
            epgBySourceAndTvgIdLower = mapOf((src.id to "wfaa.us") to epg),
            epgByTvgIdLower = mapOf("wfaa.us" to epg),
            replays = emptyList(),
        )

        val liveGame = GameEventItem(
            gameId = "cfb:9901",
            league = "cfb",
            leagueLabel = "NCAAF",
            title = "Alabama at Tennessee",
            startTs = nowSec - 1800L,
            statusName = "STATUS_IN_PROGRESS",
            statusDetail = "LIVE · Q2 06:14",
            isLive = true,
            isCompleted = false,
            homeTeam = TeamCompetitor(
                espnId = "2633",
                name = "Tennessee Volunteers",
                shortName = "Tennessee",
                abbreviation = "TENN",
                location = "Tennessee",
                nickname = "Volunteers",
            ),
            awayTeam = TeamCompetitor(
                espnId = "333",
                name = "Alabama Crimson Tide",
                shortName = "Alabama",
                abbreviation = "ALA",
                location = "Alabama",
                nickname = "Crimson Tide",
            ),
            broadcastNetworks = listOf("ABC"),
            myTeamKeys = listOf("alabama"),
        )

        val health = FeedHealthStore()
        val matcher = SportsChannelMatcher(listOf(alabamaTeam()), emptyMap(), health)
        val matched = matcher.matchFeeds(liveGame, idx, nowMs)

        assertTrue(matched.feeds.any { it.channelId == wfaa.channelId && it.badge.startsWith("Verified EPG") })
        assertTrue(matched.feeds.any { it.channelId == wbma.channelId && it.carriageConfidence == "inferred_home_dma" })

        val otherOpponent = epg.first().copy(title = "Alabama vs LSU", normBlob = "alabama lsu")
        val unrelated = matcher.matchFeeds(liveGame, idx, nowMs) { mapOf(wfaa.channelId to listOf(otherOpponent)) }
        assertTrue(unrelated.feeds.none { it.channelId == wfaa.channelId && it.carriageConfidence == "confirmed_xmltv" })

        health.recordFailure(wbma.channelId, wbma.title, hardDead = true, nowMs = nowMs)
        val rematch = matcher.matchFeeds(liveGame, idx, nowMs)
        val bestIdx = selectHealthyFeedIndex(rematch.feeds, health.unhealthyChannelIds(nowMs))
        assertEquals(wfaa.channelId, rematch.feeds[bestIdx].channelId)

        // Completed game links closest same-week VOD replay and rejects stale (> 6 days) wrong-week series replay
        val pastEpg = EpgProgramEntity(
            sourceId = src.id,
            tvgIdLower = "wfaa.us",
            startEpochSec = nowSec - 10_800L,
            endEpochSec = nowSec - 3_600L,
            title = "Alabama @ Tennessee",
            normBlob = SmartChannelMapper.normalizeSearchBlob("Alabama Tennessee"),
            isSpecificMatchup = true,
        )
        val oldSeriesReplay = SportsReplayEntity(
            replayId = "rep_old",
            sourceId = src.id,
            categoryName = "NCAAF Replays",
            title = "Alabama vs Tennessee Full Game",
            streamRef = "xtream:vod:111.mp4",
            containerExt = "mp4",
            addedEpochSec = nowSec - (30L * 86_400L),
            normBlob = SmartChannelMapper.normalizeSearchBlob("Alabama vs Tennessee Full Game"),
        )
        val currentVodReplay = SportsReplayEntity(
            replayId = "rep_01",
            sourceId = src.id,
            categoryName = "NCAAF Replays",
            title = "Alabama vs Tennessee Full Game",
            streamRef = "xtream:vod:999.mp4",
            containerExt = "mp4",
            addedEpochSec = nowSec - 1800L,
            normBlob = SmartChannelMapper.normalizeSearchBlob("Alabama vs Tennessee Full Game"),
        )
        val pastIdx = SportsChannelMatcher.CatalogIndex(
            channels = channels,
            sourcesById = mapOf(src.id to src),
            epgBySourceAndTvgIdLower = mapOf((src.id to "wfaa.us") to listOf(pastEpg)),
            epgByTvgIdLower = mapOf("wfaa.us" to listOf(pastEpg)),
            replays = listOf(oldSeriesReplay, currentVodReplay),
        )
        val doneGame = liveGame.copy(
            startTs = nowSec - 10_800L,
            statusName = "STATUS_FINAL",
            statusDetail = "Final",
            isLive = false,
            isCompleted = true,
        )
        val completedMatched = matcher.matchFeeds(doneGame, pastIdx, nowMs).applyTo(doneGame)
        assertEquals("rep_01", completedMatched.matchedReplay?.replayId)
        assertEquals(PrimaryActionKind.WATCH_REPLAY, GameScorecardPolicy.resolvePrimaryActionKind(completedMatched, null, allFeedsOffline = false))

        // If only a 30-day-old series replay exists, it is rejected cleanly
        val staleOnlyIdx = SportsChannelMatcher.CatalogIndex(
            channels = channels,
            sourcesById = mapOf(src.id to src),
            epgBySourceAndTvgIdLower = emptyMap(),
            epgByTvgIdLower = emptyMap(),
            replays = listOf(oldSeriesReplay),
        )
        assertNull(matcher.matchFeeds(doneGame, staleOnlyIdx, nowMs).matchedReplay)

        // FeedHealthStore reconciliation clears outdated snapshot entries when channel title changes
        health.reconcileCatalogTitles(
            mapOf(wbma.channelId to wbma.copy(title = "WBMA Updated Title"))
        )
        assertTrue(wbma.channelId !in health.unhealthyChannelIds(nowMs))
    }

    @Test
    fun bundledDefaultSportsConfigDeserializesCleanlyWithCompleteTeamsAndDmas() {
        val assetFile = listOf(
            File("src/main/assets/default_sports_config.json"),
            File("app/src/main/assets/default_sports_config.json"),
            File("android/app/src/main/assets/default_sports_config.json"),
        ).first { it.exists() }
        val raw = assetFile.readText(Charsets.UTF_8)
        assertEquals(-1, raw.indexOf("[{}]"))

        val bundle = SportsConfigLoader().decodeConfigBundle(raw)
        assertEquals(49, bundle.regions.size)
        assertEquals(13, bundle.scoreboards.size)
        assertEquals(166, bundle.myTeams.size)
        assertTrue(bundle.myTeams.any { it.key == "ncaa:alabama" && it.leagues.any { l -> l.leagueKey == "cfb" } })
        assertTrue(bundle.myTeams.any { it.key == "ncaa:texas" && it.leagues.any { l -> l.leagueKey == "cfb" } })
    }

    @Test
    fun broadcastNormalizationReplayDateBoundariesAndEpgWindowTighteningWork() {
        assertEquals("FOX DEPORTES", SportsChannelMatcher.normalizeBroadcastToken("FOX Deportes"))
        assertEquals("ESPN DEPORTES", SportsChannelMatcher.normalizeBroadcastToken("ESPN Deportes"))
        assertEquals("NBC SPORTS", SportsChannelMatcher.normalizeBroadcastToken("NBCSN"))
        assertNotEquals("FOX", SportsChannelMatcher.normalizeBroadcastToken("Fox News"))

        // 1/2 game must NOT rank "11/24" replay as a date hit, and earlier EPG game outside [-10m..+40m] must NOT contradict
        val jan2Cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"), Locale.US).apply {
            set(2025, Calendar.JANUARY, 2, 19, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val jan2Sec = jan2Cal.timeInMillis / 1000L
        val src = testSource()
        val espn = mapCatalog(
            src,
            listOf(
                MappedChannelCandidate(
                    streamRef = "https://iptv.example.com/espn",
                    tvgId = "espn.us",
                    tvgName = "ESPN",
                    title = "ESPN HD",
                    rawGroup = "Sports",
                    channelNumber = 206,
                    logoUrl = "",
                )
            ),
            nowEpochSec = jan2Sec,
        ).first()
        val earlierUnrelatedProg = EpgProgramEntity(
            sourceId = src.id,
            tvgIdLower = "espn.us",
            startEpochSec = jan2Sec - 7_200L,
            endEpochSec = jan2Sec - 1_200L, // Ends 20m BEFORE kickoff -> inside -30m wide window, OUTSIDE -10m..+40m contradiction window
            title = "Ohio State vs Michigan",
            normBlob = SmartChannelMapper.normalizeSearchBlob("Ohio State vs Michigan"),
            isSpecificMatchup = true,
        )
        val repWrongDate = SportsReplayEntity(
            replayId = "r_nov",
            sourceId = src.id,
            categoryName = "NCAAF Replays",
            title = "Alabama vs Tennessee 11/24 Full Game",
            streamRef = "xtream:vod:1.mp4",
            containerExt = "mp4",
            addedEpochSec = jan2Sec + 4_000L,
            normBlob = SmartChannelMapper.normalizeSearchBlob("Alabama vs Tennessee 11/24 Full Game"),
        )
        val repExactDate = SportsReplayEntity(
            replayId = "r_jan2",
            sourceId = src.id,
            categoryName = "NCAAF Replays",
            title = "Alabama vs Tennessee 1/2 Full Game",
            streamRef = "xtream:vod:2.mp4",
            containerExt = "mp4",
            addedEpochSec = jan2Sec + 10_000L,
            normBlob = SmartChannelMapper.normalizeSearchBlob("Alabama vs Tennessee 1/2 Full Game"),
        )
        val idx = SportsChannelMatcher.CatalogIndex(
            channels = listOf(espn),
            sourcesById = mapOf(src.id to src),
            epgBySourceAndTvgIdLower = mapOf((src.id to "espn.us") to listOf(earlierUnrelatedProg)),
            epgByTvgIdLower = mapOf("espn.us" to listOf(earlierUnrelatedProg)),
            replays = listOf(repWrongDate, repExactDate),
        )
        val game = GameEventItem(
            gameId = "cfb:jan2",
            league = "cfb",
            leagueLabel = "NCAAF",
            title = "Alabama at Tennessee",
            startTs = jan2Sec,
            isLive = false,
            isCompleted = true,
            homeTeam = TeamCompetitor(espnId = "2633", name = "Tennessee Volunteers", shortName = "Tennessee", location = "Tennessee", nickname = "Volunteers"),
            awayTeam = TeamCompetitor(espnId = "333", name = "Alabama Crimson Tide", shortName = "Alabama", location = "Alabama", nickname = "Crimson Tide"),
            broadcastNetworks = listOf("ESPN"),
            myTeamKeys = listOf("alabama"),
        )
        val matched = SportsChannelMatcher(listOf(alabamaTeam()), emptyMap(), FeedHealthStore()).matchFeeds(game, idx, jan2Sec * 1000L)
        assertEquals("r_jan2", matched.matchedReplay?.replayId)
        assertTrue(matched.feeds.any { it.channelId == espn.channelId })

        val matcher = SportsChannelMatcher(listOf(alabamaTeam()), emptyMap(), FeedHealthStore())
        fun options(rows: List<EpgProgramEntity>, replays: List<SportsReplayEntity> = emptyList()) =
            SportsChannelMatcher.CatalogIndex(
                channels = listOf(espn),
                sourcesById = mapOf(src.id to src),
                epgBySourceAndTvgIdLower = mapOf((src.id to "espn.us") to rows),
                epgByTvgIdLower = mapOf("espn.us" to rows),
                replays = replays,
            )
        val undatedTitle = "Alabama vs Tennessee Full Game"
        val nearUpload = repWrongDate.copy(title = undatedTitle, normBlob = SmartChannelMapper.normalizeSearchBlob(undatedTitle))
        val noTimestamp = repExactDate.copy(addedEpochSec = 0L)
        val replay = matcher.matchFeeds(game, options(emptyList(), listOf(nearUpload, noTimestamp)), jan2Sec * 1000L)
        assertEquals(noTimestamp.replayId, replay.matchedReplay?.replayId)
        val live = game.copy(isLive = true, isCompleted = false)
        val other = earlierUnrelatedProg.copy(startEpochSec = jan2Sec, endEpochSec = jan2Sec + 7200)
        val later = other.copy(title = game.title, normBlob = SmartChannelMapper.normalizeSearchBlob(game.title),
            startEpochSec = other.endEpochSec, endEpochSec = other.endEpochSec + 7200)
        assertTrue(matcher.matchFeeds(live, options(listOf(other, later)), jan2Sec * 1000L).feeds.isEmpty())
        val basketball = "College Basketball Alabama at Tennessee"
        val conflict = other.copy(title = basketball, normBlob = SmartChannelMapper.normalizeSearchBlob(basketball))
        assertTrue(matcher.matchFeeds(live, options(listOf(conflict)), jan2Sec * 1000L).feeds.isEmpty())
    }
}
