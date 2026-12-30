package com.dialbird.app.ui

import com.dialbird.app.ui.sports.BroadcastPickerDialog
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.input.InputMode
import com.dialbird.app.ui.onboarding.OnboardingScreen
import com.dialbird.app.MainUiState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.assertIsSelected
import androidx.test.platform.app.InstrumentationRegistry
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.dialbird.app.MainViewModel
import com.dialbird.app.NavSection
import com.dialbird.app.ui.theme.DialbirdFavoritePill
import android.view.KeyEvent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.fragment.app.FragmentActivity
import androidx.room.Room
import com.dialbird.app.DialbirdStore
import com.dialbird.app.cast.CastConnectionState
import com.dialbird.app.cast.CastErrorReason
import com.dialbird.app.cast.CastMediaPayload
import com.dialbird.app.cast.CastPlaybackProgress
import com.dialbird.app.cast.CastSessionUiState
import com.dialbird.app.cast.CastTargetRef
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.ModuleGatingPolicy
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.i18n.AndroidStrings
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.TrackType
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.sports.EspnFetchSnapshot
import com.dialbird.app.vm.core.AndroidCastBridge
import com.dialbird.app.vm.core.CastDevice
import com.dialbird.app.vm.core.CastPrefs
import com.dialbird.app.vm.core.EspnFetcher
import com.dialbird.app.vm.core.StorePlatformHost
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** TV D-pad tests assume 1080p at 320 DPI, including the number of posters per row.
 * The override is confined to this composition and never changes global display settings. */
@OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
internal fun ComposeContentTestRule.setTvContent(content: @androidx.compose.runtime.Composable () -> Unit) {
    setContent {
        DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(960.dp, 540.dp))) {
            content()
        }
    }
}

class AdaptiveUiTest {
    @get:Rule(order = 0) val restorePreferences = RestoreDialbirdPreferencesRule()
    @get:Rule(order = 1) val compose = createComposeRule()

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.ui.test.ExperimentalTestApi::class)
    @Test fun portraitPhoneFavoriteHandlesTouchThenKeyboard() {
        val selected = mutableStateOf(false)
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(411.dp, 914.dp))) {
                val input = LocalInputModeManager.current
                LaunchedEffect(selected.value) {
                    if (selected.value) input.requestInputMode(InputMode.Keyboard)
                }
                DialbirdFavoritePill(selected.value) { selected.value = !selected.value }
            }
        }
        val favorite = compose.onNodeWithContentDescription("Favorite channel")
        favorite.assertIsOff().performTouchInput { click() }
        favorite.assertIsOn().requestFocus()
        favorite.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        favorite.assertIsOff()
    }

    @Test fun favoriteHasSpokenStateAndATouchSizedTarget() {
        val selected = mutableStateOf(false)
        compose.setContent { DialbirdFavoritePill(selected.value) { selected.value = !selected.value } }
        compose.onNodeWithContentDescription("Favorite channel")
            .assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp).assertIsOff().performClick().assertIsOn()
    }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    @Test fun emptyBroadcastPickerFocusesCloseForKeyboardInput() {
        compose.setContent {
            val input = LocalInputModeManager.current
            LaunchedEffect(input) { input.requestInputMode(InputMode.Keyboard) }
            BroadcastPickerDialog(
                title = "Game", feeds = emptyList(), recommendedIndex = 0, activeIndex = 0,
                onSelectFeed = {}, onDismiss = {},
            )
        }
        compose.onNodeWithText("Close").assertIsFocused()
    }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    @Test fun tvOnboardingAttachesItsPrimaryFocusButtonOnEachStep() {
        compose.setContent {
            val input = LocalInputModeManager.current
            LaunchedEffect(input) { input.requestInputMode(InputMode.Keyboard) }
            val model = viewModel<MainViewModel>()
            OnboardingScreen(state = MainUiState(isTvDevice = true), viewModel = model.store)
        }
        // WELCOME -> MODULES -> MARKETS -> LEAGUES
        compose.onNodeWithText("Get Started").assertIsFocused().performClick()
        compose.onNodeWithText("Plex Media Server").assertIsFocused()
        compose.onNodeWithText("Continue").performClick()
        compose.onNode(hasSetTextAction()).assertIsFocused()
        compose.onNodeWithText("Continue").performClick()
        compose.onNodeWithText("Sports leagues").assertExists()
        // Empty league catalog falls back to the primary button.
        compose.onNodeWithText("Continue").assertIsFocused()
    }

    // The upgrade suite leaves its profiles and sources installed. Navigate the real
    // picker before driving the underlying page, without changing any profile locks.
    private fun enterRetainedFixtureIfNeeded() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences("dialbird_prefs", 0)
        if (prefs.getInt("upgrade_fixture_origin", -1) != 394) return
        val ordinary = hasText("Ordinary") and hasClickAction() and hasAnyAncestor(isDialog())
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodes(ordinary).fetchSemanticsNodes().isNotEmpty() ||
                compose.onAllNodesWithText("Guide").fetchSemanticsNodes().isNotEmpty()
        }
        if (compose.onAllNodes(ordinary).fetchSemanticsNodes().isNotEmpty()) {
            compose.onNode(ordinary).performScrollTo().performClick()
            compose.waitUntil(timeoutMillis = 5_000) {
                compose.onAllNodes(ordinary).fetchSemanticsNodes().isEmpty()
            }
        }
    }

    @Test fun sourceDraftSurvivesCompactAndExpandedBreakpoints() {
        val width = mutableStateOf(900)
        compose.setContent {
            val model = viewModel<MainViewModel>()
            LaunchedEffect(model) {
                model.configureDeviceFormFactor(isTv = false, pipSupported = false)
                model.finishOnboarding()
                model.selectSection(NavSection.SETTINGS)
            }
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                Box(Modifier.requiredSize(width.value.dp, 700.dp)) { DialbirdRootApp(model) }
            }
        }
        enterRetainedFixtureIfNeeded()
        compose.onNode(
            SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex) and
                SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange),
        ).performScrollToIndex(1)
        compose.onNodeWithText("Paste or import M3U").performScrollTo().performClick()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        fun settleIme() {
            instrumentation.uiAutomation.waitForIdle(250, 3_000)
            compose.waitForIdle()
        }
        val field = compose.onNode(hasSetTextAction() and hasText("Source Display Name"))
        field.performScrollTo().performTextReplacement("My stadium playlist")
        settleIme()
        fun chooseType(name: String) {
            val option = compose.onNode(hasText(name) and hasClickAction() and hasAnyAncestor(isDialog()))
            settleIme()
            option.performScrollTo()
            settleIme()
            option.performClick()
            option.assertIsSelected()
        }
        chooseType("Xtream Codes")
        field.assertTextContains("My stadium playlist")
        chooseType("M3U playlist")
        for (step in listOf(700, 599, 840)) {
            compose.runOnIdle { width.value = step }
            field.assertTextContains("My stadium playlist")
        }
        compose.onNodeWithText("Cancel").performClick()
    }

    @Test fun compactPhonePipHidesChromeAndCastMiniBarCoexistsWithBottomNav() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, DialbirdDatabase::class.java).build()
        val source = PlaylistSourceEntity(
            id = "adaptive-cast-pip",
            name = "Offline fixture",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
        )
        val liveChannel = ChannelEntity(
            channelId = "adaptive-live-news",
            sourceId = source.id,
            title = "Live News",
            rawGroup = "News",
            bucket = "News",
            visibility = "visible",
            streamRef = "https://example.invalid/live.ts",
        )
        runBlocking {
            db.playlistSourceDao().upsert(source)
            db.channelDao().insertBatch(listOf(liveChannel))
        }
        val castState = MutableStateFlow(
            CastSessionUiState(
                isSupported = true,
                connectionState = CastConnectionState.CONNECTED,
                hasActiveMedia = true,
                deviceName = "Living Room TV",
                activeTitle = "Night Game",
            ),
        )
        val fakeCastDevice = object : CastDevice {
            override val state: StateFlow<CastSessionUiState> = castState
            override val progress: StateFlow<CastPlaybackProgress> = MutableStateFlow(CastPlaybackProgress())
            override var onSessionConnected: ((String, Boolean) -> Unit)? = null
            override var onSessionDisconnected: ((Long, Long) -> Unit)? = null
            override var onMediaError: ((CastErrorReason) -> Unit)? = null
            override var onMediaEnded: (() -> Unit)? = null
            override var onMediaCanceled: ((Long, Long) -> Unit)? = null
            override var onRemoteMediaHydrated: ((CastTargetRef?) -> Unit)? = null
            override fun currentRemoteTargetRef(): CastTargetRef? = null
            override fun currentRemoteContentHash(): String? = null
            override fun isRemoteMediaIdle(): Boolean = false
            override fun isAwaitingResumeHydration(): Boolean = false
            override fun currentSessionId(): String? = if (castState.value.isConnected) "test-cast-session" else null
            override fun checkSupportWithoutInit(isTvDevice: Boolean): Boolean = !isTvDevice
            override fun initializeIfAllowed(isTvDevice: Boolean) = Unit
            override fun hasActiveRemoteMedia(): Boolean = castState.value.isConnected
            override fun load(payload: CastMediaPayload): Boolean = false
            override fun togglePlayPause() = Unit
            override fun seekRelative(deltaMs: Long) = Unit
            override fun seekTo(positionMs: Long) = Unit
            override fun setVolume(volume: Double) = Unit
            override fun adjustVolume(delta: Double) = Unit
            override fun toggleMute() = Unit
            override fun stopRemoteMedia() = Unit
            override fun disconnect(stopCasting: Boolean, notifyDisconnected: Boolean) {
                castState.value = CastSessionUiState(
                    isSupported = true,
                    connectionState = CastConnectionState.DISCONNECTED,
                )
            }
            override fun handleVolumeKeyEvent(event: KeyEvent): Boolean = false
            override fun showRoutePicker(activity: FragmentActivity, isDarkPalette: Boolean) = Unit
            override fun release() = Unit
        }
        val fakeCastPrefs = object : CastPrefs {
            override fun lastCastSessionId(): String? = null
            override fun lastCastRefJson(): String? = null
            override fun clearLastCastRef() = Unit
            override fun putLastCastRef(json: String, sessionId: String) = Unit
            override fun isCastWarningAcknowledged(scopeKey: String): Boolean = true
            override fun acknowledgeCastWarning(scopeKey: String) = Unit
        }
        val fakeSlot = object : PlayerSlotHandle {
            override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) = Unit
            override fun play() = Unit
            override fun pause() = Unit
            override fun seekTo(positionMs: Long) = Unit
            override fun stop() = Unit
            override fun setVolume(volume: Float) = Unit
            override fun setPlaybackSpeed(speed: Float) = Unit
            override fun setAudioDelayMs(delayMs: Long) = Unit
            override fun setLoudnessMode(mode: BroadcastLoudnessMode) = Unit
            override fun selectTrack(type: TrackType, trackId: String?) = Unit
            override fun setVideoDecoderOverride(mode: VideoDecoderMode?) = Unit
            override fun snapshotDiagnostics(): StreamDiagnosticsSnapshot = StreamDiagnosticsSnapshot.EMPTY
        }
        val fakePlayback = object : PlaybackEngine {
            override val slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
            override fun acquireSlot(slotId: Int): PlayerSlotHandle = fakeSlot
            override fun releaseSlot(slotId: Int) = Unit
            override fun supportsSoftwareVideoDecoder(): Boolean = false
            override fun recommendedMaxMultiViewSlots(): Int = 2
        }
        val prefs = InMemoryPreferencesStore().apply {
            edit(commit = true) { putBoolean("onboarding_completed", true) }
        }
        ModuleGatingPolicy.persistModules(
            prefs,
            EnabledAppModules(iptvLive = true, dvrRecordings = true, sportsHub = false),
            configured = true,
        )
        val offlineClient = IptvHttpClient(
            OkHttpClient.Builder().addInterceptor { throw IOException("Offline UI test") }.build(),
        )
        val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        var store: DialbirdStore? = null
        try {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                store = DialbirdStore(
                    parentScope = storeScope,
                    prefs = prefs,
                    dbProvider = { db },
                    playbackEngine = fakePlayback,
                    storePlatform = object : StorePlatformHost { override fun isTvDevice() = false },
                    strings = AndroidStrings(context.applicationContext as android.app.Application),
                    httpClient = offlineClient,
                    castBridgeFactory = { ops ->
                        AndroidCastBridge(ops = ops, castDevice = fakeCastDevice, castPrefs = fakeCastPrefs)
                    },
                    espnFetcher = EspnFetcher { _, _, _, _, _ ->
                        EspnFetchSnapshot(
                            scoreboardEventsByLeague = emptyMap(),
                            teamSchedules = emptyMap(),
                            allEvents = emptyList(),
                            scoresStale = false,
                            lastSuccessEpochSec = 0.0,
                        )
                    },
                )
            }
            val activeStore = checkNotNull(store)
            runBlocking {
                withTimeout(15_000L) {
                    activeStore.uiState.first { it.hasLoadedCatalog && it.visibleChannels.any { ch -> ch.channelId == liveChannel.channelId } }
                }
            }
            compose.setContent {
                val model = viewModel<MainViewModel>()
                LaunchedEffect(activeStore) {
                    activeStore.configureDeviceFormFactor(isTv = false, pipSupported = true)
                    activeStore.finishOnboarding()
                    activeStore.selectSection(NavSection.TV_GUIDE)
                }
                CompositionLocalProvider(LocalDensity provides Density(1f)) {
                    Box(Modifier.requiredSize(390.dp, 844.dp)) {
                        ProvideAndroidPlatformUi(model) {
                            CompositionLocalProvider(LocalPlatformVideoSurface provides null) {
                                DialbirdRootApp(viewModel = activeStore)
                            }
                        }
                    }
                }
            }
            compose.waitUntil(timeoutMillis = 5_000) {
                compose.onAllNodesWithText("Guide").fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodesWithText("Night Game").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Guide").assertIsDisplayed()
            compose.onNodeWithText("More").assertIsDisplayed()
            compose.onNodeWithText("Night Game").assertIsDisplayed()
            compose.onNodeWithContentDescription("Stop Casting").assertIsDisplayed()
            val castBarBounds = compose.onNodeWithText("Night Game").fetchSemanticsNode().boundsInRoot
            val bottomNavBounds = compose.onNodeWithText("Guide").fetchSemanticsNode().boundsInRoot
            assertTrue(
                "Cast mini-bar (${castBarBounds.bottom}) must sit above bottom nav (${bottomNavBounds.top}) inside DialbirdRootApp",
                castBarBounds.bottom <= bottomNavBounds.top + 1f,
            )

            // Disconnect Cast and open the real single player on the store so DialbirdRootApp drives PlayerScreen.
            compose.runOnIdle {
                castState.value = CastSessionUiState(
                    isSupported = true,
                    connectionState = CastConnectionState.DISCONNECTED,
                )
            }
            compose.waitUntil(timeoutMillis = 5_000) { !activeStore.uiState.value.cast.isConnected }
            compose.runOnIdle { activeStore.openChannelInSinglePlayer(liveChannel) }
            compose.waitUntil(timeoutMillis = 5_000) { activeStore.uiState.value.singlePlayer.isSinglePlayerOpen }
            // A compact phone exposes secondary controls through the transport's More action.
            compose.onNodeWithText("Lock controls").assertDoesNotExist()
            compose.onNodeWithText("More").performScrollTo().assertIsDisplayed().performClick()
            compose.onNodeWithText("Lock controls").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("PiP").performScrollTo().assertIsDisplayed()

            compose.runOnIdle { activeStore.setInPictureInPictureMode(true) }
            compose.waitUntil(timeoutMillis = 5_000) { activeStore.uiState.value.isInPictureInPictureMode }
            compose.waitForIdle()
            assertTrue(activeStore.uiState.value.isInPictureInPictureMode)
            compose.onNodeWithText("PiP").assertDoesNotExist()
            compose.onNodeWithText("Lock controls").assertDoesNotExist()
        } finally {
            runCatching {
                InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    store?.setInPictureInPictureMode(false)
                    store?.closeSinglePlayer()
                    castState.value = CastSessionUiState()
                    store?.onCleared()
                }
            }
            runCatching { runBlocking { storeScope.coroutineContext[Job]?.cancelAndJoin() } }
            runCatching { offlineClient.client.dispatcher.executorService.shutdown() }
            runCatching { offlineClient.client.connectionPool.evictAll() }
            runCatching { db.close() }
        }
    }
}
