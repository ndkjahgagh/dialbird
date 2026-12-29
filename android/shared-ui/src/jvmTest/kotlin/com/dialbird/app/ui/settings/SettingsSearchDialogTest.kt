package com.dialbird.app.ui.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.data.config.EnabledAppModules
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
import com.dialbird.app.ui.collectAsStateMultiplatform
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
import java.util.concurrent.Executors

@OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
class SettingsSearchDialogTest {

    @Before
    fun setUpKeys() = resetJvmKeyRepeatState()

    @After
    fun tearDownKeys() = resetJvmKeyRepeatState()

    @Test
    fun everySettingTargetMapsToValidCardIdAndNonBlankZeroArgLabel() {
        val prevLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.ENGLISH)
            val validCards = SettingsCardId.entries.toSet()
            for (target in SettingTarget.entries) {
                assertTrue(
                    "Target ${target.name} must map to a valid SettingsCardId",
                    target.cardId in validCards,
                )
                assertEquals(
                    "Backwards-compatible card index must match cardId.gridIndex for ${target.name}",
                    target.cardId.gridIndex,
                    target.card,
                )
                val label = runBlocking { getString(target.label) }
                assertTrue("Label for ${target.name} must not be blank", label.isNotBlank())
                assertFalse(
                    "Label for ${target.name} must be a 0-arg string (got '$label')",
                    label.contains("%1$") || label.contains("%s") || label.contains("%d"),
                )
            }
        } finally {
            Locale.setDefault(prevLocale)
        }
    }

    @Test
    fun globalTimeTargetsStayAvailableWithoutIptvLiveAndPlatformTargetsGateCorrectly() {
        val plexOnly = EnabledAppModules(
            iptvLive = false,
            iptvVod = false,
            dvrRecordings = false,
            jellyfin = false,
            plex = true,
        )
        // P1-11: Global clock/time-format/timezone preferences stay searchable without IPTV Live.
        assertTrue(SettingTarget.TimeFormat.available(plexOnly))
        assertTrue(SettingTarget.TimeZone.available(plexOnly))
        assertTrue(SettingTarget.Clock.available(plexOnly))

        // IPTV-Live-only settings stay hidden when IPTV Live is disabled.
        assertFalse(SettingTarget.Preview.available(plexOnly))
        assertFalse(SettingTarget.Buffer.available(plexOnly))
        assertFalse(SettingTarget.Timeshift.available(plexOnly))
        assertFalse(SettingTarget.SmbDvr.available(plexOnly))
        assertFalse(SettingTarget.JellyfinConnect.available(plexOnly))

        // The same toggle is present on phones/tablets and desktop, but absent on TV.
        val background = SettingTarget.BackgroundAudio
        assertTrue(background.available(plexOnly, isAndroidPlatform = true, isTvDevice = false))
        assertTrue(background.available(plexOnly, isAndroidPlatform = false, isTvDevice = false))
        assertFalse(background.available(plexOnly, isTvDevice = true))
        assertTrue(background.matches("Translated label", "background"))
        assertTrue(background.matches("Translated label", "audio"))

        // Plex targets remain available when Plex is enabled and hide when Plex is disabled.
        assertTrue(SettingTarget.PlexSignIn.available(plexOnly))
        assertTrue(SettingTarget.PlexSmb.available(plexOnly))
        assertTrue(SettingTarget.Captions.available(plexOnly))
        assertFalse(SettingTarget.Captions.available(plexOnly.copy(plex = false)))

        // Android-HAL-only controls hide on non-Android platforms (Desktop).
        assertFalse(SettingTarget.EngineDefault.available(plexOnly, isAndroidPlatform = false))
        assertFalse(SettingTarget.DolbyVision.available(plexOnly, isAndroidPlatform = false))
        assertFalse(SettingTarget.TrueHd.available(plexOnly, isAndroidPlatform = false))
        assertTrue(SettingTarget.EngineDefault.available(plexOnly, isAndroidPlatform = true))
        assertTrue(SettingTarget.DolbyVision.available(plexOnly, isAndroidPlatform = true))
        assertTrue(SettingTarget.TrueHd.available(plexOnly, isAndroidPlatform = true))
    }

    @Test
    fun settingsSearchDialogFiltersShowsUnavailableErrorAndDispatchesSelection() = runComposeUiTest {
        val prevLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.ENGLISH)
            val use24hLabel = runBlocking { getString(Res.string.settings_use_24h_title) }
            val unavailableMsg = runBlocking { getString(Res.string.settings_target_unavailable) }
            var query by mutableStateOf("")
            var unavailable by mutableStateOf(false)
            val selected = mutableListOf<SettingTarget>()

            setContent {
                CompositionLocalProvider(LocalIsTvDevice provides false) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        ProvidePlatformBackHost {
                            SettingsSearchDialog(
                                modules = EnabledAppModules(iptvLive = false, plex = true),
                                passthrough = false,
                                query = query,
                                unavailable = unavailable,
                                onQuery = { query = it; unavailable = false },
                                onSelect = { selected += it },
                                onDismiss = {},
                                isAndroidPlatform = false,
                            )
                        }
                    }
                }
            }
            waitForIdle()

            onNode(hasSetTextAction()).performTextInput("24")
            waitForIdle()
            onNodeWithText(use24hLabel).assertIsDisplayed().performClick()
            waitForIdle()
            assertEquals(listOf(SettingTarget.TimeFormat), selected)

            unavailable = true
            waitForIdle()
            onNodeWithText(unavailableMsg).assertIsDisplayed()
        } finally {
            Locale.setDefault(prevLocale)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun settingsScreenTouchAndTvSearchJumpsArriveWithoutUnavailableError() {
        val prevLocale = Locale.getDefault()
        val mainExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "dialbird-settings-search-test") }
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
            val createdDir = Files.createTempDirectory("dialbird-settings-search-").toFile().also { tempDir = it }
            val openedDb = DialbirdDatabase.buildJvmDatabase(createdDir.resolve("dialbird.db")).also { db = it }
            val activeScope = CoroutineScope(SupervisorJob() + mainDispatcher).also { parentScope = it }
            val prefs = InMemoryPreferencesStore().apply {
                edit(commit = true) {
                    putBoolean("onboarding_completed", true)
                    putBoolean("sync_on_launch", false)
                    putBoolean("bg_sync_enabled", false)
                }
            }
            val createdStore = DialbirdStore(
                parentScope = activeScope,
                prefs = prefs,
                parental = ParentalControls(prefs),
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

            val searchPillLabel = runBlocking { getString(Res.string.settings_search_controls) }
            val use24hLabel = runBlocking { getString(Res.string.settings_use_24h_title) }
            val startupCacheLabel = runBlocking { getString(Res.string.settings_startup_cache_title) }
            val backgroundLabel = runBlocking { getString(SettingTarget.BackgroundAudio.label) }
            val unavailableLabel = runBlocking { getString(Res.string.settings_target_unavailable) }
            var tvMode by mutableStateOf(false)
            val touchModeManager = object : InputModeManager {
                override val inputMode: InputMode = InputMode.Touch
                override fun requestInputMode(inputMode: InputMode): Boolean = false
            }
            val keyboardModeManager = object : InputModeManager {
                override val inputMode: InputMode = InputMode.Keyboard
                override fun requestInputMode(inputMode: InputMode): Boolean = false
            }

            runComposeUiTest {
                setContent {
                    val st by createdStore.uiState.collectAsStateMultiplatform()
                    val bridge = remember { object : PlatformUiBridge {} }
                    CompositionLocalProvider(
                        LocalIsTvDevice provides tvMode,
                        LocalInputModeManager provides if (tvMode) keyboardModeManager else touchModeManager,
                        LocalDialbirdPlatformUi provides bridge,
                    ) {
                        DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                            ProvidePlatformBackHost {
                                Box(Modifier.size(width = 1280.dp, height = 900.dp)) {
                                    SettingsScreen(
                                        state = st.copy(isTvDevice = tvMode),
                                        viewModel = createdStore,
                                        isPhoneCompact = false,
                                    )
                                }
                            }
                        }
                    }
                }
                waitForIdle()

                val dialogSearchField = hasSetTextAction() and hasAnyAncestor(isDialog())

                // 1. Touch mode: jump scrolls + brings TimeFormat into view without failing on requestFocus().
                onNodeWithText(searchPillLabel).performClick()
                waitForIdle()
                onNode(dialogSearchField).performTextInput(use24hLabel)
                waitForIdle()
                onNode(hasText(use24hLabel) and hasAnyAncestor(isDialog()) and !hasSetTextAction()).performClick()
                waitUntil(timeoutMillis = 5_000) {
                    onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() &&
                        onAllNodesWithText(use24hLabel).fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithText(unavailableLabel).assertDoesNotExist()
                onNodeWithText(use24hLabel).assertIsDisplayed()

                onNodeWithText(searchPillLabel).performClick()
                waitForIdle()
                onNode(dialogSearchField).performTextInput("background audio")
                waitForIdle()
                onNode(hasText(backgroundLabel) and hasAnyAncestor(isDialog()) and !hasSetTextAction()).performClick()
                waitUntil(timeoutMillis = 5_000) {
                    onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() &&
                        onAllNodesWithText(backgroundLabel).fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithText(unavailableLabel).assertDoesNotExist()
                onNodeWithText(backgroundLabel).assertIsDisplayed()

                // 2. TV mode: jump back up to StartupCache (card 3) and assert focus lands on the target row.
                // On TV, ClubhouseTextField starts in Browse Mode (readOnly = true, no SetText) until activated via Enter.
                tvMode = true
                waitForIdle()
                onNodeWithText(searchPillLabel).performClick()
                waitUntil(timeoutMillis = 5_000) {
                    onAllNodes(isFocused() and hasAnyAncestor(isDialog())).fetchSemanticsNodes().isNotEmpty()
                }
                onNode(isFocused() and hasAnyAncestor(isDialog())).performKeyInput { pressKey(Key.Enter) }
                waitForIdle()
                onNode(dialogSearchField).performTextInput(startupCacheLabel)
                waitForIdle()
                onNode(hasText(startupCacheLabel) and hasAnyAncestor(isDialog()) and !hasSetTextAction()).performClick()
                waitUntil(timeoutMillis = 5_000) {
                    onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() &&
                        onAllNodes(hasText(startupCacheLabel) and isFocused()).fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithText(unavailableLabel).assertDoesNotExist()
                onNodeWithText(startupCacheLabel).assertIsDisplayed().assertIsFocused()
            }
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
