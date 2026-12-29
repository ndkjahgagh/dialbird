package com.dialbird.app.ui.multiview

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import com.dialbird.app.ui.resetJvmKeyRepeatState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class MultiViewPipTest {
    @Test fun zoomAndInsetStayInOnePhysicalPaneInBothOrientations() {
        val vertical = IntRect(400, -16, 440, 1100)
        val inset = computeMultiViewTileRegions("PIP", 1200, 1000, 2, 4, vertical, true)
        assertEquals(IntRect(440, 0, 1200, 1000), inset.first())
        assertTrue(inset.last().left >= 440 && inset.last().right <= 1200)
        val horizontal = IntRect(-10, 600, 1400, 640)
        val zoom = computeMultiViewTileRegions("2x2", 1200, 1000, 4, 4, horizontal, false, zoomedTileIndex = 2)
        assertEquals(IntRect(0, 0, 1200, 600), zoom[2])
        assertTrue(zoom.filterIndexed { i, _ -> i != 2 }.all { it.width == 0 })
        val clipped = computeMultiViewTileRegions("PIP", 1000, 600, 2, 4, IntRect(-4, 0, 34, 650), true)
        assertEquals(34, clipped.first().left)
    }

    @Test fun movingFoldsNeverCoverPipOrZoomWhileChangingThePrimaryTile() {
        val window = IntRect(0, 0, 1217, 933)
        for (vertical in listOf(true, false)) {
            val axis = if (vertical) window.width else window.height
            val steps = listOf(null, -15, 181, axis / 2, axis - 38, axis - 6, axis + 2, null)
            steps.forEach { start ->
                val hinge = start?.let {
                    if (vertical) IntRect(it, -23, it + 31, window.bottom + 16)
                    else IntRect(-12, it, window.right + 4, it + 31)
                }
                for (primary in 0..1) {
                    for (zoom in listOf(null, 0, 1)) {
                        for (layout in listOf("PIP", "2-split", "2x2")) {
                            if (zoom == null && layout != "PIP") continue
                            val count = if (layout == "2x2") 4 else 2
                            val tiles = computeMultiViewTileRegions(
                                layout, window.width, window.height, count, 6, hinge, vertical,
                                primaryTileIndex = primary, zoomedTileIndex = zoom,
                            )
                            val owner = tiles[zoom ?: primary]
                            assertTrue(owner.width > 0 && owner.height > 0)
                            if (start == null || start >= axis) assertEquals(window, owner)
                            for (rect in tiles) {
                                assertTrue(rect.left >= 0 && rect.top >= 0)
                                assertTrue(rect.right <= window.right && rect.bottom <= window.bottom)
                                if (hinge == null) continue
                                val overlapWidth = minOf(hinge.right, rect.right) - maxOf(hinge.left, rect.left)
                                val overlapHeight = minOf(hinge.bottom, rect.bottom) - maxOf(hinge.top, rect.top)
                                assertTrue("$layout $rect crosses $hinge", overlapWidth <= 0 || overlapHeight <= 0)
                            }
                        }
                    }
                }
            }
        }
    }

    @Test fun insetDimensionsRespectDensityShortViewportsAndTvSafeArea() {
        fun regions(width: Int, height: Int, gap: Int) =
            computeMultiViewTileRegions("PIP", width, height, 2, gap, tvSafeArea = true)
        val tv = regions(1920, 1080, 4).last()
        assertTrue(tv.right <= 1824 && tv.bottom <= 1026)
        val small = regions(360, 640, 4).last()
        val dense = regions(1080, 1920, 12).last()
        assertEquals(small.width * 3, dense.width)
        val letterbox = regions(1200, 100, 4).last()
        assertTrue(letterbox.height <= 40)
        assertEquals(16f / 9f, letterbox.width.toFloat() / letterbox.height, 0.025f)
        val overflow = computeMultiViewTileRegions("PIP", 1200, 720, 4, 4)
        assertEquals(4, overflow.toSet().size)
        assertTrue(overflow.all { it.width > 0 && it.height > 0 })
    }

    @Test fun pipSwapReversesRolesAndZoomKeepsTheHiddenTextureMeasured() {
        fun regions(primary: Int, zoom: Int? = null) = computeMultiViewTileRegions(
            "PIP", 1920, 1080, 2, 4, primaryTileIndex = primary, zoomedTileIndex = zoom,
        )
        val initial = regions(0)
        assertEquals(IntRect(0, 0, 1920, 1080), initial.first())
        assertTrue(initial.last().width in 1 until 1920 && initial.last().height in 1 until 1080)
        assertEquals(initial.reversed(), regions(1))
        assertEquals(regions(1), regions(1, 1))
        assertEquals(initial, regions(0, 0))
    }

    @Test fun largeTileMovesWithPrimarySlot() {
        val regions = computeMultiViewTileRegions("1+3", 1920, 1080, 4, 4, primaryTileIndex = 3)
        assertEquals(3, regions.indices.maxBy { regions[it].width * regions[it].height })
    }

    @Test fun arrowKeysTransferActualFocusBothWaysBetweenOverlappingTiles() = runComposeUiTest {
        resetJvmKeyRepeatState()
        val main = FocusRequester()
        val inset = FocusRequester()
        setContent {
            Box {
                Box(Modifier.size(300.dp).testTag("main").pipPeerNavigation(inset, false).focusRequester(main).focusable())
                Box(Modifier.size(80.dp).testTag("inset").pipPeerNavigation(main, false).focusRequester(inset).focusable())
            }
            LaunchedEffect(Unit) { main.requestFocus() }
        }
        onNodeWithTag("main").assertIsFocused().performKeyInput { pressKey(Key.DirectionRight) }
        onNodeWithTag("inset").assertIsFocused().performKeyInput { pressKey(Key.DirectionLeft) }
        onNodeWithTag("main").assertIsFocused().performKeyInput { pressKey(Key.DirectionDown) }
        onNodeWithTag("inset").assertIsFocused().performKeyInput { pressKey(Key.DirectionDown) }
        onNodeWithTag("main").assertIsFocused()
    }
}
