package com.dialbird.app.player

import com.dialbird.app.player.api.SlotPlaybackStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SeekRangeStateMachineTest {
    @Test
    fun undispatchedAndSupersededRestartsDoNotSettlePendingSeekAndCompletionResetsDispatchedSeq() {
        val sm = SeekRangeStateMachine(pendingTimeoutMs = 5_000L, rangePollIntervalMs = 1_000L)
        sm.resetForOpen(1L)
        sm.onTimePosSample(currentOpenGen = 1L, timePosSec = 10.0, nowMs = 100L)
        assertEquals(10_000L, sm.confirmedPositionMs)

        val seek1 = assertNotNull(
            sm.beginSeek(
                currentOpenGen = 1L,
                targetMs = 60_000L,
                status = SlotPlaybackStatus.READY,
                hasMediaItem = true,
                nowMs = 200L,
            ),
        )
        // D18 / PLAT-01: restart before seek1 is dispatched (dispatchedSeekSeq == 0L) must not settle.
        assertNull(sm.onPlaybackRestart(currentOpenGen = 1L, liveTimePosSec = 10.5))
        assertEquals(60_000L, sm.pendingSeekPositionMs(1L, nowMs = 250L))
        assertEquals(10_000L, sm.confirmedPositionMs)

        sm.markSeekDispatched(1L, seek1.seekSeq)
        val seek2 = assertNotNull(
            sm.beginSeek(
                currentOpenGen = 1L,
                targetMs = 120_000L,
                status = SlotPlaybackStatus.READY,
                hasMediaItem = true,
                nowMs = 300L,
            ),
        )
        // Restart for superseded seek1 must be ignored.
        assertNull(sm.onPlaybackRestart(currentOpenGen = 1L, liveTimePosSec = 60.0, observedSeekSeq = seek1.seekSeq))
        assertEquals(120_000L, sm.currentPositionMs(1L, nowMs = 350L))

        sm.markSeekDispatched(1L, seek2.seekSeq)
        val completed = assertNotNull(sm.onPlaybackRestart(currentOpenGen = 1L, liveTimePosSec = 120.25))
        assertEquals(SeekCompleted(openGen = 1L, confirmedPositionMs = 120_250L), completed)
        assertEquals(0L, sm.dispatchedSeekSeq)
        assertNull(sm.pendingSeek)
        assertEquals(120_250L, sm.confirmedPositionMs)
    }

    @Test
    fun cancelPendingSeekAndRangePollingHandleNegativeMonotonicClocks() {
        val sm = SeekRangeStateMachine(pendingTimeoutMs = 5_000L, rangePollIntervalMs = 1_000L)
        sm.resetForOpen(2L)
        val seek = assertNotNull(
            sm.beginSeek(
                currentOpenGen = 2L,
                targetMs = 30_000L,
                status = SlotPlaybackStatus.READY,
                hasMediaItem = true,
                nowMs = -5_000L,
            ),
        )
        sm.markSeekDispatched(2L, seek.seekSeq)
        sm.cancelPendingSeek(2L, seek.seekSeq)
        assertNull(sm.pendingSeek)
        assertEquals(0L, sm.dispatchedSeekSeq)

        assertTrue(sm.shouldPollSeekableRange(nowMs = -2_000L))
        assertFalse(sm.shouldPollSeekableRange(nowMs = -1_500L))
        assertTrue(sm.shouldPollSeekableRange(nowMs = -1_000L))
        assertTrue(sm.shouldPollSeekableRange(nowMs = -900L, force = true))
    }
}
