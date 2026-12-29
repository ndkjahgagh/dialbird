package com.dialbird.app.ui.multiview

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.dialbird.app.MainUiState
import com.dialbird.app.MultiViewUiState
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.i18n.ProvideAppResourceLocale
import com.dialbird.app.player.MultiViewBudget
import com.dialbird.app.ui.LocalPlatformVideoSurface
import com.dialbird.app.ui.RecordingStubPlaybackEngine
import com.dialbird.app.ui.resetJvmKeyRepeatState
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.withTestDialbirdStore
import java.util.Locale
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class MultiViewAdaptiveRegressionTest {
    private val channels = (1..4).map {
        ChannelEntity(
            channelId = "channel-$it", sourceId = "src-ui", streamRef = "https://example.invalid/$it.ts",
            title = "Deportes internacionales $it", rawGroup = "Sport", bucket = "Sport",
        )
    }
    private val budget = MultiViewBudget(4, 4, 4, true, listOf("2-split", "PIP", "1+3", "2x2"))

    @After
    fun resetKeys() = resetJvmKeyRepeatState()

    private fun SemanticsNodeInteraction.assertFullyVisible() {
        val node = assertIsDisplayed().fetchSemanticsNode()
        val bounds = node.boundsInRoot
        assertEquals(node.config.toString(), node.size.width.toFloat(), bounds.width, 1f)
        assertEquals(node.config.toString(), node.size.height.toFloat(), bounds.height, 1f)
    }

    @Test
    fun emptyScreenCentersRemainingSpaceAndScrollsEveryActionOnShortWindows() =
        withTestDialbirdStore(channels) { store, _ ->
            runComposeUiTest {
                var compact by mutableStateOf(false)
                val state = MainUiState(multiViewBudget = budget)
                setContent {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        CompositionLocalProvider(
                            LocalIsTvDevice provides false,
                            LocalDensity provides Density(1f, if (compact) 2f else 1f),
                        ) {
                            Box(Modifier.size(520.dp, if (compact) 176.dp else 720.dp)) {
                                MultiViewScreen(state, store)
                            }
                        }
                    }
                }
                val preset = onNodeWithText("1+1 Side by Side")
                val title = onNodeWithText("Watch channels together")
                val choose = onNodeWithText("Choose channels")
                val auto = onNodeWithText("Auto-fill sports")
                val top = preset.fetchSemanticsNode().boundsInRoot.bottom + 12f
                val before = title.fetchSemanticsNode().boundsInRoot.top - top
                val after = 720f - auto.fetchSemanticsNode().boundsInRoot.bottom
                assertTrue("Expected spare height around empty card", before > 60f)
                assertEquals(before, after, 12f)
                runOnIdle { compact = true }
                for (entry in listOf(title, choose, auto, title)) {
                    entry.performScrollTo().assertFullyVisible()
                }
                choose.performScrollTo().assertHasClickAction().assertIsEnabled()
                auto.performScrollTo().assertHasClickAction().assertIsEnabled()
            }
        }

    @Test
    fun handheldKeyboardAndTvFocusRemainInsideAllFourEdges() = runComposeUiTest {
        val engine = RecordingStubPlaybackEngine()
        val requester = FocusRequester()
        var tv by mutableStateOf(false)
        var audio by mutableStateOf(false)
        setContent {
            ProvideAppResourceLocale(Locale.ENGLISH) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    CompositionLocalProvider(LocalIsTvDevice provides tv, LocalDensity provides Density(1f, 1f)) {
                        MultiViewGridTile(
                            playbackEngine = engine, tileIndex = 0, channel = channels.first(),
                            isFocusedTile = true, isAudioPlaying = audio, errorMessage = null,
                            tileFocusRequester = requester, onFocusTile = {}, onPromoteFullscreen = {},
                            onRetry = {}, onSwap = {}, showHudInlineFullscreen = false,
                            modifier = Modifier.size(300.dp, 168.dp).testTag("edge"),
                        )
                    }
                }
            }
        }
        for (remote in listOf(false, true)) {
            for (playing in listOf(false, true)) {
                runOnIdle {
                    tv = remote
                    audio = playing
                }
                val tile = onNodeWithTag("edge").requestFocus().assertIsFocused()
                tile.assertFullyVisible()
                val image = tile.captureToImage().toPixelMap()
                assertEquals(300, image.width)
                assertEquals(168, image.height)
                fun white(x: Int, y: Int) {
                    val c = image[x, y]
                    assertTrue("tv=$remote audio=$playing ring at $x,$y was $c", minOf(c.red, c.green, c.blue) > 0.93f)
                }
                for (inset in 0..2) {
                    for (n in 1..3) {
                        white(image.width * n / 4, inset)
                        white(image.width * n / 4, image.height - 1 - inset)
                        white(inset, image.height * n / 4)
                        white(image.width - 1 - inset, image.height * n / 4)
                    }
                }
            }
        }
    }

    @Test
    fun tvInsetAndVisibleTitlesRespectOverscanInBothDirectionsAfterSwapping() =
        withTestDialbirdStore(channels, isTvDevice = true) { store, _ ->
            runComposeUiTest {
                var primary by mutableStateOf(0)
                var direction by mutableStateOf(LayoutDirection.Ltr)
                setContent {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        CompositionLocalProvider(
                            LocalIsTvDevice provides true, LocalDensity provides Density(1f, 1f),
                            LocalLayoutDirection provides direction,
                        ) {
                            Box(Modifier.size(960.dp, 540.dp)) {
                                MultiViewScreen(
                                    MainUiState(
                                        isTvDevice = true, multiViewBudget = budget,
                                        multiView = MultiViewUiState(
                                            layout = "PIP", tileChannels = channels.take(2),
                                            focusedTileIndex = primary, primaryTileIndex = primary,
                                            audioPlayingTileIndex = primary,
                                        ),
                                    ), store,
                                )
                            }
                        }
                    }
                }
                for (dir in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
                    for (main in listOf(0, 1)) {
                        runOnIdle {
                            direction = dir
                            primary = main
                        }
                        val inset = 1 - main
                        val tile = onNodeWithContentDescription("Tile ${inset + 1}, ${channels[inset].title}")
                        val bounds = tile.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                        assertEquals(912f, bounds.right, 1f)
                        assertEquals(513f, bounds.bottom, 1f)
                        assertEquals(288f, bounds.width, 1f)
                        assertEquals(162f, bounds.height, 1f)
                        for (channel in channels.take(2)) {
                            val title = onNodeWithText(channel.title, useUnmergedTree = true)
                            val text = title.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                            assertTrue("Unsafe $text for $dir", text.left >= 48 && text.right <= 912 && text.bottom <= 513)
                            assertTrue("No visible title", text.width > 60f)
                            if (channel == channels[main]) assertFalse("Covered title $text", bounds.overlaps(text))
                        }
                        val audio = onNodeWithText("Audio on", useUnmergedTree = true)
                            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                        assertFalse("Inset $bounds covers audio $audio", bounds.overlaps(audio))
                        assertTrue(audio.left >= 48f && audio.right <= 912f && audio.bottom <= 513f)
                    }
                }
            }
        }

    @Test
    fun portraitRailKeepsTitlesAndSurfaceIdentityAcrossAudioAndLayoutChanges() =
        withTestDialbirdStore(channels, maxMultiViewSlots = 4) { store, _ ->
            runComposeUiTest {
                var audio by mutableStateOf(0)
                var layout by mutableStateOf("1+3")
                val attached = IntArray(4)
                val released = IntArray(4)
                setContent {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        CompositionLocalProvider(
                            LocalIsTvDevice provides false, LocalDensity provides Density(1f, 2f),
                            LocalPlatformVideoSurface provides { slot, _, _, _, _, modifier ->
                                DisposableEffect(slot) {
                                    attached[slot]++
                                    onDispose { released[slot]++ }
                                }
                                Box(modifier.background(Color.Magenta))
                            },
                        ) {
                            Box(Modifier.size(320.dp, 680.dp)) {
                                MultiViewScreen(
                                    MainUiState(
                                        multiViewBudget = budget,
                                        multiView = MultiViewUiState(
                                            layout = layout, tileChannels = channels,
                                            focusedTileIndex = audio, audioPlayingTileIndex = audio,
                                        ),
                                    ), store,
                                )
                            }
                        }
                    }
                }
                for (i in 0..7) {
                    runOnIdle {
                        audio = i % 4
                        layout = if (i >= 4 && i % 2 == 0) "2x2" else "1+3"
                    }
                    val tiles = channels.mapIndexed { index, channel ->
                        val tag = onNodeWithContentDescription("Tile ${index + 1}, ${channel.title}")
                        tag.assert(SemanticsMatcher.expectValue(
                            SemanticsProperties.StateDescription, if (audio == index) "Audio on" else "Muted",
                        ))
                        val bounds = tag.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                        val text = onNodeWithText(channel.title, useUnmergedTree = true)
                            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                        assertTrue("Title $text in $bounds", text.width >= 36f && text.left >= bounds.left && text.right <= bounds.right)
                        bounds
                    }
                    for (a in tiles.indices) for (b in 0 until a) {
                        assertFalse("Tiles $a and $b overlap", tiles[a].overlaps(tiles[b]))
                    }
                    runOnIdle {
                        assertArrayEquals(intArrayOf(1, 1, 1, 1), attached)
                        assertArrayEquals(IntArray(4), released)
                    }
                }
            }
        }

    @Test
    fun compactToolbarLeavesRoomForPresetsSwapAndCountAtDoubleText() =
        withTestDialbirdStore(channels, maxMultiViewSlots = 4) { store, _ ->
            runComposeUiTest {
                val state = MainUiState(
                    multiViewBudget = budget,
                    multiView = MultiViewUiState(layout = "1+3", tileChannels = channels),
                )
                var scale by mutableStateOf(1f)
                var direction by mutableStateOf(LayoutDirection.Ltr)
                setContent {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        CompositionLocalProvider(
                            LocalIsTvDevice provides false,
                            LocalDensity provides Density(1f, scale),
                            LocalLayoutDirection provides direction,
                        ) {
                            Box(Modifier.size(360.dp, 640.dp)) { MultiViewScreen(state, store) }
                        }
                    }
                }
                for (dir in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
                    for (font in listOf(1f, 2f)) {
                        runOnIdle {
                            scale = font
                            direction = dir
                        }
                        val stop = onNode(hasText("Stop Multi-View") or hasContentDescription("Stop Multi-View"))
                        stop.assertFullyVisible()
                        val fixed = stop.assertHasClickAction().assertIsEnabled().fetchSemanticsNode().boundsInRoot
                        val strip = onNode(hasScrollAction() and hasAnyDescendant(hasText("Swap")))
                        val viewport = strip.fetchSemanticsNode().boundsInRoot
                        assertFalse(viewport.overlaps(fixed))
                        assertTrue("Toolbar area $viewport", viewport.width >= 180f && viewport.height >= 56f)
                        for (label in listOf("1+3 Rail", "Swap", "4 of 4 tiles", "Swap")) {
                            val action = onNodeWithText(label).performScrollTo()
                            action.assertFullyVisible()
                            assertEquals(fixed, stop.fetchSemanticsNode().boundsInRoot)
                            val text = onNodeWithText(label, useUnmergedTree = true)
                            val layouts = mutableListOf<TextLayoutResult>()
                            text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
                            val result = layouts.single()
                            assertFalse(label, (0 until result.lineCount).any { result.isLineEllipsized(it) })
                            assertEquals(label.length, result.getLineEnd(result.lineCount - 1, visibleEnd = true))
                        }
                    }
                }
            }
        }

    @Test
    fun fadeCoversTheMeasuredToolbarFromFirstToLastPixelInEitherDirection() = runComposeUiTest {
        var height by mutableStateOf(56)
        var direction by mutableStateOf(LayoutDirection.Ltr)
        var atStart by mutableStateOf(true)
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, 1f), LocalLayoutDirection provides direction) {
                Box(Modifier.testTag("strip").background(Color.Magenta)) {
                    Box(Modifier.size(226.dp, height.dp))
                    MultiViewHudScrollFades(
                        canScrollBackward = !atStart,
                        canScrollForward = atStart,
                        isRtl = direction == LayoutDirection.Rtl,
                    )
                }
            }
        }
        for (size in listOf(56, 82)) {
            for (dir in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
                for (start in listOf(true, false)) {
                    runOnIdle {
                        height = size
                        direction = dir
                        atStart = start
                    }
                    val pixels = onNodeWithTag("strip").captureToImage().toPixelMap()
                    assertEquals(size, pixels.height)
                    val left = (dir == LayoutDirection.Rtl) == start
                    for (y in 0 until size) {
                        val hidden = pixels[if (left) 0 else pixels.width - 1, y]
                        val shown = pixels[if (left) pixels.width - 1 else 0, y]
                        assertTrue("Fade at y=$y for $dir start=$start", hidden.red + 0.4f < shown.red)
                        assertEquals(Color.Magenta, pixels[pixels.width / 2, y])
                    }
                }
            }
        }
    }

    @Test
    fun failedTopRowUsesSwapThenRetryBeforeLeavingForToolbar() =
        withTestDialbirdStore(channels, isTvDevice = true) { store, _ ->
            runComposeUiTest {
                val state = MainUiState(
                    isTvDevice = true, multiViewBudget = budget,
                    multiView = MultiViewUiState(
                        layout = "2-split", tileChannels = channels.take(2),
                        tileErrors = mapOf(0 to "No se pudo establecer la conexión con la emisora"),
                    ),
                )
                setContent {
                    val locale = Locale.forLanguageTag("es")
                    ProvideAppResourceLocale(locale) {
                        DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = locale) {
                            CompositionLocalProvider(LocalIsTvDevice provides true, LocalDensity provides Density(1f, 1.5f)) {
                                Box(Modifier.size(960.dp, 540.dp)) { MultiViewScreen(state, store) }
                            }
                        }
                    }
                }
                val retry = onNodeWithText("Reintentar")
                val swap = onNodeWithText("Intercambiar")
                val toolbar = onNodeWithText("1+1 Lado a lado")
                retry.assertIsDisplayed().assertIsFocused().performKeyInput { pressKey(Key.DirectionDown) }
                swap.assertIsDisplayed().assertIsFocused().performKeyInput { pressKey(Key.DirectionUp) }
                retry.assertIsFocused().performKeyInput { pressKey(Key.DirectionUp) }
                toolbar.assertIsFocused().performKeyInput { pressKey(Key.DirectionDown) }
                retry.assertIsFocused()
            }
        }
}
