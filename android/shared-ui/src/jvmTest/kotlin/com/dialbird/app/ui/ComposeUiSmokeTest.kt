package com.dialbird.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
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
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.mapping.CountryFilterMode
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
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.HybridTvOledPalette
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.vm.core.EspnFetcher
import com.dialbird.app.vm.core.JvmStorePlatformHost
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.channels
import com.dialbird.shared.ui.generated.resources.common_syncing_clock
import com.dialbird.shared.ui.generated.resources.dialbird_mark
import com.dialbird.shared.ui.generated.resources.guide_outside_catchup_window
import com.dialbird.shared.ui.generated.resources.nav_tv_guide
import com.dialbird.shared.ui.generated.resources.plex_sans_bold
import com.dialbird.shared.ui.generated.resources.plex_sans_medium
import com.dialbird.shared.ui.generated.resources.plex_sans_regular
import com.dialbird.shared.ui.generated.resources.plex_sans_semibold
import com.dialbird.shared.ui.generated.resources.settings_country_filter_title
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.jetbrains.compose.resources.getPluralString
import org.jetbrains.compose.resources.getString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class ComposeUiSmokeTest {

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

    @Test
    fun allSevenLocalesResolveComposeResourcesCleanly() = runBlocking {
        // Verify drawable & font accessors are generated cleanly in Res.
        assertNotNull(Res.drawable.dialbird_mark)
        assertNotNull(Res.font.plex_sans_regular)
        assertNotNull(Res.font.plex_sans_medium)
        assertNotNull(Res.font.plex_sans_semibold)
        assertNotNull(Res.font.plex_sans_bold)

        val originalLocale = Locale.getDefault()
        val tags = listOf("en", "es", "zh-CN", "hi", "ar", "pt-BR", "fr")
        val resolvedGuideLabels = LinkedHashMap<String, String>()
        try {
            for (tag in tags) {
                Locale.setDefault(Locale.forLanguageTag(tag))
                val guide = getString(Res.string.nav_tv_guide)
                val countryTitle = getString(Res.string.settings_country_filter_title)
                val apostropheString = getString(Res.string.guide_outside_catchup_window)
                val formatted = getString(Res.string.common_syncing_clock, "12:00")
                val pluralOne = getPluralString(Res.plurals.channels, 1, 1)
                val pluralFive = getPluralString(Res.plurals.channels, 5, 5)

                assertTrue("$tag nav_tv_guide blank", guide.isNotBlank())
                assertTrue("$tag settings_country_filter_title blank", countryTitle.isNotBlank())
                assertTrue("$tag guide_outside_catchup_window blank", apostropheString.isNotBlank())
                assertFalse("$tag leaked literal \\' escape: $apostropheString", apostropheString.contains("\\'"))
                assertTrue("$tag formatted string missing arg: $formatted", formatted.contains("12:00"))
                assertTrue("$tag plural(1) missing arg: $pluralOne", pluralOne.contains("1"))
                assertTrue("$tag plural(5) missing arg: $pluralFive", pluralFive.contains("5"))

                resolvedGuideLabels[tag] = guide
            }

            // Confirm regional resources (-rCN / -rBR) and non-English locales resolve distinct strings.
            assertEquals("TV Guide", resolvedGuideLabels["en"])
            assertEquals("电视指南", resolvedGuideLabels["zh-CN"])
            assertEquals("Guia de TV", resolvedGuideLabels["pt-BR"])
            assertEquals("Guide TV", resolvedGuideLabels["fr"])
            assertNotEquals(resolvedGuideLabels["en"], resolvedGuideLabels["es"])
            assertNotEquals(resolvedGuideLabels["en"], resolvedGuideLabels["hi"])
            assertNotEquals(resolvedGuideLabels["en"], resolvedGuideLabels["ar"])

            // Arabic CLDR 6-form plural resolution check.
            Locale.setDefault(Locale.forLanguageTag("ar"))
            for (qty in listOf(0, 1, 2, 3, 11, 100)) {
                val arPlural = getPluralString(Res.plurals.channels, qty, qty)
                assertTrue("ar plural($qty) blank", arPlural.isNotBlank())
            }
        } finally {
            Locale.setDefault(originalLocale)
        }
    }

    @Test
    fun watchNowHomeAndDialbirdRootRenderOnJvmHeadlessUiTest() = runComposeUiTest {
        val originalLocale = Locale.getDefault()
        val mainExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "dialbird-ui-smoke-main") }
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        var tempDir: java.io.File? = null
        var db: DialbirdDatabase? = null
        var parentScope: CoroutineScope? = null
        var store: DialbirdStore? = null
        try {
            Locale.setDefault(Locale.ENGLISH)
            Dispatchers.setMain(mainDispatcher)
            val createdDir = Files.createTempDirectory("dialbird-shared-ui-smoke-").toFile().also { tempDir = it }
            val openedDb = DialbirdDatabase.buildJvmDatabase(createdDir.resolve("dialbird.db")).also { db = it }
            val activeScope = CoroutineScope(SupervisorJob() + mainDispatcher).also { parentScope = it }
            runBlocking {
                openedDb.playlistSourceDao().upsert(
                    PlaylistSourceEntity(
                        id = "src-smoke",
                        name = "Example Source",
                        sourceType = SourceType.M3U_PLAYLIST.name,
                        classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
                        maxConnections = 2,
                        enabled = true,
                    ),
                )
                openedDb.channelDao().insertBatch(
                    listOf(
                        ChannelEntity(
                            channelId = "ch-news-1",
                            sourceId = "src-smoke",
                            streamRef = "https://example.invalid/live/news1.m3u8",
                            title = "Example News HD",
                            visibility = "visible",
                        ),
                    ),
                )
            }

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
            val createdStore = DialbirdStore(
                parentScope = activeScope,
                prefs = prefs,
                parental = ParentalControls(prefs),
                secretStore = InMemorySecretStore(),
                dbProvider = { openedDb },
                playbackEngine = StubPlaybackEngine(),
                storePlatform = JvmStorePlatformHost(),
                espnFetcher = noOpEspn,
                mainImmediate = mainDispatcher,
            )
            store = createdStore

            runBlocking {
                withTimeout(10_000) {
                    createdStore.uiState.first { st ->
                        st.visibleChannels.any { it.channelId == "ch-news-1" }
                    }
                }
            }
            createdStore.setCountryFilterMode(CountryFilterMode.EXCLUDE_SELECTED)
            assertEquals(CountryFilterMode.EXCLUDE_SELECTED, createdStore.uiState.value.countryFilterMode)

            setContent {
                val st by createdStore.uiState.collectAsStateMultiplatform()
                val focusRequester = remember { FocusRequester() }
                val bridge = remember { object : PlatformUiBridge {} }
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalDialbirdPlatformUi provides bridge,
                ) {
                    DialbirdAppTheme(palette = HybridTvOledPalette, locale = Locale.ENGLISH) {
                        Box(Modifier.size(width = 1280.dp, height = 720.dp)) {
                            WatchNowHomeScreen(
                                state = st,
                                viewModel = createdStore,
                                entryFocus = focusRequester,
                            )
                        }
                    }
                }
            }

            waitUntil(timeoutMillis = 5_000) {
                onAllNodesWithText("Example News HD", substring = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithText("Example News HD", substring = true).assertIsDisplayed()

            createdStore.selectSection(NavSection.TV_GUIDE)
            setContent {
                val bridge = remember { object : PlatformUiBridge {} }
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalDialbirdPlatformUi provides bridge,
                ) {
                    DialbirdAppTheme(palette = HybridTvOledPalette, locale = Locale.ENGLISH) {
                        Box(Modifier.size(width = 1280.dp, height = 720.dp)) {
                            DialbirdRootApp(viewModel = createdStore)
                        }
                    }
                }
            }

            waitUntil(timeoutMillis = 5_000) {
                onAllNodesWithText("TV Guide", substring = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }
            onAllNodesWithText("TV Guide", substring = true)[0].assertExists()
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
}
