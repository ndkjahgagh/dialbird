package com.dialbird.app.vm

import com.dialbird.app.vm.core.InProcessPeriodicSyncScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** D-04: Desktop keeps playlists/EPG fresh in-process while the app runs (including hidden in the tray). */
@OptIn(ExperimentalCoroutinesApi::class)
class InProcessPeriodicSyncSchedulerTest {
    private val dispatcher = StandardTestDispatcher()

    private class Recorder {
        val calls = mutableListOf<Boolean>()
        var next: (Boolean) -> PeriodicRefreshOutcome = { PeriodicRefreshOutcome.NOT_DUE }
    }

    private fun TestScope.scheduler(rec: Recorder): InProcessPeriodicSyncScheduler {
        val scope = CoroutineScope(SupervisorJob(backgroundScope.coroutineContext[Job]) + dispatcher)
        return InProcessPeriodicSyncScheduler(
            scope = scope,
            refresh = { allow -> rec.calls += allow; rec.next(allow) },
            nowMs = { testScheduler.currentTime },
            initialDelayMs = 1_000L,
            checkIntervalMs = 10_000L,
            maxDeferralMs = 30_000L,
        )
    }

    @Test
    fun checksPeriodicallyOnlyWhileEnabled() = runTest(dispatcher) {
        val rec = Recorder()
        val s = scheduler(rec)
        s.configure(intervalHours = 12, enabled = false)
        advanceTimeBy(60_000L); runCurrent()
        assertTrue(rec.calls.isEmpty())
        assertFalse(s.isRunning)

        s.configure(intervalHours = 6, enabled = true)
        assertEquals(6, s.intervalHours)
        advanceTimeBy(1_001L); runCurrent()
        assertEquals(1, rec.calls.size)
        advanceTimeBy(10_000L); runCurrent()
        assertEquals(2, rec.calls.size)

        s.configure(intervalHours = 6, enabled = false)
        advanceTimeBy(60_000L); runCurrent()
        assertEquals(2, rec.calls.size)
        assertFalse(s.isRunning)
    }

    @Test
    fun deferredRefreshIsRetriedAndForcedAfterMaxDeferral() = runTest(dispatcher) {
        val rec = Recorder()
        rec.next = { allow -> if (allow) PeriodicRefreshOutcome.STARTED else PeriodicRefreshOutcome.DEFERRED_BUSY }
        val s = scheduler(rec)
        s.configure(intervalHours = 12, enabled = true)
        advanceTimeBy(1_001L); runCurrent()
        assertEquals(listOf(false), rec.calls)
        assertEquals(PeriodicRefreshOutcome.DEFERRED_BUSY, s.lastOutcome)
        val firstDeferral = s.deferredSinceMs
        // Retried every check (not skipped until the next launch) without forcing while under the budget.
        advanceTimeBy(20_000L); runCurrent()
        assertEquals(listOf(false, false, false), rec.calls)
        assertEquals(firstDeferral, s.deferredSinceMs)
        // Past the 30 s budget the next check forces the refresh even though the app is still busy.
        advanceTimeBy(10_000L); runCurrent()
        assertEquals(true, rec.calls.last())
        assertEquals(PeriodicRefreshOutcome.STARTED, s.lastOutcome)
        assertNull(s.deferredSinceMs)
        s.stop()
    }

    @Test
    fun nudgeTriggersAnImmediateCheck() = runTest(dispatcher) {
        val rec = Recorder()
        val s = scheduler(rec)
        s.configure(intervalHours = 12, enabled = true)
        advanceTimeBy(1_001L); runCurrent()
        assertEquals(1, rec.calls.size)
        s.nudge()
        runCurrent()
        assertEquals(2, rec.calls.size)
        // A settings change (forceUpdate) also re-checks right away.
        s.configure(intervalHours = 24, enabled = true, forceUpdate = true)
        runCurrent()
        assertEquals(3, rec.calls.size)
        s.stop()
    }
}
