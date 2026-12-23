package com.dialbird.app.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VideoFrameStallDetectorTest {
    @Test
    fun frameProgressRestartsWindowAndOneIncidentIsReportedOnce() {
        val detector = VideoFrameStallDetector()
        assertFalse(detector.sample(0L, 19L, true))
        assertFalse(detector.sample(10_000L, 20L, true))
        assertFalse(detector.sample(21_999L, 20L, true))
        assertTrue(detector.sample(22_000L, 20L, true))
        detector.suspendObservation()
        assertFalse(detector.sample(23_000L, 22L, true))
        assertFalse(detector.sample(40_000L, 22L, true))
        detector.reset()
        assertFalse(detector.sample(41_000L, 1L, true))
        assertTrue(detector.sample(53_000L, 1L, true))
    }

    @Test
    fun missingOutputPauseAndSeekCannotAccumulateFrozenTime() {
        val detector = VideoFrameStallDetector()
        assertFalse(detector.sample(0, 100, true))
        assertFalse(detector.sample(12_000, null, true))
        assertFalse(detector.sample(25_000, 100, true))
        assertFalse(detector.sample(37_000, 100, false))
        assertFalse(detector.sample(52_000, 100, true))
        detector.suspendObservation()
        assertFalse(detector.sample(90_000, 100, true))
        assertFalse(detector.sample(101_999, 100, true))
        assertTrue(detector.sample(102_000, 100, true))
    }

    @Test
    fun rendererWithAnUnsupportedOrConstantTimingProbeNeverArms() {
        val detector = VideoFrameStallDetector(requireProgressBeforeArming = true)
        assertFalse(detector.sample(0, 1, true))
        assertFalse(detector.sample(40_000, 1, true))
        assertFalse(detector.sample(41_000, 2, true))
        assertTrue(detector.sample(53_000, 2, true))
    }

    @Test
    fun sustainedProgressAllowsAnotherReport() {
        for ((rearmAfterMs, expected) in listOf(60_000L to listOf(12L, 142L), null to listOf(12L))) {
            val detector = VideoFrameStallDetector(rearmAfterMs = rearmAfterMs)
            // Frozen until 20 s, 30 s of progress, a 10 s freeze, 70 s of progress, frozen again.
            val reports = (0L..160L).filter { s ->
                val token = when {
                    s < 20L -> 0L
                    s < 50L -> s
                    s < 60L -> 49L
                    s < 131L -> s
                    else -> 130L
                }
                detector.sample(s * 1_000L, token, true)
            }
            assertEquals(expected, reports)
        }
    }

    @Test
    fun onlyTheLastMinuteOfAKnownLengthIsNearTheEnd() {
        assertTrue(VideoFrameStallDetector.isNearEnd(3_540_000L, 3_600_000L))
        assertFalse(VideoFrameStallDetector.isNearEnd(3_539_999L, 3_600_000L))
        assertFalse(VideoFrameStallDetector.isNearEnd(10_000L, 0L))
        assertFalse(VideoFrameStallDetector.isNearEnd(null, 3_600_000L))
    }

    @Test
    fun clockRewindAndCounterReplacementStartNewObservation() {
        val detector = VideoFrameStallDetector()
        assertFalse(detector.sample(4_000, 100, true))
        assertFalse(detector.sample(1_000, 100, true))
        assertFalse(detector.sample(12_000, 1, true))
        assertFalse(detector.sample(23_999, 1, true))
        assertTrue(detector.sample(24_000, 1, true))
    }
}
