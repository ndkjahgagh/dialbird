package com.dialbird.app.ui.multiview

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.ui.RecordingStubPlaybackEngine
import com.dialbird.app.ui.resetJvmKeyRepeatState
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class MultiViewTileInputTest {
    @After
    fun clearKeys() {
        resetJvmKeyRepeatState()
    }

    @Test
    fun desktopClickKeepsGridWhenFocusChangesDuringPressAndEnterPromotesOnce() = runComposeUiTest {
        val engine = RecordingStubPlaybackEngine()
        val channel = ChannelEntity(
            channelId = "second",
            sourceId = "source",
            streamRef = "https://example.invalid/second.ts",
            title = "Second",
            rawGroup = "Sports",
            bucket = "Sports",
        )
        val focus = FocusRequester()
        var selected by mutableStateOf(false)
        var hudVisible by mutableStateOf(false)
        var chromeVisible by mutableStateOf(true)
        var selections = 0
        var promotions = 0
        setContent {
            DialbirdAppTheme(palette = CinemaGlassDarkPalette) {
                CompositionLocalProvider(LocalIsTvDevice provides false) {
                    MultiViewGridTile(
                        playbackEngine = engine,
                        tileIndex = 1,
                        channel = channel,
                        isFocusedTile = selected,
                        isAudioPlaying = selected,
                        errorMessage = null,
                        showHudInlineFullscreen = !hudVisible,
                        tileChromeVisible = chromeVisible,
                        tileFocusRequester = focus,
                        onFocusTile = {
                            selections++
                            selected = true
                            hudVisible = true
                        },
                        onPromoteFullscreen = { promotions++ },
                        onRetry = {},
                        onSwap = {},
                        modifier = Modifier.size(400.dp, 225.dp).testTag("tile"),
                    )
                }
            }
        }

        val tile = onNodeWithTag("tile")
        tile.performMouseInput {
            moveTo(center)
            press()
        }
        // Reproduce native focus and HUD recomposition before the mouse button comes up.
        runOnIdle { focus.requestFocus() }
        waitForIdle()
        assertTrue(selected)
        tile.performMouseInput { release() }
        waitForIdle()
        assertEquals(0, promotions)

        val previousSelections = selections
        tile.performMouseInput { click() }
        waitForIdle()
        assertTrue(selections > previousSelections)
        assertEquals(0, promotions)

        tile.performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        assertEquals(1, promotions)

        // Idle chrome cannot add a focusable action on top of the video.
        runOnIdle { hudVisible = false; chromeVisible = false }
        waitForIdle()
        onNode(hasClickAction() and hasAnyAncestor(hasTestTag("tile"))).assertDoesNotExist()
        runOnIdle { chromeVisible = true }
        waitForIdle()
        val fullscreen = onNode(hasClickAction() and hasAnyAncestor(hasTestTag("tile")))
        fullscreen.requestFocus()
        fullscreen.assertIsFocused()
        fullscreen.performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        assertEquals(2, promotions)
        fullscreen.performMouseInput { click() }
        waitForIdle()
        assertEquals(3, promotions)
    }
}
