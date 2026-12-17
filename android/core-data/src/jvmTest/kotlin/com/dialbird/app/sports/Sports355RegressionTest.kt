package com.dialbird.app.sports

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.IOException
import kotlin.test.Test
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
}
