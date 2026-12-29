package com.dialbird.app.ui.settings

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocusable
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import com.dialbird.app.DialbirdStore
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.TrackType
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.sports.EspnFetchSnapshot
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.PlatformUiBridge
import com.dialbird.app.ui.ProvidePlatformBackHost
import com.dialbird.app.ui.dialbirdRepeatCount
import com.dialbird.app.ui.resetJvmKeyRepeatState
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.vm.core.EspnFetcher
import com.dialbird.app.vm.core.JvmStorePlatformHost
import com.dialbird.shared.ui.generated.resources.*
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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.jetbrains.compose.resources.getString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class ParentPinDialogTest {

    @Before
    fun setUpKeys() = resetJvmKeyRepeatState()

    @After
    fun tearDownKeys() = resetJvmKeyRepeatState()

    @Test
    fun tvCreateFlowRestoresFocusToDigitOneOnConfirmAndMismatch() = withTestStore { store ->
        runComposeUiTest {
            val continueLbl = runBlocking { getString(Res.string.common_continue) }
            val saveLbl = runBlocking { getString(Res.string.parental_save_pin) }
            val mismatchErr = runBlocking { getString(Res.string.parental_pins_must_match) }
            val confirmHeader = runBlocking { getString(Res.string.parental_confirm_pin_label) }
            var dismissals = 0

            setContent {
                CompositionLocalProvider(
                    LocalIsTvDevice provides true,
                    LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        ProvidePlatformBackHost {
                            ParentPinDialog(store = store, create = true) { dismissals++ }
                        }
                    }
                }
            }
            waitForIdle()

            val one = onNode(hasText("1") and isFocusable())
            one.assertIsFocused()

            // Enter 1234 and advance to confirmation step.
            "1234".forEach { onNodeWithText(it.toString()).performClick() }
            waitForIdle()
            onNodeWithText(continueLbl).assertIsEnabled().performClick()
            waitForIdle()

            onNodeWithText(confirmHeader).assertIsDisplayed()
            // P1-13: Focus must return to digit '1' on the confirmation step.
            one.assertIsFocused()

            // Enter mismatched PIN 5678 and click Save -> resets to step 1 and restores focus to '1'.
            "5678".forEach { onNodeWithText(it.toString()).performClick() }
            waitForIdle()
            onNodeWithText(saveLbl).assertIsEnabled().performClick()
            waitForIdle()

            onNodeWithText(mismatchErr).assertIsDisplayed()
            onNodeWithText(continueLbl).assertIsDisplayed().assertIsNotEnabled()
            one.assertIsFocused()
            assertEquals(0, dismissals)
        }
    }

    @OptIn(InternalComposeUiApi::class)
    @Test
    fun tvEighthDigitMovesFocusToSubmitAndIgnoresHeldRepeatsFromFooter() = withTestStore { store ->
        runComposeUiTest {
            val continueLbl = runBlocking { getString(Res.string.common_continue) }
            val cancelLbl = runBlocking { getString(Res.string.common_cancel) }
            val closeLbl = runBlocking { getString(Res.string.common_close) }

            setContent {
                CompositionLocalProvider(
                    LocalIsTvDevice provides true,
                    LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        ProvidePlatformBackHost {
                            ParentPinDialog(store = store, create = true) {}
                        }
                    }
                }
            }
            waitForIdle()

            // Send an initial hardware key press followed by a held repeat while focus is on footer Cancel.
            onNodeWithText(cancelLbl).performKeyInput {
                pressKey(Key.Two)
            }
            // Mark Key.Two held in the JVM key-repeat tracker so the next KeyDown arrives with repeatCount == 1
            // without tripping Compose KeyInjectionScope's duplicate-keyDown guard.
            assertEquals(0, KeyEvent(key = Key.Two, type = KeyEventType.KeyDown).dialbirdRepeatCount)
            onNodeWithText(cancelLbl).performKeyInput {
                pressKey(Key.Two) // Held repeat (repeatCount == 1) -> must be ignored; KeyUp clears tracker
            }
            waitForIdle()
            // Only 1 digit entered so far -> Continue remains disabled (< 4 digits).
            onNodeWithText(continueLbl).assertIsNotEnabled()

            onNodeWithText(closeLbl).performKeyInput {
                pressKey(Key.Three)
                pressKey(Key.Four)
            }
            waitForIdle()
            // 3 digits entered -> Continue still disabled.
            onNodeWithText(continueLbl).assertIsNotEnabled()

            onNodeWithText(closeLbl).performKeyInput {
                pressKey(Key.Five)
            }
            waitForIdle()
            // 4 digits entered -> Continue is now enabled.
            onNodeWithText(continueLbl).assertIsEnabled()

            // Enter 4 more digits to hit the 8-digit cap -> digit keys disable and focus moves to Continue.
            repeat(4) { onNodeWithText("1").performClick() }
            waitForIdle()
            onNodeWithText("1").assertIsNotEnabled()
            onNodeWithText(continueLbl).assertIsFocused()
        }
    }

    @Test
    fun biometricUnlockTracksBusyAndRefusesDismissWhenStoreStaysLocked() = withTestStore(
        configurePrefs = { prefs ->
            prefs.edit(commit = true) {
                putBoolean("biometric_parental_enabled", true)
            }
        },
        seedPin = "1234",
    ) { store ->
        runComposeUiTest {
            val useBioLbl = runBlocking { getString(Res.string.parental_use_biometrics) }
            val bioUnavailableErr = runBlocking { getString(Res.string.parental_biometric_unavailable) }
            var launchCount = 0
            var pendingSuccess: (() -> Unit)? = null
            var pendingCancelled: (() -> Unit)? = null
            var dismissals = 0

            val fakeBridge = object : PlatformUiBridge {
                override fun isBiometricParentalAvailable(): Boolean = true
                override fun launchBiometricPrompt(
                    title: String,
                    subtitle: String,
                    onSuccess: () -> Unit,
                    onKeyInvalidated: () -> Unit,
                    onFailure: (String?) -> Unit,
                    onCancelled: () -> Unit,
                ) {
                    launchCount++
                    pendingSuccess = onSuccess
                    pendingCancelled = onCancelled
                }
            }

            setContent {
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalDialbirdPlatformUi provides fakeBridge,
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        ProvidePlatformBackHost {
                            ParentPinDialog(store = store, create = false) { dismissals++ }
                        }
                    }
                }
            }

            waitUntil(timeoutMillis = 5_000) {
                onAllNodesWithText(useBioLbl).fetchSemanticsNodes().isNotEmpty()
            }

            // 1. While host is backgrounded (isHostForeground == false), biometric button disables while busy,
            //    and store.unlockParentalWithBiometric() refuses to unlock -> dialog stays open with error.
            onNodeWithText(useBioLbl).assertIsEnabled().performClick()
            waitForIdle()
            assertEquals(1, launchCount)
            onNodeWithText(useBioLbl).assertIsNotEnabled()

            runOnIdle { pendingSuccess?.invoke() }
            waitForIdle()
            assertFalse(store.uiState.value.parent.unlocked)
            assertEquals(0, dismissals)
            onNodeWithText(bioUnavailableErr).assertIsDisplayed()
            onNodeWithText(useBioLbl).assertIsEnabled()

            // 1b. H57: Cancelling the biometric prompt must clear busy without showing an error so dialog stays interactive.
            onNodeWithText(useBioLbl).performClick()
            waitForIdle()
            assertEquals(2, launchCount)
            onNodeWithText(useBioLbl).assertIsNotEnabled()
            runOnIdle { pendingCancelled?.invoke() }
            waitForIdle()
            onNodeWithText(useBioLbl).assertIsEnabled()
            assertEquals(0, dismissals)

            // 2. Once foregrounded, biometric unlock succeeds and dismisses the dialog.
            runOnIdle { store.onForegroundStart() }
            waitForIdle()
            onNodeWithText(useBioLbl).performClick()
            waitForIdle()
            assertEquals(3, launchCount)
            onNodeWithText(useBioLbl).assertIsNotEnabled()

            runOnIdle { pendingSuccess?.invoke() }
            waitForIdle()
            assertTrue(store.uiState.value.parent.unlocked)
            assertEquals(1, dismissals)
        }
    }

    private fun withTestStore(
        configurePrefs: (InMemoryPreferencesStore) -> Unit = {},
        seedPin: String? = null,
        block: (DialbirdStore) -> Unit,
    ) {
        val prevLocale = Locale.getDefault()
        val mainExecutor: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "dialbird-parent-pin-test") }
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        var mainSet = false
        var tempDir: File? = null
        var db: DialbirdDatabase? = null
        var parentScope: CoroutineScope? = null
        var store: DialbirdStore? = null
        try {
            Locale.setDefault(Locale.ENGLISH)
            Dispatchers.setMain(mainDispatcher)
            mainSet = true
            val createdDir = Files.createTempDirectory("dialbird-parent-pin-").toFile().also { tempDir = it }
            val openedDb = DialbirdDatabase.buildJvmDatabase(createdDir.resolve("dialbird.db")).also { db = it }
            val activeScope = CoroutineScope(SupervisorJob() + mainDispatcher).also { parentScope = it }
            val prefs = InMemoryPreferencesStore().apply {
                edit(commit = true) {
                    putBoolean("onboarding_completed", true)
                    putBoolean("sync_on_launch", false)
                    putBoolean("bg_sync_enabled", false)
                }
                configurePrefs(this)
            }
            val parental = ParentalControls(prefs)
            if (seedPin != null) {
                parental.setPin(seedPin)
            }
            val createdStore = DialbirdStore(
                parentScope = activeScope,
                prefs = prefs,
                parental = parental,
                secretStore = InMemorySecretStore(),
                dbProvider = { openedDb },
                playbackEngine = noOpPlaybackEngine(),
                storePlatform = JvmStorePlatformHost(),
                espnFetcher = noOpEspnFetcher(),
                mainImmediate = mainDispatcher,
            ).also { store = it }
            runBlocking {
                withTimeout(10_000) {
                    createdStore.uiState.first { it.hasLoadedCatalog }
                }
            }
            block(createdStore)
        } finally {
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
            Locale.setDefault(prevLocale)
        }
    }

    private fun noOpEspnFetcher(): EspnFetcher = EspnFetcher { _, _, _, _, _ ->
        EspnFetchSnapshot(
            scoreboardEventsByLeague = emptyMap(),
            teamSchedules = emptyMap(),
            allEvents = emptyList(),
            scoresStale = false,
            lastSuccessEpochSec = 0.0,
        )
    }

    private fun noOpPlaybackEngine(): PlaybackEngine = object : PlaybackEngine {
        private val listeners = CopyOnWriteArrayList<PlaybackEngineListener>()
        private val _slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
        override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots.asStateFlow()
        override fun acquireSlot(slotId: Int): PlayerSlotHandle = object : PlayerSlotHandle {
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
        override fun releaseSlot(slotId: Int) = Unit
        override fun supportsSoftwareVideoDecoder(): Boolean = false
        override fun recommendedMaxMultiViewSlots(): Int = 2
        override fun addListener(listener: PlaybackEngineListener) { listeners.addIfAbsent(listener) }
        override fun removeListener(listener: PlaybackEngineListener) { listeners.remove(listener) }
    }
}
