package com.dialbird.app.recording

import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.GameFeedOption
import kotlin.test.Test
import kotlin.test.assertEquals

/** A guide may list a week ahead, but its listings are booked only about 62 hours before they start. */
class AutoDvrBookingLeadTest {
    private val nowSec = 1_800_000_000L
    private val channel = ChannelEntity(
        channelId = "a", sourceId = "src_1", title = "Sports a", tvgIdLower = "a.us", streamRef = "https://cdn.example.com/a.ts",
    )

    private fun rule(type: String) = AutoDvrRuleEntity(
        id = "rule", label = "Lions", ruleType = type, matchQuery = "Lions", enabled = true, channelId = "a",
    )

    private fun airing(startSec: Long) = EpgProgramEntity(
        sourceId = "src_1", tvgIdLower = "a.us", startEpochSec = startSec, endEpochSec = startSec + 3_600L, title = "Lions at Bears",
    )

    private fun game(startSec: Long, confidence: String) = GameEventItem(
        gameId = "game", league = "nba", title = "Lions at Bears", startTs = startSec,
        feeds = listOf(GameFeedOption(channelId = "a", sourceId = "src_1", title = "Sports a", carriageConfidence = confidence)),
    )

    private fun starts(
        rule: AutoDvrRuleEntity,
        programs: List<EpgProgramEntity> = emptyList(),
        games: List<GameEventItem> = emptyList(),
        at: Long = nowSec,
        offsetMinutes: Int = 0,
    ) = AutoDvrRuleEvaluator.planNewProgramsToSchedule(
        rules = listOf(rule),
        upcomingPrograms = programs,
        channels = listOf(channel),
        existingRecordings = emptyList(),
        nowSec = at,
        matchedGames = games,
        channelPrefs = mapOf("a" to ChannelPrefEntity(channelId = "a", epgOffsetMinutes = offsetMinutes)),
    ).candidates.map { it.startEpochSec }

    @Test
    fun aListingIsBookedOnlyOnceItComesWithinTheLead() {
        val near = nowSec + 61 * 3_600L
        val far = nowSec + 63 * 3_600L
        for (type in listOf(AutoDvrRuleTypes.TEAM, AutoDvrRuleTypes.KEYWORD, AutoDvrRuleTypes.CHANNEL_SHOW)) {
            val listings = listOf(airing(near), airing(far))
            assertEquals(listOf(near), starts(rule(type), listings), type)
            assertEquals(listOf(near, far), starts(rule(type), listings, at = nowSec + 2 * 3_600L), type)
            // The lead counts to the time the channel really shows it.
            assertEquals(emptyList(), starts(rule(type), listOf(airing(near)), offsetMinutes = 120), type)
        }
    }

    @Test
    fun aGameWaitsOnlyWhenTheGuideNamesItsChannel() {
        val inFiveDays = nowSec + 5 * 86_400L
        val team = rule(AutoDvrRuleTypes.TEAM)
        assertEquals(emptyList(), starts(team, games = listOf(game(inFiveDays, "confirmed_xmltv"))))
        assertEquals(listOf(inFiveDays), starts(team, games = listOf(game(inFiveDays, "confirmed_xmltv")), at = nowSec + 3 * 86_400L))
        assertEquals(listOf(inFiveDays), starts(team, games = listOf(game(inFiveDays, "network_suggestion"))))
    }

    @Test
    fun aRepeatingRuleStillBooksAWeek() {
        val daily = rule(AutoDvrRuleTypes.RECURRING).copy(
            recurrenceRule = "DAILY", recurrenceStartMinutes = 600, recurrenceDurationMinutes = 60,
        )
        assertEquals(5, starts(daily).size)
    }
}
