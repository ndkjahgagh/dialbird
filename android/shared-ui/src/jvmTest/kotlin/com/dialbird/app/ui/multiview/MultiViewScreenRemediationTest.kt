package com.dialbird.app.ui.multiview

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import com.dialbird.app.MultiViewLayoutPreset
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.i18n.ProvideAppResourceLocale
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.TrackType
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.ui.DialbirdRootApp
import com.dialbird.app.ui.LocalPlatformVideoSurface
import com.dialbird.app.ui.resetJvmKeyRepeatState
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.withTestDialbirdStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.multiview_swap
import com.dialbird.shared.ui.generated.resources.multiview_tile_error
import com.dialbird.shared.ui.generated.resources.common_retry
import org.jetbrains.compose.resources.stringResource
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class MultiViewScreenRemediationTest {
    @Test
    fun companionHandoffWaitsForFirstMatchButFallsBackWhenRefreshIsEmpty() = runBlocking {
        val delayed = kotlinx.coroutines.flow.flow {
            emit(false)
            kotlinx.coroutines.delay(30)
            emit(true)
        }
        assertTrue(awaitCompanionGame(delayed, 1_000))
        assertFalse(awaitCompanionGame(MutableStateFlow(false), 30))
    }

    @Test
    fun tileFilterMatchesTranslatedAndProviderBucketsAndTracksLocaleChanges() {
        val channels = listOf(
            testChannel("sports", "One").copy(bucket = "US Sports"),
            testChannel("raw", "Two").copy(bucket = "Community"),
        )
        val labels = com.dialbird.app.i18n.DialbirdStringMappers.BucketLabel.entries.map { it.name }
        val translated = labels.map { if (it == "SPORTS") "Deportes" else it }
        assertEquals(listOf(channels.first()), filterMultiViewOptions(channels, "deportes", translated))
        assertTrue(filterMultiViewOptions(channels, "deportes", labels).isEmpty())
        assertEquals(listOf(channels.last()), filterMultiViewOptions(channels, "community", labels))
    }

    @Test
    fun failedPhoneInsetOpensFullSizeRetryAndSwapOutsideTile() = runComposeUiTest {
        val channel = testChannel("inset", "Inset")
        val engine = TestPlaybackEngine()
        val focus = FocusRequester()
        var error = ""
        var retry = ""
        var swap = ""
        var retryCount = 0
        var swapCount = 0
        setContent {
            ProvideAppResourceLocale(java.util.Locale.ENGLISH) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = java.util.Locale.ENGLISH) {
                    error = stringResource(Res.string.multiview_tile_error, 2, "offline")
                    retry = stringResource(Res.string.common_retry)
                    swap = stringResource(Res.string.multiview_swap)
                    MultiViewGridTile(
                        playbackEngine = engine, tileIndex = 1, channel = channel,
                        isFocusedTile = false, isAudioPlaying = false,
                        pipPair = true, isPipSecondary = true, errorMessage = "offline",
                        tileFocusRequester = focus, onFocusTile = {}, onPromoteFullscreen = {},
                        onRetry = { retryCount++ }, onSwap = { swapCount++ },
                        modifier = Modifier.size(108.dp, 61.dp),
                    )
                }
            }
        }
        waitForIdle()
        onNodeWithContentDescription(error).assertIsDisplayed().performClick()
        onNodeWithText(swap).assertIsDisplayed()
        onNodeWithText(retry).assertIsDisplayed().performClick()
        waitForIdle()
        assertEquals(1, retryCount)
        onNodeWithContentDescription(error).performClick()
        onNodeWithText(swap).assertIsDisplayed().performClick()
        waitForIdle()
        assertEquals(1, swapCount)
    }


    @Test
    fun failedInsetActionsDispatchOnceAcrossCompactWidthsAndRemoteModes() = runComposeUiTest {
        val channel = testChannel("failed-2", "Failed secondary")
        val engine = TestPlaybackEngine()
        val tileFocus = FocusRequester()
        val width = mutableStateOf(320)
        val font = mutableStateOf(1f)
        val tv = mutableStateOf(false)
        val events = mutableListOf<String>()
        val expected = mutableListOf<String>()
        var label = ""
        var retry = ""
        var swap = ""
        setContent {
            ProvideAppResourceLocale(java.util.Locale.ENGLISH) {
                CompositionLocalProvider(
                    LocalIsTvDevice provides tv.value,
                    androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(1f, font.value),
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = java.util.Locale.ENGLISH) {
                        label = stringResource(Res.string.multiview_tile_error, 2, "offline")
                        retry = stringResource(Res.string.common_retry)
                        swap = stringResource(Res.string.multiview_swap)
                        val inset = computeMultiViewTileRegions("PIP", width.value, 680, 2, 4).last()
                        MultiViewGridTile(
                            playbackEngine = engine, tileIndex = 1, channel = channel,
                            isFocusedTile = true, isAudioPlaying = false,
                            pipPair = true, isPipSecondary = true, errorMessage = "offline",
                            tileFocusRequester = tileFocus, onFocusTile = {}, onPromoteFullscreen = { error("promoted") },
                            onRetry = { events += "retry" }, onSwap = { events += "swap" },
                            modifier = Modifier.size(inset.width.dp, inset.height.dp),
                        )
                    }
                }
            }
        }
        for (w in listOf(320, 360, 412)) {
            for (scale in listOf(1f, 2f)) {
                for (remote in listOf(false, true)) {
                    runOnIdle {
                        width.value = w
                        font.value = scale
                        tv.value = remote
                    }
                    waitForIdle()
                    for (chooseSwap in listOf(false, true)) {
                        val failed = onNodeWithContentDescription(label).assertIsDisplayed()
                        if (remote) {
                            failed.requestFocus()
                            failed.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
                        } else failed.performTouchInput { click() }
                        waitForIdle()
                        val action = onNodeWithText(if (chooseSwap) swap else retry)
                        if (remote) {
                            val first = onNodeWithText(retry).assertIsFocused()
                            if (chooseSwap) first.performKeyInput { pressKey(Key.DirectionDown) }
                            action.assertIsFocused().assertIsDisplayed().performKeyInput { pressKey(Key.Enter) }
                        } else action.assertIsDisplayed().performTouchInput { click() }
                        waitForIdle()
                        expected += if (chooseSwap) "swap" else "retry"
                        assertEquals(expected, events)
                    }
                }
            }
        }
    }

    @After
    fun clearKeys() {
        resetJvmKeyRepeatState()
    }

    private class TestPlaybackEngine(
        initialSlots: Map<Int, PlayerSlotState> = emptyMap(),
    ) : PlaybackEngine {
        val mutableSlots = MutableStateFlow(initialSlots)
        override val slots: StateFlow<Map<Int, PlayerSlotState>> = mutableSlots.asStateFlow()

        override fun acquireSlot(slotId: Int): PlayerSlotHandle = object : PlayerSlotHandle {
            override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {}
            override fun play() {}
            override fun pause() {}
            override fun seekTo(positionMs: Long) {}
            override fun stop() {}
            override fun setVolume(volume: Float) {}
            override fun setPlaybackSpeed(speed: Float) {}
            override fun setAudioDelayMs(delayMs: Long) {}
            override fun setLoudnessMode(mode: BroadcastLoudnessMode) {}
            override fun selectTrack(type: TrackType, trackId: String?) {}
            override fun setVideoDecoderOverride(mode: VideoDecoderMode?) {}
            override fun snapshotDiagnostics(): StreamDiagnosticsSnapshot = StreamDiagnosticsSnapshot.EMPTY
        }

        override fun releaseSlot(slotId: Int) {
            mutableSlots.value = mutableSlots.value - slotId
        }

        override fun supportsSoftwareVideoDecoder(): Boolean = false
        override fun recommendedMaxMultiViewSlots(): Int = 4
    }

    private fun testChannel(id: String, title: String) = ChannelEntity(
        channelId = id,
        sourceId = "src-1",
        streamRef = "https://example.com/$id.ts",
        title = title,
        rawGroup = "Sports",
        bucket = "Sports",
    )

    @Test
    fun tvLiveMatchPickerReturnsFocusToCloseWhenTheFinalGameDisappears() = runComposeUiTest {
        var games by mutableStateOf(listOf(com.dialbird.app.sports.GameEventItem(gameId = "one", title = "Final game")))
        var closed = false
        setContent {
            ProvideAppResourceLocale(java.util.Locale.ENGLISH) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = java.util.Locale.ENGLISH) {
                    CompositionLocalProvider(LocalIsTvDevice provides true) {
                        LiveMatchPickerDialog(0, games, onSelectGame = { _, _ -> error("Unexpected game selection") }, onDismiss = { closed = true })
                    }
                }
            }
        }
        onNodeWithText("Final game").assertIsFocused()
        runOnIdle { games = emptyList() }
        onNodeWithText("No events available").assertIsDisplayed()
        onNodeWithText("Close").assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        runOnIdle { assertTrue(closed) }
    }

    @Test
    fun fullPickerAndOccupiedSwapSlotsAreUnavailableOnTv() = runComposeUiTest {
        val channels = (1..3).map { testChannel("channel-$it", "Channel $it") }
        var swapping by mutableStateOf(false)
        var launched: List<ChannelEntity>? = null
        setContent {
            ProvideAppResourceLocale(java.util.Locale.ENGLISH) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = java.util.Locale.ENGLISH) {
                    CompositionLocalProvider(LocalIsTvDevice provides true) {
                        MultiViewPickerOverlay(
                            channels = channels,
                            initialChannels = channels.take(2),
                            maxSelectable = 2,
                            swapTileIndex = if (swapping) 0 else null,
                            onLaunch = { launched = it },
                            onDismiss = {},
                        )
                    }
                }
            }
        }
        onNodeWithText("Channel 3").assertIsNotEnabled().assertHasNoClickAction()
        onNodeWithText("Channel 1").performClick()
        onNodeWithText("Channel 3").assertIsEnabled().performClick()
        runOnIdle { swapping = true }
        onNodeWithText("Channel 2").assertIsNotEnabled().assertHasNoClickAction()
        onNodeWithText("Channel 3").assertIsEnabled().performClick()
        runOnIdle { assertEquals(listOf(channels.last()), launched) }
    }

    @Test
    fun desktopEscapeReturnsFocusFromZoomToolbarThenRestoresFourTileRail() {
        val channels = (1..4).map { testChannel("ch-$it", "Station $it").copy(visibility = "visible") }
        withTestDialbirdStore(
            channels = channels,
            sourceId = "src-1",
            isTvDevice = false,
            startForeground = true,
            markFirstFrameRendered = true,
            maxMultiViewSlots = 4,
        ) { store, _ ->
            runBlocking(Dispatchers.Main) {
                withTimeout(5_000L) {
                    // Source connection limits can arrive after the channel catalog.
                    store.uiState.first { it.multiViewBudget.maxConcurrentTiles >= channels.size }
                    store.selectSection(NavSection.MULTI_VIEW)
                    store.setMultiViewLayoutPreset(MultiViewLayoutPreset.FOCUS_1_PLUS_3)
                    store.assignMultiViewChannels(channels)
                    store.uiState.first { it.multiView.tileChannels.size == channels.size }
                }
            }
            runComposeUiTest {
                setContent {
                    ProvideAppResourceLocale(java.util.Locale.ENGLISH) {
                        DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = java.util.Locale.ENGLISH) {
                            CompositionLocalProvider(LocalIsTvDevice provides false) {
                                Box(Modifier.size(1280.dp, 720.dp)) { DialbirdRootApp(viewModel = store) }
                            }
                        }
                    }
                }
                val third = onNodeWithContentDescription("Tile 3, Station 3")
                third.performClick()
                waitUntil(timeoutMillis = 5_000) { store.uiState.value.multiView.focusedTileIndex == 2 }
                val zoom = onNodeWithText("Zoom Tile")
                zoom.requestFocus()
                zoom.performClick()
                waitUntil(timeoutMillis = 5_000) { store.uiState.value.multiView.zoomedTileIndex == 2 }
                zoom.assertIsFocused().performKeyInput { pressKey(Key.Escape) }
                waitForIdle()
                zoom.assertDoesNotExist()
                assertEquals(2, store.uiState.value.multiView.zoomedTileIndex)
                // No click or explicit focus request between Escape presses.
                third.assertIsFocused().performKeyInput { pressKey(Key.Escape) }
                waitUntil(timeoutMillis = 5_000) { store.uiState.value.multiView.zoomedTileIndex == null }
                assertEquals(MultiViewLayoutPreset.FOCUS_1_PLUS_3, store.uiState.value.multiView.layoutPreset)
                assertEquals(2, store.uiState.value.multiView.audioPlayingTileIndex)
                onNodeWithContentDescription("Tile 4, Station 4").assertIsDisplayed()
            }
        }
    }

    @Test
    fun pipInsetKeepsOpaqueBarsOverBrightPrimaryThroughFirstFrameAndFailure() = runComposeUiTest {
        val channel = testChannel("inset", "Inset")
        val playing = PlayerSlotState(
            slotId = 1,
            channelId = channel.channelId,
            status = SlotPlaybackStatus.READY,
            firstFrameRendered = true,
            displayAspectRatio = 4f / 3f,
        )
        val engine = TestPlaybackEngine()
        val focus = FocusRequester()
        setContent {
            DialbirdAppTheme(palette = CinemaGlassDarkPalette) {
                CompositionLocalProvider(
                    LocalIsTvDevice provides true,
                    LocalPlatformVideoSurface provides { _, _, _, _, _, modifier ->
                        Box(modifier.background(Color.Green))
                    },
                ) {
                    Box(Modifier.size(320.dp, 180.dp).background(Color.Magenta).testTag("primary")) {
                        MultiViewGridTile(
                            playbackEngine = engine,
                            tileIndex = 1,
                            channel = channel,
                            isFocusedTile = false,
                            isAudioPlaying = false,
                            pipPair = true,
                            isPipSecondary = true,
                            errorMessage = null,
                            tileFocusRequester = focus,
                            onFocusTile = {},
                            onPromoteFullscreen = {},
                            onRetry = {},
                            onSwap = {},
                            modifier = Modifier.size(320.dp, 180.dp),
                        )
                    }
                }
            }
        }

        fun assertPixels(center: Color) {
            waitForIdle()
            val pixels = onNodeWithTag("primary").captureToImage().toPixelMap()
            val y = pixels.height / 4
            assertEquals(Color.Black, pixels[pixels.width / 16, y])
            assertEquals(center, pixels[pixels.width / 2, y])
            assertEquals(Color.Black, pixels[pixels.width * 15 / 16, y])
        }
        assertPixels(Color.Black)
        runOnIdle { engine.mutableSlots.value = mapOf(1 to playing) }
        assertPixels(Color.Green)
        runOnIdle { engine.mutableSlots.value = mapOf(1 to playing.copy(status = SlotPlaybackStatus.ERROR)) }
        assertPixels(Color.Black)
    }

    @Test
    fun tvPipSurfaceContractUsesSurfaceViewAndOverlayOnlyOnInset() {
        val tvPrimary = resolveTileSurfaceConfig(
            isTv = true,
            pipPair = true,
            isPipSecondary = false,
            isZoomedOutHidden = false,
        )
        assertTrue(tvPrimary.mountSurface)
        assertFalse(tvPrimary.useTextureView)
        assertFalse(tvPrimary.isOverlaySurface)

        val tvInset = resolveTileSurfaceConfig(
            isTv = true,
            pipPair = true,
            isPipSecondary = true,
            isZoomedOutHidden = false,
        )
        assertTrue(tvInset.mountSurface)
        assertFalse(tvInset.useTextureView)
        assertTrue(tvInset.isOverlaySurface)

        val tvPipHiddenInsetDuringZoom = resolveTileSurfaceConfig(
            isTv = true,
            pipPair = true,
            isPipSecondary = false,
            isZoomedOutHidden = true,
        )
        assertFalse(tvPipHiddenInsetDuringZoom.mountSurface)
        assertFalse(tvPipHiddenInsetDuringZoom.isOverlaySurface)

        val tvNonPipZoomedOut = resolveTileSurfaceConfig(
            isTv = true,
            pipPair = false,
            isPipSecondary = false,
            isZoomedOutHidden = true,
        )
        assertTrue(tvNonPipZoomedOut.mountSurface)
        assertFalse(tvNonPipZoomedOut.useTextureView)
        assertFalse(tvNonPipZoomedOut.isOverlaySurface)

        val handheldPip = resolveTileSurfaceConfig(
            isTv = false,
            pipPair = true,
            isPipSecondary = true,
            isZoomedOutHidden = false,
        )
        assertTrue(handheldPip.mountSurface)
        assertTrue(handheldPip.useTextureView)
        assertTrue(handheldPip.isOverlaySurface)
    }

    @Test
    fun pipErrorTileFocusNeverAutoSwapsBrokenStreamToFullscreen() {
        val errors = mapOf(1 to "HTTP 503")
        assertFalse(shouldAutoSwapPipTileOnFocus(isPipSecondary = true, tileIndex = 1, tileErrors = errors))
        assertTrue(shouldAutoSwapPipTileOnFocus(isPipSecondary = true, tileIndex = 0, tileErrors = errors))
        assertFalse(shouldAutoSwapPipTileOnFocus(isPipSecondary = false, tileIndex = 0, tileErrors = emptyMap()))
    }

    @Test
    fun focus1Plus3SwapHonorsFocusedSecondaryTile() {
        assertEquals(
            2,
            resolveMultiViewSwapTarget(
                preset = MultiViewLayoutPreset.FOCUS_1_PLUS_3,
                primaryTileIndex = 0,
                focusedTileIndex = 2,
                renderedCount = 4,
            ),
        )
        assertEquals(
            1,
            resolveMultiViewSwapTarget(
                preset = MultiViewLayoutPreset.FOCUS_1_PLUS_3,
                primaryTileIndex = 0,
                focusedTileIndex = 0,
                renderedCount = 4,
            ),
        )
        assertEquals(
            1,
            resolveMultiViewSwapTarget(
                preset = MultiViewLayoutPreset.PIP,
                primaryTileIndex = 0,
                focusedTileIndex = 0,
                renderedCount = 2,
            ),
        )
    }

    @Test
    fun twoSplitNeverSilentlyDropsOverflowChildren() {
        val regions = tileRegions("2-split", 1920, 1080, count = 3, gap = 4)
        assertEquals(3, regions.size)
        assertTrue(regions[0].width > 0 && regions[1].width > 0)
        assertEquals(IntRect(0, 0, 0, 0), regions[2])
    }

    @Test
    fun multiViewHudIgnoresKeyUpVolumeAndHiddenHorizontalKeys() = runComposeUiTest {
        resetJvmKeyRepeatState()
        val focus = FocusRequester()
        var hudVisible by mutableStateOf(false)
        var wakeCount = 0
        setContent {
            Box(
                Modifier
                    .size(200.dp)
                    .testTag("root")
                    .focusRequester(focus)
                    .focusable()
                    .onPreviewKeyEvent { ev ->
                        if (shouldWakeMultiViewHud(ev, hudVisible)) wakeCount++
                        false
                    },
            )
            LaunchedEffect(Unit) { focus.requestFocus() }
        }
        onNodeWithTag("root").performKeyInput {
            pressKey(Key.VolumeUp)
            pressKey(Key.VolumeDown)
            pressKey(Key.VolumeMute)
            pressKey(Key.DirectionLeft)
            pressKey(Key.DirectionRight)
            pressKey(Key.Escape)
        }
        assertEquals(0, wakeCount)

        onNodeWithTag("root").performKeyInput { pressKey(Key.DirectionUp) }
        assertEquals(1, wakeCount)

        hudVisible = true
        onNodeWithTag("root").performKeyInput { pressKey(Key.DirectionRight) }
        assertEquals(2, wakeCount)
    }

    @Test
    fun multiViewTileIsolatesSlotTicksAndHidesPipZoomOverhead() = runComposeUiTest {
        val ch0 = testChannel("ch-0", "ESPN HD")
        val engine = TestPlaybackEngine(
            mapOf(
                0 to PlayerSlotState(
                    slotId = 0,
                    channelId = ch0.channelId,
                    status = SlotPlaybackStatus.READY,
                    firstFrameRendered = true,
                    prepGen = 1L,
                ),
            ),
        )
        var tileOuterCompositions = 0
        val observedSurfaces = mutableListOf<Triple<Int, Boolean, Boolean>>()
        var zoomedOutHidden by mutableStateOf(false)
        var pipPair by mutableStateOf(true)
        var isPipSecondary by mutableStateOf(true)
        val focusRequester = FocusRequester()

        setContent {
            DialbirdAppTheme(palette = CinemaGlassDarkPalette) {
                CompositionLocalProvider(
                    LocalIsTvDevice provides true,
                    LocalPlatformVideoSurface provides { slotId, _, useTextureView, isOverlaySurface, _, mod ->
                        observedSurfaces.add(Triple(slotId, useTextureView, isOverlaySurface))
                        Box(mod.testTag("surface_$slotId"))
                    },
                ) {
                    tileOuterCompositions++
                    Box(Modifier.size(400.dp, 225.dp)) {
                        MultiViewGridTile(
                            playbackEngine = engine,
                            tileIndex = 0,
                            channel = ch0,
                            isFocusedTile = true,
                            isAudioPlaying = true,
                            pipPair = pipPair,
                            isPipSecondary = isPipSecondary,
                            isZoomedOutHidden = zoomedOutHidden,
                            errorMessage = null,
                            tileFocusRequester = focusRequester,
                            onFocusTile = {},
                            onPromoteFullscreen = {},
                            onRetry = {},
                            onSwap = {},
                            modifier = Modifier.size(400.dp, 225.dp),
                        )
                    }
                }
            }
        }

        waitForIdle()
        assertEquals(1, tileOuterCompositions)
        assertEquals(Triple(0, false, true), observedSurfaces.last())
        onNodeWithText("ESPN HD").assertIsDisplayed()

        val updates = mutableListOf(engine.mutableSlots.value)
        // Exercise the exact projection that suppresses high-frequency metadata.
        for (tick in 2..10) {
            engine.mutableSlots.value = mapOf(
                0 to PlayerSlotState(
                    slotId = 0,
                    channelId = ch0.channelId,
                    status = SlotPlaybackStatus.READY,
                    firstFrameRendered = true,
                    prepGen = tick.toLong(),
                    videoFps = 50 + tick,
                ),
            )
            updates.add(engine.mutableSlots.value)
            waitForIdle()
        }
        assertEquals(1, tileOuterCompositions)
        updates.add(emptyMap())
        val visuals = runBlocking {
            updates.asFlow().map { extractTileVideoVisualState(it, 0, ch0.channelId) }.distinctUntilChanged().toList()
        }
        assertEquals(listOf(true, false), visuals.map { it.showPicture })

        // Zooming out a PiP inset unmounts its surface and hides its bottom title bar cleanly.
        isPipSecondary = false
        zoomedOutHidden = true
        waitForIdle()
        onNodeWithTag("surface_0", useUnmergedTree = true).assertDoesNotExist()
        onNodeWithText("ESPN HD").assertDoesNotExist()

        // Non-PiP TV zoom preserves the PlatformVideoSurface mounted with isOverlaySurface = false.
        pipPair = false
        waitForIdle()
        assertEquals(Triple(0, false, false), observedSurfaces.last())
        onNodeWithTag("surface_0", useUnmergedTree = true).assertExists()
    }
}
