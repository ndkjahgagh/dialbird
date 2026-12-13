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
