package com.dialbird.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocusable
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.FavoriteChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.TrackType
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.sports.EspnFetchSnapshot
import com.dialbird.app.ui.browse.AllChannelsScreen
import com.dialbird.app.ui.browse.FavoritesScreen
import com.dialbird.app.ui.guide.TvGuideScreen
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.HybridTvOledPalette
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.vm.core.EspnFetcher
import com.dialbird.app.vm.core.StorePlatformHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class ChannelListPreviewUiTest {

    private class RecordingStubPlaybackEngine : PlaybackEngine {
        val openedChannelIds = CopyOnWriteArrayList<String>()
        private val listeners = CopyOnWriteArrayList<PlaybackEngineListener>()
        private val _slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
        override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots.asStateFlow()

        override fun acquireSlot(slotId: Int): PlayerSlotHandle = object : PlayerSlotHandle {
            override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {
                openedChannelIds.add(config.channelId)
                _slots.update { cur ->
                    cur + (
                        slotId to PlayerSlotState(
                            slotId = slotId,
                            channelId = config.channelId,
                            isLive = config.isLive,
                            isMultiView = config.isMultiView,
                            status = SlotPlaybackStatus.READY,
                            playWhenReady = config.playWhenReady,
                            isPlaying = config.playWhenReady,
                            firstFrameRendered = true,
                        )
                        )
                }
            }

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
            _slots.update { it - slotId }
        }

        override fun supportsSoftwareVideoDecoder(): Boolean = false
        override fun recommendedMaxMultiViewSlots(): Int = 2
        override fun addListener(listener: PlaybackEngineListener) {
            listeners.addIfAbsent(listener)
        }

        override fun removeListener(listener: PlaybackEngineListener) {
            listeners.remove(listener)
        }
    }

    private fun withChannelListUiEnv(
        channels: List<ChannelEntity>,
        favorites: List<String> = emptyList(),
        isTvDevice: Boolean = false,
        initialSection: NavSection = NavSection.ALL_CHANNELS,
        block: (
            store: DialbirdStore,
            engine: RecordingStubPlaybackEngine,
        ) -> Unit,
    ) {
        val originalLocale = Locale.getDefault()
        val mainExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "dialbird-ch-preview-ui-main") }
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        var tempDir: java.io.File? = null
        var db: DialbirdDatabase? = null
        var parentScope: CoroutineScope? = null
        var store: DialbirdStore? = null
        try {
            Locale.setDefault(Locale.ENGLISH)
            Dispatchers.setMain(mainDispatcher)
            val createdDir = Files.createTempDirectory("dialbird-ch-preview-ui-").toFile().also { tempDir = it }
            val openedDb = DialbirdDatabase.buildJvmDatabase(createdDir.resolve("dialbird.db")).also { db = it }
            val activeScope = CoroutineScope(SupervisorJob() + mainDispatcher).also { parentScope = it }
            runBlocking {
                openedDb.playlistSourceDao().upsert(
                    PlaylistSourceEntity(
                        id = "src-ui",
                        name = "Main IPTV",
                        sourceType = SourceType.M3U_PLAYLIST.name,
                        classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
                        maxConnections = 2,
                        enabled = true,
                    ),
                )
                openedDb.channelDao().insertBatch(channels)
                favorites.forEachIndexed { idx, id ->
                    openedDb.favoriteDao().upsert(
                        FavoriteChannelEntity(
                            channelId = id,
                            addedEpochSec = 1_700_000_000L + idx,
                            sortOrder = idx,
                        ),
                    )
                }
            }
            val prefs = InMemoryPreferencesStore().apply {
                edit(commit = true) {
                    putBoolean("onboarding_completed", true)
                }
            }
            val engine = RecordingStubPlaybackEngine()
            val noOpEspn = EspnFetcher { _, _, _, _, _ ->
                EspnFetchSnapshot(emptyMap(), emptyMap(), emptyList(), false, 0.0)
            }
            val createdStore = DialbirdStore(
                parentScope = activeScope,
                prefs = prefs,
                parental = ParentalControls(prefs),
                secretStore = InMemorySecretStore(),
                dbProvider = { openedDb },
                playbackEngine = engine,
                storePlatform = object : StorePlatformHost {
                    override fun isTvDevice(): Boolean = isTvDevice
                },
                espnFetcher = noOpEspn,
                mainImmediate = mainDispatcher,
            )
            store = createdStore
            runBlocking {
                withTimeout(10_000) {
                    createdStore.uiState.first { st ->
                        st.hasLoadedCatalog && st.visibleChannels.size >= channels.size
                    }
                }
            }
            createdStore.onForegroundStart()
            createdStore.selectSection(initialSection)
            block(createdStore, engine)
        } finally {
            store?.onCleared()
            runBlocking {
                withContext(NonCancellable) {
                    parentScope?.coroutineContext?.get(Job)?.cancelAndJoin()
                }
            }
            runCatching { db?.close() }
            Dispatchers.resetMain()
            mainExecutor.shutdownNow()
            tempDir?.deleteRecursively()
            Locale.setDefault(originalLocale)
        }
    }

    @Test
    fun allChannelsFirstClickPreviewsAndSecondClickOpensFullscreen() = runComposeUiTest {
        val channels = listOf(
            ChannelEntity(channelId = "ch-1", sourceId = "src-ui", streamRef = "https://example.invalid/1.ts", title = "Alpha Sports HD", visibility = "visible"),
            ChannelEntity(channelId = "ch-2", sourceId = "src-ui", streamRef = "https://example.invalid/2.ts", title = "Bravo News HD", visibility = "visible"),
        )
        withChannelListUiEnv(channels = channels, isTvDevice = false, initialSection = NavSection.ALL_CHANNELS) { store, engine ->
            store.setPreviewInGuide(true)
            store.setAutoPreviewInGuide(false)

            setContent {
                val st by store.uiState.collectAsStateMultiplatform()
                val bridge = remember { object : PlatformUiBridge {} }
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalDialbirdPlatformUi provides bridge,
                ) {
                    DialbirdAppTheme(palette = HybridTvOledPalette, locale = Locale.ENGLISH) {
                        Box(Modifier.size(width = 1280.dp, height = 720.dp)) {
                            AllChannelsScreen(state = st, viewModel = store)
                        }
                    }
                }
            }

            waitUntil(timeoutMillis = 5_000) {
                onAllNodes(hasText("Bravo News HD") and hasClickAction()).fetchSemanticsNodes().isNotEmpty()
            }

            // First click starts inline mini-preview without opening fullscreen.
            onNode(hasText("Bravo News HD") and hasClickAction()).performClick()
            waitUntil(timeoutMillis = 5_000) { store.uiState.value.guidePreviewChannelId == "ch-2" }
            assertFalse(store.uiState.value.singlePlayer.isSinglePlayerOpen)
            onNodeWithText("Watch live").assertIsDisplayed()
            onNodeWithContentDescription("Stop preview").assertIsDisplayed()

            // Clicking Stop preview closes mini-preview and releases slot 0; clicking the channel row again re-previews, and 2nd click opens fullscreen.
            onNodeWithContentDescription("Stop preview").performClick()
            waitUntil(timeoutMillis = 5_000) {
                store.uiState.value.guidePreviewChannelId == null && engine.slots.value[0] == null
            }
            assertNull(engine.slots.value[0])

            onNode(hasText("Bravo News HD") and hasClickAction()).performClick()
            waitUntil(timeoutMillis = 5_000) { store.uiState.value.guidePreviewChannelId == "ch-2" }

            onNode(hasText("Bravo News HD") and hasClickAction()).performClick()
            waitUntil(timeoutMillis = 5_000) { store.uiState.value.singlePlayer.isSinglePlayerOpen }
            assertEquals("ch-2", store.uiState.value.singlePlayer.activeChannelId)
        }
    }

    @Test
    fun favoritesScreenReorderModeStopsActivePreview() = runComposeUiTest {
        val channels = listOf(
            ChannelEntity(channelId = "ch-1", sourceId = "src-ui", streamRef = "https://example.invalid/1.ts", title = "Fav One", visibility = "visible"),
            ChannelEntity(channelId = "ch-2", sourceId = "src-ui", streamRef = "https://example.invalid/2.ts", title = "Fav Two", visibility = "visible"),
        )
        withChannelListUiEnv(
            channels = channels,
            favorites = listOf("ch-1", "ch-2"),
            isTvDevice = false,
            initialSection = NavSection.FAVORITES,
        ) { store, engine ->
            store.setPreviewInGuide(true)
            store.setAutoPreviewInGuide(false)

            setContent {
                val st by store.uiState.collectAsStateMultiplatform()
                val bridge = remember { object : PlatformUiBridge {} }
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalDialbirdPlatformUi provides bridge,
                ) {
                    DialbirdAppTheme(palette = HybridTvOledPalette, locale = Locale.ENGLISH) {
                        Box(Modifier.size(width = 1280.dp, height = 720.dp)) {
                            FavoritesScreen(state = st, viewModel = store)
                        }
                    }
                }
            }

            waitUntil(timeoutMillis = 5_000) {
                onAllNodes(hasText("Fav Two") and hasClickAction()).fetchSemanticsNodes().isNotEmpty()
            }
            onNode(hasText("Fav Two") and hasClickAction()).performClick()
            waitUntil(timeoutMillis = 5_000) { store.uiState.value.guidePreviewChannelId == "ch-2" }

            onNodeWithText("Reorder").performClick()
            waitUntil(timeoutMillis = 5_000) {
                store.uiState.value.guidePreviewChannelId == null && engine.slots.value[0] == null
            }
            assertNull(store.uiState.value.guidePreviewChannelId)
            assertNull(engine.slots.value[0])
        }
    }

    @Test
    fun tvGuideListViewAndAllChannelsAutoPreviewDebouncesRapidFocusBeforeDwellSettles() = runComposeUiTest {
        val channels = listOf(
            ChannelEntity(channelId = "ch-1", sourceId = "src-ui", streamRef = "https://example.invalid/1.ts", title = "Rapid One", visibility = "visible"),
            ChannelEntity(channelId = "ch-2", sourceId = "src-ui", streamRef = "https://example.invalid/2.ts", title = "Rapid Two", visibility = "visible"),
            ChannelEntity(channelId = "ch-3", sourceId = "src-ui", streamRef = "https://example.invalid/3.ts", title = "Rapid Three", visibility = "visible"),
        )
        withChannelListUiEnv(channels = channels, isTvDevice = true, initialSection = NavSection.TV_GUIDE) { store, engine ->
            store.setTvGuideGridMode(false)
            store.setPreviewInGuide(true)
            store.setAutoPreviewInGuide(true)

            setContent {
                val st by store.uiState.collectAsStateMultiplatform()
                val bridge = remember { object : PlatformUiBridge {} }
                CompositionLocalProvider(
                    LocalIsTvDevice provides true,
                    LocalDialbirdPlatformUi provides bridge,
                ) {
                    DialbirdAppTheme(palette = HybridTvOledPalette, locale = Locale.ENGLISH) {
                        Box(Modifier.size(width = 1280.dp, height = 720.dp)) {
                            TvGuideScreen(state = st, viewModel = store)
                        }
                    }
                }
            }

            waitUntil(timeoutMillis = 5_000) {
                onAllNodes(hasText("Rapid Three") and isFocusable()).fetchSemanticsNodes().isNotEmpty()
            }

            // Move focus rapidly across rows before 750ms elapses; intermediate ch-2 must be skipped.
            onNode(hasText("Rapid One") and isFocusable()).requestFocus()
            waitForIdle()
            onNode(hasText("Rapid Two") and isFocusable()).requestFocus()
            waitForIdle()
            onNode(hasText("Rapid Three") and isFocusable()).requestFocus()
            waitForIdle()

            assertFalse("Transient ch-2 must be debounced", engine.openedChannelIds.contains("ch-2"))

            waitUntil(timeoutMillis = 5_000) {
                store.uiState.value.guidePreviewChannelId == "ch-3" && engine.slots.value[0]?.channelId == "ch-3"
            }
            assertFalse("Transient ch-2 must not have opened during rapid focus", engine.openedChannelIds.contains("ch-2"))
            assertTrue(engine.openedChannelIds.contains("ch-3"))
            assertEquals("ch-3", engine.slots.value[0]?.channelId)
        }
    }

    @Test
    fun allChannelsAutoPreviewDebouncesRapidFocusBeforeDwellSettles() = runComposeUiTest {
        val channels = listOf(
            ChannelEntity(channelId = "ch-1", sourceId = "src-ui", streamRef = "https://example.invalid/1.ts", title = "Rapid One", visibility = "visible"),
            ChannelEntity(channelId = "ch-2", sourceId = "src-ui", streamRef = "https://example.invalid/2.ts", title = "Rapid Two", visibility = "visible"),
            ChannelEntity(channelId = "ch-3", sourceId = "src-ui", streamRef = "https://example.invalid/3.ts", title = "Rapid Three", visibility = "visible"),
        )
        withChannelListUiEnv(channels = channels, isTvDevice = true, initialSection = NavSection.ALL_CHANNELS) { store, engine ->
            store.setPreviewInGuide(true)
            store.setAutoPreviewInGuide(true)

            setContent {
                val st by store.uiState.collectAsStateMultiplatform()
                val bridge = remember { object : PlatformUiBridge {} }
                CompositionLocalProvider(
                    LocalIsTvDevice provides true,
                    LocalDialbirdPlatformUi provides bridge,
                ) {
                    DialbirdAppTheme(palette = HybridTvOledPalette, locale = Locale.ENGLISH) {
                        Box(Modifier.size(width = 1280.dp, height = 720.dp)) {
                            AllChannelsScreen(state = st, viewModel = store)
                        }
                    }
                }
            }

            waitUntil(timeoutMillis = 5_000) {
                onAllNodes(hasText("Rapid Three") and isFocusable()).fetchSemanticsNodes().isNotEmpty()
            }

            onNode(hasText("Rapid One") and isFocusable()).requestFocus()
            waitForIdle()
            onNode(hasText("Rapid Two") and isFocusable()).requestFocus()
            waitForIdle()
            onNode(hasText("Rapid Three") and isFocusable()).requestFocus()
            waitForIdle()

            assertFalse("Transient ch-2 must be debounced on AllChannelsScreen", engine.openedChannelIds.contains("ch-2"))

            waitUntil(timeoutMillis = 5_000) {
                store.uiState.value.guidePreviewChannelId == "ch-3" && engine.slots.value[0]?.channelId == "ch-3"
            }
            assertFalse("Transient ch-2 must not have opened during rapid focus", engine.openedChannelIds.contains("ch-2"))
            assertTrue(engine.openedChannelIds.contains("ch-3"))
            assertEquals("ch-3", engine.slots.value[0]?.channelId)
        }
    }

    @Test
    fun allChannelsSearchFilteredTvFocusRestoreAndResumeGuidePreview() = runComposeUiTest {
        val ch1 = ChannelEntity(channelId = "ch-1", sourceId = "src-ui", streamRef = "https://example.invalid/1.ts", title = "Alpha One", visibility = "visible")
        val ch2 = ChannelEntity(channelId = "ch-2", sourceId = "src-ui", streamRef = "https://example.invalid/2.ts", title = "Bravo Match", visibility = "visible")
        val ch3 = ChannelEntity(channelId = "ch-3", sourceId = "src-ui", streamRef = "https://example.invalid/3.ts", title = "Charlie Match", visibility = "visible")
        withChannelListUiEnv(
            channels = listOf(ch1, ch2, ch3),
            isTvDevice = true,
            initialSection = NavSection.ALL_CHANNELS,
        ) { store, engine ->
            store.setPreviewInGuide(true)
            store.setAutoPreviewInGuide(false)
            store.setDirectorySearchQuery("Match")

            setContent {
                val st by store.uiState.collectAsStateMultiplatform()
                val bridge = remember { object : PlatformUiBridge {} }
                CompositionLocalProvider(
                    LocalIsTvDevice provides true,
                    LocalDialbirdPlatformUi provides bridge,
                ) {
                    DialbirdAppTheme(palette = HybridTvOledPalette, locale = Locale.ENGLISH) {
                        Box(Modifier.size(width = 1280.dp, height = 720.dp)) {
                            if (!st.singlePlayer.isSinglePlayerOpen) {
                                AllChannelsScreen(state = st, viewModel = store)
                            }
                        }
                    }
                }
            }

            waitUntil(timeoutMillis = 5_000) {
                onAllNodes(hasText("Charlie Match") and isFocusable()).fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithText("Alpha One").assertDoesNotExist()

            // Open ch-3 fullscreen (unmounts AllChannelsScreen while SinglePlayer is open).
            store.openChannelInSinglePlayer(ch3)
            waitUntil(timeoutMillis = 5_000) { store.uiState.value.singlePlayer.isSinglePlayerOpen }

            // User-initiated Back/Close from SinglePlayer resumes preview and restores TV focus to Charlie Match.
            store.closeSinglePlayer(resumeGuidePreview = true)
            waitUntil(timeoutMillis = 5_000) {
                !store.uiState.value.singlePlayer.isSinglePlayerOpen &&
                    !store.uiState.value.pendingDirectoryFocusRestore &&
                    store.uiState.value.guidePreviewChannelId == "ch-3" &&
                    engine.slots.value[0]?.channelId == "ch-3"
            }

            onNode(hasText("Charlie Match") and isFocusable()).assertIsFocused()
            assertEquals("ch-3", store.uiState.value.guidePreviewChannelId)
            assertEquals("ch-3", engine.slots.value[0]?.channelId)
        }
    }

    @Test
    fun allChannelsTvStopPreviewRetainsFocusAndReleasesSlot0() = runComposeUiTest {
        val channels = listOf(
            ChannelEntity(channelId = "ch-1", sourceId = "src-ui", streamRef = "https://example.invalid/1.ts", title = "Alpha Sports HD", visibility = "visible"),
            ChannelEntity(channelId = "ch-2", sourceId = "src-ui", streamRef = "https://example.invalid/2.ts", title = "Bravo News HD", visibility = "visible"),
        )
        withChannelListUiEnv(channels = channels, isTvDevice = true, initialSection = NavSection.ALL_CHANNELS) { store, engine ->
            store.setPreviewInGuide(true)
            store.setAutoPreviewInGuide(false)

            setContent {
                val st by store.uiState.collectAsStateMultiplatform()
                val bridge = remember { object : PlatformUiBridge {} }
                CompositionLocalProvider(
                    LocalIsTvDevice provides true,
                    LocalDialbirdPlatformUi provides bridge,
                ) {
                    DialbirdAppTheme(palette = HybridTvOledPalette, locale = Locale.ENGLISH) {
                        Box(Modifier.size(width = 1280.dp, height = 720.dp)) {
                            AllChannelsScreen(state = st, viewModel = store)
                        }
                    }
                }
            }

            waitUntil(timeoutMillis = 5_000) {
                onAllNodes(hasText("Bravo News HD") and isFocusable()).fetchSemanticsNodes().isNotEmpty()
            }

            onNode(hasText("Bravo News HD") and isFocusable()).requestFocus()
            waitForIdle()
            onNode(hasText("Bravo News HD") and isFocusable()).performKeyInput { pressKey(Key.Enter) }
            waitUntil(timeoutMillis = 5_000) {
                store.uiState.value.guidePreviewChannelId == "ch-2" && engine.slots.value[0]?.channelId == "ch-2"
            }

            onNodeWithContentDescription("Stop preview").requestFocus()
            waitForIdle()
            onNodeWithContentDescription("Stop preview").assertIsFocused()

            onNodeWithContentDescription("Stop preview").performKeyInput { pressKey(Key.Enter) }
            waitUntil(timeoutMillis = 5_000) {
                store.uiState.value.guidePreviewChannelId == null &&
                    !store.uiState.value.pendingDirectoryFocusRestore &&
                    engine.slots.value[0] == null
            }
            waitForIdle()
            assertNull(engine.slots.value[0])
            onNode(hasText("Bravo News HD") and isFocusable()).assertIsFocused()
        }
    }

    @Test
    fun tvGuideGridModeStopPreviewRetainsFocusAndReleasesSlot0() = runComposeUiTest {
        val channels = listOf(
            ChannelEntity(channelId = "ch-1", sourceId = "src-ui", streamRef = "https://example.invalid/1.ts", title = "Alpha Sports HD", visibility = "visible"),
            ChannelEntity(channelId = "ch-2", sourceId = "src-ui", streamRef = "https://example.invalid/2.ts", title = "Bravo News HD", visibility = "visible"),
        )
        withChannelListUiEnv(channels = channels, isTvDevice = true, initialSection = NavSection.TV_GUIDE) { store, engine ->
            store.setTvGuideGridMode(true)
            store.setPreviewInGuide(true)
            store.setAutoPreviewInGuide(false)

            setContent {
                val st by store.uiState.collectAsStateMultiplatform()
                val bridge = remember { object : PlatformUiBridge {} }
                CompositionLocalProvider(
                    LocalIsTvDevice provides true,
                    LocalDialbirdPlatformUi provides bridge,
                ) {
                    DialbirdAppTheme(palette = HybridTvOledPalette, locale = Locale.ENGLISH) {
                        Box(Modifier.size(width = 1280.dp, height = 720.dp)) {
                            TvGuideScreen(state = st, viewModel = store)
                        }
                    }
                }
            }

            waitUntil(timeoutMillis = 5_000) {
                onAllNodes(hasText("Bravo News HD") and isFocusable()).fetchSemanticsNodes().isNotEmpty()
            }

            onNode(hasText("Bravo News HD") and isFocusable()).requestFocus()
            waitForIdle()
            onNode(hasText("Bravo News HD") and isFocusable()).performKeyInput { pressKey(Key.Enter) }
            waitUntil(timeoutMillis = 5_000) {
                store.uiState.value.guidePreviewChannelId == "ch-2" && engine.slots.value[0]?.channelId == "ch-2"
            }

            onNodeWithContentDescription("Stop preview").requestFocus()
            waitForIdle()
            onNodeWithContentDescription("Stop preview").assertIsFocused()

            onNodeWithContentDescription("Stop preview").performKeyInput { pressKey(Key.Enter) }
            waitUntil(timeoutMillis = 5_000) {
                store.uiState.value.guidePreviewChannelId == null &&
                    !store.uiState.value.pendingDirectoryFocusRestore &&
                    engine.slots.value[0] == null
            }
            waitForIdle()
            assertNull(engine.slots.value[0])
            onNode(hasText("Bravo News HD") and isFocusable()).assertIsFocused()
        }
    }
}
