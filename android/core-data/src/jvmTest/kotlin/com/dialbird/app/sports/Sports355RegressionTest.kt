package com.dialbird.app.sports

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.time.Instant
import java.util.TimeZone as JavaTimeZone
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Sports355RegressionTest {
    @Test
    fun oldSuccessCannotClearNewBackoff429() = runBlocking {
        verifyOldSuccessCannotClearNewBackoff("HTTP/2 429")
    }

    @Test
    fun oldSuccessCannotClearNewBackoff403() = runBlocking {
        verifyOldSuccessCannotClearNewBackoff("HTTP/2 403")
    }

    @Test
    fun newerSuccessAfterBackoffExpiresClearsBackoff() = runBlocking {
        var now = 5_000L
        val client = EspnClient(nowMillis = { now }, jitterMsProvider = { 0L }, textFetcher = { url ->
            if (url.endsWith("=fail")) throw IOException("HTTP/2 429") else "{}"
        })
        client.fetchGameBoxScore("one", "fail", "nba", "basketball/nba")
        assertTrue(client.isEndpointBackedOff("boxscore:nba"))
        now += 120_000L
        client.fetchGameBoxScore("two", "ok", "nba", "basketball/nba")
        assertFalse(client.isEndpointBackedOff("boxscore:nba"))
    }

    private suspend fun verifyOldSuccessCannotClearNewBackoff(httpError: String) {
        withTimeout(10_000L) {
            val started = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val client = EspnClient(nowMillis = { 5_000L }, jitterMsProvider = { 0L }, textFetcher = { url ->
                if (url.endsWith("=1")) {
                    started.complete(Unit)
                    finish.await()
                    "{}"
                } else {
                    throw IOException(httpError)
                }
            })
            val old = async { client.fetchGameBoxScore("one", "1", "nba", "basketball/nba") }
            started.await()
            client.fetchGameBoxScore("two", "2", "nba", "basketball/nba")
            val blocked = client.isEndpointBackedOff("boxscore:nba")
            finish.complete(Unit)
            old.await()
            assertTrue(blocked, "The second request must engage backoff ($httpError)")
            assertTrue(client.isEndpointBackedOff("boxscore:nba"), "Older success erased newer backoff ($httpError)")
        }
    }

    @Test
    fun m124_alertOnlyUsesEasternDateWindowUnderNonUsTimezone() = runBlocking {
        val prevTz = JavaTimeZone.getDefault()
        try {
            JavaTimeZone.setDefault(JavaTimeZone.getTimeZone("Asia/Tokyo"))
            val myTeam = MyTeamConfig(
                key = "celtics",
                displayName = "Boston Celtics",
                shortName = "Celtics",
                badgeCode = "BOS",
                leagues = listOf(TeamLeagueConfig("nba", "basketball/nba", "2")),
            )
            val nba = ScoreboardConfig("nba", "NBA", "basketball/nba")
            val nfl = ScoreboardConfig("nfl", "NFL", "football/nfl")

            // 2026-12-14T16:30:00Z -> Dec 15 01:30 in Tokyo, Dec 14 11:30 in New York (>= 04:00 Eastern -> only 20261214)
            val middayEasternMs = Instant.parse("2026-12-14T16:30:00Z").toEpochMilli()
            val urlsMidday = CopyOnWriteArrayList<String>()
            val clientMidday = EspnClient(nowMillis = { middayEasternMs }, textFetcher = { url ->
                urlsMidday.add(url)
                """{"events":[]}"""
            })
            clientMidday.fetchMyTeamsAndLeague(listOf(myTeam), null, listOf(nba, nfl), alertOnly = true)
            val sbUrlsMidday = urlsMidday.filter { "/scoreboard" in it }
            assertEquals(1, sbUrlsMidday.size)
            assertTrue("dates=20261214" in sbUrlsMidday.single(), "Expected Eastern date 20261214, got: $sbUrlsMidday")
            assertFalse(urlsMidday.any { "/football/nfl/" in it }, "alertOnly must fetch only followed teams' leagues")

            // 2026-12-15T06:30:00Z -> Dec 15 15:30 in Tokyo, Dec 15 01:30 in New York (< 04:00 Eastern -> 20261214 and 20261215)
            val earlyEasternMs = Instant.parse("2026-12-15T06:30:00Z").toEpochMilli()
            val urlsEarly = CopyOnWriteArrayList<String>()
            val clientEarly = EspnClient(nowMillis = { earlyEasternMs }, textFetcher = { url ->
                urlsEarly.add(url)
                """{"events":[]}"""
            })
            clientEarly.fetchMyTeamsAndLeague(listOf(myTeam), null, listOf(nba, nfl), alertOnly = true)
            val sbUrlsEarly = urlsEarly.filter { "/scoreboard" in it }
            assertEquals(2, sbUrlsEarly.size)
            assertTrue(sbUrlsEarly.any { "dates=20261214" in it })
            assertTrue(sbUrlsEarly.any { "dates=20261215" in it })
        } finally {
            JavaTimeZone.setDefault(prevTz)
        }
    }
}
