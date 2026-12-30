package com.dialbird.app.cast

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.core.graphics.ColorUtils
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dialbird.app.R
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.CinemaGlassLightPalette
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalMotionEnabled
import com.dialbird.app.ui.theme.LocalVideoOverlaySurface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise the Android controls without network access or an attached Cast receiver. */
@RunWith(AndroidJUnit4::class)
class CastControlsDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val receiver = CastSessionUiState(
        connectionState = CastConnectionState.CONNECTED,
        hasActiveMedia = true,
        activeTitle = "Sample",
        isLive = false,
        canSeek = true,
    )

    private fun showOverlay(
        state: State<CastSessionUiState>,
        onClose: () -> Unit = {},
        onSetVolume: (Double) -> Unit = {},
        onSeek: (Long) -> Unit = {},
    ) {
        compose.setContent {
            CastRemotePlayerOverlay(
                castState = state.value,
                progress = CastPlaybackProgress(positionMs = 10_000, durationMs = 60_000),
                channelTitle = "",
                channelSubtitle = "",
                logoUrl = "",
                artworkLoader = null,
                hasFeedOptions = false,
                feedOptionsCount = 0,
                onOpenRoutePicker = {},
                onTogglePlayPause = {},
                onSeekRelative = {},
                onSeekTo = onSeek,
                onAdjustVolume = {},
                onSetVolume = onSetVolume,
                onToggleMute = {},
                onZapChannel = {},
                onOpenMiniGuide = {},
                onOpenRecents = {},
                onOpenBroadcastPicker = {},
                onOpenSleepTimer = {},
                onPlayLocally = {},
                onDisconnect = {},
                onCloseToMiniController = onClose,
            )
        }
    }

    @Test
    fun focusedButtonsRenderASeparatorOnBothPalettes() {
        val palette = mutableStateOf(CinemaGlassLightPalette)
        compose.setContent {
            val input = LocalInputModeManager.current
            LaunchedEffect(input) { input.requestInputMode(InputMode.Keyboard) }
            CompositionLocalProvider(
                LocalDialbirdColors provides palette.value,
                LocalVideoOverlaySurface provides false,
            ) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(Modifier.width(288.dp)) {
                        // The active input indication tints only the fill, inside the borders.
                        // Use the same focus state on a plain accent swatch as a pixel reference.
                        Box(
                            Modifier.testTag("focus-fill")
                                .size(48.dp)
                                .background(palette.value.accent)
                                .clickable(role = Role.Button) {},
                        )
                        DialbirdCastButton(receiver, {}, Modifier.testTag("route"))
                        CastMiniControllerBar(receiver, {}, {}, {})
                    }
                }
            }
        }
        val reference = compose.onNodeWithTag("focus-fill")
        val route = compose.onNodeWithTag("route")
        val pause = compose.onNodeWithContentDescription(compose.activity.getString(R.string.common_pause))
        for (colors in listOf(CinemaGlassLightPalette, CinemaGlassDarkPalette)) {
            compose.runOnIdle { palette.value = colors }
            for (button in listOf(route, pause)) {
                reference.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }.assertIsFocused()
                val swatch = reference.captureToImage().asAndroidBitmap()
                val focusedFill = swatch.getPixel(swatch.width / 2, swatch.height / 2)
                val idle = button.captureToImage().asAndroidBitmap()
                assertEquals(colors.accent.toArgb(), idle.getPixel(idle.width / 6, idle.height / 2))
                button.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }.assertIsFocused()
                val bitmap = button.captureToImage().asAndroidBitmap()
                // Sample at the straight edge, away from rounded corners and icon strokes.
                val edge = (0 until bitmap.width / 4).map { bitmap.getPixel(it, bitmap.height / 2) }
                val ring = edge.indexOf(colors.focusRing.toArgb())
                val separator = edge.indexOf(colors.onAccent.toArgb())
                val fill = edge.indexOf(focusedFill)
                assertTrue("Expected focus ring, separator, fill. Found $edge", ring >= 0 && separator > ring && fill > separator)
                assertTrue(separator - ring >= bitmap.width / 48 && fill - separator >= bitmap.width / 48)
                assertTrue(ColorUtils.calculateContrast(edge[ring], edge[separator]) >= 3.0)
                assertTrue(ColorUtils.calculateContrast(edge[separator], edge[fill]) >= 3.0)
            }
        }
    }

    @Test
    fun reducedMotionKeepsTheConnectingGlyphFullyVisible() {
        val connecting = mutableStateOf(false)
        compose.setContent {
            CompositionLocalProvider(LocalMotionEnabled provides false) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CastGlyph(
                        connected = false,
                        connecting = connecting.value,
                        tint = Color.White,
                        size = 48.dp,
                        modifier = Modifier.testTag("glyph").background(Color.Black),
                    )
                }
            }
        }
        val glyph = compose.onNodeWithTag("glyph")
        val idle = glyph.captureToImage().asAndroidBitmap()
        // The midpoint of the outer broadcast arc is clear of both the frame and the inner arc.
        val arc = idle.getPixel((0.41f * idle.width).toInt(), (0.51f * idle.height).toInt())
        assertEquals(Color.White.toArgb(), arc)
        compose.runOnIdle { connecting.value = true }
        assertTrue(idle.sameAs(glyph.captureToImage().asAndroidBitmap()))
    }

    @Test
    fun cancelledSwipeDoesNotCollapseAndACompletedSwipeClosesExactlyOnce() {
        var closed = 0
        showOverlay(mutableStateOf(receiver), onClose = { closed++ })
        val distance = 150f * compose.activity.resources.displayMetrics.density
        fun swipe(release: Boolean) {
            compose.onRoot().performTouchInput {
                down(Offset(width * 0.12f, height * 0.25f))
                moveBy(Offset(0f, distance))
                if (release) up() else cancel()
            }
        }
        swipe(false)
        compose.runOnIdle { assertEquals(0, closed) }
        swipe(true)
        compose.runOnIdle { assertEquals(1, closed) }
    }

    @Test
    fun sliderKeepsPendingVolumeUntilEchoAndDropsItOnReceiverReplacement() {
        val state = mutableStateOf(receiver.copy(deviceId = "receiver-a", volume = 0.25))
        val sent = mutableListOf<Double>()
        showOverlay(state, onSetVolume = { sent.add(it) })
        fun volume(percent: Int) = compose.onNodeWithContentDescription(
            compose.activity.getString(R.string.cast_tv_volume, percent),
        )
        volume(25).performSemanticsAction(SemanticsActions.SetProgress) { it(0.75f) }
        volume(75).assertIsEnabled()
        compose.runOnIdle {
            assertEquals(listOf(0.75), sent)
            state.value = state.value.copy(volume = 0.75)
        }
        compose.waitForIdle()
        compose.runOnIdle { state.value = state.value.copy(volume = 0.5) }
        volume(50).performSemanticsAction(SemanticsActions.SetProgress) { it(0.25f) }
        volume(25).assertIsEnabled()
        compose.runOnIdle { state.value = state.value.copy(deviceId = "receiver-b", volume = 1.0) }
        volume(100).assertIsEnabled()
        compose.runOnIdle { assertEquals(listOf(0.75, 0.25), sent) }
    }

    @Test
    fun aConnectedReceiverLosesTransportWhenTheFilmEnds() {
        val state = mutableStateOf(receiver)
        showOverlay(state)
        val timeline = compose.onNodeWithContentDescription(
            compose.activity.getString(R.string.a11y_playback_timeline_slider),
        )
        timeline.assertIsEnabled()
        // The receiver remains connected and may still report metadata from the last load.
        compose.runOnIdle { state.value = receiver.copy(hasActiveMedia = false) }
        timeline.assertDoesNotExist()
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.common_pause)).assertDoesNotExist()
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.common_play)).assertDoesNotExist()
    }

    @Test
    fun pendingSeekResetsWhenReceiverRevokesSeeking() {
        val state = mutableStateOf(receiver)
        val sent = mutableListOf<Long>()
        showOverlay(state, onSeek = { sent.add(it) })
        val timeline = compose.onNodeWithContentDescription(
            compose.activity.getString(R.string.a11y_playback_timeline_slider),
        )
        fun current() = timeline.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current
        timeline.performSemanticsAction(SemanticsActions.SetProgress) { it(0.75f) }
        assertEquals(0.75f, current(), 0.001f)
        compose.runOnIdle { state.value = state.value.copy(canSeek = false) }
        timeline.assertIsNotEnabled()
        assertEquals(1f / 6f, current(), 0.001f)
        compose.runOnIdle { assertEquals(listOf(45_000L), sent) }
    }

    @Test
    fun timelineFollowsTheReceiverAndTheHandleExposesACollapseAction() {
        val state = mutableStateOf(receiver)
        var closed = 0
        showOverlay(state, onClose = { closed++ })
        val timeline = compose.onNodeWithContentDescription(
            compose.activity.getString(R.string.a11y_playback_timeline_slider),
        )
        timeline.assertIsEnabled()
        compose.runOnIdle { state.value = receiver.copy(canSeek = false) }
        timeline.assertIsNotEnabled()
        compose.runOnIdle { state.value = receiver.copy(isLive = true) }
        timeline.assertDoesNotExist()
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.a11y_swipe_down_collapse))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assertHasClickAction()
            .performClick()
        compose.runOnIdle { assertEquals(1, closed) }
    }

    @Test
    fun miniBarNamesItsRemoteActionSeparatelyFromPlayback() {
        var opened = 0
        compose.setContent {
            CastMiniControllerBar(
                castState = receiver,
                onOpenRemote = { opened++ },
                onTogglePlayPause = { error("unexpected play/pause") },
                onDisconnect = { error("unexpected disconnect") },
            )
        }
        val label = compose.activity.getString(R.string.cast_manage_device)
        compose.onNode(SemanticsMatcher("Open Cast controls") {
            it.config.getOrNull(SemanticsActions.OnClick)?.label == label
        }).assertHasClickAction().performClick()
        compose.runOnIdle { assertEquals(1, opened) }
    }
}
