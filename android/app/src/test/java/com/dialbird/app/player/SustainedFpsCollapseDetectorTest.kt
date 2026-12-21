package com.dialbird.app.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SustainedFpsCollapseDetectorTest {
    @Test
    fun unknownOrAlreadyDepressedRateUsesDroppedFramesWithoutCountingIntentionalSkips() {
        for (fps in listOf(-1f, 0f, 3f, Float.NaN)) {
            val detector = SustainedFpsCollapseDetector()
            for (second in 0L..8L) {
                val result = detector.sample(second * 1_000L, 20L + 3 * second, fps, true, 900L + 22 * second)
                assertEquals(second == 8L, result.isDegradedCollapse)
                assertFalse(result.isRecovered)
            }
        }
        // A low-cadence feed, pre-existing drops or intentional renderer skips are not new drops.
        val sparse = SustainedFpsCollapseDetector()
        for (second in 0L..16L) {
            assertFalse(sparse.sample(second * 1_000L, 3 * second, -1f, true, 900L).isDegradedCollapse)
        }
    }

    @Test
    fun stuckOutputAndOneDropBurstAreNotSustainedCollapse() {
        val stuck = SustainedFpsCollapseDetector()
        val burst = SustainedFpsCollapseDetector()
        for (second in 0L..16L) {
            val still = stuck.sample(second * 1_000L, 30L, 60f, true, second * 60L)
            assertFalse(still.isDegradedCollapse)
            assertFalse(still.isRecovered)
            val dropped = if (second == 0L) 0L else 500L
            assertFalse(burst.sample(second * 1_000L, second * 4L, -1f, true, dropped).isDegradedCollapse)
        }
        val delayed = SustainedFpsCollapseDetector()
        delayed.sample(0L, 0L, -1f, true, 0L)
        assertFalse(delayed.sample(15_000L, 45L, -1f, true, 300L).isDegradedCollapse)
    }

    @Test
    fun counterResetsInsideAnIntervalDiscardBothHistories() {
        for (resetRendered in listOf(true, false)) {
            val detector = SustainedFpsCollapseDetector()
            detector.sample(0L, 50L, -1f, true, 100L)
            detector.sample(3_000L, 59L, -1f, true, 166L)
            detector.sample(6_000L, 68L, -1f, true, 232L)
            detector.sample(7_000L, 71L, -1f, true, 254L)
            // Roll back relative to the previous tick, but stay above the last interval boundary.
            val frames = if (resetRendered) 70L else 74L
            val drops = if (resetRendered) 276L else 250L
            assertFalse(detector.sample(8_000L, frames, -1f, true, drops).isDegradedCollapse)
            assertFalse(detector.sample(12_000L, frames + 12, -1f, true, drops + 88).isDegradedCollapse)
            assertTrue(detector.sample(16_000L, frames + 24, -1f, true, drops + 176).isDegradedCollapse)
        }
    }

    @Test
    fun bufferingMissingCountersAndSeeksCannotBridgeAnObservationWindow() {
        for (interruption in 0..2) {
            val detector = SustainedFpsCollapseDetector()
            detector.sample(0L, 0L, 50f, true)
            detector.sample(3_000L, 15L, 50f, true)
            detector.sample(6_000L, 30L, 50f, true)
            when (interruption) {
                0 -> detector.sample(7_000L, 35L, 50f, false)
                1 -> detector.sample(7_000L, null, 50f, true)
                else -> detector.reset()
            }
            assertFalse(detector.sample(8_000L, 40L, 50f, true).isDegradedCollapse)
            assertFalse(detector.sample(12_000L, 60L, 50f, true).isDegradedCollapse)
            assertTrue(detector.sample(16_000L, 80L, 50f, true).isDegradedCollapse)
        }
    }

    @Test
    fun sustainedRecoveryClearsOnlyCollapseDecimation() {
        val detector = SustainedFpsCollapseDetector()
        detector.sample(0L, 0L, -1f, true, 0L)
        detector.sample(4_000L, 12L, -1f, true, 88L)
        assertTrue(detector.sample(8_000L, 24L, -1f, true, 176L).isDegradedCollapse)
        val brief = detector.sample(12_000L, 124L, -1f, true, 176L)
        assertFalse(brief.isRecovered)
        // Visible progress accompanied by heavy loss does not count as healthy.
        assertFalse(detector.sample(16_000L, 204L, -1f, true, 276L).isRecovered)
        assertFalse(detector.sample(20_000L, 304L, -1f, true, 276L).isRecovered)
        val recovered = detector.sample(24_000L, 404L, -1f, true, 276L)
        assertTrue(recovered.isRecovered)
        assertFalse(recovered.isDegradedCollapse)
        assertFalse(recovered.canRetryFullRate)
        assertFalse(multiViewDropDecimation(false, 4, 0, recovered.isDegradedCollapse))
        assertTrue(multiViewDropDecimation(false, 4, 1, recovered.isDegradedCollapse))
        assertFalse(multiViewDropDecimation(false, 2, 1, recovered.isDegradedCollapse))
    }

    @Test
    fun hfrRecoveryRequiresThreeStableWindowsAfterTheLastBurst() {
        val detector = SustainedFpsCollapseDetector()
        fun sample(tick: Long, drops: Long) = detector.sample(tick * 2_000L, 60L * tick, 60f, true, drops)
        for (tick in 0L..10L) assertFalse(sample(tick, 0).canRetryFullRate)
        detector.onDropBurst()
        for (tick in 11L..21L) assertFalse(sample(tick, 0).canRetryFullRate)
        // A meaningful new loss breaks the full-rate cooldown even if output remains smooth.
        assertFalse(sample(22L, 8).canRetryFullRate)
        for (tick in 23L..33L) assertFalse(sample(tick, 8).canRetryFullRate)
        assertTrue(sample(34L, 8).canRetryFullRate)
        assertFalse(detector.sample(70_000L, 2100, 60f, false, 8).canRetryFullRate)
    }

    @Test
    fun failedMultiViewTrialsBackOffPerTileAndRemainBounded() {
        val tile = MultiViewHfrRecovery()
        for (seconds in listOf(24, 48, 96, 192, 240, 240)) {
            // The same tile can get fresh counters after a selector change or a rebuild.
            val detector = SustainedFpsCollapseDetector()
            detector.sample(0, 0, 60f, true)
            for (second in 2..seconds step 2) {
                val capped = detector.sample(second * 1_000L, second * 30L, 60f, true)
                assertEquals(second == seconds, tile.shouldRetry(1, capped))
                if (second == 24) {
                    // A different tile or a newly tuned stream still gets its first trial.
                    assertTrue(MultiViewHfrRecovery().shouldRetry(1, capped))
                    assertTrue(capped.canRetryFullRate)
                }
            }
        }
    }

    @Test
    fun onlySustainedHighRateOutputRestoresTheInitialMultiViewRetry() {
        val tile = MultiViewHfrRecovery()
        val detector = SustainedFpsCollapseDetector()
        var now = 0L
        var rendered = 0L
        fun play(fps: Int, seconds: Int, capped: Boolean): Boolean {
            var retry = false
            repeat(seconds / 2) {
                now += 2_000L
                rendered += 2L * fps
                val sample = detector.sample(now, rendered, 60f, true)
                retry = tile.shouldRetry(if (capped) 1 else 0, sample)
            }
            return retry
        }
        detector.sample(now, rendered, 60f, true)
        assertTrue(play(30, 24, capped = true))
        // The rendition can stay at 30 after removing the drop cap. A short HFR
        // run following it must not inherit any of those stable seconds.
        assertFalse(play(30, 32, capped = false))
        assertFalse(play(60, 22, capped = false))
        detector.onDropBurst()
        assertFalse(play(30, 24, capped = true))
        detector.onDropBurst()
        assertFalse(play(30, 46, capped = true))
        assertTrue(play(30, 2, capped = true))
        assertFalse(play(50, 24, capped = false))
        detector.onDropBurst()
        assertTrue(play(30, 24, capped = true))
    }
}
