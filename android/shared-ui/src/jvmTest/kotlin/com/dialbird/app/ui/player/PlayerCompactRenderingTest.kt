package com.dialbird.app.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.MainUiState
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.jellyfin.MediaSegmentType
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.ui.LocalPlatformVideoSurface
import com.dialbird.app.ui.PlatformFoldingState
import com.dialbird.app.ui.resetJvmKeyRepeatState
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.CinemaGlassLightPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalVideoOverlaySurface
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.a11y_playback_timeline_slider
import com.dialbird.shared.ui.generated.resources.common_pause
import com.dialbird.shared.ui.generated.resources.player_auto_skip_label
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

@OptIn(ExperimentalTestApi::class)
class PlayerCompactRenderingTest {
    @After
    fun resetKeys() = resetJvmKeyRepeatState()

    @Test
    fun autoSkipTextHasReadableContrastOverWhiteVideoInBothThemes() = runComposeUiTest {
        val intro = MediaSegmentType.INTRO
        val label = runBlocking {
            getString(Res.string.player_auto_skip_label, getString(DialbirdStringMappers.mediaSegmentTypeRes(intro)))
        }
        var palette by mutableStateOf(CinemaGlassDarkPalette)
        setContent {
            DialbirdAppTheme(palette = palette, locale = Locale.ENGLISH) {
                CompositionLocalProvider(
                    LocalVideoOverlaySurface provides true,
                    LocalDialbirdColors provides rememberVideoPalette(),
                    LocalDensity provides Density(2f),
                ) {
                    Box(Modifier.size(320.dp, 180.dp).background(Color.White)) {
                        PlayerAutoSkipBanner(intro, true)
                    }
                }
            }
        }
        for (theme in listOf(CinemaGlassDarkPalette, CinemaGlassLightPalette)) {
            runOnIdle { palette = theme }
            waitForIdle()
            // Sample the text bounds only, excluding the tag's separate outline.
            val pixels = onNodeWithText(label).assertIsDisplayed().captureToImage().toPixelMap()
            val values = buildList {
                for (y in 0 until pixels.height) for (x in 0 until pixels.width) {
                    add(pixels[x, y].luminance())
                }
            }.sorted()
            val background = values[values.size / 2]
            val ink = values[values.size * 99 / 100]
            val contrast = (ink + 0.05f) / (background + 0.05f)
            assertTrue("Rendered contrast was $contrast against a white frame", contrast >= 4.5f)
        }
    }

    @Test
    fun radioFillsOverscanAndTabletopBeforeScrimsAndShowsOnlyLogoInPip() = runComposeUiTest {
        val channel = ChannelEntity(channelId = "radio", sourceId = "source", streamRef = "radio", title = "Radio News", bucket = "Radio")
        val slots = MutableStateFlow(emptyMap<Int, PlayerSlotState>())
        var pip by mutableStateOf(false)
        var scrim by mutableStateOf(false)
        var tabletop by mutableStateOf(false)
        setContent {
            DialbirdAppTheme(palette = CinemaGlassLightPalette, locale = Locale.ENGLISH) {
                CompositionLocalProvider(
                    LocalVideoOverlaySurface provides true,
                    LocalDialbirdColors provides rememberVideoPalette(),
                    LocalDensity provides Density(1f),
                    LocalPlatformVideoSurface provides { _, _, _, _, _, _ ->
                        Box(Modifier.fillMaxSize().background(Color.White))
                    },
                ) {
                    val frame = when {
                        pip -> Modifier.size(240.dp, 135.dp)
                        tabletop -> Modifier.size(600.dp, 800.dp)
                        else -> Modifier.size(720.dp, 360.dp)
                    }
                    Box(frame.testTag("radio-frame")) {
                        PlaybackFrame(
                            state = MainUiState(
                                isTvDevice = !tabletop, isInPictureInPictureMode = pip,
                                singlePlayer = ActivePlaybackState(isSinglePlayerOpen = true, activeChannelId = channel.channelId),
                            ),
                            slotsFlow = slots, onVideoBoundsChange = {}, onTabletopChanged = {},
                            showScrims = scrim, useFoldingOverride = true,
                            foldingStateOverride = if (tabletop) PlatformFoldingState(
                                isSeparating = true, isHalfOpenedHorizontal = true, boundsTop = 360, boundsBottom = 380,
                            ) else null,
                            videoBackdrop = { PlayerRadioStationOverlay(channel, "News at ten", "", !tabletop, pip) },
                            content = {},
                        )
                    }
                }
            }
        }
        val plate = CinemaGlassDarkPalette.overlayPanel.copy(alpha = 1f)
        fun assertEdges(height: Int) {
            val frame = onNodeWithTag("radio-frame").captureToImage().toPixelMap()
            for (x in listOf(0, frame.width - 1)) for (y in listOf(0, height - 1)) {
                assertEquals("Uncovered edge at ($x,$y)", plate, frame[x, y])
            }
        }
        onNodeWithText(channel.title).assertIsDisplayed()
        assertEdges(360)
        runOnIdle { scrim = true }
        val shaded = onNodeWithTag("radio-frame").captureToImage().toPixelMap()
        assertTrue(shaded[1, 1].luminance() < plate.luminance())
        assertEquals(plate, shaded[1, shaded.height / 2])
        runOnIdle {
            scrim = false
            tabletop = true
        }
        assertEdges(360)
        assertTrue(onNodeWithText(channel.title).assertIsDisplayed().fetchSemanticsNode().boundsInRoot.bottom <= 360f)
        runOnIdle {
            tabletop = false
            pip = true
        }
        onNodeWithText(channel.title).assertDoesNotExist()
        onNodeWithText("News at ten").assertDoesNotExist()
        assertEdges(135)
        val compact = onNodeWithTag("radio-frame").captureToImage().toPixelMap()
        var ink = 0
        for (y in 0 until compact.height) for (x in 0 until compact.width) {
            if (compact[x, y] != plate) {
                assertTrue("Compact radio content escaped the central logo", x in 99..140 && y in 46..88)
                ink++
            }
        }
        assertTrue("Missing compact logo", ink > 100)
    }

    @Test
    fun vodTimelineUsesTheSameTouchTargetAndFollowsChangingPosition() = runComposeUiTest {
        val label = runBlocking { getString(Res.string.a11y_playback_timeline_slider) }
        val progress = PlayerProgressState().apply {
            positionMs = 10_000L
            durationMs = 40_000L
        }
        val seeks = mutableListOf<Long>()
        val timelineFocus = FocusRequester()
        val playFocus = FocusRequester()
        setContent {
            DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                CompositionLocalProvider(LocalDensity provides Density(1f, 2f)) {
                    Box(Modifier.size(320.dp, 220.dp)) {
                        PlayerTimelineSection(
                            activeChannelId = "movie", isTvDevice = false, isLiveStream = false, isSeekable = true,
                            liveTimeshiftSec = 0, progressState = progress, isRtl = false,
                            tvTimelineFocusRequester = timelineFocus, playPauseFocusRequester = playFocus,
                            seekMinus15Label = "-15", seekPlus15Label = "+15",
                            onSeekTo = { seeks += it }, onSeekRelative = { _, _ -> error("Expected absolute seek") },
                            onInteraction = {},
                        )
                    }
                }
            }
        }
        val slider = onNodeWithContentDescription(label)
        fun fraction() = slider.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current
        assertTrue(slider.fetchSemanticsNode().touchBoundsInRoot.height >= 48f)
        assertEquals(0.25f, fraction(), 0.0001f)
        runOnIdle { progress.positionMs = 30_000L }
        assertEquals(0.75f, fraction(), 0.0001f)
        slider.performTouchInput { click(center.copy(y = height - 1f)) }
        waitForIdle()
        assertTrue(seeks.single() in 19_500L..20_500L)
    }

    @Test
    fun timeshiftTouchMouseRemoteAndAccessibilityUseTheSameTimeline() = runComposeUiTest {
        val label = runBlocking { getString(Res.string.a11y_playback_timeline_slider) }
        val pause = runBlocking { getString(Res.string.common_pause) }
        val playFocus = FocusRequester()
        val timelineFocus = FocusRequester()
        val progress = PlayerProgressState().apply { liveBehindMs = 15_000L }
        var tv by mutableStateOf(false)
        var window by mutableStateOf(60)
        var preview by mutableStateOf<Long?>(null)
        val seeks = mutableListOf<Long>()
        var keepAlive = 0
        var flushes = 0
        var toggles = 0
        setContent {
            DialbirdAppTheme(palette = CinemaGlassLightPalette, locale = Locale.ENGLISH) {
                CompositionLocalProvider(LocalDensity provides Density(1f)) {
                    Column(Modifier.size(320.dp, 220.dp).testTag("timeline-host")) {
                        PlayerTimelineSection(
                            activeChannelId = "channel",
                            isTvDevice = tv, isLiveStream = true, isSeekable = true,
                            liveTimeshiftSec = window, progressState = progress, isRtl = false,
                            tvTimelineFocusRequester = timelineFocus, playPauseFocusRequester = playFocus,
                            seekMinus15Label = "-15", seekPlus15Label = "+15",
                            onSeekTo = { error("Live changes must seek relative to the playing position") },
                            onSeekRelative = { delta, _ -> seeks += delta }, onInteraction = { keepAlive++ },
                            coalescedSeekTargetMs = preview,
                            onCoalescedSeekStep = { delta, _ -> preview = (preview ?: 0L) + delta },
                            onCoalescedSeekFlush = { flushes++ },
                        )
                        PlayPausePill(isPaused = false, focusRequester = playFocus) { toggles++ }
                    }
                }
            }
        }
        val timeline = onNodeWithContentDescription(label)
        fun fraction() = timeline.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current
        val slider = timeline.assertIsDisplayed().fetchSemanticsNode()
        val touchBounds = slider.touchBoundsInRoot
        assertTrue("Live touch bounds were $touchBounds", touchBounds.height >= 48f)
        assertTrue(slider.boundsInRoot.height >= 48f)
        timeline.performTouchInput { click(center.copy(y = 1f)) }
        waitForIdle()
        assertTrue("Touch should move to the middle of the buffer", seeks.single() in -16_000L..-14_000L)
        // Material extends the horizontal accessibility bounds beyond the physical player.
        val pane = onNodeWithTag("timeline-host").fetchSemanticsNode().boundsInRoot
        timeline.performMouseInput { click(center.copy(x = pane.right - touchBounds.left - 1f)) }
        waitForIdle()
        assertEquals(15_000L, seeks.last())
        assertEquals(2, seeks.size)
        // UI-12: Released touch/mouse scrub holds its target briefly instead of snapping back on the next frame.
        assertEquals(1f, fraction(), 0.0001f)
        mainClock.advanceTimeBy(1_600L)
        waitForIdle()

        runOnIdle { tv = true }
        waitForIdle()
        assertTrue(timeline.fetchSemanticsNode().boundsInRoot.height >= 48f)
        val before = keepAlive
        timeline.requestFocus().assertIsFocused()
        assertTrue("Focus should keep the transport visible", keepAlive > before)
        assertEquals(0.75f, fraction(), 0.0001f)
        timeline.performKeyInput { pressKey(Key.DirectionLeft) }
        waitForIdle()
        assertEquals(0.5f, fraction(), 0.0001f)
        assertEquals(1, flushes)
        assertTrue(keepAlive >= before + 2)
        timeline.performKeyInput { pressKey(Key.DirectionRight) }
        assertEquals(0.75f, fraction(), 0.0001f)
        assertEquals(2, flushes)
        runOnIdle { window = 120 }
        assertEquals(0.875f, fraction(), 0.0001f)
        timeline.performSemanticsAction(SemanticsActions.SetProgress) { assertTrue(it(0.5f)) }
        assertEquals(-45_000L, seeks.last())
        timeline.performSemanticsAction(SemanticsActions.SetProgress) { assertTrue(it(1f)) }
        assertEquals(15_000L, seeks.last())
        assertEquals(4, seeks.size)
        runOnIdle { window = 0 }
        timeline.assertDoesNotExist()
        assertEquals("Unmounting a focused timeline must flush the outstanding seek", 3, flushes)
        val play = onNodeWithText(pause).assertIsDisplayed()
        assertTrue(play.fetchSemanticsNode().boundsInRoot.height >= 48f)
        play.performTouchInput { click(center.copy(y = 1f)) }
        waitForIdle()
        play.performMouseInput { click(center.copy(y = height - 2f)) }
        waitForIdle()
        assertEquals(2, toggles)
    }
}
