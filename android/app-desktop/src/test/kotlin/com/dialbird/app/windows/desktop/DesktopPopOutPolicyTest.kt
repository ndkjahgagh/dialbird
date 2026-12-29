package com.dialbird.app.windows.desktop

import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowState
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackStatus
import java.awt.Dimension
import java.awt.Rectangle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopPopOutPolicyTest {
    @Test
    fun compactDetachedTilesPrioritizeTheReturnActionAtHigherDensityAndFontScale() {
        assertFalse(useCompactReturnButton(widthDp = 268f, heightDp = 150f, fontScale = 1f))
        assertTrue(useCompactReturnButton(widthDp = 132f, heightDp = 74f, fontScale = 1f))
        assertTrue(useCompactReturnButton(widthDp = 268f, heightDp = 150f, fontScale = 2f))
        assertTrue(useCompactReturnButton(widthDp = 420f, heightDp = 96f, fontScale = 1f))
    }

    @Test
    fun pipInsetOwnsThePointerAboveEitherPrimaryTileOnlyInPairMode() {
        assertEquals(1, detachedPipInset("PIP", count = 2, primary = 0, zoomed = null))
        assertEquals(0, detachedPipInset("pip", count = 2, primary = 1, zoomed = null))
        assertNull(detachedPipInset("PIP", count = 2, primary = 1, zoomed = 0))
        assertNull(detachedPipInset("PIP", count = 1, primary = 0, zoomed = null))
        assertNull(detachedPipInset("PIP", count = 3, primary = 1, zoomed = null))
        assertNull(detachedPipInset("2-split", count = 2, primary = 1, zoomed = null))
        assertNull(detachedPipInset("2x2", count = 2, primary = 1, zoomed = null))
    }

    @Test
    fun escapedFullscreenRestoresMaximizedAndFocusLossCancelsPendingKeyUp() {
        val window = WindowState(placement = WindowPlacement.Maximized)
        val fullscreen = DesktopFullscreenToggleState(window)
        fullscreen.enterFullscreen()
        assertFalse(fullscreen.consumePendingEscape(KeyEventType.KeyDown))
        assertTrue(fullscreen.isFullscreen)
        assertTrue(fullscreen.exitOnEscape())
        assertEquals(WindowPlacement.Maximized, window.placement)
        assertTrue(fullscreen.consumePendingEscape(KeyEventType.KeyUp))
        assertFalse(fullscreen.consumePendingEscape(KeyEventType.KeyUp))
        fullscreen.enterFullscreen()
        assertTrue(fullscreen.exitOnEscape())
        fullscreen.cancelPendingEscape()
        assertFalse(fullscreen.consumePendingEscape(KeyEventType.KeyUp))
    }

    @Test
    fun fourTilesOpenInsideANegativeOriginWorkAreaWithoutOverlap() {
        val work = Rectangle(-1536, -120, 1536, 820)
        val requested = Rectangle(100, 100, 720, 430)
        val min = Dimension(400, 250)
        val tiles = (0..3).map { initialPopOutBounds(work, requested, min, it) }
        for ((index, bounds) in tiles.withIndex()) {
            assertTrue(work.contains(bounds))
            assertTrue(tiles.take(index).none { it.intersects(bounds) })
        }
        assertTrue(work.contains(initialPopOutBounds(work, requested, min, null)))
        val tiny = Rectangle(0, 0, 300, 200)
        assertEquals(tiny, initialPopOutBounds(tiny, requested, min, 2))
    }

    @Test
    fun detachedSurfaceMountsBeforeAllocationAndCoversTheOutgoingChannelUntilFirstFrame() {
        val previous = PlayerSlotState(slotId = 1, channelId = "old", firstFrameRendered = true)
        for (slot in listOf(null, previous, previous.copy(channelId = "live", firstFrameRendered = false))) {
            val result = detachedTilePresentation("live", slot, null)
            assertTrue(result.mountVideo)
            assertFalse(result.showPicture)
        }
        assertTrue(detachedTilePresentation("live", previous.copy(channelId = "live"), null).showPicture)
    }

    @Test
    fun failedTileDoesNotOfferAudioAndRecoveryReattachesBeforeNewVideo() {
        val ready = PlayerSlotState(slotId = 1, channelId = "live", status = SlotPlaybackStatus.READY, firstFrameRendered = true)
        val failed = ready.copy(status = SlotPlaybackStatus.ERROR)
        assertEquals(DetachedTilePresentation.FAILED, detachedTilePresentation("live", ready, "retry"))
        assertEquals(DetachedTilePresentation.FAILED, detachedTilePresentation("live", failed, null))
        assertEquals(DetachedTilePresentation.WAITING, detachedTilePresentation("next", failed, null))
        val retry = ready.copy(status = SlotPlaybackStatus.BUFFERING, firstFrameRendered = false)
        assertTrue(detachedTilePresentation("live", retry, null).mountVideo)
        assertEquals(DetachedTilePresentation.PLAYING, detachedTilePresentation("live", ready, null))
    }
}
