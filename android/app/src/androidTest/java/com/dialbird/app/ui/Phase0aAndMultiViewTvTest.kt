package com.dialbird.app.ui

import android.content.Context
import android.graphics.Rect
import android.os.SystemClock
import android.view.KeyEvent
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.requestFocus
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.MainActivity
import com.dialbird.app.MainUiState
import com.dialbird.app.MainViewModel
import com.dialbird.app.MultiViewLayoutPreset
import com.dialbird.app.NavSection
import com.dialbird.app.player.IptvPlayerPool
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.UserAgentPresets
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.mapping.CountryFilterMode
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.Closeable
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.util.UUID
import kotlin.concurrent.thread

@RunWith(AndroidJUnit4::class)
class Phase0aTvComposeTest {
    @get:Rule(order = 0) val restorePreferences = RestoreDialbirdPreferencesRule()
    @get:Rule(order = 1) val compose = createComposeRule()

    private fun setUiState(vm: MainViewModel, transform: (MainUiState) -> MainUiState) {
        vm.store.mutableUiState.update(transform)
    }

    private fun focusedText(inDialog: Boolean = false): String {
        // The underlying window keeps its own focus while a platform dialog is open.
        val matcher = if (inDialog) isFocused() and hasAnyAncestor(isDialog()) else isFocused()
        val nodes = compose.onAllNodes(matcher, useUnmergedTree = false).fetchSemanticsNodes()
        if (nodes.isEmpty()) return "<NONE>"
        return nodes.joinToString(" | ") { node ->
            val texts = node.config.getOrNull(SemanticsProperties.Text)?.map { it.text }.orEmpty()
            val editable = node.config.getOrNull(SemanticsProperties.EditableText)?.text
            val combined = if (!editable.isNullOrEmpty()) texts + editable else texts
            combined.joinToString("/")
        }
    }

    private fun pressKey(keyCode: Int, inDialog: Boolean = false): String {
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(keyCode)
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        compose.waitForIdle()
        return focusedText(inDialog)
    }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    private fun mountTvRoot(
        initialSection: NavSection = NavSection.SETTINGS,
        channels: List<ChannelEntity> = emptyList(),
    ): MainViewModel {
        var vmRef: MainViewModel? = null
        compose.setTvContent {
            val vm = viewModel<MainViewModel>()
            vmRef = vm
            val inputMode = LocalInputModeManager.current
            LaunchedEffect(vm, inputMode) {
                inputMode.requestInputMode(InputMode.Keyboard)
                vm.configureDeviceFormFactor(isTv = true, pipSupported = false)
                vm.finishOnboarding()
            }
            CompositionLocalProvider(LocalIsTvDevice provides true) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette) {
                    DialbirdRootApp(viewModel = vm)
                }
            }
        }
        compose.waitUntil(timeoutMillis = 10_000L) {
            vmRef != null &&
                vmRef!!.uiState.value.onboardingCompleted &&
                !vmRef!!.store.isBackgroundInitActive
        }
        compose.waitForIdle()
        val vm = vmRef!!
        compose.runOnUiThread {
            setUiState(vm) { cur ->
                cur.copy(
                    isTvDevice = true,
                    onboardingCompleted = true,
                    showOnboardingOverlay = false,
                    activeSection = initialSection,
                    hasLoadedCatalog = true,
                    allEnabledChannels = channels,
                    visibleChannels = channels,
                )
            }
        }
        compose.waitForIdle()
        return vm
    }

    @Test
    fun http403RecoveryDisplaysUserAgentPresetGuidance() {
        val vm = mountTvRoot(initialSection = NavSection.TV_GUIDE)
        compose.runOnUiThread {
            setUiState(vm) { cur ->
                cur.copy(
                    singlePlayer = ActivePlaybackState(
                        isSinglePlayerOpen = true,
                        title = "Blocked Feed HD",
                        activeChannelId = "ch_403",
                        activeSourceId = "src_1",
                        isLiveStream = true,
                        isBuffering = false,
                        errorMessage = "The provider refused this channel. Check your source or try another feed.",
                        errorCode = PlaybackErrorCode.UNAVAILABLE,
                        lastFailureHttpCode = 403,
                    ),
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("HTTP 403", substring = true).assertIsDisplayed()
        compose.onNodeWithText("TiviMate or VLC User-Agent preset", substring = true).assertIsDisplayed()
    }

    @Test
    fun settingsUserAgentPresetsAndCountryExcludeDialogMaintainTvFocus() {
        val usCh = ChannelEntity(
            channelId = "c_us",
            sourceId = "src_1",
            streamRef = "https://cdn.example.com/us.ts",
            title = "US| ESPN HD",
            rawGroup = "US| SPORTS",
            bucket = "US Sports",
            visibility = "visible",
        )
        val ukCh = ChannelEntity(
            channelId = "c_uk",
            sourceId = "src_1",
            streamRef = "https://cdn.example.com/uk.ts",
            title = "UK| Sky Sports",
            rawGroup = "UK| SPORTS",
            bucket = "UK Sports",
            visibility = "visible",
        )
        val untaggedCh = ChannelEntity(
            channelId = "c_local",
            sourceId = "src_1",
            streamRef = "https://cdn.example.com/local.ts",
            title = "Local News",
            rawGroup = "News",
            bucket = "News",
            visibility = "visible",
        )
        val vm = mountTvRoot(
            initialSection = NavSection.SETTINGS,
            channels = listOf(usCh, ukCh, untaggedCh),
        )
        compose.runOnUiThread {
            vm.setCountryFilterMode(CountryFilterMode.INCLUDE_ONLY)
            vm.setAllowedCountries(emptySet())
            vm.setDefaultUserAgent(StreamUrlResolver.DEFAULT_USER_AGENT)
        }
        compose.waitForIdle()

        // Quick-pick User-Agent presets in Settings (card_bg_sync at index 3); focus inside Settings first so the overlaid TV nav rail collapses.
        compose.onNode(
            SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex) and
                SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange),
        ).performScrollToIndex(3)
        compose.waitForIdle()
        val dialbirdPreset = compose.onNode(hasText("Dialbird") and hasClickAction())
        dialbirdPreset.performScrollTo().requestFocus()
        compose.waitForIdle()

        compose.onNode(hasText("TiviMate") and hasClickAction()).performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(UserAgentPresets.TIVIMATE, vm.uiState.value.defaultUserAgent)

        compose.onNode(hasText("VLC") and hasClickAction()).performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(UserAgentPresets.VLC, vm.uiState.value.defaultUserAgent)

        dialbirdPreset.performScrollTo().requestFocus()
        compose.waitForIdle()
        dialbirdPreset.performClick()
        compose.waitForIdle()
        assertEquals(UserAgentPresets.DIALBIRD, vm.uiState.value.defaultUserAgent)

        // Country Exclude mode selector in CountryFilterDialog (card_channel_filters at index 13 in Settings LazyVerticalGrid)
        compose.onNode(
            SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex) and
                SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange),
        ).performScrollToIndex(13)
        compose.waitForIdle()
        val chooseCountries = compose.onNode(hasText("Choose Countries") and hasClickAction())
        chooseCountries.performScrollTo().requestFocus()
        compose.waitForIdle()
        chooseCountries.performClick()
        compose.waitUntil(timeoutMillis = 5_000L) {
            compose.onAllNodes(hasText("Only Show Selected") and hasAnyAncestor(isDialog())).fetchSemanticsNodes().isNotEmpty()
        }
        val inCountryDialog = hasAnyAncestor(isDialog())
        compose.onNode(hasText("Only Show Selected") and inCountryDialog).assertIsDisplayed()
        compose.onNode(hasText("Hide Selected") and inCountryDialog).assertIsDisplayed()
        compose.onNode(hasText("Keep Untagged & Local Channels") and inCountryDialog).assertIsDisplayed()

        // Switch to Hide Selected via D-pad Right + Enter and verify includeUntagged hides
        compose.onNode(hasText("Only Show Selected") and inCountryDialog).requestFocus()
        compose.waitForIdle()
        assertTrue(focusedText().contains("Only Show Selected"))
        pressKey(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.waitUntil(timeoutMillis = 2_000L) { focusedText().contains("Hide Selected") }
        pressKey(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.waitUntil(timeoutMillis = 2_000L) {
            vm.uiState.value.countryFilterMode == CountryFilterMode.EXCLUDE_SELECTED
        }
        assertEquals(CountryFilterMode.EXCLUDE_SELECTED, vm.uiState.value.countryFilterMode)
        assertTrue(
            compose.onAllNodes(hasText("Keep Untagged & Local Channels") and inCountryDialog)
                .fetchSemanticsNodes().isEmpty(),
        )

        compose.onNode(hasText("United Kingdom (UK)", substring = true) and hasClickAction() and inCountryDialog)
            .performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(setOf("UK"), vm.uiState.value.allowedCountries)

        compose.onNode(hasText("Close") and hasClickAction() and inCountryDialog).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Hiding: UK", substring = true).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun sourceEditorUserAgentPresetsKeepDpadChainThroughEpgOffsetToSave() {
        mountTvRoot(initialSection = NavSection.SETTINGS)

        // Collapse the overlaid TV nav rail by moving focus into Settings (card_sources at index 1) before clicking Add M3U.
        compose.onNode(
            SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex) and
                SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange),
        ).performScrollToIndex(1)
        compose.waitForIdle()
        val pasteM3u = compose.onNode(hasText("Paste or import M3U") and hasClickAction())
        pasteM3u.performScrollTo().requestFocus()
        compose.waitForIdle()
        pasteM3u.performClick()
        val inEditorDialog = hasAnyAncestor(isDialog())
        compose.waitUntil(timeoutMillis = 5_000L) {
            compose.onAllNodes(hasText("Advanced options") and inEditorDialog).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNode(hasText("Advanced options") and hasClickAction() and inEditorDialog).performScrollTo().performClick()
        compose.waitForIdle()

        compose.onNode(hasText("Global Default") and hasClickAction() and inEditorDialog).performScrollTo().assertIsDisplayed()
        compose.onNode(hasText("TiviMate") and hasClickAction() and inEditorDialog).performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNode(hasText("TiviMate/4.7.0") and inEditorDialog).assertExists()

        // Verify D-pad chain from UA preset chip -> User-Agent Override -> EPG Offset / Save
        compose.onNode(hasText("Global Default") and hasClickAction() and inEditorDialog).performScrollTo().requestFocus()
        compose.waitForIdle()
        // A platform dialog measures against its own window. In portrait the
        // preset FlowRow may wrap. Traverse only actual preset rows, once each.
        val visitedPresets = mutableSetOf<String>()
        val labels = com.dialbird.app.data.config.UserAgentPresets.PRESETS.map { it.label }
        var afterPresetDown = pressKey(KeyEvent.KEYCODE_DPAD_DOWN, inDialog = true)
        while (afterPresetDown in labels && visitedPresets.add(afterPresetDown)) {
            afterPresetDown = pressKey(KeyEvent.KEYCODE_DPAD_DOWN, inDialog = true)
        }
        assertTrue(
            "Expected focus on User-Agent Override field, got: $afterPresetDown",
            afterPresetDown.contains("TiviMate/4.7.0") || afterPresetDown.contains("User-Agent Override"),
        )
        pressKey(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.waitUntil(timeoutMillis = 2_000L) {
            val cur = focusedText()
            cur.contains("EPG Offset") || cur.contains("Save & Sync Source")
        }
        val afterUaDown = focusedText()
        assertTrue(
            "Expected D-pad Down from User-Agent Override to reach EPG Offset or Save, got: $afterUaDown",
            afterUaDown.contains("EPG Offset") || afterUaDown.contains("Save & Sync Source"),
        )
        compose.onNode(hasText("Cancel") and hasClickAction() and inEditorDialog).performClick()
    }
}

@RunWith(AndroidJUnit4::class)
class MultiViewPlaybackSmokeTest {
    @get:Rule(order = 0) val restorePreferences = RestoreDialbirdPreferencesRule()
    @get:Rule(order = 1) val compose = createAndroidComposeRule<MainActivity>()

    private class MultiChannelFeed(private val ts: ByteArray) : Closeable {
        private val address = NetworkInterface.getNetworkInterfaces().toList()
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { it.isSiteLocalAddress && !it.isLoopbackAddress }
            .also { org.junit.Assume.assumeTrue("Requires RFC1918 IPv4 interface", it != null) }!!
        private val socket = ServerSocket(0)
        private val start = SystemClock.elapsedRealtime()
        val base = "http://${address.hostAddress}:${socket.localPort}"
        private val worker = thread(isDaemon = true, name = "mv-smoke-hls") {
            while (!socket.isClosed) {
                val peer = runCatching { socket.accept() }.getOrNull() ?: break
                peer.use {
                    runCatching {
                        peer.soTimeout = 4_000
                        val input = peer.getInputStream().bufferedReader()
                        val path = input.readLine()?.split(" ")?.getOrNull(1).orEmpty()
                        while (!input.readLine().isNullOrEmpty()) { /* drain headers */ }
                        val seq = (SystemClock.elapsedRealtime() - start) / 1_000L
                        val body = if (path.endsWith(".m3u8")) {
                            ("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:$seq\n" +
                                "#EXT-X-DISCONTINUITY-SEQUENCE:$seq\n#EXTINF:1,\n$seq.ts\n").toByteArray()
                        } else {
                            ts
                        }
                        val mime = if (path.endsWith(".m3u8")) "application/vnd.apple.mpegurl" else "video/mp2t"
                        val out = peer.getOutputStream()
                        out.write(
                            "HTTP/1.1 200 OK\r\nContent-Type: $mime\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                                .toByteArray(),
                        )
                        out.write(body)
                        out.flush()
                    }
                }
            }
        }
        override fun close() {
            socket.close()
            worker.join(4_000)
        }
    }

    @Test
    fun simultaneous2x2MultiViewPlaysAllFourTilesWithoutErrors() = withPlayingQuad { }

    @Test
    fun bothPicturesAdvanceAfterRailToPipAndTwoAudioSwaps() = withPlayingQuad(progressive = true) { model ->
        // Wait for both retained players to be running and presenting successive frames.
        val deadline = SystemClock.elapsedRealtime() + 12_000L
        compose.waitUntil(timeoutMillis = 15_000L) {
            var ready = false
            compose.runOnUiThread {
                if (SystemClock.elapsedRealtime() >= deadline) {
                    throw AssertionError("Initial playback never stabilized. ${describePlayers(model)}")
                }
                ready = (0..1).all {
                    val player = model.playerPool.getSlot(it)?.player
                    player?.isPlaying == true && (player.videoDecoderCounters?.renderedOutputBufferCount ?: 0) >= 3
                }
            }
            ready
        }
        compose.runOnUiThread { model.store.setMultiViewLayoutPreset(MultiViewLayoutPreset.FOCUS_1_PLUS_3) }
        compose.waitUntil(timeoutMillis = 10_000L) {
            val mv = model.uiState.value.multiView
            mv.layoutPreset == MultiViewLayoutPreset.FOCUS_1_PLUS_3 && mv.tileChannels.size == 4
        }
        val rail = awaitLayoutFrames(model, MultiViewLayoutPreset.FOCUS_1_PLUS_3, primary = 0)
        compose.runOnUiThread { model.store.setMultiViewLayoutPreset(MultiViewLayoutPreset.PIP) }
        var bounds = awaitLayoutFrames(model, MultiViewLayoutPreset.PIP, primary = 0, previous = rail)
        for (target in listOf(1, 0)) {
            compose.runOnUiThread { model.store.swapFocusBetweenTilesZeroRebuffer(target) }
            bounds = awaitLayoutFrames(model, MultiViewLayoutPreset.PIP, primary = target, previous = bounds)
        }
    }

    private fun describePlayers(model: MainViewModel) = (0..1).map { i ->
        val slot = model.playerPool.getSlot(i)
        val view = slot?.tileView?.get()
        val player = slot?.player
        val decoder = slot?.let {
            if (it.activeVideoDecoderName.isBlank()) "pending (${it.requestedVideoDecoderMode} requested)"
            else IptvPlayerPool.formatDecoderModeLabel(it.activeVideoDecoderName, it.requestedVideoDecoderMode)
        }
        "slot $i size=${view?.width}x${view?.height} state=${player?.playbackState} " +
            "decoder=$decoder view=${view?.javaClass?.simpleName} " +
            "pos=${player?.currentPosition} buf=${player?.totalBufferedDuration} loading=${player?.isLoading} " +
            "volume=${player?.volume} audio=${player?.currentTracks?.isTypeSelected(C.TRACK_TYPE_AUDIO)} " +
            "playing=${player?.isPlaying} suppressed=${player?.playbackSuppressionReason} " +
            "input=${player?.videoDecoderCounters?.queuedInputBufferCount} skipped=${player?.videoDecoderCounters?.skippedInputBufferCount} " +
            "decoded=${player?.videoDecoderCounters?.renderedOutputBufferCount} " +
            "dropped=${player?.videoDecoderCounters?.droppedBufferCount}"
    }

    private data class FrameTarget(
        val player: Player,
        val generation: Long,
        val view: View,
        val bounds: Rect,
        val output: Any,
        val decoderCounters: Any? = null,
    )

    private fun frameSample(slot: IptvPlayerPool.ManagedSlot): Pair<FrameTarget, Long>? {
        val player = slot.player
        val view = slot.tileView?.get() ?: return null
        if (!player.isPlaying || !view.isAttachedToWindow || !view.isShown ||
            view.width <= 0 || view.height <= 0
        ) return null
        val xy = IntArray(2)
        view.getLocationInWindow(xy)
        val bounds = Rect(xy[0], xy[1], xy[0] + view.width, xy[1] + view.height)
        return when (view) {
            is TextureView -> {
                if (!view.isAvailable) return null
                val texture = view.surfaceTexture ?: return null
                FrameTarget(player, slot.prepGen, view, bounds, texture) to texture.timestamp
            }
            is SurfaceView -> {
                val surface = view.holder.surface ?: return null
                // The previous output may still have decoder callbacks during a layout change.
                if (!surface.isValid || slot.renderedSurface !== surface) return null
                val counters = player.videoDecoderCounters ?: return null
                counters.ensureUpdated()
                FrameTarget(player, slot.prepGen, view, bounds, surface, counters) to
                    counters.renderedOutputBufferCount.toLong()
            }
            else -> null
        }
    }

    private fun awaitLayoutFrames(
        model: MainViewModel,
        layout: MultiViewLayoutPreset,
        primary: Int,
        previous: List<Rect> = emptyList(),
    ): List<Rect> {
        compose.waitForIdle()
        val tileCount = if (layout == MultiViewLayoutPreset.PIP) 2 else 4
        var baseline: List<Pair<FrameTarget, Long>>? = null
        val changes = IntArray(2)
        val deadline = SystemClock.elapsedRealtime() + 15_000L
        compose.waitUntil(timeoutMillis = 20_000L) {
            var samples: List<Pair<FrameTarget, Long>>? = null
            compose.runOnUiThread {
                val mv = model.uiState.value.multiView
                if (SystemClock.elapsedRealtime() >= deadline) {
                    val slots = describePlayers(model)
                    throw AssertionError(
                        "Expected $layout primary=$primary, got ${mv.layoutPreset} primary=${mv.primaryTileIndex}, audio=${mv.audioPlayingTileIndex}, " +
                            "frame changes=${changes.toList()}, slots=$slots",
                    )
                }
                if (mv.layoutPreset != layout || mv.tileChannels.size != tileCount ||
                    mv.primaryTileIndex != primary || mv.audioPlayingTileIndex != primary
                ) return@runOnUiThread
                assertNull("Audio swap zoomed the picture", mv.zoomedTileIndex)
                assertTrue("Unexpected tile error", mv.tileErrors.isEmpty())
                val pair = changes.indices.map { index ->
                    val slot = model.playerPool.getSlot(index) ?: return@runOnUiThread
                    val player = slot.player
                    val audible = player.isPlaying && player.volume > 0f &&
                        player.currentTracks.isTypeSelected(C.TRACK_TYPE_AUDIO)
                    if (audible != (index == primary)) return@runOnUiThread
                    frameSample(slot) ?: return@runOnUiThread
                }
                val bounds = pair.map { it.first.bounds }
                val hero = bounds[primary]
                val peer = bounds[1 - primary]
                if (bounds == previous || hero.width() <= peer.width() || hero.height() <= peer.height()) {
                    return@runOnUiThread
                }
                samples = pair
            }
            // Start both baselines together. Never accumulate progress across a remount,
            // changing geometry, stalled player, invalid surface or restarted decoder.
            val old = baseline
            val current = samples
            baseline = current
            if (current == null || old == null || changes.indices.any {
                    current[it].first != old[it].first || current[it].second < old[it].second
                }
            ) {
                changes.fill(0)
                return@waitUntil false
            }
            for (index in changes.indices) {
                if (old[index].second > 0L && current[index].second > old[index].second) changes[index]++
            }
            changes.all { it >= 3 }
        }
        compose.runOnUiThread {
            if (model.uiState.value.isTvDevice) {
                for (index in 0..1) {
                    val view = model.playerPool.getSlot(index)?.tileView?.get()
                    assertTrue(
                        "P0-08: Expected TV $layout slot $index to render on SurfaceView, got ${view?.javaClass?.simpleName}",
                        view is SurfaceView,
                    )
                }
            }
            android.util.Log.i("DialbirdPipTest", "Primary $primary, updates=${changes.toList()}, layout=$layout, ${describePlayers(model)}")
        }
        return checkNotNull(baseline).map { it.first.bounds }
    }

    private fun withPlayingQuad(progressive: Boolean = false, verify: (MainViewModel) -> Unit) {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val ctx: Context = instrument.targetContext
        val runtime = Runtime.getRuntime()
        android.util.Log.i("DialbirdPipTest", "Quad start progressive=$progressive " +
            "maxHeap=${runtime.maxMemory()} usedHeap=${runtime.totalMemory() - runtime.freeMemory()}")
        // The continuous transport stream matches the Dispatcharr input and carries audio.
        // The existing rolling HLS startup test uses a one-second video-only segment.
        val asset = if (progressive) "multiview-av.ts" else "one-second.ts"
        val suffix = if (progressive) "ts" else "m3u8"
        val tsBytes = instrument.context.assets.open(asset).use { it.readBytes() }
        val srcId = "mv-smoke-" + UUID.randomUUID()
        val db = DialbirdDatabase.getInstance(ctx)

        MultiChannelFeed(tsBytes).use { feed ->
            val channels = (1..4).map { idx ->
                ChannelEntity(
                    channelId = "${srcId}_ch_$idx",
                    sourceId = srcId,
                    streamRef = "${feed.base}/ch$idx.$suffix",
                    title = "MV Smoke $idx",
                    rawGroup = "Sports",
                    bucket = "Sports",
                    canonicalKey = "lin:MV_SMOKE_$idx",
                    visibility = "visible",
                    channelNumber = idx,
                )
            }
            runBlocking {
                CredentialStore.getInstance(ctx).setSecrets(
                    srcId,
                    SourceSecrets(playlistUrl = "${feed.base}/playlist.m3u"),
                )
                db.channelDao().insertBatch(channels)
                db.playlistSourceDao().upsert(
                    PlaylistSourceEntity(
                        id = srcId,
                        name = "MV Smoke Source",
                        sourceType = SourceType.M3U_PLAYLIST.name,
                        classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                        maxConnections = 4,
                        enabled = true,
                    ),
                )
            }

            val activity = compose.activity
            val model = ViewModelProvider(activity)[MainViewModel::class.java]
            val pool = model.playerPool

            try {
                compose.runOnUiThread {
                    model.configureDeviceFormFactor(isTv = true, pipSupported = false)
                    model.finishOnboarding()
                    // Allow the same scenario to compare the platform codec with the software
                    // decoder on hosts whose virtual video driver cannot switch output surfaces.
                    if (InstrumentationRegistry.getArguments().getString("softwareVideo") == "true") {
                        model.store.setVideoDecoderMode(VideoDecoderMode.SOFTWARE)
                    }
                    model.store.setMultiViewDecoderCap(4)
                }

                compose.waitUntil(timeoutMillis = 10_000L) {
                    var budgetReady = false
                    compose.runOnUiThread {
                        val st = model.uiState.value
                        budgetReady = st.sources.any { it.id == srcId } &&
                            st.allEnabledChannels.count { it.sourceId == srcId } == 4 &&
                            st.multiViewBudget.maxConcurrentTiles >= 4
                    }
                    budgetReady
                }

                compose.runOnUiThread {
                    model.selectSection(NavSection.MULTI_VIEW)
                    model.store.setMultiViewLayout("2x2")
                    model.store.assignMultiViewChannels(channels)
                }

                val seenReadyOrFrame = BooleanArray(4)
                compose.waitUntil(timeoutMillis = 25_000L) {
                    var activeCount = 0
                    var noErrors = false
                    compose.runOnUiThread {
                        val st = model.uiState.value
                        noErrors = st.multiView.tileChannels.size == 4 &&
                            st.multiView.layout == "2x2" &&
                            st.multiView.tileErrors.isEmpty()
                        for (slotIdx in 0 until 4) {
                            val slot = pool.getSlot(slotIdx)
                            if (slot != null &&
                                slot.isMultiViewMode &&
                                slot.player.playerError == null
                            ) {
                                if (slot.player.playbackState == Player.STATE_READY || slot.firstFrameRendered) {
                                    seenReadyOrFrame[slotIdx] = true
                                }
                                if (seenReadyOrFrame[slotIdx]) {
                                    activeCount++
                                }
                            }
                        }
                    }
                    noErrors && activeCount == 4
                }

                compose.runOnUiThread {
                    val mv = model.uiState.value.multiView
                    assertEquals("2x2", mv.layout)
                    assertEquals(4, mv.tileChannels.size)
                    assertTrue("Expected no tileErrors, got ${mv.tileErrors}", mv.tileErrors.isEmpty())
                    for (slotIdx in 0 until 4) {
                        val slot = pool.getSlot(slotIdx)
                        assertTrue("Expected slot $slotIdx active in Multi-View", slot != null && slot.isMultiViewMode)
                        assertNull("Expected no ExoPlayer error on slot $slotIdx", slot!!.player.playerError)
                        assertTrue("Expected slot $slotIdx to reach STATE_READY or render first frame", seenReadyOrFrame[slotIdx])
                        val state = slot.player.playbackState
                        assertTrue(
                            "Expected slot $slotIdx to be actively ready/buffering or rendered, got playbackState=$state",
                            slot.firstFrameRendered || state == Player.STATE_READY || state == Player.STATE_BUFFERING,
                        )
                    }
                }
                verify(model)
            } finally {
                compose.runOnUiThread {
                    model.selectSection(NavSection.TV_GUIDE)
                }
                compose.waitForIdle()
                runBlocking {
                    db.channelDao().deleteBySource(srcId)
                    db.playlistSourceDao().deleteById(srcId)
                    CredentialStore.getInstance(ctx).deleteSecrets(srcId)
                }
            }
        }
    }
}
