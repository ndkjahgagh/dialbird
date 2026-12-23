package com.dialbird.app.sports

import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.mapping.SmartChannelMapper
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MultiSessionEventAndSeasonYearTest {
    private fun status(name: String, completed: Boolean, detail: String, period: Int = 0) =
        """{"period":$period,"type":{"name":"$name","completed":$completed,"shortDetail":"$detail"}}"""

    private val finished = status("STATUS_FINAL", true, "Final", period = 3)
    private val scheduled = status("STATUS_SCHEDULED", false, "Main event")
    private val inProgress = status("STATUS_IN_PROGRESS", false, "R2 3:10", period = 2)

    private fun parse(league: String, sessions: List<String>, eventStatus: String? = null): GameEventItem {
        val competitions = sessions.joinToString(",") { """{"status":$it,"competitors":[]}""" }
        val ownStatus = eventStatus?.let { ""","status":$it""" }.orEmpty()
        val raw = """{"events":[{"id":"1","date":"2026-12-19T23:00Z","name":"Event"$ownStatus,"competitions":[$competitions]}]}"""
        return EspnClient().parseScoreboardJson(raw, league, league.uppercase(), emptyList()).single()
    }

    @Test
    fun finishedFirstBoutOrSessionDoesNotCompleteTheEvent() {
        for (league in listOf("ufc", "f1")) {
            val between = parse(league, listOf(finished, scheduled))
            assertFalse(between.isCompleted, league)
            assertEquals("Main event", between.statusDetail)

            val running = parse(league, listOf(finished, inProgress, scheduled))
            assertTrue(running.isLive, league)
            assertFalse(running.isCompleted, league)
            assertEquals(2, running.period)
        }
    }

    @Test
    fun eventStatusWinsForMultiSessionEvents() {
        val card = parse("ufc", listOf(finished, scheduled), eventStatus = inProgress)
        assertTrue(card.isLive)
        assertFalse(card.isCompleted)
        assertTrue(parse("ufc", listOf(finished, scheduled), eventStatus = finished).isCompleted)
    }

    @Test
    fun eventCompletesOnceEverySessionIsFinishedOrCalledOff() {
        val canceled = status("STATUS_CANCELED", false, "Canceled")
        assertTrue(parse("f1", listOf(finished, finished)).isCompleted)
        assertTrue(parse("ufc", listOf(finished, canceled, finished)).isCompleted)
    }

    @Test
    fun singleCompetitionStillPrefersItsOwnStatus() {
        assertTrue(parse("nfl", listOf(finished), eventStatus = scheduled).isCompleted)
    }

    private val januaryKickoff = Instant.parse("2027-01-03T18:00:00Z").epochSecond

    private fun matchedReplay(
        league: String,
        title: String,
        addedEpochSec: Long,
        startTs: Long = januaryKickoff,
    ): SportsReplayEntity? {
        val game = GameEventItem(
            gameId = "${league}_1",
            league = league,
            leagueLabel = league.uppercase(),
            title = "Detroit Lions at Chicago Bears",
            startTs = startTs,
            statusName = "STATUS_FINAL",
            statusDetail = "Final",
            isLive = false,
            isCompleted = true,
            homeTeam = TeamCompetitor(
                name = "Chicago Bears", shortName = "Bears", abbreviation = "CHI", location = "Chicago", nickname = "Bears",
            ),
            awayTeam = TeamCompetitor(
                name = "Detroit Lions", shortName = "Lions", abbreviation = "DET", location = "Detroit", nickname = "Lions",
            ),
        )
        val index = SportsChannelMatcher.CatalogIndex(
            channels = emptyList(),
            sourcesById = emptyMap(),
            epgBySourceAndTvgIdLower = emptyMap(),
            epgByTvgIdLower = emptyMap(),
            replays = listOf(
                SportsReplayEntity(
                    replayId = "replay",
                    sourceId = "src_1",
                    streamRef = "https://cdn.example.com/replay.mp4",
                    title = title,
                    categoryName = "Replays",
                    normBlob = SmartChannelMapper.normalizeSearchBlob(title),
                    addedEpochSec = addedEpochSec,
                ),
            ),
        )
        return SportsChannelMatcher(myTeams = emptyList(), dmaDirectory = emptyMap())
            .attachFeedsToGame(game, index).matchedReplay
    }

    @Test
    fun januaryGameAcceptsAReplayNamedBySeasonYear() {
        assertEquals("replay", matchedReplay("nfl", "NFL 2026 Week 18 Lions vs Bears", januaryKickoff + 14_400L)?.replayId)
    }

    @Test
    fun previousYearIsStillRejectedWhenItIsNotASeasonName() {
        val sameDay = januaryKickoff + 14_400L
        assertNull(matchedReplay("nfl", "NFL 2026 Week 18 Lions vs Bears", 0L), "unknown upload time")
        assertNull(matchedReplay("nfl", "NFL 2026-01-04 Lions vs Bears", sameDay), "dated last season")
        assertNull(matchedReplay("nfl", "NFL 2025 Week 18 Lions vs Bears", sameDay), "two seasons back")
        val may = Instant.parse("2027-05-03T18:00:00Z").epochSecond
        assertNull(matchedReplay("mlb", "2026 Lions vs Bears", may + 14_400L, startTs = may), "single-year season")
        val november = Instant.parse("2027-11-07T18:00:00Z").epochSecond
        assertNull(matchedReplay("nfl", "NFL 2026 Week 9 Lions vs Bears", november + 14_400L, startTs = november))
    }
}
