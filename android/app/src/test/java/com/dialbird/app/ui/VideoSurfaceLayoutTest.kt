package com.dialbird.app.ui

import androidx.compose.ui.unit.IntSize
import com.dialbird.app.player.VideoAspectMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoSurfaceLayoutTest {
    @Test
    fun nativeMpvOwnsTheLetterboxWhilePipReportsOnlyVisibleVideo() {
        val box = IntSize(1920, 1080)
        val native = videoOutputLayout(box, VideoAspectMode.FIT, 2.4f, nativeLetterbox = true)
        assertEquals(box, native.renderer)
        assertEquals(IntSize(1920, 800), native.visible)
        val fourThree = videoOutputLayout(box, VideoAspectMode.RATIO_4_3, 2.4f, nativeLetterbox = true)
        assertEquals(box, fourThree.renderer)
        assertEquals(IntSize(1440, 1080), fourThree.visible)
        val preview = videoOutputLayout(box, VideoAspectMode.FIT, 2.4f)
        assertEquals(native.visible, preview.renderer)
        val fill = videoOutputLayout(box, VideoAspectMode.FILL, 4f / 3f)
        assertEquals(box, fill.visible)
        assertEquals(IntSize(1920, 1440), fill.renderer)
    }

    @Test
    fun fitAndFixedModesUseVisibleVideoBoundsInBothOrientations() {
        assertEquals(IntSize(1080, 608), videoOutputSize(1080, 1920, VideoAspectMode.FIT, 16f / 9f))
        assertEquals(IntSize(608, 1080), videoOutputSize(1920, 1080, VideoAspectMode.FIT, 9f / 16f))
        assertEquals(IntSize(1440, 1080), videoOutputSize(1920, 1080, VideoAspectMode.RATIO_4_3, 16f / 9f))
        assertEquals(IntSize(1280, 720), videoOutputSize(1280, 960, VideoAspectMode.RATIO_16_9, 4f / 3f))
    }

    @Test
    fun viewFillCropsOutsideTheReportedFrameWithoutStretch() {
        val visible = videoOutputSize(1440, 1080, VideoAspectMode.FILL, 16f / 9f)
        assertEquals(IntSize(1440, 1080), visible)
        assertEquals(IntSize(1920, 1080), videoFillSize(visible, 16f / 9f))
        val wide = IntSize(1920, 1080)
        assertEquals(IntSize(1920, 1440), videoFillSize(wide, 4f / 3f))
        assertEquals(wide, videoFillSize(wide, 16f / 9f))
    }

    @Test
    fun singlePlayerPreservesTheFullSourceBeforeClippingAtDisplayResolution() {
        val viewport = IntSize(784, 350)
        val fill = videoOutputLayout(viewport, VideoAspectMode.FILL, 320f / 180f)
        assertEquals(viewport, fill.visible)
        assertEquals(IntSize(784, 441), fill.renderer)
        assertEquals(96f * fill.renderer.width / 320f, 96f * fill.renderer.height / 180f, 0.001f)
        val tile = videoOutputLayout(viewport, VideoAspectMode.FILL, 320f / 180f, cropInView = false)
        assertEquals(viewport, tile.renderer)
        assertEquals(viewport, tile.visible)
    }

    @Test
    fun unknownTileRatioPreservesItsParentBoundsUntilFirstSize() {
        val tile = IntSize(300, 400)
        for (ratio in listOf(null, Float.NaN, Float.POSITIVE_INFINITY, -1f, 0f)) {
            assertEquals(tile, videoOutputSize(tile.width, tile.height, VideoAspectMode.FIT, ratio))
            assertEquals(tile, videoFillSize(tile, ratio))
        }
        assertEquals(IntSize(1, 1), videoOutputSize(0, 0, VideoAspectMode.FIT, 16f / 9f))
    }

    @Test
    fun onlyTheSingleFullscreenPlayerOwnsTheAssOverlay() {
        assertTrue(shouldMountAssOverlay(true, 0, hasPlayerBounds = true, isInsetOrTile = false))
        assertFalse(shouldMountAssOverlay(true, 0, hasPlayerBounds = false, isInsetOrTile = false))
        assertFalse(shouldMountAssOverlay(true, 0, hasPlayerBounds = true, isInsetOrTile = true))
        assertFalse(shouldMountAssOverlay(true, 1, hasPlayerBounds = true, isInsetOrTile = false))
        assertFalse(shouldMountAssOverlay(false, 0, hasPlayerBounds = true, isInsetOrTile = false))
    }

    @Test
    fun insetOrderIsConfiguredBeforeAttachmentOnLegacyAndroidAndInPlaceOnApi36() {
        assertTrue(needsPreAttachOverlay(true, 35))
        assertFalse(needsPreAttachOverlay(false, 35))
        assertFalse(needsPreAttachOverlay(true, 36))
        assertTrue(tileCompositionOrder(true) > tileCompositionOrder(false))
        assertTrue(tileCompositionOrder(true) < 0)
    }
}
