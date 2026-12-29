package com.dialbird.app.sports

import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class LiveSportsFreshnessTest {
    private val live = GameEventItem(gameId = "nba_1", espnEventId = "1", league = "nba",
        myTeamKeys = listOf("mine"), isLive = true,
        homeTeam = TeamCompetitor(abbreviation = "A", score = "1"),
        awayTeam = TeamCompetitor(abbreviation = "B", score = "1"))

    @Test fun finalTransitionBypassesTheLiveCacheAndFailedRequestsCannotExtendIt() = runBlocking {
        var now = 1000000L
        var status: String? = "4th"
        val calls = AtomicInteger()
        val client = EspnClient(nowMillis = { now }, textFetcher = {
            calls.incrementAndGet()
            val detail = status ?: error("offline")
            """{"header":{"competitions":[{"status":{"type":{"shortDetail":"$detail"}}}]}}"""
        })
        val completed = live.copy(isLive = false, isCompleted = true)
        suspend fun fetch(game: GameEventItem) = client.fetchGameBoxScore(game, "basketball/nba")
        assertEquals("4th", fetch(live)?.statusDetail)
        now += 1000
        status = null
        assertNull(fetch(completed))
        now += 120000
        status = "Final"
        assertEquals("Final", fetch(completed)?.statusDetail)
        val count = calls.get()
        now += 60000
        assertEquals("Final", fetch(completed)?.statusDetail)
        assertEquals(count, calls.get())
    }

    @Test fun spoilerProtectionSuppressesFreeTextEvenIfTheGameEnds() {
        fun alert(safe: Boolean): LiveScoreAlert {
            val monitor = ScoreAlertMonitor()
            monitor.evaluate(listOf(live), true, setOf("mine"), safe, nowMs = 1000000L)
            val ended = live.copy(homeTeam = live.homeTeam.copy(score = "2"),
                statusDetail = "A wins 2-1", statusName = "A wins", isCompleted = true, isLive = false)
            return checkNotNull(monitor.evaluate(listOf(ended), true, setOf("mine"), safe, nowMs = 1030000L))
        }
        val safe = alert(true)
        assertTrue(safe.isSpoilerSafe)
        assertEquals("B vs A", safe.headline)
        assertEquals("Live update", safe.detail)
        assertEquals("A wins 2-1", alert(false).detail)
    }

    @Test fun liveFreshnessTracksTheActualScoreNotCachedInactiveDaysOrAFailedPoll() = runBlocking {
        val today = LocalDate.of(2026, 12, 14)
        var now = today.atTime(12, 0).atZone(ZoneId.of("UTC")).toInstant().toEpochMilli()
        var available = true
        val fetches = AtomicInteger()
        val client = EspnClient(nowMillis = { now }, textFetcher = { url ->
            fetches.incrementAndGet()
            when {
                "dates=20261214" !in url -> """{"events":[]}"""
                !available -> "{}"
                else -> """{"events":[{"id":"1","status":{"type":{"name":"STATUS_IN_PROGRESS"}}}]}"""
            }
        })
        val league = ScoreboardConfig("nba", "NBA", "basketball/nba")
        suspend fun poll() = client.fetchMyTeamsAndLeague(emptyList(), league, listOf(league))
        assertTrue(poll().allEvents.single().isLive)
        now += 360000L
        val refreshed = poll()
        assertEquals(4, fetches.get())
        assertFalse(refreshed.scoresStale)
        assertEquals(now / 1000.0, refreshed.lastSuccessEpochSec, 0.0)
        now += 120000L
        available = false
        val stale = poll()
        assertTrue(stale.scoresStale)
        assertEquals(refreshed.lastSuccessEpochSec, stale.lastSuccessEpochSec, 0.0)
    }
    @Test fun incompleteScoreNeverReplacesAnObservedPairButZeroIsValid() {
        val monitor = ScoreAlertMonitor(cooldownMs = 1L)
        fun observe(away: String, now: Long) = monitor.evaluate(
            listOf(live.copy(awayTeam = live.awayTeam.copy(score = away))),
            enabled = true, myTeamKeys = setOf("mine"), nowMs = now,
        )
        assertNull(observe("", 1_000L))
        assertNull(observe("2", 2_000L))
        assertNull(observe("  ", 3_000L))
        assertNull(observe("2", 4_000L))
        assertEquals("B 0 - 1 A", observe("0", 5_000L)?.headline)
    }

    @Test fun teamScheduleReplacesStaleLiveScoreAcrossAllViews() = runBlocking {
        var now = java.time.Instant.parse("2026-12-14T19:00:00Z").toEpochMilli()
        var offline = false
        val league = ScoreboardConfig("nba", "NBA", "basketball/nba")
        val team = MyTeamConfig("mine", "Mine", "Mine", badgeCode = "M",
            leagues = listOf(TeamLeagueConfig("nba", league.sportPath, "1")))
        val client = EspnClient(nowMillis = { now }, textFetcher = { url ->
            if ("scoreboard" in url && offline) error("scoreboard unavailable")
            val status = if (offline) """{"name":"STATUS_FINAL","completed":true}""" else """{"name":"STATUS_IN_PROGRESS"}"""
            """{"events":[{"id":"1","date":"2026-12-14T18:00:00Z","status":{"type":$status}}]}"""
        })
        suspend fun poll() = client.fetchMyTeamsAndLeague(listOf(team), league, listOf(league), forceRefresh = true)
        assertTrue(poll().allEvents.single().isLive)
        now += 61_000L
        offline = true
        val result = poll()
        assertTrue(result.scoresStale)
        assertTrue(result.allEvents.single().isCompleted)
        assertTrue(result.teamSchedules.getValue("mine").single().isCompleted)
        assertTrue(result.scoreboardEventsByLeague.getValue("nba").single().isCompleted)
    }

    @Test fun scoreboardAndScheduleResponsesShareABoundedPipeline() = runBlocking {
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val bothInFlight = CompletableDeferred<Unit>()
        val client = EspnClient(textFetcher = {
            val current = active.incrementAndGet()
            peak.updateAndGet { prior -> maxOf(prior, current) }
            try {
                if (current >= 2) bothInFlight.complete(Unit)
                withTimeout(2_000L) { bothInFlight.await() }
                """{"events":[]}"""
            } finally { active.decrementAndGet() }
        })
        val league = ScoreboardConfig("nba", "NBA", "basketball/nba")
        val teams = (1..6).map {
            MyTeamConfig("key$it", "Mine", "Mine", badgeCode = "M",
                leagues = listOf(TeamLeagueConfig("nba", league.sportPath, it.toString())))
        }
        client.fetchMyTeamsAndLeague(teams, league, listOf(league), forceRefresh = true)
        assertEquals(2, peak.get())
        assertEquals(0, active.get())
    }
}
