package com.dialbird.app.player

import com.dialbird.app.testing.DialbirdGlobalStateRule
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.Closeable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The order in which the engine takes a routed slot down: close the session, stop mpv, then free the account. */
class MpvRoutedTeardownTest {

    @get:Rule
    val globalStateRule = DialbirdGlobalStateRule()

    private val account = "acct_routed"
    private val executor = MpvSerialExecutor(slotId = 0, prepGen = 1L)
    private val drain = MpvProviderDrain().apply { onLeaseAcquired(account) }
    private val events = CopyOnWriteArrayList<String>()
    private val session = Closeable { record("close") }

    @After
    fun tearDown() {
        executor.dispose(quiesce = {}, destroy = {})
    }

    private fun awaitAccount(timeoutMs: Long): Boolean =
        runBlocking { withTimeoutOrNull(timeoutMs) { ViewerTransport.awaitHandoff(account) } } == true

    /** Notes [event], and whether the account was already handed over when it happened. */
    private fun record(event: String) {
        events += if (awaitAccount(50L)) "$event after the drain" else event
    }

    @Test
    fun stoppingClosesTheSessionThenMpvThenCompletesTheDrain() {
        drain.stopRouted(executor, session, detachObservers = { record("detach") }) { record("stop") }
        assertTrue(awaitAccount(5_000L))
        assertEquals(listOf("detach", "close", "stop"), events)
    }

    @Test
    fun aFailingSessionCloseNeitherSkipsTheStopNorLeaksTheDrain() {
        drain.stopRouted(executor, Closeable { error("close failed") }) {
            record("stop")
            error("stop failed")
        }
        assertTrue(awaitAccount(5_000L))
        assertEquals(listOf("stop"), events)
    }

    @Test
    fun disposalThatOvertakesAQueuedStopStillClosesTheSessionBeforeTheDrainCompletes() {
        val running = CountDownLatch(1)
        val gate = CountDownLatch(1)
        assertTrue(
            executor.submit {
                running.countDown()
                gate.await(10, TimeUnit.SECONDS)
            },
        )
        assertTrue(running.await(5, TimeUnit.SECONDS))
        drain.stopRouted(executor, session) { record("skipped stop") }
        drain.disposeRouted(
            executor = executor,
            session = session,
            detachObservers = { record("detach") },
            stop = { record("stop") },
            destroy = { record("destroy") },
        )
        gate.countDown()
        assertTrue(awaitAccount(5_000L))
        assertEquals(listOf("detach", "close", "stop", "destroy"), events)
    }

    @Test
    fun aSlotThatIsAlreadyDisposedStillCompletesTheDrain() {
        executor.dispose(quiesce = {}, destroy = {})
        drain.begin()
        drain.disposeRouted(executor, session, stop = { record("stop") }, destroy = { record("destroy") })
        assertTrue(awaitAccount(5_000L))
        assertEquals(emptyList<String>(), events)
    }
}
