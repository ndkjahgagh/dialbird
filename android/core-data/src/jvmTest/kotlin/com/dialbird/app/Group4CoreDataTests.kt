package com.dialbird.app

import com.dialbird.app.recording.MultipartTimeline
import kotlin.test.Test
import kotlin.test.assertEquals

class Group4CoreDataTests {
    @Test
    fun l1_totalDurationMsReturnsZeroUnlessEveryPartIsKnown() {
        val timeline = MultipartTimeline(2)
        timeline.updatePartDuration(0, 60_000L)
        assertEquals(0L, timeline.totalDurationMs())
        timeline.updatePartDuration(1, 90_000L)
        assertEquals(150_000L, timeline.totalDurationMs())
    }

    @Test
    fun l1_forwardJumpNeverLandsBeforeCurrentPositionOnStaleProbedDuration() {
        val timeline = MultipartTimeline(1)
        timeline.updatePartDuration(0, 60_000L)
        val (part, offset) = timeline.resolveRelativeJump(currentPartIndex = 0, currentPartPosMs = 65_000L, deltaMs = 30_000L)
        assertEquals(0, part)
        assertEquals(65_000L, offset)
    }
}
