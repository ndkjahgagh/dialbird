package com.dialbird.app

import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.sports.EspnClient
import com.dialbird.app.sports.ScoreboardConfig
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class SportsRefreshTest {
    @Test
    fun cachedDaysKeepTheirTimestampAndMalformedRefreshPreservesScores() = runBlocking {
        val calls = AtomicInteger()
        var payload = """{"events":[{"id":"101","date":"2026-11-25T20:00Z","name":"Away at Home"}]}"""
        var now = 1_795_622_400_000L
        val transport = OkHttpClient.Builder().addInterceptor { request ->
            calls.incrementAndGet()
            Response.Builder().request(request.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(payload.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val client = EspnClient(IptvHttpClient(transport), nowMillis = { now })
        val league = ScoreboardConfig("nfl", "NFL", "football/nfl")
        val first = client.fetchMyTeamsAndLeague(emptyList(), league, listOf(league))
        assertEquals(3, calls.get())
        assertEquals(1, first.scoreboardEventsByLeague.getValue("nfl").size)
        now += 10_000L
        val cached = client.fetchMyTeamsAndLeague(emptyList(), league, listOf(league))
        assertEquals(3, calls.get())
        assertEquals(first.lastSuccessEpochSec, cached.lastSuccessEpochSec, 0.0)
        payload = "{}"
        val stale = client.fetchMyTeamsAndLeague(emptyList(), league, listOf(league), forceRefresh = true)
        assertTrue(stale.scoresStale)
        assertEquals(first.allEvents, stale.allEvents)
        assertEquals(first.lastSuccessEpochSec, stale.lastSuccessEpochSec, 0.0)
        val cleared = client.fetchMyTeamsAndLeague(emptyList(), null, listOf(league), enabledLeagues = emptySet())
        assertTrue(cleared.allEvents.isEmpty())
        assertEquals(6, calls.get())
        val second = ScoreboardConfig("nba", "NBA", "basketball/nba")
        val unavailable = client.fetchMyTeamsAndLeague(emptyList(), second, listOf(second))
        assertTrue(unavailable.scoresStale)
        assertEquals(0.0, unavailable.lastSuccessEpochSec, 0.0)
    }
}
