package com.dialbird.app.ui.player

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isFocusable
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.unit.dp
import coil3.compose.LocalPlatformContext
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.size.Size
import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.ActiveSeriesEpisodeOption
import com.dialbird.app.DialbirdStore
import com.dialbird.app.JellyfinChapterInfo
import com.dialbird.app.JellyfinTrickplayTileSpec
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.StreamVariantOption
import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.RemoteKeyAction
import com.dialbird.app.data.config.RemoteKeyBindings
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.jellyfin.JellyfinMediaSegment
import com.dialbird.app.jellyfin.MediaSegmentType
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.TextCue
import com.dialbird.app.player.TrackType
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.sports.EspnFetchSnapshot
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.LocalPlatformSubtitleOverlay
import com.dialbird.app.ui.LocalPlatformVideoSurface
import com.dialbird.app.ui.LocalToggleFullscreen
import com.dialbird.app.ui.PlatformFoldingState
import com.dialbird.app.ui.PlatformUiBridge
import com.dialbird.app.ui.ProvidePlatformBackHost
import com.dialbird.app.ui.collectAsStateMultiplatform
import com.dialbird.app.ui.dialbirdPlatformBackDispatch
import com.dialbird.app.ui.resetJvmKeyRepeatState
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.vm.core.EspnFetcher
import com.dialbird.app.vm.core.DvrPlatform
import com.dialbird.app.vm.core.JvmDvrPlatform
import com.dialbird.app.recording.Recording
import com.dialbird.shared.ui.generated.resources.recordings_dialog_record_live
import com.dialbird.shared.ui.generated.resources.recordings_record_now
import com.dialbird.app.vm.core.JvmStorePlatformHost
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodKind
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.common_close
import com.dialbird.shared.ui.generated.resources.common_global
import com.dialbird.shared.ui.generated.resources.common_ms_plus_short
import com.dialbird.shared.ui.generated.resources.common_pause
import com.dialbird.shared.ui.generated.resources.common_play
import com.dialbird.shared.ui.generated.resources.common_reset
import com.dialbird.shared.ui.generated.resources.err_no_backup_feed
import com.dialbird.shared.ui.generated.resources.guide_column_channel
import com.dialbird.shared.ui.generated.resources.player_chapters_button
import com.dialbird.shared.ui.generated.resources.player_episodes_adjacent_title
import com.dialbird.shared.ui.generated.resources.player_go_back_to
import com.dialbird.shared.ui.generated.resources.player_mini_guide
import com.dialbird.shared.ui.generated.resources.player_recent_channels
import com.dialbird.shared.ui.generated.resources.player_record
import com.dialbird.shared.ui.generated.resources.player_skip_intro
import com.dialbird.shared.ui.generated.resources.player_sleep_timer
import com.dialbird.shared.ui.generated.resources.player_switch_stream_button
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
import org.jetbrains.compose.resources.getString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class PlayerScreenRemediationTest {

    @After
    fun tearDownKeys() {
        resetJvmKeyRepeatState()
    }

    private class RecordingPlaybackEngine(private val maxSlots: Int) : PlaybackEngine {
        private val listeners = CopyOnWriteArrayList<PlaybackEngineListener>()
        private val _slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
        override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots.asStateFlow()

        @Volatile
        var currentPosMs: Long = 5_000L

        @Volatile
        var streamDurationMs: Long = 120_000L

        val seekTargets = CopyOnWriteArrayList<Long>()
        val openCount = AtomicInteger(0)
        val pauseCount = AtomicInteger(0)
        val playCount = AtomicInteger(0)

        override fun acquireSlot(slotId: Int): PlayerSlotHandle = object : PlayerSlotHandle {
            override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {
                openCount.incrementAndGet()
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
                            hasMediaItem = true,
                            isSeekable = !config.isLive,
                            firstFrameRendered = true,
                        )
                        )
                }
            }

            override fun play() {
                playCount.incrementAndGet()
                _slots.update { cur ->
                    val existing = cur[slotId] ?: return@update cur
                    cur + (slotId to existing.copy(playWhenReady = true, isPlaying = true, status = SlotPlaybackStatus.READY))
                }
                listeners.forEach { listener ->
                    listener.onPlayWhenReadyChanged(slotId, true)
                    listener.onPlaybackStatusChanged(slotId, SlotPlaybackStatus.READY)
                }
            }

            override fun pause() {
                pauseCount.incrementAndGet()
                _slots.update { cur ->
                    val existing = cur[slotId] ?: return@update cur
                    cur + (slotId to existing.copy(playWhenReady = false, isPlaying = false))
                }
                listeners.forEach { listener ->
                    listener.onPlayWhenReadyChanged(slotId, false)
                }
            }

            override fun ownsCapacityLease(): Boolean = true

            override fun seekTo(positionMs: Long) {
                currentPosMs = positionMs
                seekTargets += positionMs
            }

            override fun stop() {}
            override fun setVolume(volume: Float) {}
            override fun setPlaybackSpeed(speed: Float) {}
            override fun setAudioDelayMs(delayMs: Long) {}
            override fun setLoudnessMode(mode: BroadcastLoudnessMode) {}
            override fun selectTrack(type: TrackType, trackId: String?) {}
            override fun setVideoDecoderOverride(mode: VideoDecoderMode?) {}
            override fun currentPositionMs(): Long = currentPosMs
            override fun durationMs(): Long = streamDurationMs
            override fun snapshotDiagnostics(): StreamDiagnosticsSnapshot = StreamDiagnosticsSnapshot.EMPTY
        }

        override fun releaseSlot(slotId: Int) {
            _slots.update { it - slotId }
        }

        override fun supportsSoftwareVideoDecoder(): Boolean = true
        override fun recommendedMaxMultiViewSlots(): Int = maxSlots
        override fun addListener(listener: PlaybackEngineListener) {
            listeners.addIfAbsent(listener)
        }

        override fun removeListener(listener: PlaybackEngineListener) {
            listeners.remove(listener)
        }
    }

    private class PlayerStoreFixture(
        val store: DialbirdStore,
        val engine: RecordingPlaybackEngine,
        val channels: List<ChannelEntity>,
        private val closeBlock: () -> Unit,
    ) : AutoCloseable {
        override fun close() = closeBlock()
    }

    private fun createStoreFixture(
        channelCount: Int = 2,
        hasCatchup: Boolean = false,
        onStopRecording: (String) -> Unit = {},
    ): PlayerStoreFixture {
        val originalLocale = Locale.getDefault()
        Locale.setDefault(Locale.ENGLISH)
        val mainExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "dialbird-player-test-main") }
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val tempDir: File = Files.createTempDirectory("dialbird-player-remediation-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dialbird.db"))
        val parentScope = CoroutineScope(SupervisorJob() + mainDispatcher)
        val titles = listOf("News One HD", "Sports Two HD", "Sports Three HD", "News Four HD")
        val channels = titles.take(channelCount).mapIndexed { index, title ->
            ChannelEntity(
                channelId = "ch-${index + 1}",
                sourceId = "src-1",
                streamRef = "https://example.invalid/live/${index + 1}.m3u8",
                title = title,
                bucket = title.substringBefore(' '),
                visibility = "visible",
                hasCatchup = hasCatchup,
                catchupDays = if (hasCatchup) 3 else 0,
            )
        }
        runBlocking {
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "src-1",
                    name = "Test Source",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
                    maxConnections = channels.size,
                    enabled = true,
                ),
            )
            db.channelDao().insertBatch(channels)
        }
        val prefs = InMemoryPreferencesStore().apply {
            edit(commit = true) { putBoolean("onboarding_completed", true) }
        }
        val engine = RecordingPlaybackEngine(channels.size)
        val noOpEspn = EspnFetcher { _, _, _, _, _ ->
            EspnFetchSnapshot(
                scoreboardEventsByLeague = emptyMap(),
                teamSchedules = emptyMap(),
                allEvents = emptyList(),
                scoresStale = false,
                lastSuccessEpochSec = 0.0,
            )
        }
        val store = DialbirdStore(
            parentScope = parentScope,
            prefs = prefs,
            parental = ParentalControls(prefs),
            secretStore = InMemorySecretStore(),
            dbProvider = { db },
            playbackEngine = engine,
            storePlatform = JvmStorePlatformHost(),
            dvrPlatform = object : DvrPlatform by JvmDvrPlatform(prefs) {
                override fun stopRecordingService(recordingId: String) = onStopRecording(recordingId)
            },
            espnFetcher = noOpEspn,
            mainImmediate = mainDispatcher,
        )
        runBlocking {
            withTimeout(10_000L) {
                store.uiState.first { st -> st.visibleChannels.size >= channels.size }
            }
        }
        store.onForegroundStart()
        return PlayerStoreFixture(store, engine, channels) {
            store.onCleared()
            runBlocking {
                withContext(NonCancellable) {
                    parentScope.coroutineContext[Job]?.cancelAndJoin()
                }
            }
            runCatching { db.close() }
            Dispatchers.resetMain()
            mainExecutor.shutdownNow()
            tempDir.deleteRecursively()
            Locale.setDefault(originalLocale)
        }
    }

    @Test
    fun escapeAfterPromotionHidesControlsThenRestoresFourWayLineup() = runComposeUiTest {
        createStoreFixture(channelCount = 4).use { fixture ->
            val store = fixture.store
            val promotedIndex = 2
            runBlocking {
                withTimeout(5_000L) {
                    store.uiState.first { it.multiViewBudget.maxConcurrentTiles >= 4 }
                    store.selectSection(NavSection.MULTI_VIEW)
                    store.setMultiViewLayout("2x2")
                    store.assignMultiViewChannels(fixture.channels)
                    store.promoteMultiViewTileToFullscreen(promotedIndex)
                    store.uiState.first { it.singlePlayer.isSinglePlayerOpen && it.canReturnToMultiView }
                }
            }
            val pauseLabel = runBlocking { getString(Res.string.common_pause) }
            setContent {
                val state by store.uiState.collectAsStateMultiplatform()
                val bridge = remember { object : PlatformUiBridge {} }
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalDialbirdPlatformUi provides bridge,
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        ProvidePlatformBackHost {
                            Box(Modifier.size(1280.dp, 720.dp).dialbirdPlatformBackDispatch()) {
                                if (state.singlePlayer.isSinglePlayerOpen) {
                                    PlayerScreen(viewModel = store, state = state)
                                }
                            }
                        }
                    }
                }
            }

            waitForIdle()
            mainClock.advanceTimeBy(100L)
            onNodeWithText(pauseLabel).assertIsDisplayed().performKeyInput { pressKey(Key.Escape) }
            mainClock.advanceTimeBy(120L)
            waitForIdle()
            assertTrue(store.uiState.value.singlePlayer.isSinglePlayerOpen)
            assertTrue(onAllNodesWithText(pauseLabel).fetchSemanticsNodes().isEmpty())

            onAllNodes(isRoot())[0].performKeyInput { pressKey(Key.Escape) }
            waitForIdle()
            val restored = store.uiState.value
            assertFalse(restored.singlePlayer.isSinglePlayerOpen)
            assertFalse(restored.canReturnToMultiView)
            assertEquals(NavSection.MULTI_VIEW, restored.activeSection)
            assertEquals("2x2", restored.multiView.layout)
            assertEquals(fixture.channels.map { it.channelId }, restored.multiView.tileChannels.map { it.channelId })
            assertEquals(promotedIndex, restored.multiView.focusedTileIndex)
            assertEquals(promotedIndex, restored.multiView.audioPlayingTileIndex)
        }
    }

    private fun openTestVodSession(fixture: PlayerStoreFixture) {
        fixture.store.setEnabledAppModules(
            EnabledAppModules(iptvLive = true, dvrRecordings = true, iptvVod = true),
        )
        fixture.store.openIptvVodPlayback(
            VodCatalogItem(
                id = "vod-1",
                sourceId = "src-1",
                kind = VodKind.MOVIE,
                title = "Example Sci-Fi Movie",
                categoryId = "cat-1",
                categoryName = "Movies",
                streamRef = "https://example.invalid/vod/movie.mp4",
            ),
        )
        runBlocking {
            withTimeout(5_000L) {
                fixture.store.uiState.first { it.singlePlayer.isSinglePlayerOpen && !it.singlePlayer.isLiveStream }
                fixture.engine.slots.first { it[0]?.isSeekable == true }
            }
        }
    }

    /**
     * P0-02: TV "Skip Intro / Skip Credits" pill must be directly activatable via OK/Center
     * when OSD is hidden, without PlayerScreen's ancestor preview key handler intercepting OK.
     */
    @Test
    fun p0_02_tvSkipIntroClickableViaOkCenterWhenOsdHidden() = runComposeUiTest {
        createStoreFixture().use { fixture ->
            openTestVodSession(fixture)
            fixture.engine.currentPosMs = 5_000L
            val skipIntroLabel = runBlocking { getString(Res.string.player_skip_intro) }
            val pauseLabel = runBlocking { getString(Res.string.common_pause) }
            val introSegment = JellyfinMediaSegment(
                id = "seg-intro-1",
                type = MediaSegmentType.INTRO,
                startMs = 0L,
                endMs = 30_000L,
            )

            setContent {
                val st by fixture.store.uiState.collectAsStateMultiplatform()
                val tvVodState = st.copy(
                    isTvDevice = true,
                    singlePlayer = st.singlePlayer.copy(
                        isPlexPlayback = true,
                        activeMediaSegments = listOf(introSegment),
                    ),
                )
                val bridge = remember { object : PlatformUiBridge {} }
                CompositionLocalProvider(
                    LocalIsTvDevice provides true,
                    LocalDialbirdPlatformUi provides bridge,
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        ProvidePlatformBackHost {
                            Box(Modifier.size(1280.dp, 720.dp).dialbirdPlatformBackDispatch()) {
                                PlayerScreen(viewModel = fixture.store, state = tvVodState)
                            }
                        }
                    }
                }
            }

            waitForIdle()
            mainClock.advanceTimeBy(100L)
            waitForIdle()
            // Hide the initial OSD with Escape so Skip Intro takes TV focus while !showOsd.
            onNodeWithText(pauseLabel).assertIsDisplayed().performKeyInput {
                pressKey(Key.Escape)
            }
            mainClock.advanceTimeBy(120L)
            waitForIdle()

            assertTrue(
                "OSD should be hidden before activating Skip Intro",
                onAllNodesWithText(pauseLabel).fetchSemanticsNodes().isEmpty(),
            )
            onNodeWithText(skipIntroLabel).assertIsDisplayed().assertIsFocused()

            // Press TV OK/Center directly on the focused Skip Intro pill.
            onNodeWithText(skipIntroLabel).performKeyInput {
                pressKey(Key.DirectionCenter)
            }
            waitForIdle()

            assertTrue(
                "Expected OK/Center to invoke skip seek to 30_000L, actual seeks=${fixture.engine.seekTargets}",
                fixture.engine.seekTargets.contains(30_000L),
            )
            assertTrue(
                "OK/Center on focused Skip Intro must not be hijacked to reopen OSD",
                onAllNodesWithText(pauseLabel).fetchSemanticsNodes().isEmpty(),
            )
        }
    }

    /**
     * P1-7a: On VOD (!isLiveStream), D-pad Up/Down when OSD is hidden must open the OSD interactively
     * (osdOpenedByZap = false) instead of zapping channels or stranding localOsdInteractive = false.
     */
    @Test
    fun p1_7_vodDpadUpDownOpensInteractiveOsdWithoutStrandingZapFlag() = runComposeUiTest {
        createStoreFixture().use { fixture ->
            openTestVodSession(fixture)
            val pauseLabel = runBlocking { getString(Res.string.common_pause) }
            val openCountBefore = fixture.engine.openCount.get()

            setContent {
                val st by fixture.store.uiState.collectAsStateMultiplatform()
                val tvVodState = st.copy(isTvDevice = true)
                val bridge = remember { object : PlatformUiBridge {} }
                CompositionLocalProvider(
                    LocalIsTvDevice provides true,
                    LocalDialbirdPlatformUi provides bridge,
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        ProvidePlatformBackHost {
                            Box(Modifier.size(1280.dp, 720.dp).dialbirdPlatformBackDispatch()) {
                                PlayerScreen(viewModel = fixture.store, state = tvVodState)
                            }
                        }
                    }
                }
            }

            waitForIdle()
            mainClock.advanceTimeBy(100L)
            waitForIdle()
            // Hide OSD first.
            onNodeWithText(pauseLabel).assertIsDisplayed().performKeyInput {
                pressKey(Key.Escape)
            }
            mainClock.advanceTimeBy(100L)
            waitForIdle()
            assertTrue(onAllNodesWithText(pauseLabel).fetchSemanticsNodes().isEmpty())

            // Press D-pad Up on hidden VOD player.
            onNode(isFocused()).performKeyInput {
                pressKey(Key.DirectionUp)
            }
            mainClock.advanceTimeBy(100L)
            waitForIdle()

            // OSD must open interactively with Pause focused (not stranded with osdOpenedByZap = true).
            onNodeWithText(pauseLabel).assertIsDisplayed().assertIsFocused()
            assertFalse("VOD session must remain non-live", fixture.store.uiState.value.singlePlayer.isLiveStream)
            assertEquals("VOD D-pad Up must not trigger live channel open", openCountBefore, fixture.engine.openCount.get())

            // Confirm Enter works immediately on the focused Pause button instead of being swallowed.
            onNodeWithText(pauseLabel).performKeyInput {
                pressKey(Key.Enter)
            }
            waitForIdle()
            assertTrue("Pause should trigger immediately when OSD is interactive", fixture.engine.pauseCount.get() >= 1)
        }
    }

    /**
     * P1-7b: OSD must NOT auto-hide while playback is paused.
     */
    @Test
    fun p1_7_pausedOsdRemainsVisiblePastAutoHideTimeout() = runComposeUiTest {
        createStoreFixture().use { fixture ->
            openTestVodSession(fixture)
            fixture.store.togglePauseSinglePlayer()
            runBlocking {
                withTimeout(5_000L) {
                    fixture.store.uiState.first { it.singlePlayer.isPaused }
                }
            }
            val playLabel = runBlocking { getString(Res.string.common_play) }
            val pauseLabel = runBlocking { getString(Res.string.common_pause) }

            setContent {
                val st by fixture.store.uiState.collectAsStateMultiplatform()
                val bridge = remember { object : PlatformUiBridge {} }
                CompositionLocalProvider(
                    LocalIsTvDevice provides true,
                    LocalDialbirdPlatformUi provides bridge,
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        ProvidePlatformBackHost {
                            Box(Modifier.size(1280.dp, 720.dp).dialbirdPlatformBackDispatch()) {
                                PlayerScreen(viewModel = fixture.store, state = st.copy(isTvDevice = true))
                            }
                        }
                    }
                }
            }

            waitForIdle()
            onNodeWithText(playLabel).assertIsDisplayed()

            // Advance well past the 5,500ms OSD auto-hide timeout while paused.
            mainClock.advanceTimeBy(7_500L)
            waitForIdle()
            onNodeWithText(playLabel).assertIsDisplayed()

            // Resuming playback switches Play -> Pause and re-enables auto-hide after 5,500ms.
            fixture.store.togglePauseSinglePlayer()
            runBlocking {
                withTimeout(5_000L) {
                    fixture.store.uiState.first { !it.singlePlayer.isPaused }
                }
            }
            waitForIdle()
            onNodeWithText(pauseLabel).assertIsDisplayed()
            mainClock.advanceTimeBy(7_500L)
            waitForIdle()
            assertTrue(
                "OSD should auto-hide once playback resumes",
                onAllNodesWithText(pauseLabel).fetchSemanticsNodes().isEmpty() &&
                    onAllNodesWithText(playLabel).fetchSemanticsNodes().isEmpty(),
            )
        }
    }

    /**
     * P1-7c: Holding OK to open a modal/overlay must consume the orphan KeyUp release and never
     * clear consumeNextConfirmUp on modal open (so releasing OK does not fire inside the modal).
     */
    @Test
    fun p1_7_okLongPressKeyUpDoesNotLeakIntoOpenedModal() = runComposeUiTest {
        createStoreFixture().use { fixture ->
            fixture.store.setRemoteKeyBindings(
                RemoteKeyBindings(okLongPress = RemoteKeyAction.MINI_GUIDE),
            )
            fixture.store.openChannelInSinglePlayer(fixture.channels.first())
            runBlocking {
                withTimeout(5_000L) {
                    fixture.store.uiState.first { it.singlePlayer.isSinglePlayerOpen && it.singlePlayer.isLiveStream }
                }
            }
            val pauseLabel = runBlocking { getString(Res.string.common_pause) }
            val miniGuideTitle = runBlocking { getString(Res.string.player_mini_guide) }

            setContent {
                val st by fixture.store.uiState.collectAsStateMultiplatform()
                val bridge = remember { object : PlatformUiBridge {} }
                CompositionLocalProvider(
                    LocalIsTvDevice provides true,
                    LocalDialbirdPlatformUi provides bridge,
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        ProvidePlatformBackHost {
                            Box(Modifier.size(1280.dp, 720.dp).dialbirdPlatformBackDispatch()) {
                                PlayerScreen(viewModel = fixture.store, state = st.copy(isTvDevice = true))
                            }
                        }
                    }
                }
            }

            waitForIdle()
            mainClock.advanceTimeBy(100L)
            waitForIdle()
            // Hide OSD via Escape so surface holds focus.
            onNodeWithText(pauseLabel).assertIsDisplayed().performKeyInput {
                pressKey(Key.Escape)
            }
            mainClock.advanceTimeBy(100L)
            waitForIdle()

            // Press and HOLD OK/Center past 550ms long-press threshold without releasing yet.
            onAllNodes(isRoot())[0].performKeyInput {
                keyDown(Key.DirectionCenter)
            }
            mainClock.advanceTimeBy(650L)
            waitForIdle()

            onNodeWithText(miniGuideTitle).assertIsDisplayed()
            val openCountWhenModalOpened = fixture.engine.openCount.get()

            // Now release OK/Center while Mini Guide is open and focused: KeyUp must be swallowed.
            onAllNodes(isRoot())[0].performKeyInput {
                keyUp(Key.DirectionCenter)
            }
            mainClock.advanceTimeBy(100L)
            waitForIdle()

            onNodeWithText(miniGuideTitle).assertIsDisplayed()
            assertEquals(
                "Orphan OK KeyUp must not activate a focused item inside the newly opened Mini Guide",
                openCountWhenModalOpened,
                fixture.engine.openCount.get(),
            )
        }
    }

    /**
     * P1-7c (Dialog modal variant): Opening a Dialog modal (Sleep Timer) via OK long-press must NOT
     * prematurely clear consumeNextConfirmUp when hasDialogModalOpen flips true.
     */
    @Test
    fun p1_7_okLongPressDialogModalDoesNotLeakOrphanKeyUp() = runComposeUiTest {
        // Direct state-machine verification: consumeNextConfirmUp stays true on modal open and
        // clears only on modal dismiss.
        val flags = PlayerInteractionFlags().apply {
            consumeNextConfirmUp = true
            okPressArmed = false
            okLongPressFired = true
        }
        reconcileModalInteractionFlags(flags, hasModalOpen = true, shouldCancelLongPress = true)
        assertTrue("consumeNextConfirmUp must remain true when modal opens", flags.consumeNextConfirmUp)
        reconcileModalInteractionFlags(flags, hasModalOpen = true, shouldCancelLongPress = true)
        assertTrue("consumeNextConfirmUp must remain true while modal stays open", flags.consumeNextConfirmUp)
        reconcileModalInteractionFlags(flags, hasModalOpen = false, shouldCancelLongPress = false)
        assertFalse("consumeNextConfirmUp must clear when modal dismisses", flags.consumeNextConfirmUp)

        createStoreFixture().use { fixture ->
            fixture.store.setRemoteKeyBindings(
                RemoteKeyBindings(okLongPress = RemoteKeyAction.SLEEP_TIMER),
            )
            fixture.store.openChannelInSinglePlayer(fixture.channels.first())
            runBlocking {
                withTimeout(5_000L) {
                    fixture.store.uiState.first { it.singlePlayer.isSinglePlayerOpen }
                }
            }
            val pauseLabel = runBlocking { getString(Res.string.common_pause) }
            val sleepTimerTitle = runBlocking { getString(Res.string.player_sleep_timer) }

            setContent {
                val st by fixture.store.uiState.collectAsStateMultiplatform()
                val bridge = remember { object : PlatformUiBridge {} }
                CompositionLocalProvider(
                    LocalIsTvDevice provides true,
                    LocalDialbirdPlatformUi provides bridge,
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        ProvidePlatformBackHost {
                            Box(Modifier.size(1280.dp, 720.dp).dialbirdPlatformBackDispatch()) {
                                PlayerScreen(viewModel = fixture.store, state = st.copy(isTvDevice = true))
                            }
                        }
                    }
                }
            }

            waitForIdle()
            mainClock.advanceTimeBy(100L)
            waitForIdle()
            onNodeWithText(pauseLabel).assertIsDisplayed().performKeyInput {
                pressKey(Key.Escape)
            }
            mainClock.advanceTimeBy(100L)
            waitForIdle()

            onAllNodes(isRoot())[0].performKeyInput {
                keyDown(Key.DirectionCenter)
            }
            mainClock.advanceTimeBy(650L)
            waitForIdle()
            onNodeWithText(sleepTimerTitle).assertIsDisplayed()

            onAllNodes(isRoot())[0].performKeyInput {
                keyUp(Key.DirectionCenter)
            }
            mainClock.advanceTimeBy(100L)
            waitForIdle()

            // Sleep Timer dialog must remain open (the orphan KeyUp must not click "Off" and dismiss it).
            onNodeWithText(sleepTimerTitle).assertIsDisplayed()
        }
    }

    /**
     * P1-8: Positive subtitle delay must suspend delivery while paused (shifting due timestamps by
     * pause duration), preserve currently displayed cues while paused when delayMs is adjusted, and
     * flush queued cues immediately on seek discontinuity.
     */
    @Test
    fun p1_8_positiveSubtitleDelaySuspendsOnPausePreservesPausedCueAndFlushesOnSeek() = runComposeUiTest {
        val cuesFlow = MutableStateFlow<List<TextCue>>(emptyList())
        var fakeClockMs = 1_000L
        var isPaused by mutableStateOf(false)
        var seekGeneration by mutableIntStateOf(0)
        var captionStyle by mutableStateOf(CaptionStylePrefs(offsetMs = 2_000L))
        var latestRenderedCues: List<TextCue> = emptyList()

        fun advanceBoth(ms: Long) {
            fakeClockMs += ms
            mainClock.advanceTimeBy(ms)
            waitForIdle()
        }

        setContent {
            val subtitleOverlay: @Composable (List<TextCue>, CaptionStylePrefs, Boolean, Modifier) -> Unit = remember {
                { cues, _, _, _ -> latestRenderedCues = cues }
            }
            CompositionLocalProvider(
                LocalPlatformSubtitleOverlay provides subtitleOverlay,
            ) {
                LiveSubtitleOverlayContent(
                    cuesFlow = cuesFlow,
                    captionStyle = captionStyle,
                    isHdr = false,
                    isPaused = isPaused,
                    seekGeneration = seekGeneration,
                    resetKey = "session-1",
                    clockMs = { fakeClockMs },
                )
            }
        }

        waitForIdle()
        // 1. Enqueue cue at t=1000 with +2000ms delay -> due at t=3000.
        cuesFlow.value = listOf(TextCue(text = "Line One"))
        waitForIdle()
        assertTrue("Cue must wait for +2000ms delay", latestRenderedCues.isEmpty())

        // Advance 1000ms (t=2000, 1000ms remaining) and pause playback.
        advanceBoth(1_000L)
        assertTrue(latestRenderedCues.isEmpty())

        isPaused = true
        waitForIdle()

        // Spend 5000ms paused (t=7000): delayed cue MUST NOT drain while paused.
        advanceBoth(5_000L)
        assertTrue("Queued cue must remain suspended during pause", latestRenderedCues.isEmpty())

        // Resume at t=7000 -> remaining 1000ms shifts due time to t=8000.
        isPaused = false
        waitForIdle()
        advanceBoth(500L) // t=7500
        assertTrue("Cue should still wait remaining 500ms after resume", latestRenderedCues.isEmpty())

        advanceBoth(600L) // t=8100
        assertEquals(listOf("Line One"), latestRenderedCues.map { it.text })

        // Queue the clear before pausing. The flow will stay silent through resume.
        cuesFlow.value = emptyList()
        waitForIdle()
        // 2. While paused with a cue displayed, adjusting delayMs must preserve the displayed cue.
        isPaused = true
        waitForIdle()
        captionStyle = CaptionStylePrefs(offsetMs = 3_000L)
        waitForIdle()
        assertEquals(
            "Adjusting positive delayMs while paused must preserve displayed cues",
            listOf("Line One"),
            latestRenderedCues.map { it.text },
        )
        captionStyle = CaptionStylePrefs(offsetMs = 0L)
        waitForIdle()
        assertEquals(
            "Resetting delayMs to 0 while paused must still preserve displayed cues",
            listOf("Line One"),
            latestRenderedCues.map { it.text },
        )

        isPaused = false
        waitForIdle()
        assertTrue("Resume must apply the queued clear without a new emission", latestRenderedCues.isEmpty())

        // 3. Seek discontinuity must flush queued cues immediately and prevent stale flashes.
        captionStyle = CaptionStylePrefs(offsetMs = 2_000L)
        waitForIdle()

        cuesFlow.value = listOf(TextCue(text = "Stale Pre-Seek Cue"))
        waitForIdle()
        advanceBoth(500L)

        // User seeks -> seekGeneration increments.
        seekGeneration++
        waitForIdle()
        assertTrue("Seek must immediately clear displayed cues", latestRenderedCues.isEmpty())

        // Advance past the original 2000ms delay -> stale cue must NEVER appear.
        advanceBoth(3_000L)
        assertTrue("Flushed pre-seek cue must never render after seek", latestRenderedCues.isEmpty())

        // New post-seek cue arrives and renders normally after delayMs.
        cuesFlow.value = listOf(TextCue(text = "Fresh Post-Seek Cue"))
        waitForIdle()
        advanceBoth(2_100L)
        assertEquals(listOf("Fresh Post-Seek Cue"), latestRenderedCues.map { it.text })
    }

    @Test
    fun p1_8_subtitleSeekDiscontinuityDetectorHandlesSpeedPauseAndJumps() {
        // Normal 1x playback over 500ms
        assertFalse(isSubtitleSeekDiscontinuity(10_000L, 10_500L, 500L, 1.0f, isPaused = false))
        // Normal 2x playback over 500ms (1000ms advance)
        assertFalse(isSubtitleSeekDiscontinuity(10_000L, 11_000L, 500L, 2.0f, isPaused = false))
        // Forward seek > 2500ms
        assertTrue(isSubtitleSeekDiscontinuity(10_000L, 15_000L, 500L, 1.0f, isPaused = false))
        // Backward seek > 2500ms
        assertTrue(isSubtitleSeekDiscontinuity(20_000L, 15_000L, 500L, 1.0f, isPaused = false))
        // Seek while paused > 2500ms
        assertTrue(isSubtitleSeekDiscontinuity(20_000L, 24_000L, 500L, 1.0f, isPaused = true))
        // Stationary while paused
        assertFalse(isSubtitleSeekDiscontinuity(20_000L, 20_000L, 500L, 1.0f, isPaused = true))
    }

    /**
     * P1-10: When state.isMutationRestricted is true, Record / Stop Recording buttons are hidden
     * and the hardware Record shortcut is blocked.
     */
    @Test
    fun p1_10_mutationRestrictedHidesRecordActionsAndBlocksShortcut() = runComposeUiTest {
        val stopped = mutableListOf<String>()
        createStoreFixture(onStopRecording = { stopped.add(it) }).use { fixture ->
            fixture.store.openChannelInSinglePlayer(fixture.channels.first())
            runBlocking {
                withTimeout(5_000L) {
                    fixture.store.uiState.first { it.singlePlayer.isSinglePlayerOpen }
                }
            }
            val recordLabel = runBlocking { getString(Res.string.player_record) }
            val pauseLabel = runBlocking { getString(Res.string.common_pause) }
            var restricted by mutableStateOf(true)
            val dialogTitle = runBlocking { getString(Res.string.recordings_dialog_record_live) }
            val recordNow = runBlocking { getString(Res.string.recordings_record_now) }
            val channel = fixture.channels.first()
            val now = System.currentTimeMillis()
            val active = Recording(
                id = "test-active", channelId = channel.channelId, sourceId = channel.sourceId,
                channelTitle = channel.title, groupKey = channel.bucket, feedKey = channel.channelId,
                title = "Live", startMs = now - 30_000, endMs = now + 120_000, status = Recording.ACTIVE,
            )
            var recordings by mutableStateOf(emptyList<Recording>())

            setContent {
                val st by fixture.store.uiState.collectAsStateMultiplatform()
                val testState = st.copy(
                    isTvDevice = true,
                    enabledModules = EnabledAppModules(iptvLive = true, dvrRecordings = true),
                    parent = ParentRules(enabled = restricted, unlocked = false),
                    recordings = recordings,
                )
                val bridge = remember { object : PlatformUiBridge {} }
                CompositionLocalProvider(
                    LocalIsTvDevice provides true,
                    LocalDialbirdPlatformUi provides bridge,
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        ProvidePlatformBackHost {
                            Box(Modifier.size(1280.dp, 720.dp).dialbirdPlatformBackDispatch()) {
                                PlayerScreen(viewModel = fixture.store, state = testState)
                            }
                        }
                    }
                }
            }

            waitForIdle()
            onNodeWithText(pauseLabel).assertIsDisplayed()
            assertTrue(
                "Record pill must be hidden when isMutationRestricted is true",
                onAllNodesWithText(recordLabel).fetchSemanticsNodes().isEmpty(),
            )

            // Pressing hardware Red (default Record binding) must NOT open RecordDialog.
            onNodeWithText(pauseLabel).performKeyInput {
                pressKey(Key.ProgramRed)
            }
            waitForIdle()
            assertTrue(onAllNodesWithText(dialogTitle).fetchSemanticsNodes().isEmpty())
            assertTrue(onAllNodesWithText(recordNow).fetchSemanticsNodes().isEmpty())

            recordings = listOf(active)
            waitForIdle()
            onNodeWithText(pauseLabel).performKeyInput { pressKey(Key.ProgramRed) }
            waitForIdle()
            assertTrue(stopped.isEmpty())
            restricted = false
            waitForIdle()
            onNodeWithText(pauseLabel).performKeyInput { pressKey(Key.ProgramRed) }
            waitForIdle()
            assertEquals(listOf(active.id), stopped)

            recordings = emptyList()
            waitForIdle()
            onNodeWithText(recordLabel).assertIsDisplayed()
            onNodeWithText(pauseLabel).performKeyInput { pressKey(Key.ProgramRed) }
            waitForIdle()
            onNodeWithText(dialogTitle).assertIsDisplayed()
            onNodeWithText(recordNow).assertIsDisplayed()
        }
    }

    /**
     * P1-14: Folding/unfolding into Tabletop Mode must reparent the existing PlatformVideoSurface
     * via movableContentOf without disposing or recreating it.
     */
    @Test
    fun p1_14_tabletopTransitionPreservesPlatformVideoSurfaceInstance() = runComposeUiTest {
        val slotsFlow = MutableStateFlow(
            mapOf(
                0 to PlayerSlotState(
                    slotId = 0,
                    channelId = "ch-1",
                    status = SlotPlaybackStatus.READY,
                    firstFrameRendered = true,
                ),
            ),
        )
        var foldingState by mutableStateOf<PlatformFoldingState?>(null)
        val tabletopChanges = mutableListOf<Boolean>()
        val surfaceMounts = AtomicInteger(0)
        val surfaceDisposes = AtomicInteger(0)
        val observedInstanceIds = mutableListOf<Int>()
        val nextId = AtomicInteger(1)

        setContent {
            CompositionLocalProvider(
                LocalPlatformVideoSurface provides { _, _, _, _, _, _ ->
                    val instanceId = remember { nextId.getAndIncrement() }
                    observedInstanceIds += instanceId
                    DisposableEffect(Unit) {
                        surfaceMounts.incrementAndGet()
                        onDispose { surfaceDisposes.incrementAndGet() }
                    }
                    Box(Modifier.size(100.dp))
                },
            ) {
                Box(Modifier.size(width = 600.dp, height = 800.dp)) {
                    PlaybackFrame(
                        state = MainUiState(
                            isTvDevice = false,
                            singlePlayer = ActivePlaybackState(
                                isSinglePlayerOpen = true,
                                activeChannelId = "ch-1",
                            ),
                        ),
                        slotsFlow = slotsFlow,
                        onVideoBoundsChange = {},
                        showScrims = false,
                        onTabletopChanged = { tabletopChanges += it },
                        foldingStateOverride = foldingState,
                        useFoldingOverride = true,
                        content = {},
                    )
                }
            }
        }

        waitForIdle()
        assertEquals(1, surfaceMounts.get())
        assertEquals(0, surfaceDisposes.get())
        assertEquals(false, tabletopChanges.lastOrNull())

        // Enter Tabletop Mode (horizontal half-open hinge dividing 800px window).
        foldingState = PlatformFoldingState(
            isSeparating = true,
            isHalfOpenedHorizontal = true,
            boundsTop = 360,
            boundsBottom = 380,
        )
        waitForIdle()
        assertEquals(true, tabletopChanges.lastOrNull())
        assertEquals("Entering Tabletop Mode must NOT recreate video surface", 1, surfaceMounts.get())
        assertEquals("Entering Tabletop Mode must NOT dispose video surface", 0, surfaceDisposes.get())

        // Exit Tabletop Mode back to flat fullscreen.
        foldingState = null
        waitForIdle()
        assertEquals(false, tabletopChanges.lastOrNull())
        assertEquals("Exiting Tabletop Mode must NOT recreate video surface", 1, surfaceMounts.get())
        assertEquals("Exiting Tabletop Mode must NOT dispose video surface", 0, surfaceDisposes.get())
        assertEquals(setOf(1), observedInstanceIds.toSet())
    }

    /**
     * P2-4: Resetting a per-channel audio-sync override to 0ms must keep the UI in Channel scope
     * (showing 0ms, not snapping to a non-zero global offset) so subsequent adjustments update the
     * channel override instead of silently mutating the global offset.
     */
    @Test
    fun p2_4_audioSyncResetToZeroStaysInChannelScopeAndDoesNotMutateGlobal() = runComposeUiTest {
        val resetLabel = runBlocking { getString(Res.string.common_reset) }
        val plus50Label = runBlocking { getString(Res.string.common_ms_plus_short, 50) }
        val channelLabel = runBlocking { getString(Res.string.guide_column_channel) }
        val globalLabel = runBlocking { getString(Res.string.common_global) }

        var channelOffset by mutableIntStateOf(-50)
        var globalOffset by mutableIntStateOf(100)
        var scope by mutableStateOf(
            resolveInitialAudioSyncScope(canUseChannelScope = true, channelOffsetMs = channelOffset),
        )
        val channelWrites = mutableListOf<Pair<String, Int>>()
        val globalWrites = mutableListOf<Int>()

        assertEquals(PlayerAudioSyncScope.CHANNEL, scope)

        setContent {
            val syncState = resolveAudioSyncUiState(
                activeChannelId = "ch-1",
                isLiveStream = true,
                hasActiveChannel = true,
                isMutationRestricted = false,
                channelPrefOffsetMs = channelOffset,
                globalOffsetMs = globalOffset,
                selectedScope = scope,
            )
            DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                ProvidePlatformBackHost {
                    TrackSelectionDialog(
                        findSubtitles = {},
                        mode = TrackPickerMode.AUDIO,
                        tracks = emptyList(),
                        audioSyncState = syncState,
                        onSelectAudioSyncScope = { scope = it },
                        captionOffsetMs = 0L,
                        onAdjustAudioSync = { next ->
                            applyAudioSyncAdjustment(
                                syncState = syncState,
                                activeChannelId = "ch-1",
                                nextOffsetMs = next,
                                onSetChannelOffset = { id, off ->
                                    channelWrites += id to off
                                    channelOffset = off
                                },
                                onSetGlobalOffset = { off ->
                                    globalWrites += off
                                    globalOffset = off
                                },
                            )
                        },
                        onAdjustCaptionOffset = {},
                        onOpenEdgeSyncBar = {},
                        onSelect = {},
                        onDismiss = {},
                    )
                }
            }
        }

        waitForIdle()
        onNodeWithText(channelLabel).assertIsDisplayed()
        onNodeWithText(globalLabel).assertIsDisplayed()

        // 1. Reset channel override from -50ms to 0ms.
        onNodeWithText(resetLabel).performClick()
        waitForIdle()
        assertEquals(listOf("ch-1" to 0), channelWrites)
        assertTrue("Resetting channel override must not touch Global offset", globalWrites.isEmpty())
        assertEquals(PlayerAudioSyncScope.CHANNEL, scope)
        assertEquals(100, globalOffset)

        // 2. Subsequent +50ms click MUST step from 0ms -> +50ms on Channel (NOT 100 -> 150 on Global!).
        onNodeWithText(plus50Label).performClick()
        waitForIdle()
        assertEquals(listOf("ch-1" to 0, "ch-1" to 50), channelWrites)
        assertTrue("Subsequent click in Channel scope must never mutate Global", globalWrites.isEmpty())
        assertEquals(100, globalOffset)

        // 3. Explicitly switching to Global scope edits Global offset cleanly (100 -> 150).
        onNodeWithText(globalLabel).performClick()
        waitForIdle()
        assertEquals(PlayerAudioSyncScope.GLOBAL, scope)

        onNodeWithText(plus50Label).performClick()
        waitForIdle()
        assertEquals(listOf(150), globalWrites)
        assertEquals(150, globalOffset)
    }

    /**
     * P2-2: Trickplay sprite sheets are capped to bounded decode dimensions (<= 1920x1080) and
     * session-only Plex frames keep disk cache disabled while enabling profile-scoped memory cache.
     */
    @Test
    fun p2_2_trickplayDecodeBoundsAndPlexMemoryCachePolicy() = runComposeUiTest {
        val hugeJellyfinSheet = JellyfinTrickplayTileSpec(
            imageUrl = "https://jf.example.invalid/Videos/1/Trickplay/320/0.jpg",
            authHeaderValue = "",
            allowPrivateLan = true,
            tileIndex = 0,
            row = 2,
            column = 3,
            tileWidthPx = 640,
            tileHeightPx = 360,
            gridColumns = 10,
            gridRows = 10,
            sessionOnly = false,
        )
        val (jfW, jfH) = computeTrickplayDecodeBoundsPx(
            tileSpec = hugeJellyfinSheet,
            renderedTileWidthPx = 480,
            renderedTileHeightPx = 270,
        )
        assertTrue("Bounded width must be <= 1920, got $jfW", jfW in 1..TRICKPLAY_MAX_DECODE_WIDTH_PX)
        assertTrue("Bounded height must be <= 1080, got $jfH", jfH in 1..TRICKPLAY_MAX_DECODE_HEIGHT_PX)

        val plexFrame = JellyfinTrickplayTileSpec(
            imageUrl = "https://plex.example.invalid/library/parts/1/indexes/sd/1000?X-Plex-Token=secret-tok",
            authHeaderValue = "",
            allowPrivateLan = true,
            tileIndex = 0,
            row = 0,
            column = 0,
            tileWidthPx = 160,
            tileHeightPx = 90,
            gridColumns = 1,
            gridRows = 1,
            sessionOnly = true,
        )
        var reqProfileA: ImageRequest? = null
        var reqProfileB: ImageRequest? = null
        setContent {
            val ctx = LocalPlatformContext.current
            reqProfileA = buildTrickplayImageRequest(ctx, plexFrame, 160, 90, "profile-a|user-1|rev-1")
            reqProfileB = buildTrickplayImageRequest(ctx, plexFrame, 160, 90, "profile-b|user-2|rev-1")
        }
        waitForIdle()

        val reqA = requireNotNull(reqProfileA)
        val reqB = requireNotNull(reqProfileB)
        assertEquals(CachePolicy.DISABLED, reqA.diskCachePolicy)
        assertEquals(CachePolicy.ENABLED, reqA.memoryCachePolicy)
        assertNotNull(reqA.memoryCacheKey)
        assertNotEquals(reqA.memoryCacheKey, reqB.memoryCacheKey)
        assertFalse("Memory cache key must not leak raw token", reqA.memoryCacheKey!!.contains("secret-tok"))
        assertEquals(Size(160, 90), runBlocking { reqA.sizeResolver.size() })
    }

    /**
     * P2-1: Off-thread mini-guide and recents channel filtering helpers preserve ordering,
     * unhealthy exclusion (while keeping active channel), favorites, and group selection.
     */
    @Test
    fun p2_1_miniGuideAndRecentChannelFilteringHelpers() {
        val ch1 = ChannelEntity(channelId = "ch-1", sourceId = "s", streamRef = "u1", title = "News", bucket = "News")
        val ch2 = ChannelEntity(channelId = "ch-2", sourceId = "s", streamRef = "u2", title = "Sports", bucket = "Sports")
        val ch3 = ChannelEntity(channelId = "ch-3", sourceId = "s", streamRef = "u3", title = "Movies", bucket = "Movies")

        val base = computeMiniGuideBaseChannels(
            visibleChannels = listOf(ch1, ch2, ch3),
            unhealthyChannelIds = setOf("ch-1", "ch-2"),
            showUnhealthyFeeds = false,
            favoriteIds = setOf("ch-3"),
            activeChannelId = "ch-1",
        )
        assertEquals(listOf("ch-1", "ch-3"), base.allChannels.map { it.channelId })
        assertEquals(listOf("ch-3"), base.favorites.map { it.channelId })
        assertEquals("News", base.activeBucket)

        val favsOnly = computeMiniGuideGroupChannels(base, favoritesOnly = true, selectedGroup = null, activeChannelId = "ch-1")
        assertEquals(listOf("ch-3"), favsOnly.groupChannels.map { it.channelId })

        val recents = resolveRecentChannels(
            recentChannelIds = listOf("ch-3", "missing", "ch-1"),
            visibleChannels = listOf(ch1, ch2, ch3),
        )
        assertEquals(listOf("ch-3", "ch-1"), recents.map { it.channelId })
    }

    /**
     * H11: After OSD auto-hides and the progress poller sleeps, FF/RW media keys must refresh
     * slot(0) position/duration in title time on the first press rather than seeking from stale HUD state.
     */
    @Test
    fun h11_mediaFastForwardAndRewindAfterOsdAutoHideSeekFromLiveSlot0Position() = runComposeUiTest {
        createStoreFixture().use { fixture ->
            openTestVodSession(fixture)
            fixture.engine.currentPosMs = 10_000L
            fixture.engine.streamDurationMs = 300_000L
            val pauseLabel = runBlocking { getString(Res.string.common_pause) }

            setContent {
                val st by fixture.store.uiState.collectAsStateMultiplatform()
                val bridge = remember { object : PlatformUiBridge {} }
                CompositionLocalProvider(
                    LocalIsTvDevice provides true,
                    LocalDialbirdPlatformUi provides bridge,
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        ProvidePlatformBackHost {
                            Box(Modifier.size(1280.dp, 720.dp).dialbirdPlatformBackDispatch()) {
                                PlayerScreen(viewModel = fixture.store, state = st.copy(isTvDevice = true))
                            }
                        }
                    }
                }
            }

            waitForIdle()
            mainClock.advanceTimeBy(120L)
            waitForIdle()
            onNodeWithText(pauseLabel).assertIsDisplayed()

            // Let OSD auto-hide past 5,500ms so PlayerProgressPollerLeaf sleeps at ~10,000ms.
            mainClock.advanceTimeBy(7_500L)
            waitForIdle()
            mainClock.advanceTimeBy(120L)
            waitForIdle()
            assertTrue(
                "OSD must auto-hide before hidden-OSD media key test",
                onAllNodesWithText(pauseLabel).fetchSemanticsNodes().isEmpty(),
            )

            // Playback advances silently on slot 0 while OSD is hidden.
            fixture.engine.currentPosMs = 95_000L
            onNode(isFocused()).performKeyInput {
                pressKey(Key.MediaFastForward)
            }
            waitForIdle()
            assertEquals(
                "MediaFastForward must anchor from slot(0)=95_000ms (+15_000ms), not stale 10_000ms",
                listOf(110_000L),
                fixture.engine.seekTargets.toList(),
            )

            // Let OSD auto-hide again, advance slot 0 further, and verify MediaRewind anchors from 180_000ms.
            mainClock.advanceTimeBy(7_500L)
            waitForIdle()
            mainClock.advanceTimeBy(120L)
            waitForIdle()
            assertTrue(onAllNodesWithText(pauseLabel).fetchSemanticsNodes().isEmpty())
            fixture.engine.currentPosMs = 180_000L
            onNode(isFocused()).performKeyInput {
                pressKey(Key.MediaRewind)
            }
            waitForIdle()
            assertEquals(
                "MediaRewind must anchor from slot(0)=180_000ms (-15_000ms), not stale 110_000ms",
                listOf(110_000L, 165_000L),
                fixture.engine.seekTargets.toList(),
            )
        }
    }

    private val twoVariants = listOf(
        StreamVariantOption(variantId = "v-1", label = "Feed one", streamUrl = "https://example.invalid/v1.m3u8"),
        StreamVariantOption(variantId = "v-2", label = "Feed two", streamUrl = "https://example.invalid/v2.m3u8"),
    )
    private val twoChapters = listOf(
        JellyfinChapterInfo(index = 0, name = "Opening", startMs = 0L),
        JellyfinChapterInfo(index = 1, name = "Finale", startMs = 60_000L),
    )

    private fun openCatchupChannel(fixture: PlayerStoreFixture) {
        fixture.store.openChannelInSinglePlayer(fixture.channels.first())
        runBlocking {
            withTimeout(5_000L) {
                fixture.store.uiState.first { it.singlePlayer.isSinglePlayerOpen && it.singlePlayer.isLiveStream }
            }
        }
    }

    private fun updateSinglePlayer(fixture: PlayerStoreFixture, transform: (ActivePlaybackState) -> ActivePlaybackState) {
        fixture.store.uiStateAccess.update { it.copy(singlePlayer = transform(it.singlePlayer)) }
    }

    private fun ComposeUiTest.setTvPlayer(fixture: PlayerStoreFixture, parentRules: () -> ParentRules? = { null }) {
        setContent {
            val st by fixture.store.uiState.collectAsStateMultiplatform()
            val bridge = remember { object : PlatformUiBridge {} }
            CompositionLocalProvider(
                LocalIsTvDevice provides true,
                LocalDialbirdPlatformUi provides bridge,
            ) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    ProvidePlatformBackHost {
                        Box(Modifier.size(1280.dp, 720.dp).dialbirdPlatformBackDispatch()) {
                            PlayerScreen(
                                viewModel = fixture.store,
                                state = st.copy(isTvDevice = true, parent = parentRules() ?: st.parent),
                            )
                        }
                    }
                }
            }
        }
        settlePlayer()
    }

    private fun ComposeUiTest.settlePlayer() {
        waitForIdle()
        mainClock.advanceTimeBy(300L)
        waitForIdle()
    }

    private fun ComposeUiTest.osdPill(label: String): SemanticsNodeInteraction =
        onNode(hasText(label) and isFocusable() and !hasAnyAncestor(isDialog()))

    private fun ComposeUiTest.openFromOsdPill(label: String) {
        osdPill(label).requestFocus()
        waitForIdle()
        osdPill(label).performKeyInput { pressKey(Key.Enter) }
        settlePlayer()
        assertEquals("Expected a dialog from the $label pill", 1, onAllNodes(isDialog()).fetchSemanticsNodes().size)
    }

    private fun ComposeUiTest.closeDialog() {
        val closeLabel = runBlocking { getString(Res.string.common_close) }
        val close = onNode(hasText(closeLabel) and isFocusable() and hasAnyAncestor(isDialog()))
        close.requestFocus()
        waitForIdle()
        close.performKeyInput { pressKey(Key.Enter) }
        settlePlayer()
        assertTrue(onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty())
    }

    /** The dialog's data went away: the player must act as if the viewer had closed it. */
    private fun ComposeUiTest.assertDialogReleasedPlayer(pauseLabel: String) {
        settlePlayer()
        assertTrue(onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty())
        osdPill(pauseLabel).assertIsFocused()
        mainClock.advanceTimeBy(7_500L)
        settlePlayer()
        assertTrue(
            "Controls must auto-hide once the dialog is gone",
            onAllNodesWithText(pauseLabel).fetchSemanticsNodes().isEmpty(),
        )
    }

    @Test
    fun streamVariantsDialogReleasesPlayerWhenOnlyOneVariantRemains() = runComposeUiTest {
        createStoreFixture().use { fixture ->
            openTestVodSession(fixture)
            updateSinglePlayer(fixture) { it.copy(streamVariants = twoVariants) }
            val pauseLabel = runBlocking { getString(Res.string.common_pause) }
            setTvPlayer(fixture)
            openFromOsdPill(runBlocking { getString(Res.string.player_switch_stream_button) })

            updateSinglePlayer(fixture) { it.copy(streamVariants = twoVariants.take(1)) }
            assertDialogReleasedPlayer(pauseLabel)

            updateSinglePlayer(fixture) { it.copy(streamVariants = twoVariants) }
            settlePlayer()
            assertTrue("The dialog must not reopen by itself", onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty())
        }
    }

    @Test
    fun chaptersDialogReleasesPlayerWhenChaptersDisappear() = runComposeUiTest {
        createStoreFixture().use { fixture ->
            openTestVodSession(fixture)
            updateSinglePlayer(fixture) { it.copy(jellyfinChapters = twoChapters) }
            val pauseLabel = runBlocking { getString(Res.string.common_pause) }
            setTvPlayer(fixture)
            openFromOsdPill(runBlocking { getString(Res.string.player_chapters_button) })

            updateSinglePlayer(fixture) { it.copy(jellyfinChapters = emptyList()) }
            assertDialogReleasedPlayer(pauseLabel)
        }
    }

    @Test
    fun goBackDialogReleasesPlayerWhenReplaysBecomeLocked() = runComposeUiTest {
        createStoreFixture(hasCatchup = true).use { fixture ->
            openCatchupChannel(fixture)
            val pauseLabel = runBlocking { getString(Res.string.common_pause) }
            var rules by mutableStateOf<ParentRules?>(null)
            setTvPlayer(fixture) { rules }
            openFromOsdPill(runBlocking { getString(Res.string.player_go_back_to) })

            rules = ParentRules(enabled = true, unlocked = false, lockReplays = true)
            assertDialogReleasedPlayer(pauseLabel)
        }
    }

    @Test
    fun closingVodOsdDialogsReturnsTvFocusToTheirPill() = runComposeUiTest {
        createStoreFixture().use { fixture ->
            openTestVodSession(fixture)
            // A paused player keeps its controls on screen for the whole test.
            fixture.store.togglePauseSinglePlayer()
            runBlocking { withTimeout(5_000L) { fixture.store.uiState.first { it.singlePlayer.isPaused } } }
            updateSinglePlayer(fixture) {
                it.copy(
                    streamVariants = twoVariants,
                    jellyfinChapters = twoChapters,
                    adjacentEpisodes = listOf(
                        ActiveSeriesEpisodeOption(episodeId = "ep-1", title = "Pilot", isCurrent = true),
                        ActiveSeriesEpisodeOption(episodeId = "ep-2", title = "Second"),
                    ),
                )
            }
            setTvPlayer(fixture)
            for (resource in listOf(
                Res.string.player_episodes_adjacent_title,
                Res.string.player_switch_stream_button,
                Res.string.player_chapters_button,
            )) {
                val label = runBlocking { getString(resource) }
                openFromOsdPill(label)
                closeDialog()
                osdPill(label).assertIsFocused()
            }
        }
    }

    @Test
    fun closingGoBackDialogReturnsTvFocusToItsPill() = runComposeUiTest {
        createStoreFixture(hasCatchup = true).use { fixture ->
            openCatchupChannel(fixture)
            setTvPlayer(fixture)
            val label = runBlocking { getString(Res.string.player_go_back_to) }
            openFromOsdPill(label)
            closeDialog()
            osdPill(label).assertIsFocused()
        }
    }

    @Test
    fun desktopLiveKeysMatchTvDirectionAndBindFToFullscreen() = runComposeUiTest {
        createStoreFixture().use { fixture ->
            openCatchupChannel(fixture)
            val miniGuideTitle = runBlocking { getString(Res.string.player_mini_guide) }
            val recentTitle = runBlocking { getString(Res.string.player_recent_channels) }
            val noBackupToast = runBlocking { getString(Res.string.err_no_backup_feed) }
            var fullscreenToggles = 0
            setContent {
                val st by fixture.store.uiState.collectAsStateMultiplatform()
                val bridge = remember { object : PlatformUiBridge {} }
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalDialbirdPlatformUi provides bridge,
                    LocalToggleFullscreen provides { fullscreenToggles++ },
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        ProvidePlatformBackHost {
                            Box(Modifier.size(1280.dp, 720.dp).dialbirdPlatformBackDispatch()) {
                                PlayerScreen(
                                    viewModel = fixture.store,
                                    state = st.copy(isTvDevice = false),
                                )
                            }
                        }
                    }
                }
            }
            settlePlayer()
            mainClock.advanceTimeBy(7_500L)
            waitForIdle()
            mainClock.advanceTimeBy(120L)
            waitForIdle()

            onNode(isFocused()).performKeyInput { pressKey(Key.DirectionRight) }
            settlePlayer()
            onNodeWithText(miniGuideTitle).assertIsDisplayed()

            onNode(isFocused()).performKeyInput { pressKey(Key.Escape) }
            settlePlayer()
            assertTrue(onAllNodesWithText(miniGuideTitle).fetchSemanticsNodes().isEmpty())

            onNode(isFocused()).performKeyInput { pressKey(Key.DirectionLeft) }
            settlePlayer()
            onNodeWithText(recentTitle).assertIsDisplayed()

            onNode(isFocused()).performKeyInput { pressKey(Key.Escape) }
            settlePlayer()
            assertTrue(onAllNodesWithText(recentTitle).fetchSemanticsNodes().isEmpty())

            onNode(isFocused()).performKeyInput { pressKey(Key.F) }
            settlePlayer()
            assertEquals(1, fullscreenToggles)
            assertTrue(fixture.store.toastState.value?.message != noBackupToast)

            onNode(isFocused()).performKeyInput {
                withKeyDown(Key.ShiftLeft) { pressKey(Key.F) }
            }
            settlePlayer()
            assertEquals(1, fullscreenToggles)
            assertEquals(noBackupToast, fixture.store.toastState.value?.message)
        }
    }
}
