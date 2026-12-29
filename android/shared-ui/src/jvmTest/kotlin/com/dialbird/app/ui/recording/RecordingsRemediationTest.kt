package com.dialbird.app.ui.recording

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.ingest.DispatcharrRecordingStatus
import com.dialbird.app.data.ingest.DispatcharrServerRecording
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.TrackType
import com.dialbird.app.ui.SavedRecordingTracks
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.recording.AdBreakMarker
import com.dialbird.app.recording.AutoDvrRuleTypes
import com.dialbird.app.recording.CommercialSkipMarkers
import com.dialbird.app.recording.MultipartTimeline
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingRemoveResult
import com.dialbird.app.recording.RecordingTarget
import com.dialbird.app.recording.SmbTestResult
import com.dialbird.app.sports.EspnFetchSnapshot
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.LocalPlatformSavedVideoSurface
import com.dialbird.app.ui.LocalSavedRecordingPlayerFactory
import com.dialbird.app.ui.PlatformSavedRecordingPlayer
import com.dialbird.app.ui.PlatformUiBridge
import com.dialbird.app.ui.SavedRecordingPlaybackState
import com.dialbird.app.ui.SavedRecordingPlayerFactory
import com.dialbird.app.ui.resetJvmKeyRepeatState
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.CinemaGlassLightPalette
import com.dialbird.app.ui.theme.DialbirdPalette
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.rememberTvFocusRestoreScope
import com.dialbird.app.vm.core.DvrPlatform
import com.dialbird.app.vm.core.EspnFetcher
import com.dialbird.app.vm.core.StorePlatformHost
import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class, ExperimentalComposeUiApi::class)
class RecordingsRemediationTest {

    @After
    fun resetKeys() {
        resetJvmKeyRepeatState()
    }

    private class StubPlaybackEngine : PlaybackEngine {
        private val listeners = CopyOnWriteArrayList<PlaybackEngineListener>()
        private val _slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
        override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots.asStateFlow()

        override fun acquireSlot(slotId: Int): PlayerSlotHandle = object : PlayerSlotHandle {
            override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {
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

    private class FakeSavedRecordingPlayer(
        initialState: SavedRecordingPlaybackState = SavedRecordingPlaybackState(),
        private val autoPlayOnPrepare: Boolean = true,
    ) : PlatformSavedRecordingPlayer {
        private val _state = MutableStateFlow(initialState)
        override val state: StateFlow<SavedRecordingPlaybackState> = _state.asStateFlow()

        val initialUris = mutableListOf<String>()
        val appendedUris = mutableListOf<String>()
        val seekCalls = mutableListOf<Pair<Int, Long>>()
        var playCalls: Int = 0

        override fun setMediaItems(uriStrings: List<String>, startPartIndex: Int, startPositionMs: Long) {
            initialUris.clear()
            initialUris.addAll(uriStrings)
            val durations = if (_state.value.partDurationsMs.size == uriStrings.size) {
                _state.value.partDurationsMs
            } else {
                List(uriStrings.size.coerceAtLeast(1)) { 0L }
            }
            _state.update {
                it.copy(
                    currentPartIndex = startPartIndex.coerceAtLeast(0),
                    currentPositionMs = startPositionMs.coerceAtLeast(0L),
                    partDurationsMs = durations,
                )
            }
        }

        override fun appendMediaItems(uriStrings: List<String>) {
            if (uriStrings.isEmpty()) return
            appendedUris.addAll(uriStrings)
            _state.update { it.copy(partDurationsMs = it.partDurationsMs + List(uriStrings.size) { 0L }) }
        }

        override fun prepareAndPlay() {
            if (autoPlayOnPrepare) {
                _state.update { it.copy(isPlaying = true, playWhenReady = true, isBuffering = false) }
            }
        }

        override fun play() {
            playCalls++
            _state.update { it.copy(isPlaying = true, playWhenReady = true, isEnded = false) }
        }

        override fun pause() {
            _state.update { it.copy(isPlaying = false, playWhenReady = false) }
        }

        override fun setPlayWhenReady(playWhenReady: Boolean) {
            _state.update { it.copy(isPlaying = playWhenReady, playWhenReady = playWhenReady) }
        }

        override fun seekTo(partIndex: Int, positionMs: Long) {
            seekCalls.add(partIndex to positionMs)
            _state.update {
                it.copy(
                    currentPartIndex = partIndex.coerceAtLeast(0),
                    currentPositionMs = positionMs.coerceAtLeast(0L),
                    isEnded = false,
                )
            }
        }

        override fun setPlaybackSpeed(speed: Float) = Unit
        override fun release() = Unit

        fun updateState(transform: (SavedRecordingPlaybackState) -> SavedRecordingPlaybackState) {
            _state.update(transform)
        }
    }

    private class FakeDvrPlatform(
        var urisProvider: (Recording) -> List<String> = { emptyList() },
    ) : DvrPlatform {
        override fun putDvrPadding(pre: Int, post: Int) = Unit
        override fun putCommercialSkipMode(mode: CommercialSkipMode) = Unit
        override fun putCommercialJumpSec(sec: Int) = Unit
        override suspend fun scheduleRecording(item: Recording, prePaddingMinutes: Int, postPaddingMinutes: Int): Recording = item
        override fun stopRecordingService(recordingId: String) = Unit
        override suspend fun removeRecording(item: Recording, forceRemoveRowOnly: Boolean): RecordingRemoveResult =
            RecordingRemoveResult.Removed
        override fun clearSafTreeUri() = Unit
        override fun isSafTreeWritable(treeUri: String): Boolean = false
        override fun persistSafTreeUri(treeUri: String): Boolean = false
        override fun saveSafTreeUri(treeUri: String) = Unit
        override fun describeConfiguredTree(): String? = null
        override fun resolvePlaybackUris(item: Recording): List<String> = urisProvider(item)
        override fun isChasePlayReady(item: Recording): Boolean = true
        override fun testSmbConnection(config: SmbDvrConfig): SmbTestResult = SmbTestResult(ok = false)
    }

    private data class StoreHarness(
        val store: DialbirdStore,
        val db: DialbirdDatabase,
        val secrets: InMemorySecretStore,
        val dvrPlatform: FakeDvrPlatform,
        val cleanup: () -> Unit,
    )

    private fun createStoreHarness(
        isTv: Boolean = false,
        seedDb: suspend (DialbirdDatabase, InMemorySecretStore) -> Unit = { _, _ -> },
    ): StoreHarness {
        val originalLocale = Locale.getDefault()
        val mainExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "dialbird-rec-test-main") }
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        var mainSet = false
        var tempDir: File? = null
        var db: DialbirdDatabase? = null
        var parentScope: CoroutineScope? = null
        var store: DialbirdStore? = null
        fun cleanup() {
            runCatching { store?.onCleared() }
            runCatching {
                runBlocking {
                    withContext(NonCancellable) {
                        parentScope?.coroutineContext?.get(Job)?.cancelAndJoin()
                    }
                }
            }
            runCatching { db?.close() }
            if (mainSet) {
                runCatching { Dispatchers.resetMain() }
            }
            runCatching { mainExecutor.shutdownNow() }
            runCatching { tempDir?.deleteRecursively() }
            Locale.setDefault(originalLocale)
        }
        try {
            Locale.setDefault(Locale.ENGLISH)
            Dispatchers.setMain(mainDispatcher)
            mainSet = true
            val createdDir = Files.createTempDirectory("dialbird-rec-remed-").toFile().also { tempDir = it }
            val openedDb = DialbirdDatabase.buildJvmDatabase(createdDir.resolve("dialbird.db")).also { db = it }
            val activeScope = CoroutineScope(SupervisorJob() + mainDispatcher).also { parentScope = it }
            val secrets = InMemorySecretStore()
            val dvrPlatform = FakeDvrPlatform()
            runBlocking { seedDb(openedDb, secrets) }
            val prefs = InMemoryPreferencesStore().apply {
                edit(commit = true) { putBoolean("onboarding_completed", true) }
            }
            val noOpEspn = EspnFetcher { _, _, _, _, _ ->
                EspnFetchSnapshot(
                    scoreboardEventsByLeague = emptyMap(),
                    teamSchedules = emptyMap(),
                    allEvents = emptyList(),
                    scoresStale = false,
                    lastSuccessEpochSec = 0.0,
                )
            }
            val platformHost = object : StorePlatformHost {
                override fun isTvDevice(): Boolean = isTv
            }
            val createdStore = DialbirdStore(
                parentScope = activeScope,
                prefs = prefs,
                parental = ParentalControls(prefs),
                secretStore = secrets,
                dbProvider = { openedDb },
                playbackEngine = StubPlaybackEngine(),
                storePlatform = platformHost,
                dvrPlatform = dvrPlatform,
                espnFetcher = noOpEspn,
                mainImmediate = mainDispatcher,
            ).also { store = it }
            runBlocking {
                withTimeout(5_000L) {
                    createdStore.uiState.first { it.isTvDevice == isTv }
                }
            }
            return StoreHarness(
                store = createdStore,
                db = openedDb,
                secrets = secrets,
                dvrPlatform = dvrPlatform,
                cleanup = ::cleanup,
            )
        } catch (t: Throwable) {
            cleanup()
            throw t
        }
    }

    // ==================== P1-5: Dispatcharr Polling Loop Resilience ====================

    @Test
    fun savedPipRejectsKidsParentalUnlockTvAndConflictingPlayback() {
        val state = com.dialbird.app.MainUiState(isTvDevice = false, onboardingCompleted = true)
        assertTrue(state.allowsSavedRecordingPip())
        assertFalse(state.copy(isTvDevice = true).allowsSavedRecordingPip())
        assertFalse(state.copy(activeProfile = state.activeProfile.copy(isKidsProfile = true)).allowsSavedRecordingPip())
        assertFalse(state.copy(parent = state.parent.copy(enabled = true, unlocked = true)).allowsSavedRecordingPip())
        assertFalse(state.copy(singlePlayer = state.singlePlayer.copy(isSinglePlayerOpen = true)).allowsSavedRecordingPip())
    }

    @Test
    fun dispatcharrRefreshLoopContinuesWhenServerListDoesNotChangeAndStopsOnCompletion() = runTest {
        var nowSec = 1095L
        var rows = listOf(
            DispatcharrServerRecording(
                id = 7,
                channelId = 10,
                startEpochSec = 900L,
                endEpochSec = 1100L,
                status = DispatcharrRecordingStatus.RECORDING,
            ),
        )
        var refreshCount = 0

        runDispatcharrRefreshLoop(
            recordingsProvider = { rows },
            nowSecProvider = { nowSec },
            delayFn = { ms -> nowSec += ms / 1_000L },
            onRefresh = {
                refreshCount++
                // First 3 refreshes leave the RECORDING row unchanged (simulating fast-LAN <16ms
                // StateFlow conflation or DispatcharrRefreshGate coalescing).
                if (refreshCount >= 4) {
                    rows = listOf(rows.first().copy(status = DispatcharrRecordingStatus.COMPLETED))
                }
            },
        )

        assertEquals(4, refreshCount)
    }

    @Test
    fun dispatcharrRefreshLoopStopsAfterGraceWindowExpires() = runTest {
        var nowSec = 1100L
        val stuck = listOf(
            DispatcharrServerRecording(
                id = 8,
                channelId = 10,
                startEpochSec = 900L,
                endEpochSec = 1100L,
                status = DispatcharrRecordingStatus.RECORDING,
            ),
        )
        var refreshCount = 0

        runDispatcharrRefreshLoop(
            recordingsProvider = { stuck },
            nowSecProvider = { nowSec },
            delayFn = { ms -> nowSec += ms / 1_000L },
            onRefresh = { refreshCount++ },
        )

        assertTrue("Expected multiple polls across finalization window", refreshCount >= 5)
        assertTrue("Loop must terminate once past endEpochSec + 300s", nowSec > 1400L)
    }

    // ==================== P1-13: Ended Guide Show Guard ====================

    @Test
    fun recordWindowRejectsEndedGuideProgramme() {
        val nowMs = 2_000_000_000L
        val ended = validateRecordWindow(
            fromGuide = true,
            timed = false,
            nowMs = nowMs,
            guideStartSec = (nowMs / 1000L) - 3600L,
            guideEndSec = (nowMs / 1000L) - 5L,
            customStartMs = nowMs,
            durationMinutesText = "60",
        )
        assertEquals(RecordWindowResult.ErrProgrammeEnded, ended)

        val zeroLength = validateRecordWindow(
            fromGuide = true,
            timed = false,
            nowMs = nowMs,
            guideStartSec = (nowMs / 1000L) + 600L,
            guideEndSec = (nowMs / 1000L) + 600L,
            customStartMs = nowMs,
            durationMinutesText = "60",
        )
        assertEquals(RecordWindowResult.ErrProgrammeEnded, zeroLength)

        val valid = validateRecordWindow(
            fromGuide = true,
            timed = false,
            nowMs = nowMs,
            guideStartSec = (nowMs / 1000L) - 600L,
            guideEndSec = (nowMs / 1000L) + 1800L,
            customStartMs = nowMs,
            durationMinutesText = "60",
        )
        assertTrue(valid is RecordWindowResult.Valid)
        val ok = valid as RecordWindowResult.Valid
        assertEquals(nowMs, ok.startMs)
        assertEquals(nowMs - 600_000L, ok.dispatcharrStartMs)
        val retry = validateRecordWindow(
            fromGuide = true,
            timed = false,
            nowMs = nowMs + 15_000L,
            guideStartSec = nowMs / 1000L - 600L,
            guideEndSec = nowMs / 1000L + 1800L,
            customStartMs = nowMs,
            durationMinutesText = "60",
        ) as RecordWindowResult.Valid
        assertEquals(ok.dispatcharrStartMs, retry.dispatcharrStartMs)
        assertEquals(nowMs + 15_000L, retry.startMs)
        assertEquals(((nowMs / 1000L) + 1800L) * 1000L, ok.endMs)
    }

    @Test
    fun recordDialogExplainsEndedGuideShow() = runComposeUiTest {
        val ch = ChannelEntity(
            channelId = "ch-ended-1",
            sourceId = "src-1",
            streamRef = "https://example.invalid/live/1.m3u8",
            title = "News 1",
            visibility = "visible",
        )
        val harness = createStoreHarness { db, _ ->
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "src-1",
                    name = "Test Source",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
                    maxConnections = 2,
                    enabled = true,
                ),
            )
            db.channelDao().insertBatch(listOf(ch))
        }
        try {
            runBlocking {
                withTimeout(5_000L) {
                    harness.store.uiState.first { it.visibleChannels.any { c -> c.channelId == ch.channelId } }
                }
            }
            var dismissed = false
            val nowSec = System.currentTimeMillis() / 1000L
            setContent {
                val bridge = remember { object : PlatformUiBridge {} }
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalDialbirdPlatformUi provides bridge,
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        Box(Modifier.size(900.dp, 700.dp)) {
                            RecordDialog(
                                channel = ch,
                                programTitle = "Already Ended Show",
                                startSec = nowSec - 3600L,
                                endSec = nowSec - 30L,
                                zone = TimeZone.getTimeZone("UTC"),
                                viewModel = harness.store,
                                onDismiss = { dismissed = true },
                            )
                        }
                    }
                }
            }

            onNodeWithText("Record now").performClick()
            waitForIdle()

            onNodeWithText("This programme has ended.").assertIsDisplayed()
            assertFalse("Ended guide show must not dismiss/schedule", dismissed)
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun editableRecordingFormFitsShortTvAtDoubleText() = editableRecordingForm(640, 300, true)

    @Test
    fun editableRecordingFormFitsSmallPhoneAtDoubleText() = editableRecordingForm(320, 480, false)

    private fun editableRecordingForm(width: Int, height: Int, tv: Boolean) =
        runDesktopComposeUiTest(width = width, height = height) {
            val channel = ChannelEntity(
                channelId = "compact", sourceId = "src-1", title = "News",
                streamRef = "https://example.invalid/live/1.m3u8", visibility = "visible",
            )
            val harness = createStoreHarness(isTv = tv)
            try {
                var dismissed = false
                setContent {
                    CompositionLocalProvider(
                        LocalIsTvDevice provides tv,
                        LocalDialbirdPlatformUi provides remember { object : PlatformUiBridge {} },
                    ) {
                        DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                            CompositionLocalProvider(LocalDensity provides Density(1f, fontScale = 2f)) {
                                RecordDialog(
                                    channel = channel, programTitle = "Original",
                                    startSec = null, endSec = null,
                                    zone = TimeZone.getTimeZone("UTC"), viewModel = harness.store,
                                    onDismiss = { dismissed = true },
                                )
                            }
                        }
                    }
                }
                fun edit(value: String, replacement: String) {
                    val field = onNodeWithText(value).performScrollTo().assertIsDisplayed()
                    field.requestFocus()
                    if (tv) field.performKeyInput { pressKey(Key.Enter) }
                    field.performTextReplacement(replacement)
                    onNodeWithText(replacement).assertExists()
                }
                edit("Original", "Edited title")
                onNodeWithText("Later").performScrollTo().assertIsDisplayed().performClick()
                edit("60", "0")
                val schedule = onNodeWithText("Schedule").performScrollTo().assertIsDisplayed().assertIsEnabled()
                val node = schedule.fetchSemanticsNode()
                assertTrue("Primary recording action has no usable height", node.boundsInWindow.height >= 44f)
                assertEquals(node.size.width.toFloat(), node.boundsInWindow.width, 1f)
                schedule.performClick()
                onNodeWithText("Enter a duration from 1 to 720 minutes.").assertIsDisplayed()
                assertFalse(dismissed)
                assertTrue(harness.store.uiState.value.recordings.isEmpty())
                onNodeWithText("Cancel").performScrollTo().assertIsDisplayed().performClick()
                runOnIdle { assertTrue(dismissed) }
            } finally {
                harness.cleanup()
            }
        }

    @Test
    fun compactRecordingActionsFitAtDoubleFontSizeAndExplainARejectedAttempt() =
        runDesktopComposeUiTest(width = 320, height = 480) {
            val channel = ChannelEntity(
                channelId = "small", sourceId = "src-1", title = "News",
                streamRef = "https://example.invalid/live/1.m3u8", visibility = "visible",
            )
            val harness = createStoreHarness { _, _ -> }
            try {
                val now = System.currentTimeMillis() / 1000L
                var dismissed = false
                setContent {
                    CompositionLocalProvider(
                        LocalIsTvDevice provides false,
                        LocalDialbirdPlatformUi provides remember { object : PlatformUiBridge {} },
                    ) {
                        DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                            CompositionLocalProvider(LocalDensity provides Density(1f, fontScale = 2f)) {
                                RecordDialog(
                                    channel = channel, programTitle = "Ended",
                                    startSec = now - 3600L, endSec = now - 60L,
                                    zone = TimeZone.getTimeZone("UTC"), viewModel = harness.store,
                                    onDismiss = { dismissed = true },
                                )
                            }
                        }
                    }
                }
                val record = onNodeWithText("Record now").performScrollTo().assertIsDisplayed()
                val node = record.fetchSemanticsNode()
                assertTrue("Primary action collapsed", node.size.width >= 48)
                assertEquals(node.size.width.toFloat(), node.boundsInWindow.width, 1f)
                record.performClick()
                onNodeWithText("This programme has ended.").assertIsDisplayed()
                assertFalse(dismissed)
                onNodeWithText("Cancel").performScrollTo().assertIsDisplayed().performClick()
                runOnIdle { assertTrue(dismissed) }
            } finally {
                harness.cleanup()
            }
        }

    @Test
    fun aRefusedRecordingIsExplainedInViewOnATvSizedScreen() = recordDialogOnATv(sourceId = "src-1") {
        onNodeWithText("Record now").performClick()
        waitForIdle()
        onNodeWithText("This programme has ended.").assertIsDisplayed()
    }

    @Test
    fun aJellyfinChannelSaysItCannotBeRecordedBeforeAnythingIsPressed() =
        recordDialogOnATv(sourceId = SourceType.JELLYFIN_LIVE_SOURCE_ID) {
            onNodeWithText("cannot record channels from Jellyfin", substring = true).assertIsDisplayed()
            onNodeWithText("Record now").assertIsNotEnabled()
            onNodeWithText("Cancel").assertIsDisplayed().assertIsEnabled()
        }

    @OptIn(ExperimentalTestApi::class)
    private fun recordDialogOnATv(sourceId: String, check: ComposeUiTest.() -> Unit) =
        runDesktopComposeUiTest(width = 960, height = 420) {
            val channel = ChannelEntity(
                channelId = "ch-tv-1",
                sourceId = sourceId,
                streamRef = "https://example.invalid/live/1.m3u8",
                title = "News 1",
                visibility = "visible",
            )
            val harness = createStoreHarness { _, _ -> }
            try {
                val nowSec = System.currentTimeMillis() / 1000L
                setContent {
                    CompositionLocalProvider(
                        LocalIsTvDevice provides true,
                        LocalDialbirdPlatformUi provides remember { object : PlatformUiBridge {} },
                    ) {
                        DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                            RecordDialog(
                                channel = channel,
                                programTitle = "Ended Show",
                                startSec = nowSec - 3600L,
                                endSec = nowSec - 30L,
                                zone = TimeZone.getTimeZone("UTC"),
                                viewModel = harness.store,
                                onDismiss = {},
                            )
                        }
                    }
                }
                waitForIdle()
                check()
            } finally {
                harness.cleanup()
            }
        }

    // ==================== P1-13: Dispatcharr Bookmark Preservation on Failed Seek ====================

    @Test
    fun dispatcharrBookmarkTrackerPreservesBookmarkWhenInitialSeekFails() {
        val tracker = DispatcharrBookmarkTracker(startMs = 1_800_000L, restart = false)
        // Initial seek failed: playback starts from 0:00 and advances well below startMs - 5s.
        assertFalse(tracker.onTick(200L, isPlaying = true, isBuffering = false, hasError = false))
        assertFalse(tracker.onTick(450L, isPlaying = true, isBuffering = false, hasError = false))
        assertFalse(tracker.onTick(5_000L, isPlaying = true, isBuffering = false, hasError = false))
        assertFalse(tracker.onTick(1_700_000L, isPlaying = true, isBuffering = false, hasError = false))
        assertFalse(tracker.hasAdvanced)

        // Once seek lands within 5s tolerance (e.g., keyframe at 1_798_000L) and advances, it activates.
        assertFalse(tracker.onTick(1_798_000L, isPlaying = true, isBuffering = false, hasError = false))
        assertTrue(tracker.onTick(1_798_250L, isPlaying = true, isBuffering = false, hasError = false))
        assertTrue(tracker.hasAdvanced)

        // Explicit seek lifts the floor and waits for clock advancement from the new baseline.
        val afterSeek = DispatcharrBookmarkTracker(startMs = 1_800_000L, restart = false)
        assertFalse(afterSeek.onTick(250L, isPlaying = true, isBuffering = false, hasError = false))
        afterSeek.markExplicitSeek()
        assertFalse(afterSeek.onTick(60_000L, isPlaying = true, isBuffering = false, hasError = false))
        assertTrue(afterSeek.onTick(60_300L, isPlaying = true, isBuffering = false, hasError = false))

        // Restart starts at 0 and triggers once clock advances past 0.
        val restartTracker = DispatcharrBookmarkTracker(startMs = 0L, restart = true)
        assertFalse(restartTracker.onTick(0L, isPlaying = true, isBuffering = false, hasError = false))
        assertTrue(restartTracker.onTick(250L, isPlaying = true, isBuffering = false, hasError = false))
    }

    @Test
    fun multipartFilePrefillResolvesEarlierTransportStreamAcrossClockWrap() = runBlocking {
        fun packet(base: Long) = ByteArray(188).apply {
            this[0] = 0x47
            this[2] = 0x10
            this[3] = 0x30
            this[4] = 7
            this[5] = 0x10
            for (index in 0..3) this[6 + index] = (base ushr (25 - 8 * index)).toByte()
            this[10] = ((base and 1) shl 7).toByte()
        }
        val file = java.io.File.createTempFile("timeline test", ".ts")
        try {
            val wrap = 1L shl 33
            file.writeBytes(packet(wrap - 90_000) + packet(0) + packet(90_000))
            val timeline = MultipartTimeline(2)
            val bridge = object : PlatformUiBridge {}
            bridge.prefillMultipartTimeline(timeline, listOf(file.toURI().toString(), file.toURI().toString()))
            assertEquals(2_500L, timeline.cumulativePositionMsOrNull(1, 500))
            assertEquals(0 to 1_000L, timeline.resolvePartAndOffset(1_000L))
            file.writeBytes(ByteArray(188 * 5))
            val invalid = MultipartTimeline(2)
            bridge.prefillMultipartTimeline(invalid, listOf(file.toURI().toString(), file.toURI().toString()))
            assertNull(invalid.knownPrefixMsOrNull(1))
        } finally {
            file.delete()
        }
    }

    // ==================== P1-13: Honest Skip Ad Return ====================

    @Test
    fun resolveSeekToCumulativeMsReturnsNullForUnresolvedPartAndHonestSkipAdInSavedPlayer() = runComposeUiTest {
        val timeline = MultipartTimeline(2)
        val unresolvedSnap = SavedRecordingPlaybackState(
            isPlaying = true,
            currentPartIndex = 0,
            currentPositionMs = 585_000L,
            durationMs = 600_000L,
            partDurationsMs = listOf(600_000L, -1L),
        )
        assertNull(resolveSeekToCumulativeMs(timeline, unresolvedSnap, trackedPartCount = 2, targetCumMs = 650_000L))
        val resolvedSnap = unresolvedSnap.copy(partDurationsMs = listOf(600_000L, 600_000L))
        assertEquals(
            1 to 50_000L,
            resolveSeekToCumulativeMs(timeline, resolvedSnap, trackedPartCount = 2, targetCumMs = 650_000L),
        )

        val harness = createStoreHarness(isTv = false)
        try {
            harness.store.setCommercialSkipMode(CommercialSkipMode.PROMPT)
            runBlocking {
                withTimeout(5_000L) {
                    harness.store.uiState.first { it.commercialSkipMode == CommercialSkipMode.PROMPT }
                }
            }
            val fakePlayer = FakeSavedRecordingPlayer(
                initialState = SavedRecordingPlaybackState(
                    isPlaying = true,
                    currentPartIndex = 0,
                    currentPositionMs = 585_000L,
                    durationMs = 600_000L,
                    partDurationsMs = listOf(600_000L, -1L),
                ),
            )
            val adJson = CommercialSkipMarkers.encode(listOf(AdBreakMarker(startMs = 580_000L, endMs = 650_000L)))
            val rec = Recording(
                id = "rec-ad-honest",
                channelId = "ch-1",
                sourceId = "src-1",
                channelTitle = "Sports HD",
                groupKey = "sports",
                feedKey = "sports",
                title = "Big Game",
                startMs = 0L,
                endMs = 1_200_000L,
                status = Recording.COMPLETE,
                adMarkersJson = adJson,
            )

            setContent {
                val bridge = remember { object : PlatformUiBridge {} }
                val factory = remember { SavedRecordingPlayerFactory { _, _, _, _, _, _ -> fakePlayer } }
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalDialbirdPlatformUi provides bridge,
                    LocalSavedRecordingPlayerFactory provides factory,
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        Box(Modifier.size(1280.dp, 720.dp)) {
                            SavedPlayer(
                                item = rec,
                                viewModel = harness.store,
                                profileId = UserProfileEntity.DEFAULT_ID,
                                overrideUris = listOf("file:///part0.ts", "file:///part1.ts"),
                                onClose = {},
                            )
                        }
                    }
                }
            }

            // Force currentPositionMs inside the ad break (setMediaItems starts at 0L when overrideUris != null).
            fakePlayer.updateState {
                it.copy(
                    isPlaying = true,
                    currentPartIndex = 0,
                    currentPositionMs = 585_000L,
                    durationMs = 600_000L,
                    partDurationsMs = listOf(600_000L, -1L),
                )
            }
            mainClock.advanceTimeBy(600L)
            waitForIdle()

            onNodeWithText("Skip Commercial (OK)").assertIsDisplayed()
            onNodeWithText("Skip Commercial (OK)").performClick()
            waitForIdle()

            // Unresolved part 1 duration: must NOT seek, must keep button visible, must NOT lie.
            assertTrue("Unresolved seek must not call seekTo", fakePlayer.seekCalls.isEmpty())
            onNodeWithText("Skip Commercial (OK)").assertIsDisplayed()
            onNodeWithText("Skipped commercial break").assertDoesNotExist()

            // Once part 1 duration is known, clicking Skip Commercial seeks honestly and shows banner.
            fakePlayer.updateState { it.copy(partDurationsMs = listOf(600_000L, 600_000L)) }
            waitForIdle()
            onNodeWithText("Skip Commercial (OK)").performClick()
            waitForIdle()

            assertEquals(listOf(1 to 50_000L), fakePlayer.seekCalls)
            onNodeWithText("Skipped commercial break").assertIsDisplayed()
            onNodeWithText("Skip Commercial (OK)").assertDoesNotExist()
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun pausedRecordingReflectsProbeTracksAndDesktopSeekWithRtlControls() = runComposeUiTest {
        val harness = createStoreHarness(isTv = false)
        val probe = CompletableDeferred<Unit>()
        try {
            val fake = FakeSavedRecordingPlayer(autoPlayOnPrepare = false)
            val english = MediaTrackOption(0, 0, "English audio", "en", true, 1)
            val french = MediaTrackOption(0, 1, "French audio", "fr", false, 1)
            val captions = MediaTrackOption(1, 0, "English subtitles", "en", false, 3)
            val choices = mutableListOf<Pair<TrackType, String?>>()
            val saved = object : PlatformSavedRecordingPlayer by fake {
                override val tracks = MutableStateFlow(SavedRecordingTracks(listOf(english, french), listOf(captions)))
                override fun selectTrack(type: TrackType, option: MediaTrackOption?) {
                    choices.add(type to option?.trackId)
                }
            }
            val bridge = object : PlatformUiBridge {
                override suspend fun prefillMultipartTimeline(timeline: MultipartTimeline, uriStrings: List<String>) {
                    probe.await()
                    timeline.updatePartDuration(0, 60_000L)
                    timeline.updatePartDuration(1, 60_000L)
                }
            }
            val item = Recording(
                id = "paused-probe", channelId = "one", sourceId = "src", channelTitle = "Station",
                groupKey = "g", feedKey = "feed", title = "Two-part programme",
                startMs = 0L, endMs = 120_000L, status = Recording.COMPLETE,
            )
            val factory = SavedRecordingPlayerFactory { _, _, _, _, _, _ -> saved }
            setContent {
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalDialbirdPlatformUi provides bridge,
                    LocalSavedRecordingPlayerFactory provides factory,
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                            SavedPlayer(
                                item = item,
                                viewModel = harness.store,
                                profileId = UserProfileEntity.DEFAULT_ID,
                                overrideUris = listOf("file:///part0.ts", "file:///part1.ts"),
                                onClose = {},
                            )
                        }
                    }
                }
            }
            waitForIdle()
            val slider = onNodeWithContentDescription("Playback timeline")
            slider.assertIsNotEnabled()
            probe.complete(Unit)
            waitUntil(timeoutMillis = 5_000) { !slider.fetchSemanticsNode().config.contains(SemanticsProperties.Disabled) }
            slider.assertIsEnabled()
            val rewind = onNodeWithText("-15s").fetchSemanticsNode().boundsInRoot
            val forward = onNodeWithText("+15s").fetchSemanticsNode().boundsInRoot
            assertTrue("Chronological seek order must survive RTL", rewind.right < forward.left)
            onNodeWithContentDescription("Next part (2 of 2)").assertIsDisplayed()
            val play = onNodeWithText("Play")
            play.requestFocus()
            // UI-11: With controls visible on desktop, Left/Right must not hijack arrow navigation for ±15s seek.
            play.performKeyInput { pressKey(Key.DirectionRight) }
            waitForIdle()
            assertTrue(fake.seekCalls.isEmpty())
            play.performKeyInput { pressKey(Key.MediaFastForward) }
            waitForIdle()
            assertEquals(listOf(0 to 15_000L), fake.seekCalls)
            play.performKeyInput { pressKey(Key.MediaRewind) }
            waitForIdle()
            assertEquals(0 to 0L, fake.seekCalls.last())
            onNodeWithText("Audio").performClick()
            onNodeWithText("French audio").performClick()
            onNodeWithText("Captions").performClick()
            onNodeWithText("English subtitles").performClick()
            onNodeWithText("Captions").performClick()
            onNodeWithText("Off / Disable Captions").performClick()
            assertEquals(
                listOf(TrackType.AUDIO to french.trackId, TrackType.TEXT to captions.trackId, TrackType.TEXT to null),
                choices,
            )
        } finally {
            probe.cancel()
            harness.cleanup()
        }
    }

    @Test
    fun emptyRecordingChannelSearchHasAVisibleResult() = runComposeUiTest {
        setContent {
            DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                RecordingChannelPickerDialog(channels = emptyList(), onSelect = { error("No playback source") }, onDismiss = {})
            }
        }
        waitForIdle()
        onNodeWithText("No matching channels").assertIsDisplayed()
    }

    // ==================== P1-6 & P1-1: SavedPlayer TV OSD Auto-Hide & Surface Isolation ====================

    @Test
    fun savedPlayerTvOsdAutoHidesWithInitialPlayPauseFocusAndIsolatesVideoSurface() = runComposeUiTest {
        val harness = createStoreHarness(isTv = true)
        try {
            val fakePlayer = FakeSavedRecordingPlayer(
                initialState = SavedRecordingPlaybackState(
                    isPlaying = true,
                    isBuffering = false,
                    currentPartIndex = 0,
                    currentPositionMs = 1_000L,
                    durationMs = 600_000L,
                    partDurationsMs = listOf(600_000L),
                ),
            )
            val rec = Recording(
                id = "rec-tv-osd",
                channelId = "ch-1",
                sourceId = "src-1",
                channelTitle = "Cinema HD",
                groupKey = "movies",
                feedKey = "movies",
                title = "Evening Movie",
                startMs = 0L,
                endMs = 600_000L,
                status = Recording.COMPLETE,
            )
            var surfaceCompositions = 0

            setContent {
                val bridge = remember { object : PlatformUiBridge {} }
                val factory = remember { SavedRecordingPlayerFactory { _, _, _, _, _, _ -> fakePlayer } }
                val keyboardModeManager = remember {
                    object : InputModeManager {
                        override val inputMode: InputMode = InputMode.Keyboard
                        override fun requestInputMode(inputMode: InputMode): Boolean = true
                    }
                }
                val countingSurface: @Composable (PlatformSavedRecordingPlayer, Modifier) -> Unit = { _, mod ->
                    surfaceCompositions++
                    Box(mod)
                }
                CompositionLocalProvider(
                    LocalIsTvDevice provides true,
                    LocalInputModeManager provides keyboardModeManager,
                    LocalDialbirdPlatformUi provides bridge,
                    LocalSavedRecordingPlayerFactory provides factory,
                    LocalPlatformSavedVideoSurface provides countingSurface,
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        Box(Modifier.size(1280.dp, 720.dp)) {
                            SavedPlayer(
                                item = rec,
                                viewModel = harness.store,
                                profileId = UserProfileEntity.DEFAULT_ID,
                                overrideUris = listOf("file:///movie.ts"),
                                onClose = {},
                            )
                        }
                    }
                }
            }

            mainClock.advanceTimeBy(100L)
            waitForIdle()
            onNodeWithText("Pause").assertIsDisplayed()
            onNodeWithText("Pause").assertIsFocused()

            // P1-1: High-frequency position ticks must never recompose PlatformSavedVideoSurface.
            val baselineCompositions = surfaceCompositions
            for (tick in 1..10) {
                fakePlayer.updateState { it.copy(currentPositionMs = tick * 1_000L) }
                waitForIdle()
            }
            assertEquals(
                "PlatformSavedVideoSurface must not recompose on position ticks",
                baselineCompositions,
                surfaceCompositions,
            )

            // P1-6: TV OSD must auto-hide after 4s even while initial playPauseFocus holds focus.
            mainClock.advanceTimeBy(4_500L)
            waitForIdle()
            assertTrue(
                "TV OSD controls should auto-hide after timeout even when Play/Pause initially had focus",
                onAllNodesWithText("Pause").fetchSemanticsNodes().isEmpty(),
            )
        } finally {
            harness.cleanup()
        }
    }

    // ==================== P1-13: Local Start Over & Chase-Play Final Part Race ====================

    @Test
    fun savedPlayerLocalStartOverPreservesBookmarkUntilPlaybackAdvances() = runComposeUiTest {
        val progressKey = PlaybackProgressEntity.buildKey("recording", "rec-local-restart")
        val rec = Recording(
            id = "rec-local-restart",
            channelId = "ch-1",
            sourceId = "src-1",
            channelTitle = "Channel 1",
            groupKey = "news",
            feedKey = "news",
            title = "Morning Show",
            startMs = 0L,
            endMs = 1_800_000L,
            status = Recording.COMPLETE,
        )
        val harness = createStoreHarness { db, _ ->
            db.playbackProgressDao().upsert(
                PlaybackProgressEntity(
                    itemKey = progressKey,
                    itemType = "recording",
                    itemId = rec.id,
                    title = rec.title,
                    channelId = rec.channelId,
                    positionMs = 600_000L,
                    durationMs = 1_800_000L,
                    updatedAtEpochMs = System.currentTimeMillis(),
                    profileId = UserProfileEntity.DEFAULT_ID,
                ),
            )
        }
        try {
            harness.dvrPlatform.urisProvider = { listOf("file:///morning-0.ts") }
            runBlocking {
                withTimeout(5_000L) {
                    harness.store.uiState.first { it.progressByKey[progressKey]?.positionMs == 600_000L }
                }
            }
            val fakePlayer = FakeSavedRecordingPlayer(
                initialState = SavedRecordingPlaybackState(
                    isPlaying = true,
                    isBuffering = false,
                    currentPartIndex = 0,
                    currentPositionMs = 0L,
                    durationMs = 1_800_000L,
                    partDurationsMs = listOf(1_800_000L),
                ),
            )

            setContent {
                val bridge = remember { object : PlatformUiBridge {} }
                val factory = remember { SavedRecordingPlayerFactory { _, _, _, _, _, _ -> fakePlayer } }
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalDialbirdPlatformUi provides bridge,
                    LocalSavedRecordingPlayerFactory provides factory,
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        Box(Modifier.size(1280.dp, 720.dp)) {
                            SavedPlayer(
                                item = rec,
                                viewModel = harness.store,
                                profileId = UserProfileEntity.DEFAULT_ID,
                                restart = true,
                                onClose = {},
                            )
                        }
                    }
                }
            }

            waitUntil(timeoutMillis = 5_000L) { fakePlayer.initialUris.isNotEmpty() }
            waitForIdle()
            mainClock.advanceTimeBy(500L)
            waitForIdle()

            // Clock still at 0L -> prior bookmark must remain intact.
            assertEquals(600_000L, harness.store.uiState.value.progressByKey[progressKey]?.positionMs)

            // Once playback clock advances past 0L, the prior bookmark is cleared.
            fakePlayer.updateState { it.copy(currentPositionMs = 500L) }
            mainClock.advanceTimeBy(300L)
            waitForIdle()
            runBlocking {
                withTimeout(5_000L) {
                    harness.store.uiState.first { it.progressByKey[progressKey] == null }
                }
            }
            assertNull(harness.store.uiState.value.progressByKey[progressKey])
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun savedPlayerChasePlayCompletionAppendsFinalPartBeforeClearingProgress() = runComposeUiTest {
        val progressKey = PlaybackProgressEntity.buildKey("recording", "rec-chase-race")
        val activeRec = Recording(
            id = "rec-chase-race",
            channelId = "ch-1",
            sourceId = "src-1",
            channelTitle = "Channel 1",
            groupKey = "sports",
            feedKey = "sports",
            title = "Live Match",
            startMs = 0L,
            endMs = 1_800_000L,
            status = Recording.ACTIVE,
        )
        val harness = createStoreHarness { db, _ ->
            db.playbackProgressDao().upsert(
                PlaybackProgressEntity(
                    itemKey = progressKey,
                    itemType = "recording",
                    itemId = activeRec.id,
                    title = activeRec.title,
                    channelId = activeRec.channelId,
                    positionMs = 300_000L,
                    durationMs = 1_800_000L,
                    updatedAtEpochMs = System.currentTimeMillis(),
                    profileId = UserProfileEntity.DEFAULT_ID,
                ),
            )
        }
        try {
            var resolvedParts = listOf("file:///chase-0.ts")
            harness.dvrPlatform.urisProvider = { resolvedParts }
            runBlocking {
                withTimeout(5_000L) {
                    harness.store.uiState.first { it.progressByKey[progressKey]?.positionMs == 300_000L }
                }
            }
            val fakePlayer = FakeSavedRecordingPlayer(
                initialState = SavedRecordingPlaybackState(
                    isPlaying = true,
                    currentPartIndex = 0,
                    currentPositionMs = 300_000L,
                    durationMs = 600_000L,
                    partDurationsMs = listOf(600_000L),
                ),
            )
            var currentItem by mutableStateOf(activeRec)

            setContent {
                val bridge = remember { object : PlatformUiBridge {} }
                val factory = remember { SavedRecordingPlayerFactory { _, _, _, _, _, _ -> fakePlayer } }
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalDialbirdPlatformUi provides bridge,
                    LocalSavedRecordingPlayerFactory provides factory,
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        Box(Modifier.size(1280.dp, 720.dp)) {
                            SavedPlayer(
                                item = currentItem,
                                viewModel = harness.store,
                                profileId = UserProfileEntity.DEFAULT_ID,
                                onClose = {},
                            )
                        }
                    }
                }
            }

            waitUntil(timeoutMillis = 5_000L) { fakePlayer.initialUris.isNotEmpty() }

            // Recording finalizes with a newly rotated final TS part just as part 0 hits isEnded.
            resolvedParts = listOf("file:///chase-0.ts", "file:///chase-1.ts")
            currentItem = activeRec.copy(status = Recording.COMPLETE)
            fakePlayer.updateState { it.copy(isEnded = true, isPlaying = false) }
            waitUntil(timeoutMillis = 5_000L) {
                fakePlayer.appendedUris.contains("file:///chase-1.ts") &&
                    fakePlayer.seekCalls.contains(1 to 0L)
            }

            assertEquals(listOf("file:///chase-1.ts"), fakePlayer.appendedUris)
            assertTrue("Expected seek into final appended part", fakePlayer.seekCalls.contains(1 to 0L))
            assertNotNull(
                "Local watch progress must not be cleared when a final rotated part was appended",
                harness.store.uiState.value.progressByKey[progressKey],
            )
        } finally {
            harness.cleanup()
        }
    }

    // ==================== P2-4: RecordDialog Target Location Stability ====================

    @Test
    fun recordDialogTargetLocationUpgradesBeforeInteractionAndStaysStableMidEdit() = runComposeUiTest {
        // Pure state-resolution contract checks.
        assertEquals(
            RecordingTarget.DISPATCHARR_SERVER,
            resolveRecordTargetLocation(
                current = RecordingTarget.THIS_DEVICE,
                canServerRecord = true,
                userChoseTargetLocation = false,
            ),
        )
        assertEquals(
            RecordingTarget.THIS_DEVICE,
            resolveRecordTargetLocation(
                current = RecordingTarget.THIS_DEVICE,
                canServerRecord = true,
                userChoseTargetLocation = true,
            ),
        )
        assertEquals(
            RecordingTarget.THIS_DEVICE,
            resolveRecordTargetLocation(
                current = RecordingTarget.DISPATCHARR_SERVER,
                canServerRecord = false,
                userChoseTargetLocation = true,
            ),
        )

        // End-to-end RecordDialog UI check: user starts editing while Dispatcharr capability is not
        // yet loaded; once Dispatcharr credentials become available asynchronously, target location
        // stays on "This device" rather than flipping mid-edit.
        val dspSource = PlaylistSourceEntity(
            id = "src-dsp",
            name = "Dispatcharr Server",
            sourceType = SourceType.DISPATCHARR.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            maxConnections = 2,
            enabled = true,
        )
        val ch = ChannelEntity(
            channelId = "ch-dsp-1",
            sourceId = dspSource.id,
            streamRef = "https://example.invalid/live/dsp1.m3u8",
            title = "Local Fox",
            visibility = "visible",
        )
        val harness = createStoreHarness { db, _ ->
            db.playlistSourceDao().upsert(dspSource)
            db.channelDao().insertBatch(listOf(ch))
        }
        try {
            runBlocking {
                withTimeout(5_000L) {
                    harness.store.uiState.first { it.visibleChannels.any { c -> c.channelId == ch.channelId } }
                }
            }
            assertFalse(harness.store.canRecordOnDispatcharr(ch))

            setContent {
                val bridge = remember { object : PlatformUiBridge {} }
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalDialbirdPlatformUi provides bridge,
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        Box(Modifier.size(900.dp, 700.dp)) {
                            RecordDialog(
                                channel = ch,
                                programTitle = "Late News",
                                startSec = null,
                                endSec = null,
                                zone = TimeZone.getTimeZone("UTC"),
                                viewModel = harness.store,
                                onDismiss = {},
                            )
                        }
                    }
                }
            }

            waitForIdle()
            // User interacts with the form before Dispatcharr capability finishes loading.
            onNodeWithText("Late News").performTextInput(" Final")
            waitForIdle()

            // Async Dispatcharr DVR capability becomes available mid-edit.
            harness.secrets.setSecrets(dspSource.id, SourceSecrets(dispatcharrApiToken = "tok-live"))
            harness.store.dvr.invalidateDispatcharrCredentialCache(dspSource.id)
            runBlocking {
                harness.db.playlistSourceDao().upsert(dspSource.copy(name = "Dispatcharr Ready"))
                withTimeout(5_000L) {
                    harness.store.uiState.first { st ->
                        st.sources.any { it.id == dspSource.id && it.name == "Dispatcharr Ready" }
                    }
                }
            }
            assertTrue(harness.store.canRecordOnDispatcharr(ch))
            waitUntil(timeoutMillis = 5_000L) {
                onAllNodesWithText("This device").fetchSemanticsNodes().isNotEmpty()
            }

            onNodeWithText("This device").performScrollTo().assertIsDisplayed().assertIsSelected()
            onNodeWithText("Record on Dispatcharr").performScrollTo().assertIsDisplayed().assertIsNotSelected()
        } finally {
            harness.cleanup()
        }
    }

    // ==================== D01 & D03: Buffering Spinner Play Intent & Dark Palette in Light Mode ====================

    @Test
    fun savedPlayerShowsDebouncedBufferingSpinnerUnderMedia3StallAndClearsOnPauseInLightMode() = runComposeUiTest {
        val harness = createStoreHarness(isTv = true)
        try {
            // autoPlayOnPrepare = false lets us simulate Media3 STATE_BUFFERING where isPlaying is FALSE
            // while playWhenReady is TRUE.
            val fakePlayer = FakeSavedRecordingPlayer(
                initialState = SavedRecordingPlaybackState(
                    isPlaying = false,
                    isBuffering = true,
                    hasError = false,
                    playWhenReady = true,
                ),
                autoPlayOnPrepare = false,
            )
            val rec = Recording(
                id = "rec-d01-stall",
                channelId = "ch-1",
                sourceId = "src-1",
                channelTitle = "Cinema HD",
                groupKey = "movies",
                feedKey = "movies",
                title = "Stalled Recording",
                startMs = 0L,
                endMs = 600_000L,
                status = Recording.COMPLETE,
            )
            setContent {
                val bridge = remember { object : PlatformUiBridge {} }
                val factory = remember { SavedRecordingPlayerFactory { _, _, _, _, _, _ -> fakePlayer } }
                val keyboardModeManager = remember {
                    object : InputModeManager {
                        override val inputMode: InputMode = InputMode.Keyboard
                        override fun requestInputMode(inputMode: InputMode): Boolean = true
                    }
                }
                CompositionLocalProvider(
                    LocalIsTvDevice provides true,
                    LocalInputModeManager provides keyboardModeManager,
                    LocalDialbirdPlatformUi provides bridge,
                    LocalSavedRecordingPlayerFactory provides factory,
                ) {
                    DialbirdAppTheme(palette = CinemaGlassLightPalette, locale = Locale.ENGLISH) {
                        Box(Modifier.size(1280.dp, 720.dp)) {
                            SavedPlayer(
                                item = rec,
                                viewModel = harness.store,
                                profileId = UserProfileEntity.DEFAULT_ID,
                                overrideUris = listOf("file:///stalled.ts"),
                                onClose = {},
                            )
                        }
                    }
                }
            }

            // Before 250ms delay expires, buffering spinner must stay hidden.
            mainClock.advanceTimeBy(100L)
            waitForIdle()
            assertTrue(
                "Spinner must not flash before 250ms buffering delay",
                onAllNodesWithContentDescription("Buffering\u2026").fetchSemanticsNodes().isEmpty(),
            )

            // Past 250ms with playWhenReady = true && isBuffering = true && isPlaying = false:
            // spinner appears with polite live-region semantics and Pause reflects active play intent.
            mainClock.advanceTimeBy(250L)
            waitForIdle()
            onNodeWithContentDescription("Buffering\u2026")
                .assertIsDisplayed()
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
            onNodeWithText("Pause").assertIsDisplayed()

            // Pausing during a stall clears playWhenReady and hides the buffering spinner immediately.
            onNodeWithText("Pause").performClick()
            waitForIdle()
            assertFalse("Pausing during stall must clear playWhenReady", fakePlayer.state.value.playWhenReady)
            assertTrue(
                "Spinner must clear immediately when paused",
                onAllNodesWithContentDescription("Buffering\u2026").fetchSemanticsNodes().isEmpty(),
            )
            onNodeWithText("Play").assertIsDisplayed()
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun savedPlayerBindsDarkPaletteForUnavailableAndDecodeErrorStatesInLightMode() {
        val harness = createStoreHarness(isTv = true)
        try {
            runComposeUiTest {
                val rec = Recording(
                    id = "rec-d03-dark",
                    channelId = "ch-1",
                    sourceId = "src-1",
                    channelTitle = "News HD",
                    groupKey = "news",
                    feedKey = "news",
                    title = "Missing Recording",
                    startMs = 0L,
                    endMs = 600_000L,
                    status = Recording.COMPLETE,
                )
                val fakePlayer = FakeSavedRecordingPlayer(
                    initialState = SavedRecordingPlaybackState(isPlaying = false, hasError = true, playWhenReady = false),
                    autoPlayOnPrepare = false,
                )
                var showErrorBranch by mutableStateOf(false)
                var hostPalette: DialbirdPalette? = null
                setContent {
                    val bridge = remember { object : PlatformUiBridge {} }
                    val factory = remember { SavedRecordingPlayerFactory { _, _, _, _, _, _ -> fakePlayer } }
                    val keyboardModeManager = remember {
                        object : InputModeManager {
                            override val inputMode: InputMode = InputMode.Keyboard
                            override fun requestInputMode(inputMode: InputMode): Boolean = true
                        }
                    }
                    CompositionLocalProvider(
                        LocalIsTvDevice provides true,
                        LocalInputModeManager provides keyboardModeManager,
                        LocalDialbirdPlatformUi provides bridge,
                        LocalSavedRecordingPlayerFactory provides factory,
                    ) {
                        DialbirdAppTheme(palette = CinemaGlassLightPalette, locale = Locale.ENGLISH) {
                            hostPalette = LocalDialbirdColors.current
                            Box(Modifier.size(1280.dp, 720.dp)) {
                                SavedPlayer(
                                    item = rec,
                                    viewModel = harness.store,
                                    profileId = UserProfileEntity.DEFAULT_ID,
                                    overrideUris = if (showErrorBranch) listOf("file:///corrupt.ts") else emptyList(),
                                    onClose = {},
                                )
                            }
                        }
                    }
                }

                fun assertDarkCardSurfaceAndReadableLightText(title: String) {
                    val pixels = onNodeWithText(title).assertIsDisplayed().captureToImage().toPixelMap()
                    val luminances = buildList(pixels.width * pixels.height) {
                        for (y in 0 until pixels.height) {
                            for (x in 0 until pixels.width) {
                                add(pixels[x, y].luminance())
                            }
                        }
                    }.sorted()
                    val bgLuminance = luminances[luminances.size / 2]
                    val inkLuminance = luminances[luminances.size * 99 / 100]
                    assertTrue(
                        "Expected dark palette surface behind '$title' in light mode, got bg luminance=$bgLuminance",
                        bgLuminance < 0.1f,
                    )
                    assertTrue(
                        "Expected light foreground ink for '$title' on dark surface, got ink luminance=$inkLuminance",
                        inkLuminance > 0.5f,
                    )
                    val contrast = (inkLuminance + 0.05f) / (bgLuminance + 0.05f)
                    assertTrue("Expected readable dark-palette contrast >= 4.5 for '$title', got $contrast", contrast >= 4.5f)
                }

                mainClock.advanceTimeBy(100L)
                waitForIdle()
                assertFalse("Host theme must be light mode", requireNotNull(hostPalette).isDark)
                assertDarkCardSurfaceAndReadableLightText("Recording unavailable")
                onNodeWithText("Back").assertIsDisplayed().assertIsFocused()

                showErrorBranch = true
                mainClock.advanceTimeBy(100L)
                waitForIdle()
                assertDarkCardSurfaceAndReadableLightText("Unable to play recording")
                onNodeWithText("Back").assertIsDisplayed().assertIsFocused()
            }
        } finally {
            harness.cleanup()
        }
    }

    // ==================== D02: LocalRecordingCard Secondary Menu & Details Hierarchy ====================

    @Test
    fun localRecordingCardTucksTechnicalBadgesAndPermanentDeleteBehindMoreMenu() = runComposeUiTest {
        val rec = Recording(
            id = "rec-d02-card",
            channelId = "ch-1",
            sourceId = "src-1",
            channelTitle = "Sports HD",
            groupKey = "sports",
            feedKey = "sports",
            title = "Championship Final",
            startMs = 1_700_000_000_000L,
            endMs = 1_700_003_600_000L,
            status = Recording.COMPLETE,
            originDevice = "LivingRoomTV",
            adMarkersJson = CommercialSkipMarkers.encode(listOf(AdBreakMarker(startMs = 10_000L, endMs = 40_000L))),
        )
        var moreOpened = false
        setContent {
            DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                val focusRestore = rememberTvFocusRestoreScope()
                Box(Modifier.size(800.dp, 300.dp)) {
                    LocalRecordingCard(
                        item = rec,
                        isChasePlayReady = false,
                        progress = null,
                        replaysLocked = false,
                        mutationRestricted = false,
                        canMoveToTrash = true,
                        zone = TimeZone.getTimeZone("UTC"),
                        use24HourTime = false,
                        activeLocale = Locale.ENGLISH,
                        isRtl = false,
                        restoreRequester = null,
                        focusRestore = focusRestore,
                        onPlay = {},
                        onStop = {},
                        onMoveToTrash = {},
                        onDelete = {},
                        onOpenMore = { moreOpened = true },
                    )
                }
            }
        }

        waitForIdle()
        onNodeWithText("Championship Final").assertIsDisplayed()
        onNodeWithText("Move to Trash").assertIsDisplayed()
        assertTrue(
            "Permanent delete must not sit directly beside Move to Trash on the card",
            onAllNodesWithText("Delete permanently").fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(
            "Internal storage badge must be hidden behind More",
            onAllNodesWithText("Internal").fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(
            "Origin device badge must be hidden behind More",
            onAllNodesWithText("From LivingRoomTV").fetchSemanticsNodes().isEmpty(),
        )
        onNodeWithText("More").assertIsDisplayed().performClick()
        assertTrue(moreOpened)
    }

    @Test
    fun recordingDetailsDialogShowsTechnicalDetailsAndPermanentDelete() = runComposeUiTest {
        var rec by mutableStateOf(Recording(
            id = "rec-d02-dialog",
            channelId = "ch-1",
            sourceId = "src-1",
            channelTitle = "Sports HD",
            groupKey = "sports",
            feedKey = "sports",
            title = "Championship Final",
            startMs = 1_700_000_000_000L,
            endMs = 1_700_003_600_000L,
            status = Recording.COMPLETE,
            originDevice = "LivingRoomTV",
            prePaddingMinutes = 5,
            adMarkersJson = CommercialSkipMarkers.encode(listOf(AdBreakMarker(startMs = 10_000L, endMs = 40_000L))),
        ))
        var deleteRequested = false
        setContent {
            val keyboardModeManager = remember {
                object : InputModeManager {
                    override val inputMode: InputMode = InputMode.Keyboard
                    override fun requestInputMode(inputMode: InputMode): Boolean = true
                }
            }
            CompositionLocalProvider(
                LocalIsTvDevice provides true,
                LocalInputModeManager provides keyboardModeManager,
            ) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    Box(Modifier.size(900.dp, 700.dp)) {
                        RecordingDetailsAndActionsDialog(
                            item = rec,
                            canDeletePermanently = true,
                            zone = TimeZone.getTimeZone("UTC"),
                            use24HourTime = false,
                            activeLocale = Locale.ENGLISH,
                            onDeletePermanently = { deleteRequested = true },
                            onDismiss = {},
                        )
                    }
                }
            }
        }

        mainClock.advanceTimeBy(100L)
        waitForIdle()
        onNodeWithText("Close").assertIsDisplayed().assertIsFocused()
        onNodeWithText("Internal").assertIsDisplayed()
        onNodeWithText("From LivingRoomTV").assertIsDisplayed()
        onNodeWithText("1 ad break").assertIsDisplayed()
        runOnIdle {
            rec = rec.copy(adMarkersJson = CommercialSkipMarkers.encode(listOf(
                AdBreakMarker(startMs = 10_000L, endMs = 40_000L),
                AdBreakMarker(startMs = 80_000L, endMs = 100_000L),
            )))
        }
        onNodeWithText("2 ad breaks").assertIsDisplayed()
        onNodeWithText("Delete permanently").assertIsDisplayed().performClick()
        assertTrue(deleteRequested)
    }

    private val ruleChannels = listOf(
        ChannelEntity(channelId = "ch-a", sourceId = "src-1", streamRef = "https://example.invalid/a.ts", title = "Alpha One", visibility = "visible"),
        ChannelEntity(channelId = "ch-b", sourceId = "src-1", streamRef = "https://example.invalid/b.ts", title = "Bravo Two", visibility = "visible"),
    )

    /** Picks "Bravo Two" in the rule dialog, republishes the channels as [refreshed], saves, and returns the saved channel. */
    private fun savedRuleChannel(initialRule: AutoDvrRuleEntity?, refreshed: List<ChannelEntity>): String? {
        var saved: String? = null
        val originalLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.ENGLISH)
            runComposeUiTest {
                var channels by mutableStateOf(ruleChannels)
                setContent {
                    CompositionLocalProvider(LocalIsTvDevice provides false) {
                        DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                            AddAutoDvrRuleDialog(
                                channels = channels,
                                defaultPrePad = 2,
                                defaultPostPad = 30,
                                initialRule = initialRule,
                                onSave = { _, _, _, channelId, _, _ -> saved = channelId },
                                onDismiss = {},
                            )
                        }
                    }
                }
                waitForIdle()
                if (initialRule == null) {
                    onNodeWithText("Channel / Show").performScrollTo().performClick()
                    onAllNodes(hasSetTextAction())[0].performTextInput("Evening News")
                    waitForIdle()
                }
                onNodeWithText("Choose a channel").performScrollTo().performClick()
                waitForIdle()
                onNodeWithText("Bravo Two").performClick()
                waitForIdle()
                onNodeWithText("Channel: Bravo Two").assertExists()

                channels = refreshed
                waitForIdle()
                val expectedTitle = refreshed.firstOrNull { it.channelId == "ch-b" }?.title ?: "Bravo Two"
                onNodeWithText("Channel: $expectedTitle").assertExists()
                onNodeWithText("Save Rule").performClick()
                waitForIdle()
            }
        } finally {
            Locale.setDefault(originalLocale)
        }
        return saved
    }

    @Test
    fun ruleDialogKeepsThePickedChannelWhenChannelsRefresh() {
        val renamed = ruleChannels.map { if (it.channelId == "ch-b") it.copy(title = "Bravo Two East") else it }
        val existing = AutoDvrRuleEntity(
            id = "rule-1",
            label = "News",
            ruleType = AutoDvrRuleTypes.CHANNEL_SHOW,
            matchQuery = "Evening News",
            channelId = "ch-a",
        )
        assertEquals("ch-b", savedRuleChannel(existing, renamed))
        assertEquals("ch-b", savedRuleChannel(initialRule = null, refreshed = renamed))
        assertEquals("ch-b", savedRuleChannel(existing, ruleChannels.take(1)))
    }
}
