package com.dialbird.app.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SessionPerformanceTest {
    @Test
    fun rollingPercentilesDiscardOldOrInvalidValuesAndIgnoreLateArrivalsAfterReset() {
        val metrics = SessionPerformance()
        val before = metrics.revision
        (1L..200L).forEach { metrics.record(LatencyMetric.SEARCH, it) }
        metrics.record(LatencyMetric.SEARCH, -5)
        assertEquals(LatencySummary(120, 200, 140, 194), metrics.snapshot().timings[LatencyMetric.SEARCH])
        metrics.clear()
        metrics.record(LatencyMetric.RESULTS, 99, before)
        assertTrue(metrics.snapshot().timings.isEmpty())
    }

    @Test
    fun rapidSwitchOnlyMeasuresLastRequestAndStallsRequireTheSameGeneration() {
        var now = 1L
        val metrics = SessionPerformance()
        val probe = PlaybackLatencyProbe(metrics) { now }
        probe.pressed("A", false)
        now = 101
        probe.pressed("B", true)
        probe.rendered("A")
        now = 131
        probe.rendered("B")
        probe.rendered("B")
        probe.buffering(0, 1, true, false)
        probe.buffering(0, 2, true, true)
        probe.buffering(0, 3, false, true)
        probe.buffering(2, 3, true, true)
        now += 22
        probe.buffering(2, 3, true, true)
        now += 12
        probe.buffering(2, 3, false, true)
        probe.error(2, true)
        probe.error(0, false)
        val snapshot = metrics.snapshot()
        assertEquals(2, snapshot.timings.size)
        assertEquals(1L, snapshot.openFailures)
        assertEquals(1L, snapshot.playbackErrors)
        assertEquals(LatencySummary(1, 30, 30, 30), snapshot.timings[LatencyMetric.RAPID_ZAP])
        assertEquals(LatencySummary(1, 34, 34, 34), snapshot.timings[LatencyMetric.REBUFFER])
    }

    @Test
    fun pauseAndSupersededOpensDoNotPolluteSuccessfulSamples() {
        val metrics = SessionPerformance()
        val probe = PlaybackLatencyProbe(metrics) { 5L }
        probe.buffering(0, 2, true, true)
        probe.paused(0, 2)
        probe.buffering(0, 2, false, true)
        probe.pressed("A", false, 3)
        probe.rendered("A", 4)
        probe.cancelPress()
        probe.rendered("A", 3)
        assertTrue(metrics.snapshot().timings.isEmpty())
    }

    @Test
    fun firstFrameIsRecordedOncePerOpenAndOnlyAfterConfirmedOutput() {
        var now = 100L
        val metrics = SessionPerformance.local
        metrics.clear()
        val tracker = TuneTimingTracker { now }
        val first = TuneTimingStage.FIRST_RENDERED_FRAME
        tracker.start(0, 1)
        metrics.clear()
        tracker.mark(0, 1, first)
        now += 30_000
        tracker.start(0, 2)
        tracker.mark(0, 1, first)
        tracker.mark(0, 2, first, false)
        now += 101
        tracker.mark(0, 2, first)
        tracker.mark(0, 2, first)
        tracker.start(1, 3)
        now += 12
        tracker.mark(1, 3, first)
        val timings = metrics.snapshot().timings
        assertEquals(LatencySummary(1, 101, 101, 101), timings[LatencyMetric.COLD_OPEN])
        assertEquals(LatencySummary(1, 12, 12, 12), timings[LatencyMetric.WARM_OPEN])
        metrics.clear()
    }
}
