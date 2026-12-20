package com.dialbird.app.windows.desktop.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

class MpvRenderPacingTest {
    private val period = MpvRenderPipeline.MULTI_VIEW_MIN_FRAME_INTERVAL_NS
    private val start = 1_000_000_000L

    @Test
    fun smallTimerOvershootsDoNotAccumulateAcrossOneMinuteOfRendering() {
        var anchor = start
        val jitter = 800_000L
        repeat(1_800) {
            val now = anchor + period + jitter
            anchor = MpvRenderPipeline.multiViewPacingAnchorNs(now, anchor, period, false, false)
            val delay = MpvRenderPipeline.multiViewPacingDelayNs(true, false, false, now, anchor, period)
            assertEquals(period - jitter, delay)
        }
        assertEquals(start + 1_800 * period, anchor)
    }

    @Test
    fun correctionIsBoundedAndStallsRebaseWithoutCatchUp() {
        val deadline = start + period
        val limit = period / 10
        val atLimit = deadline + limit
        assertEquals(deadline, MpvRenderPipeline.multiViewPacingAnchorNs(atLimit, start, period, false, false))
        assertEquals(period - limit, MpvRenderPipeline.multiViewPacingDelayNs(true, false, false, atLimit, deadline, period))
        for (now in listOf(atLimit + 1L, deadline + 8 * period)) {
            val anchor = MpvRenderPipeline.multiViewPacingAnchorNs(now, start, period, false, false)
            assertEquals(now, anchor)
            assertEquals(period, MpvRenderPipeline.multiViewPacingDelayNs(true, false, false, now, anchor, period))
        }
    }

    @Test
    fun initialUnpacedPausedAndForcedFramesUseActualTime() {
        val now = start + period + 500_000L
        assertEquals(now, MpvRenderPipeline.multiViewPacingAnchorNs(now, 0L, period, false, false))
        assertEquals(now, MpvRenderPipeline.multiViewPacingAnchorNs(now, start, 0L, false, false))
        assertEquals(now, MpvRenderPipeline.multiViewPacingAnchorNs(now, start, period, true, false))
        assertEquals(now, MpvRenderPipeline.multiViewPacingAnchorNs(now, start, period, false, true))
        assertEquals(0L, MpvRenderPipeline.multiViewPacingDelayNs(true, false, false, now, now, 0L))
    }

    @Test
    fun runningTickCanRearmItselfWithoutSchedulingDuplicates() {
        val signal = AtomicBoolean(true)
        val scheduled = mutableListOf<FutureTask<Unit>>()
        var drains = 0
        lateinit var timer: MultiViewPacingTick
        timer = MultiViewPacingTick(signal, {
            drains++
            if (drains == 1) timer.arm(2L) else timer.clear()
        }) { task, delay ->
            assertEquals(scheduled.size.toLong() + 1L, delay)
            FutureTask(task, Unit).also { scheduled.add(it) }
        }

        timer.arm(1L)
        timer.arm(1L)
        assertEquals(1, scheduled.size)
        scheduled.first().run()
        assertTrue(signal.get())
        assertEquals(2, scheduled.size)
        scheduled.last().run()
        assertEquals(2, drains)
        assertFalse(signal.get())
    }

    @Test
    fun cancelledRunnableCannotConsumeReplacementTick() {
        val signal = AtomicBoolean(true)
        val tasks = mutableListOf<Runnable>()
        var drains = 0
        val timer = MultiViewPacingTick(signal, { drains++ }) { task, _ ->
            tasks.add(task)
            FutureTask(task, Unit)
        }
        timer.arm(1L)
        timer.clear()
        assertTrue(signal.compareAndSet(false, true))
        timer.arm(2L)
        // Simulate cancel(false) after the executor already started the old runnable.
        tasks.first().run()
        assertEquals(0, drains)
        assertTrue(signal.get())
        tasks.last().run()
        assertEquals(1, drains)
    }

    @Test
    fun rejectedTickReleasesSignalForNextUpdate() {
        val signal = AtomicBoolean(true)
        val timer = MultiViewPacingTick(signal, { error("Unexpected drain") }) { _, _ ->
            throw RejectedExecutionException()
        }
        timer.arm(1L)
        assertTrue(signal.compareAndSet(false, true))
    }
}
