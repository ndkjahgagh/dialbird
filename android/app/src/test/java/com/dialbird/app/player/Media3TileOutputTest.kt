package com.dialbird.app.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Media3TileOutputTest {
    @Test
    fun aRetainedTileGetsANewDeadlineAfterReattachmentEvenIfCountersDisappear() {
        val output = Media3TileOutput()
        val guard = VideoOutputGuard()
        fun sample(time: Long, rendered: Long?) = guard.sample(time, output.counter(rendered, guard), true)
        assertFalse(output.onSizeChanged(800, 450, false, guard))
        assertNull(output.counter(null, guard))
        output.onFrame()
        assertEquals(VideoOutputGuard.Action.NONE, sample(0, 93))
        assertFalse(output.onSizeChanged(0, 0, true, guard))
        assertTrue(output.onSizeChanged(1920, 1080, true, guard))
        assertEquals(VideoOutputGuard.Action.NONE, sample(50_000, null))
        assertEquals(VideoOutputGuard.Action.NONE, sample(61_999, 0))
        assertEquals(VideoOutputGuard.Action.RESTART, sample(62_000, 0))
        assertFalse(output.onSizeChanged(0, 0, true, guard))
        assertTrue(output.onSizeChanged(1920, 1080, true, guard))
        assertEquals(VideoOutputGuard.Action.NONE, sample(63_000, 0))
        assertEquals(VideoOutputGuard.Action.FAIL, sample(75_000, 0))
        assertEquals(VideoOutputGuard.Action.NONE, sample(90_000, 0))
    }

    @Test
    fun activeVideoAndIneligiblePeriodsNeverTriggerRecovery() {
        val output = Media3TileOutput()
        val guard = VideoOutputGuard()
        assertTrue(output.onSizeChanged(1280, 720, true, guard))
        for (i in 0L..20L) {
            val count = output.counter(i, guard)
            assertEquals(VideoOutputGuard.Action.NONE, guard.sample(i * 2_000, count, true))
        }
        assertEquals(VideoOutputGuard.Action.NONE, guard.sample(80_000, 20, false))
        assertEquals(VideoOutputGuard.Action.NONE, guard.sample(100_000, 20, true))
        output.onFrame()
        assertNull(output.counter(null, guard))
    }

    @Test
    fun dropFallbackSurvivesLayoutUpdatesOnlyOnCrowdedTiles() {
        assertEquals(60, multiViewFrameRateCap(60, 4, 0))
        assertEquals(30, multiViewFrameRateCap(60, 4, 1))
        assertEquals(24, multiViewFrameRateCap(24, 3, 2))
        assertEquals(60, multiViewFrameRateCap(60, 2, 1))
    }

    @Test
    fun successfulWritesDoNotPrimeAnAudioFlushAfterAGap() {
        val detector = AudioTrackStallDetector()
        fun write(time: Long, blocked: Boolean) = detector.observe(123, true, blocked, time)
        assertEquals(AudioTrackStallDetector.Action.NONE, write(0, true))
        assertEquals(AudioTrackStallDetector.Action.NONE, write(100, false))
        assertEquals(AudioTrackStallDetector.Action.NONE, write(313, true))
        assertEquals(AudioTrackStallDetector.Action.NONE, write(510, true))
        assertEquals(AudioTrackStallDetector.Action.FLUSH_REPRIME, write(526, true))
    }
}
