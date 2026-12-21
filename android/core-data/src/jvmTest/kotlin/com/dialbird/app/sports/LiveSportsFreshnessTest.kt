package com.dialbird.app.sports

import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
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
        var now = today.atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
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
}
