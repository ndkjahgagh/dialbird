package com.dialbird.app.ui.player

import com.dialbird.app.JellyfinSkipSegmentMode
import com.dialbird.app.ui.theme.SystemTimeZoneRevision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WaveP22SharedUiTest {

    @Test
    fun coalescedSeekControllerMergesHeldRepeatsIntoSingleCommit() {
        val controller = CoalescedSeekController()
        assertFalse(controller.isActive)
        var preview = 0L
        repeat(40) {
            preview = controller.step(
                currentPosMs = 10_000L,
                durationMs = 1_000_000L,
                deltaMs = 15_000L,
                isLiveTimeshift = false,
            )
        }
        assertTrue(controller.isActive)
        assertEquals(610_000L, preview)
        assertEquals(610_000L, controller.consumeCommitTarget())
        assertNull(controller.consumeCommitTarget())
        assertFalse(controller.isActive)

        // Clamps to [0, durationMs]
        assertEquals(0L, controller.step(5_000L, 60_000L, -30_000L, isLiveTimeshift = false))
        assertEquals(60_000L, controller.step(5_000L, 60_000L, 90_000L, isLiveTimeshift = false))
        controller.cancel()
        assertFalse(controller.isActive)
        assertNull(controller.consumeCommitTarget())

        // Live timeshift accumulates relative delta
        controller.step(0L, 0L, -15_000L, isLiveTimeshift = true)
        controller.step(0L, 0L, -15_000L, isLiveTimeshift = true)
        assertEquals(-30_000L, controller.consumeCommitDelta())
        assertNull(controller.consumeCommitDelta())
    }

    @Test
    fun skipSegmentPollingDisabledWhenModeIsOff() {
        assertFalse(shouldPollForSkipSegments(JellyfinSkipSegmentMode.OFF, supportsSkipSegments = true, hasSegments = true))
        assertTrue(shouldPollForSkipSegments(JellyfinSkipSegmentMode.PROMPT, supportsSkipSegments = true, hasSegments = true))
        assertTrue(shouldPollForSkipSegments(JellyfinSkipSegmentMode.AUTO_SKIP, supportsSkipSegments = true, hasSegments = true))
        assertFalse(shouldPollForSkipSegments(JellyfinSkipSegmentMode.PROMPT, supportsSkipSegments = true, hasSegments = false))
        assertFalse(shouldPollForSkipSegments(JellyfinSkipSegmentMode.AUTO_SKIP, supportsSkipSegments = false, hasSegments = true))
    }

    @Test
    fun systemTimeZoneRevisionBumpIncrementsCounter() {
        val before = SystemTimeZoneRevision.current
        SystemTimeZoneRevision.bump()
        assertEquals(before + 1, SystemTimeZoneRevision.current)
    }
}
