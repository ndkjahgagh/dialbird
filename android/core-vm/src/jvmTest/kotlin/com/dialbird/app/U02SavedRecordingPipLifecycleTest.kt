package com.dialbird.app

import com.dialbird.app.cast.CastConnectionState
import com.dialbird.app.cast.CastSessionUiState
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.UserProfileEntity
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

/**
 * Permanent regression suite for U02 (converted from AuditDeepPip):
 * eligible saved-recording PiP must remain playing on background entry and pause once when PiP
 * closes in the background, while non-PiP / TV / Cast / DVR-disabled / parentally restricted
 * backgrounding must still pause immediately and stale generation callbacks must be ignored.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class U02SavedRecordingPipLifecycleTest {

    private class FakeSlot0Handle : PlayerSlotHandle {
        val pauses = AtomicInteger(0)
        val stopCalls = AtomicInteger(0)
        override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) = Unit
        override fun play() = Unit
        override fun pause() { pauses.incrementAndGet() }
        override fun seekTo(positionMs: Long) = Unit
        override fun stop() { stopCalls.incrementAndGet() }
        override fun stop(clearItems: Boolean) { stopCalls.incrementAndGet() }
        override fun setVolume(volume: Float) = Unit
        override fun setPlaybackSpeed(speed: Float) = Unit
        override fun setAudioDelayMs(delayMs: Long) = Unit
        override fun setLoudnessMode(mode: BroadcastLoudnessMode) = Unit
        override fun selectTrack(type: TrackType, trackId: String?) = Unit
        override fun setVideoDecoderOverride(mode: VideoDecoderMode?) = Unit
        override fun snapshotDiagnostics(): StreamDiagnosticsSnapshot = error("unused")
        override fun currentPositionMs(): Long = 45_000L
        override fun durationMs(): Long = 3_600_000L
    }

    private class FakeSlot0Engine : PlaybackEngine {
        val slot0 = FakeSlot0Handle()
        private val _slots = MutableStateFlow(
            mapOf(
                0 to PlayerSlotState(
                    slotId = 0,
                    status = SlotPlaybackStatus.READY,
                    playWhenReady = true,
                    isPlaying = true,
                ),
            ),
        )
        override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots.asStateFlow()
        override fun acquireSlot(slotId: Int): PlayerSlotHandle = slot0
        override fun releaseSlot(slotId: Int) = Unit
        override fun setFocusedAudioSlot(slotId: Int) = Unit
        override fun supportsSoftwareVideoDecoder(): Boolean = false
        override fun recommendedMaxMultiViewSlots(): Int = 2
        override fun addListener(listener: PlaybackEngineListener) = Unit
        override fun removeListener(listener: PlaybackEngineListener) = Unit
        override fun releaseAll() = Unit
    }

    private fun withSavedRecordingStore(
        block: suspend (store: DialbirdStore, engine: FakeSlot0Engine) -> Unit,
    ) = runBlocking {
        val tmpDir = Files.createTempDirectory("dialbird-u02-pip-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(tmpDir, "test.db"))
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("u02-pip-main")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        val prefs = InMemoryPreferencesStore().apply {
            edit(commit = true) {
                putBoolean("onboarding_completed", true)
                putBoolean("bg_audio_enabled", false)
            }
        }
        val engine = FakeSlot0Engine()
        Dispatchers.setMain(mainDisp)
        val store = DialbirdStore(
            parentScope = scope,
            prefs = prefs,
            dbProvider = { db },
            playbackEngine = engine,
            autoStartStartupLoads = false,
            mainImmediate = mainDisp,
            ioDispatcher = Dispatchers.IO,
            defaultDispatcher = Dispatchers.Default,
        )
        try {
            withContext(mainDisp) {
                store.onForegroundStart()
                store.setSavedRecordingOpen(true)
                store.uiStateHolder.update { cur ->
                    cur.copy(
                        isTvDevice = false,
                        bgAudioEnabled = false,
                        enabledModules = EnabledAppModules(iptvLive = true, dvrRecordings = true),
                        parent = ParentRules(enabled = false, unlocked = false),
                        cast = CastSessionUiState(connectionState = CastConnectionState.DISCONNECTED),
                        singlePlayer = cur.singlePlayer.copy(
                            isSinglePlayerOpen = false,
                            isPaused = false,
                            isLiveStream = false,
                        ),
                    )
                }
                block(store, engine)
            }
        } finally {
            closeDatabaseAfterWork(
                scope = scope,
                db = db,
                store = store,
                onBeforeJoin = { withContext(mainDisp) { store.onCleared() } },
            )
            Dispatchers.resetMain()
            mainExec.shutdownNow()
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun savedRecordingWithPipEnabledStaysPlayingOnBackgroundThenPausesOnceOnPipClose() =
        withSavedRecordingStore { store, engine ->
            val callbacks = AtomicInteger(0)
            store.hostLifecycle.onSavedRecordingBackgroundPipEnded = { callbacks.incrementAndGet() }

            store.onBackgroundStop(keepLiveAudioAlive = false, keepPictureInPicture = true)
            assertEquals("eligible saved recording PiP must NOT pause on background entry", 0, engine.slot0.pauses.get())
            assertTrue(store.hostLifecycle.savedRecordingPipActive)
            assertEquals(0, store.hostLifecycle.backgroundPipEndedRevision.value)
            assertEquals(0, callbacks.get())

            val ownerToken = store.currentSavedRecordingPipToken()
            assertTrue("active saved recording PiP must own a non-zero token", ownerToken != 0L)
            // C-M19: Null wildcard must NOT stop an active saved-recording PiP session owning a token.
            store.onPictureInPictureStoppedWhileBackgrounded()
            assertEquals("null wildcard must be ignored while saved recording PiP owns a token", 0, engine.slot0.pauses.get())
            assertTrue(store.hostLifecycle.savedRecordingPipActive)

            store.onPictureInPictureStoppedWhileBackgrounded(ownerToken)
            assertEquals("closing PiP in background must pause saved recording once", 1, engine.slot0.pauses.get())
            assertFalse(store.hostLifecycle.savedRecordingPipActive)
            assertEquals(1, store.hostLifecycle.backgroundPipEndedRevision.value)
            assertEquals(1, callbacks.get())

            // Duplicate stop callback must be idempotent (single pause + single progress-save signal).
            store.onPictureInPictureStoppedWhileBackgrounded(ownerToken)
            assertEquals(1, engine.slot0.pauses.get())
            assertEquals(1, store.hostLifecycle.backgroundPipEndedRevision.value)
            assertEquals(1, callbacks.get())
        }

    @Test
    fun savedRecordingWithoutPipPausesImmediatelyOnBackgroundToProtectPrivacy() =
        withSavedRecordingStore { store, engine ->
            store.onBackgroundStop(keepLiveAudioAlive = false, keepPictureInPicture = false)
            assertEquals("non-PiP background must immediately pause saved recording", 1, engine.slot0.pauses.get())
            assertFalse(store.hostLifecycle.savedRecordingPipActive)
            assertEquals(0, store.hostLifecycle.backgroundPipEndedRevision.value)

            store.onPictureInPictureStoppedWhileBackgrounded()
            assertEquals("subsequent PiP stop must not pause a second time", 1, engine.slot0.pauses.get())
        }

    @Test
    fun savedRecordingPipDeniedOnTvDeviceParentalLockKidsProfileCastOrDvrDisabled() {
        val blockers = listOf<Pair<String, (MainUiState) -> MainUiState>>(
            "tvDevice" to { it.copy(isTvDevice = true) },
            "parentalLocked" to { it.copy(parent = ParentRules(enabled = true, unlocked = false)) },
            "kidsProfile" to {
                it.copy(
                    activeProfile = UserProfileEntity(
                        id = "kids-profile",
                        name = "Kids",
                        isKidsProfile = true,
                    ),
                )
            },
            "casting" to { it.copy(cast = CastSessionUiState(connectionState = CastConnectionState.CONNECTED)) },
            "dvrDisabled" to { it.copy(enabledModules = EnabledAppModules(iptvLive = true, dvrRecordings = false)) },
        )
        for ((label, mutate) in blockers) {
            withSavedRecordingStore { store, engine ->
                store.uiStateHolder.update(mutate)
                store.onBackgroundStop(keepLiveAudioAlive = false, keepPictureInPicture = true)
                assertEquals("blocker=$label must pause immediately on background", 1, engine.slot0.pauses.get())
                assertFalse("blocker=$label must not mark savedRecordingPipActive", store.hostLifecycle.savedRecordingPipActive)
            }
        }
    }

    @Test
    fun returningToForegroundKeepsPlaybackRunningAndClearsPipFlag() =
        withSavedRecordingStore { store, engine ->
            store.onBackgroundStop(keepLiveAudioAlive = false, keepPictureInPicture = true)
            assertEquals(0, engine.slot0.pauses.get())
            assertTrue(store.hostLifecycle.savedRecordingPipActive)

            store.onForegroundStart()
            assertEquals("returning to foreground must keep PiP recording playing", 0, engine.slot0.pauses.get())
            assertFalse(store.hostLifecycle.savedRecordingPipActive)

            // Late stop notification after foreground restoration must be ignored.
            store.onPictureInPictureStoppedWhileBackgrounded()
            assertEquals(0, engine.slot0.pauses.get())
        }

    @Test
    fun latePipCloseEventForOldGenerationDoesNotPauseNewlyStartedRecording() =
        withSavedRecordingStore { store, engine ->
            val gen1 = store.hostLifecycle.pipPlaybackGeneration
            store.onBackgroundStop(keepLiveAudioAlive = false, keepPictureInPicture = true)
            assertEquals(0, engine.slot0.pauses.get())
            assertEquals(gen1, store.hostLifecycle.savedRecordingPipGeneration)

            // User returns and starts a second recording (advancing generation), then backgrounds with PiP.
            store.onForegroundStart()
            store.setSavedRecordingOpen(false)
            store.setSavedRecordingOpen(true)
            val gen2 = store.hostLifecycle.pipPlaybackGeneration
            assertTrue("starting a new recording must advance pipPlaybackGeneration", gen2 > gen1)

            store.onBackgroundStop(keepLiveAudioAlive = false, keepPictureInPicture = true)
            assertEquals(0, engine.slot0.pauses.get())
            assertTrue(store.hostLifecycle.savedRecordingPipActive)

            // Late close callback from gen1 must NOT pause gen2.
            store.hostLifecycle.onPictureInPictureStoppedWhileBackgrounded(generation = gen1)
            assertEquals("stale generation callback must not pause newly started recording", 0, engine.slot0.pauses.get())
            assertTrue(store.hostLifecycle.savedRecordingPipActive)
            assertEquals(0, store.hostLifecycle.backgroundPipEndedRevision.value)

            // Matching generation close callback pauses gen2 once and bumps revision.
            store.hostLifecycle.onPictureInPictureStoppedWhileBackgrounded(generation = gen2)
            assertEquals(1, engine.slot0.pauses.get())
            assertFalse(store.hostLifecycle.savedRecordingPipActive)
            assertEquals(1, store.hostLifecycle.backgroundPipEndedRevision.value)
        }
}
