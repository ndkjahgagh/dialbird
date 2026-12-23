package com.dialbird.app.windows.desktop.player

import com.dialbird.app.player.MpvRenderSample
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopVideoProgressTest {
    private val ready = PlayerSlotState(
        slotId = 1, channelId = "test", hasMediaItem = true, status = SlotPlaybackStatus.READY,
        firstFrameRendered = true, videoWidth = 640, videoHeight = 360, isPlaying = true, playWhenReady = true,
    )

    @Test
    fun onlyVisiblePlayingVideoIsEligible() {
        assertTrue(ready.canObserveVideo(true, true, false))
        assertTrue(ready.copy(isLive = false).canObserveVideo(true, true, false))
        assertTrue(ready.copy(isMultiView = true).canObserveVideo(true, true, false))
        assertFalse(ready.canObserveVideo(false, true, false))
        assertFalse(ready.canObserveVideo(true, false, false))
        assertFalse(ready.canObserveVideo(true, true, true))
        listOf(
            ready.copy(status = SlotPlaybackStatus.ENDED), ready.copy(hasMediaItem = false),
            ready.copy(isPlaying = false), ready.copy(playWhenReady = false),
            ready.copy(isConnecting = true), ready.copy(isBuffering = true), ready.copy(videoWidth = 0),
            ready.copy(firstFrameRendered = false), ready.copy(videoFpsFloat = 0.1f),
        ).forEach { assertFalse(it.canObserveVideo(true, true, false)) }
    }

    @Test
    fun reportsOneFrozenSlotAndDoesNotRearmOnSameFeedRecovery() {
        val primary = DesktopVideoProgress()
        val other = DesktopVideoProgress()
        val events = mutableListOf<Long>()
        for (s in 0L..50L) {
            val reopened = s >= 14L
            val switched = s >= 30L
            val frame = if (s == 0L || s == 14L || s == 30L) 1L else 2L
            if (primary.sample(s * 1_000L, if (switched) "b" else "a", if (reopened) 2L else 1L, frame)) events += s
            assertFalse(other.sample(s * 1_000L, "other", 1L, s))
        }
        assertEquals(listOf(13L, 43L), events)
    }

    @Test
    fun doNotCountSeeksDetachmentsClockGapsOrStaticTimerData() {
        val watch = DesktopVideoProgress()
        for (s in 0L..60L) {
            if (s in 24L..31L) continue
            val token = when (s) {
                0L, 12L, 22L -> 1L
                10L -> null
                else -> 2L
            }
            assertFalse(watch.sample(s * 1_000L, "test", if (s < 20L) 1L else 2L, token))
        }
    }

    @Test
    fun gpuPassTokenRequiresFreshIntegerSamplesAndIgnoresRedraws() {
        val sample = """{"fresh":[{"samples":[108040,110640]}],"redraw":[{"samples":[100]}]}"""
        val token = MpvRenderSample.freshToken(sample)
        assertTrue(token != null)
        assertEquals(token, MpvRenderSample.freshToken(sample.replace("100]", "110]")))
        assertNotEquals(token, MpvRenderSample.freshToken(sample.replace("110640", "110620")))
        assertNull(MpvRenderSample.freshToken("""{"fresh":[],"redraw":[{"samples":[100]}]}"""))
        assertNull(MpvRenderSample.freshToken("""{"fresh":[{"samples":[null]}]}"""))
        assertNull(MpvRenderSample.freshToken("invalid"))
        assertNull(MpvRenderSample.freshToken(null))
    }
}
