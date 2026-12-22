package com.dialbird.app.ui.multiview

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
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class MultiViewScreenRemediationTest {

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
    fun desktopEscapeReturnsFocusFromZoomToolbarThenRestoresFourTileRail() = runComposeUiTest {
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
            setContent {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette) {
                    CompositionLocalProvider(LocalIsTvDevice provides false) {
                        Box(Modifier.size(1280.dp, 720.dp)) { DialbirdRootApp(viewModel = store) }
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
