package com.dialbird.app.recording

import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.GameFeedOption
import kotlin.test.Test
import kotlin.test.assertEquals

class AutoDvrTeamRebookTest {
    private val nowSec = 1_800_000_000L
    private val kickoffSec = nowSec + 7_200L
    private val finalWhistleSec = kickoffSec + 10_800L

    private val rule = AutoDvrRuleEntity(
        id = "rule_team",
        label = "Lions",
        ruleType = AutoDvrRuleTypes.TEAM,
        matchQuery = "Lions",
        enabled = true,
        channelId = null,
    )

    private fun channel(id: String, heightPx: Int) = ChannelEntity(
        channelId = id,
        sourceId = "src_1",
        title = "Sports $id",
        tvgIdLower = "$id.us",
        streamRef = "https://cdn.example.com/$id.ts",
        heightPx = heightPx,
    )

    private fun airing(channelId: String, title: String, subtitle: String = "", startSec: Long = kickoffSec) =
        EpgProgramEntity(
            sourceId = "src_1",
            tvgIdLower = "$channelId.us",
            startEpochSec = startSec,
            endEpochSec = finalWhistleSec,
            title = title,
            subtitle = subtitle,
        )

    private fun recording(startSec: Long, endSec: Long, title: String, status: String) = Recording(
        id = "rec_a",
        channelId = "a",
        sourceId = "src_1",
        channelTitle = "Sports a",
        groupKey = "sports",
        feedKey = "a",
        title = title,
        startMs = startSec * 1000L,
        endMs = endSec * 1000L,
        status = status,
    )

    private fun plan(existing: List<Recording>, heightA: Int, heightB: Int, startB: Long = kickoffSec) =
        AutoDvrRuleEvaluator.planNewProgramsToSchedule(
            rules = listOf(rule),
            upcomingPrograms = listOf(
                airing("a", "NFL Football", subtitle = "Lions at Bears"),
                airing("b", "Detroit Lions at Chicago Bears", startSec = startB),
            ),
            channels = listOf(channel("a", heightA), channel("b", heightB)),
            existingRecordings = existing,
            nowSec = nowSec,
        ).candidates

    @Test
    fun laterPassDoesNotBookTheSameGameOnAnotherChannelUnderAnotherTitle() {
        assertEquals(listOf("a"), plan(emptyList(), heightA = 1080, heightB = 480).map { it.channel.channelId })
        for (status in listOf(Recording.SCHEDULED, Recording.DISMISSED)) {
            val booked = listOf(recording(kickoffSec, finalWhistleSec, "NFL Football", status))
            assertEquals(emptyList(), plan(booked, heightA = 1080, heightB = 480), "$status, booked channel first")
            assertEquals(emptyList(), plan(booked, heightA = 480, heightB = 1080), "$status, other channel first")
            assertEquals(
                emptyList(),
                plan(booked, heightA = 1080, heightB = 480, startB = kickoffSec - 300L),
                "$status, other channel starts earlier",
            )
        }
    }

    @Test
    fun neighbouringRecordingOnOneChannelDoesNotSuppressTheGameOnAnother() {
        val neighbour = recording(kickoffSec - 3_600L, kickoffSec + 120L, "Evening News", Recording.SCHEDULED)
        assertEquals(listOf("b"), plan(listOf(neighbour), heightA = 1080, heightB = 480).map { it.channel.channelId })
    }

    @Test
    fun shortRecordingInsideTheGameOnOneChannelDoesNotSuppressTheGameOnAnother() {
        val short = recording(kickoffSec + 3_600L, kickoffSec + 5_400L, "Local Headlines", Recording.SCHEDULED)
        assertEquals(listOf("b"), plan(listOf(short), heightA = 1080, heightB = 480).map { it.channel.channelId })
    }

    @Test
    fun showBookedStraightAfterTheAiringDoesNotSuppressAGameWithALongerEstimatedEnd() {
        val airingEndSec = kickoffSec + 9_000L
        val postgame = recording(airingEndSec, airingEndSec + 1_800L, "Postgame Show", Recording.SCHEDULED)
        val game = GameEventItem(
            gameId = "game_1",
            league = "nba",
            title = "Lions at Bears",
            startTs = kickoffSec,
            feeds = listOf(GameFeedOption(channelId = "a", sourceId = "src_1", title = "Sports a")),
        )
        val booked = AutoDvrRuleEvaluator.planNewProgramsToSchedule(
            rules = listOf(rule),
            upcomingPrograms = listOf(airing("a", "Lions at Bears").copy(endEpochSec = airingEndSec)),
            channels = listOf(channel("a", 1080)),
            existingRecordings = listOf(postgame),
            nowSec = nowSec,
            matchedGames = listOf(game),
        ).candidates
        assertEquals(listOf(Triple("a", kickoffSec, airingEndSec)), booked.map {
            Triple(it.channel.channelId, it.startEpochSec, it.endEpochSec)
        })
    }

    @Test
    fun guideFillerNamingTheTeamIsNeverRecorded() {
        fun titlesBooked(ruleType: String, vararg titles: String) = titles.filter { title ->
            AutoDvrRuleEvaluator.planNewProgramsToSchedule(
                rules = listOf(rule.copy(ruleType = ruleType)),
                upcomingPrograms = listOf(airing("a", title)),
                channels = listOf(channel("a", 1080)),
                existingRecordings = emptyList(),
                nowSec = nowSec,
            ).candidates.isNotEmpty()
        }
        val real = arrayOf(
            "Detroit Lions at Chicago Bears",
            "Next Gen Lions",
            "No Game No Life: Lions",
            "Lions: The Game Tonight",
            "Lions Past: The Glory Years",
            "Past: A Lions Story",
        )
        for (type in listOf(AutoDvrRuleTypes.TEAM, AutoDvrRuleTypes.KEYWORD)) {
            assertEquals(
                real.toList(),
                titlesBooked(
                    type,
                    "Detroit Lions \u2014 No game right now",
                    "Lions: No games scheduled",
                    "Next game: Detroit Lions at Chicago Bears at 02/19/2027 2:35 PM EST",
                    "Upcoming - Detroit Lions at Chicago Bears",
                    "Past: Detroit Lions vs Chicago Bears",
                    "Lions Event Slot \u2014 No active game",
                    *real,
                ),
                type,
            )
        }
    }

    @Test
    fun fillerDescribedOnlyInTheSubtitleIsNeverRecorded() {
        for (type in listOf(AutoDvrRuleTypes.TEAM, AutoDvrRuleTypes.KEYWORD)) {
            val booked = AutoDvrRuleEvaluator.planNewProgramsToSchedule(
                rules = listOf(rule.copy(ruleType = type)),
                upcomingPrograms = listOf(
                    airing("a", "Detroit Lions event feed", subtitle = "Next scheduled game: Detroit Lions at Chicago Bears"),
                    airing("c", "Detroit Lions event feed", subtitle = "No further game time published in this schedule."),
                    airing("b", "NFL Football", subtitle = "Detroit Lions at Chicago Bears"),
                ),
                channels = listOf(channel("a", 1080), channel("b", 480), channel("c", 1080)),
                existingRecordings = emptyList(),
                nowSec = nowSec,
            ).candidates.map { it.channel.channelId }
            assertEquals(listOf("b"), booked, type)
        }
    }

    @Test
    fun programsTheGuideLabelsAsSomethingElseAreNotTheTeam() {
        fun booked(title: String, category: String, type: String = AutoDvrRuleTypes.TEAM) =
            AutoDvrRuleEvaluator.planNewProgramsToSchedule(
                rules = listOf(rule.copy(matchQuery = "Arkansas", ruleType = type)),
                upcomingPrograms = listOf(airing("a", title).copy(category = category)),
                channels = listOf(channel("a", 1080)),
                existingRecordings = emptyList(),
                nowSec = nowSec,
            ).candidates.isNotEmpty()

        assertEquals(false, booked("Live: Good Morning Arkansas", "Series, News"))
        assertEquals(false, booked("Arkansas Today at Noon", "News"))
        assertEquals(false, booked("Arkansas Style", "Series, Newsmagazine"))
        assertEquals(true, booked("Arkansas at Auburn", "Sports, College Football"))
        assertEquals(true, booked("Arkansas Football Weekly", "Series, Sports talk"))
        assertEquals(true, booked("Arkansas at Auburn", "Special, Basketball"))
        assertEquals(true, booked("Arkansas at Auburn", ""))
        assertEquals(true, booked("Arkansas at Auburn", "Series"))
        assertEquals(true, booked("Arkansas vs. Auburn", "News"))
        assertEquals(true, booked("Live: Good Morning Arkansas", "Series, News", AutoDvrRuleTypes.KEYWORD))
    }
}
