package com.dialbird.app.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.MediaSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(UnstableApi::class)
class SingleViewUhdPlaybackTest {
    @Test
    fun unknownRateLiveHevcRequestsThroughputOnlyOnTheAffectedDecoder() {
        fun needsHint(
            singleTs: Boolean = true,
            decoder: String = "c2.mtk.hevc.decoder",
            mime: String = MimeTypes.VIDEO_H265,
            width: Int = 3840,
            height: Int = 2160,
            fps: Float = Format.NO_VALUE.toFloat(),
            alreadySet: Boolean = false,
        ) = needsUhdOperatingRate(singleTs, decoder, mime, width, height, fps, alreadySet)

        assertTrue(needsHint())
        assertFalse(needsHint(singleTs = false))
        assertFalse(needsHint(decoder = "c2.android.hevc.decoder"))
        assertFalse(needsHint(mime = MimeTypes.VIDEO_H264))
        assertFalse(needsHint(width = 1920, height = 1080))
        assertFalse(needsHint(fps = 29.97f))
        assertFalse(needsHint(fps = 59.94f))
        assertFalse(needsHint(alreadySet = true))
    }

    @Test
    fun fixedStreamAndIsolatedStartupDropsNeverSetAnArtificialThirtyFpsLimit() {
        val recovery = UhdFrameRateRecovery()
        for (i in 0L..8L) assertFalse(recovery.shouldLimit(i * 6_000L, 60, hasLowerRate = false))
        assertFalse(recovery.shouldLimit(60_000L, 60, hasLowerRate = true))
        assertFalse(recovery.shouldLimit(90_001L, 60, hasLowerRate = true))
        assertFalse(recovery.shouldLimit(96_001L, 30, hasLowerRate = true))
        assertFalse(recovery.limited)
    }

    @Test
    fun adaptiveUhdRecoversItsOriginalRateAndBacksOffIfItDropsAgain() {
        val recovery = UhdFrameRateRecovery()
        assertFalse(recovery.shouldLimit(0L, 120, true))
        assertTrue(recovery.shouldLimit(6_000L, 120, true))
        assertNull(recovery.retry(29_999L, true, 30, null))
        assertNull(recovery.retry(30_000L, false, 30, null))
        assertEquals(120, recovery.retry(31_000L, true, 30, null))
        assertNull(recovery.retry(32_000L, true, 30, null))
        assertFalse(recovery.shouldLimit(33_000L, 120, true))
        assertTrue(recovery.shouldLimit(39_000L, 120, true))
        assertNull(recovery.retry(63_000L, true, 30, null))
        assertEquals(60, recovery.retry(87_000L, true, 30, 60))
    }

    @Test
    fun retuneReleasesOnlyAnOwnedCapAndKeepsDecoderAndDisplayLimits() {
        val recovery = UhdFrameRateRecovery()
        fun arm() {
            assertFalse(recovery.shouldLimit(1_000L, 60, true))
            assertTrue(recovery.shouldLimit(8_000L, 60, true))
        }
        arm()
        assertEquals(60, recovery.reset(30, null))
        arm()
        assertNull(recovery.reset(30, 30))
        arm()
        assertNull(recovery.retry(32_000L, true, 24, null))
        assertFalse(recovery.limited)
    }

    @Test
    fun repeatedStarvationNeedsTwoSeparateEpisodesInTheSameUhdProgram() {
        val state = DynamicAdaptiveLoadControl.UhdReserveState()
        val period = MediaSource.MediaPeriodId("live")
        fun firstRecovery() {
            state.reset()
            state.elapsedMs(1_500L, period, 1_000_000L, true, 1_000L)
            assertFalse(state.repeatedRebuffer)
            state.resumed(5_000L)
        }
        firstRecovery()
        assertEquals(0L, state.elapsedMs(8_000L, period, 3_000_000L, true, 7_500L))
        assertTrue(state.repeatedRebuffer)
        assertEquals(3_000L, state.elapsedMs(11_000L, period, 3_000_000L, true, 7_500L))
        assertTrue(state.repeatedRebuffer)
        state.resumed(11_000L)
        assertFalse(state.repeatedRebuffer)
        firstRecovery()
        state.elapsedMs(8_000L, period, 1_000_000L, true, 1_000L)
        assertFalse(state.repeatedRebuffer)
        firstRecovery()
        state.elapsedMs(40_000L, period, 3_000_000L, true, 39_000L)
        assertFalse(state.repeatedRebuffer)
        firstRecovery()
        state.elapsedMs(8_000L, MediaSource.MediaPeriodId("other"), 3_000_000L, true, 7_500L)
        assertFalse(state.repeatedRebuffer)
        firstRecovery()
        state.elapsedMs(8_000L, period, 100_000L, true, 7_500L)
        assertFalse(state.repeatedRebuffer)
        firstRecovery()
        state.elapsedMs(8_000L, period, 3_000_000L, false, C.TIME_UNSET)
        assertFalse(state.repeatedRebuffer)
    }

    @Test
    fun repeatedUhdReserveExpiresAndRetainsLiveOffsetAndAllocatorEscapes() {
        val policy = DynamicAdaptiveLoadControl.computePolicy(
            isMultiView = false, multiViewTileCount = 1, isLiveContent = true,
            liveBufferProfile = LiveBufferProfile.NORMAL, effectiveLiveBackBufferMs = 0,
            forwardCapBytes = 32 * 1024 * 1024, backCapBytes = 4 * 1024 * 1024,
            isProgressiveTsLive = true,
        )
        fun ready(buffer: Long, wait: Long, offset: Long = C.TIME_UNSET, full: Boolean = false) =
            policy.canStartPlayback(true, true, buffer, offset, full, wait, repeatedRebuffer = true)
        assertEquals(8_000_000L, policy.loadingMinimumUs(true, repeatedRebuffer = true))
        assertFalse(ready(4_500_000L, 4_500L))
        assertTrue(ready(7_500_000L, 2_000L))
        assertFalse(ready(1_800_000L, 7_499L))
        assertTrue(ready(1_800_000L, 7_500L))
        assertFalse(ready(1_799_999L, 8_000L))
        assertTrue(ready(1_000_000L, 1L, offset = 2_000_000L))
        assertTrue(ready(400_000L, 1L, full = true))
        assertFalse(ready(0L, 7_500L, full = true))
        assertTrue(policy.canStartPlayback(false, true, 1_800_000L, C.TIME_UNSET, false, repeatedRebuffer = true))
    }
}
