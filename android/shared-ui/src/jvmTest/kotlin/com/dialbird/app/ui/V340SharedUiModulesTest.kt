package com.dialbird.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.PlexUiState
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.MultiViewBudget
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.TrackType
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexMediaStream
import com.dialbird.app.plex.PlexMediaVersion
import com.dialbird.app.sports.EspnFetchSnapshot
import com.dialbird.app.ui.guide.TvGuideScreen
import com.dialbird.app.OnboardingStepKind
import com.dialbird.app.resolveOnboardingSteps
import com.dialbird.app.ui.settings.SettingsScreen
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.vod.PlexQuickSignInCard
import com.dialbird.app.ui.vod.plexFormatBadges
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

@OptIn(ExperimentalTestApi::class)
class V340SharedUiModulesTest {

    @Test
    fun navPolicyStrictlyGatesTvAndHandheldSectionsByEnabledModules() {
        val plexOnly = EnabledAppModules(
            iptvLive = false,
            sportsHub = true,
            dvrRecordings = true,
            iptvVod = false,
            plex = true,
            jellyfin = false,
            pinPlexRail = false,
        )
        assertTrue(plexOnly.isPlexOnly)
        assertFalse(plexOnly.effectiveSports)
        assertFalse(plexOnly.effectiveDvr)
        assertTrue(plexOnly.hasAnyVod)

        val tvState = MainUiState(
            isTvDevice = true,
            enabledModules = plexOnly,
            modulesConfigured = true,
            multiViewBudget = MultiViewBudget(2, 4, 2, true, emptyList()),
        )
        val tvSections = DialbirdNavPolicy.tvSectionsFor(tvState)
        assertEquals(listOf(NavSection.HOME, NavSection.VOD_LIBRARY, NavSection.SETTINGS), tvSections)
        assertEquals(NavSection.VOD_LIBRARY, DialbirdNavPolicy.rootSectionFor(tvState, tvSections))
        assertEquals(Res.string.plex_label, DialbirdNavPolicy.navLabelRes(NavSection.VOD_LIBRARY, plexOnly))

        val handheldState = tvState.copy(isTvDevice = false)
        val handheldSections = DialbirdNavPolicy.handheldSectionsFor(handheldState)
        assertEquals(listOf(NavSection.VOD_LIBRARY, NavSection.SETTINGS), handheldSections)
        assertEquals(NavSection.VOD_LIBRARY, DialbirdNavPolicy.rootSectionFor(handheldState, handheldSections = handheldSections))
        val phoneLayout = DialbirdNavPolicy.phoneBottomLayoutFor(
            handheldSections = handheldSections,
            showCastOption = false,
            canSync = false,
            iptvLive = false,
        )
        assertEquals(listOf(NavSection.VOD_LIBRARY, NavSection.SETTINGS), phoneLayout.bottomTabs)
        assertFalse(phoneLayout.showMoreButton)

        // Parental replay lock hides VOD_LIBRARY even when Plex is enabled
        val lockedState = tvState.copy(parent = ParentRules(enabled = true, unlocked = false, lockReplays = true))
        assertFalse(NavSection.VOD_LIBRARY in DialbirdNavPolicy.tvSectionsFor(lockedState))
        assertFalse(NavSection.VOD_LIBRARY in DialbirdNavPolicy.handheldSectionsFor(lockedState))
    }

    @Test
    fun navPolicyAllowsIptvWithoutSportsOrDvr() {
        val liveOnly = EnabledAppModules(
            iptvLive = true,
            sportsHub = false,
            dvrRecordings = false,
            iptvVod = false,
            plex = false,
            jellyfin = false,
        )
        val state = MainUiState(
            isTvDevice = true,
            enabledModules = liveOnly,
            modulesConfigured = true,
            multiViewBudget = MultiViewBudget(2, 4, 2, true, emptyList()),
        )
        val tvSections = DialbirdNavPolicy.tvSectionsFor(state)
        assertEquals(
            listOf(NavSection.HOME, NavSection.TV_GUIDE, NavSection.MULTI_VIEW, NavSection.SETTINGS),
            tvSections,
        )
        assertFalse(NavSection.SPORTS in tvSections)
        assertFalse(NavSection.RECORDINGS in tvSections)
        assertFalse(NavSection.VOD_LIBRARY in tvSections)
    }

    @Test
    fun onboardingStepsSkipDisabledModulesCleanly() {
        val plexOnlySteps = resolveOnboardingSteps(
            EnabledAppModules(
                iptvLive = false,
                sportsHub = true,
                dvrRecordings = true,
                iptvVod = false,
                plex = true,
                jellyfin = false,
            ),
        )
        assertEquals(
            listOf(
                OnboardingStepKind.WELCOME,
                OnboardingStepKind.MODULES,
                OnboardingStepKind.PLEX_SIGN_IN,
            ),
            plexOnlySteps,
        )

        val liveNoSportsSteps = resolveOnboardingSteps(
            EnabledAppModules(
                iptvLive = true,
                sportsHub = false,
                dvrRecordings = true,
                iptvVod = false,
                plex = false,
                jellyfin = false,
            ),
        )
        assertEquals(
            listOf(
                OnboardingStepKind.WELCOME,
                OnboardingStepKind.MODULES,
                OnboardingStepKind.PLAYLIST,
            ),
            liveNoSportsSteps,
        )

        val allSteps = resolveOnboardingSteps(
            EnabledAppModules(
                iptvLive = true,
                sportsHub = true,
                dvrRecordings = true,
                iptvVod = true,
                plex = true,
                jellyfin = true,
            ),
        )
        assertEquals(
            listOf(
                OnboardingStepKind.WELCOME,
                OnboardingStepKind.MODULES,
                OnboardingStepKind.MARKETS,
                OnboardingStepKind.LEAGUES,
                OnboardingStepKind.TEAMS,
                OnboardingStepKind.PLEX_SIGN_IN,
                OnboardingStepKind.JELLYFIN_SIGN_IN,
                OnboardingStepKind.PLAYLIST,
            ),
            allSteps,
        )
    }

    @Test
    fun plexFormatBadgesExtract4kDvTrueHdPgsAssAndBitrate() {
        val item = PlexMediaItem(
            ratingKey = "100",
            key = "/library/metadata/100",
            type = "movie",
            title = "Avengers: Age of Ultron",
            media = listOf(
                PlexMediaVersion(
                    id = 1L,
                    bitrateKbps = 54_200,
                    width = 3840,
                    height = 2160,
                    videoCodec = "hevc",
                    audioCodec = "truehd",
                    parts = listOf(
                        PlexMediaPart(
                            id = 10L,
                            key = "/library/parts/10/file.mkv",
                            streams = listOf(
                                PlexMediaStream(
                                    id = 1L,
                                    streamType = 1,
                                    codec = "hevc",
                                    dolbyVisionProfile = 7,
                                ),
                                PlexMediaStream(
                                    id = 2L,
                                    streamType = 2,
                                    codec = "truehd",
                                    selected = true,
                                    channels = 8,
                                ),
                                PlexMediaStream(
                                    id = 3L,
                                    streamType = 3,
                                    codec = "pgs",
                                ),
                                PlexMediaStream(
                                    id = 4L,
                                    streamType = 3,
                                    codec = "ass",
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val badges = plexFormatBadges(item)
        assertTrue(badges.containsAll(listOf("4K", "DV", "TrueHD", "PGS", "ASS", "54 Mbps")))
    }

    @Test
    fun v340ComposeResourceStringsResolveCleanlyAcrossAll7Locales() = runBlocking {
        val newKeys = listOf(
            Res.string.onboarding_title_modules,
            Res.string.onboarding_modules_plex_title,
            Res.string.onboarding_title_plex_signin,
            Res.string.plex_sign_in_title,
            Res.string.plex_get_pin_btn,
            Res.string.plex_route_lan_smb,
            Res.string.plex_mode_direct_play,
            Res.string.plex_mode_direct_stream,
            Res.string.plex_download_original,
            Res.string.plex_download_qsv_1080p,
            Res.string.plex_smart_rule_next_n,
            Res.string.settings_cat_modules,
            Res.string.settings_cat_plex_av,
            Res.string.settings_modules_title,
            Res.string.settings_plex_av_title,
            Res.string.settings_av_dovi_title,
            Res.string.settings_av_force_truehd_title,
            Res.string.settings_av_libass_title,
            Res.string.settings_av_subtitle_never_burn,
            Res.string.guide_search_dialog_title,
            Res.string.guide_search_input_label,
            Res.string.guide_search_hint,
            Res.string.guide_search_no_results,
        )
        val prevLocale = Locale.getDefault()
        try {
            for (loc in DialbirdLocales.SUPPORTED) {
                Locale.setDefault(DialbirdLocales.resolveLocaleForTag(loc.tag))
                for (res in newKeys) {
                    val value = getString(res)
                    assertFalse("Blank string ${res.key} in ${loc.tag}", value.isBlank())
                    assertFalse("Invalid AAPT escape in ${res.key} (${loc.tag}): $value", value.contains("\\'"))
                }
                val formattedLatency = getString(Res.string.plex_route_latency_badge, "LAN SMB", 4)
                assertTrue("Missing latency arg in ${loc.tag}: $formattedLatency", formattedLatency.contains("4"))
                val formattedBrightness = getString(Res.string.settings_av_pgs_brightness_title, 70)
                assertTrue("Missing brightness arg in ${loc.tag}: $formattedBrightness", formattedBrightness.contains("70"))
            }
        } finally {
            Locale.setDefault(prevLocale)
        }
    }

    @Test
    fun plexQuickSignInCardDisplaysPinCodeAndTriggersStartAction() = runComposeUiTest {
        var started = 0
        val prevLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.ENGLISH)
            val getPinLabel = runBlocking { getString(Res.string.plex_get_pin_btn) }
            setContent {
                CompositionLocalProvider(LocalIsTvDevice provides false) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        Box(Modifier.size(720.dp, 540.dp)) {
                            PlexQuickSignInCard(
                                plex = PlexUiState(
                                    isSigningIn = true,
                                    pinCode = "ABCD",
                                    pinLinkUrl = "https://plex.tv/link",
                                    activeRouteTier = PlexRouteTier.LAN_SMB,
                                    preferredPlaybackMode = PlexPlaybackMode.AUTO,
                                ),
                                qrMatrixProvider = { null },
                                onStartPinAuth = { started++ },
                                onCancelPinAuth = {},
                                onConfigureManualServer = { _, _, _, _ -> },
                            )
                        }
                    }
                }
            }
            waitForIdle()
            onNodeWithText("ABCD").assertIsDisplayed()
            onNodeWithText(getPinLabel).performClick()
            waitForIdle()
            assertEquals(1, started)
        } finally {
            Locale.setDefault(prevLocale)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun tvGuideSearchShowsChannelsWithoutEpgAndSettingsShowsFullSourceErrorCallout() {
        val prevLocale = Locale.getDefault()
        val mainExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "dialbird-v340-ui-search") }
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        var mainSet = false
        var tempDir: java.io.File? = null
        var db: DialbirdDatabase? = null
        var parentScope: CoroutineScope? = null
        var store: DialbirdStore? = null
        try {
            Locale.setDefault(Locale.ENGLISH)
            Dispatchers.setMain(mainDispatcher)
            mainSet = true
            val createdDir = Files.createTempDirectory("dialbird-v340-ui-search-").toFile().also { tempDir = it }
            val openedDb = DialbirdDatabase.buildJvmDatabase(createdDir.resolve("dialbird.db")).also { db = it }
            val activeScope = CoroutineScope(SupervisorJob() + mainDispatcher).also { parentScope = it }
            runBlocking {
                openedDb.playlistSourceDao().upsert(
                    PlaylistSourceEntity(
                        id = "src-err",
                        name = "Dream4k",
                        sourceType = SourceType.M3U_PLAYLIST.name,
                        classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                        enabled = true,
                        lastSyncEpochSec = System.currentTimeMillis() / 1000L,
                        lastSyncChannelCount = 1,
                        lastSyncEpgCount = 0,
                        lastSyncError = "Connection failed (Software caused connection abort)\nLine 2 diagnostic",
                    ),
                )
                openedDb.channelDao().insertBatch(
                    listOf(
                        ChannelEntity(
                            channelId = "ch-espn-ui",
                            sourceId = "src-err",
                            streamRef = "https://cdn.example.com/live/espn.ts",
                            canonicalKey = "espn_hd",
                            title = "ESPN HD",
                            callSign = "ESPN",
                            rawGroup = "Sports",
                            bucket = "Sports",
                            visibility = "visible",
                            normBlob = "ESPN HD",
                            paddedBlob = " ESPN HD ",
                        ),
                    ),
                )
            }
            val prefs = InMemoryPreferencesStore().apply {
                edit(commit = true) {
                    putBoolean("onboarding_completed", true)
                    putBoolean("sync_on_launch", false)
                    putBoolean("bg_sync_enabled", false)
                }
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
            val noOpEngine = object : PlaybackEngine {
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
            val createdStore = DialbirdStore(
                parentScope = activeScope,
                prefs = prefs,
                parental = ParentalControls(prefs),
                secretStore = InMemorySecretStore(),
                dbProvider = { openedDb },
                playbackEngine = noOpEngine,
                storePlatform = JvmStorePlatformHost(),
                espnFetcher = noOpEspn,
                mainImmediate = mainDispatcher,
            )
            store = createdStore
            runBlocking {
                withTimeout(10_000) {
                    createdStore.uiState.first { st ->
                        st.hasLoadedCatalog && st.visibleChannels.any { it.channelId == "ch-espn-ui" }
                    }
                }
            }
            val searchBtn = runBlocking { getString(Res.string.common_search) }
            val channelsShort = runBlocking { getString(Res.string.nav_channels_short) }
            val sourcesTab = runBlocking { getString(Res.string.settings_cat_sources) }
            val expectedChannelsHeader = "$channelsShort (1)"
            var showSettings by mutableStateOf(false)

            runComposeUiTest {
                setContent {
                    val st by createdStore.uiState.collectAsStateMultiplatform()
                    val bridge = remember { object : PlatformUiBridge {} }
                    CompositionLocalProvider(
                        LocalIsTvDevice provides false,
                        LocalDialbirdPlatformUi provides bridge,
                    ) {
                        DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                            if (!showSettings) {
                                Box(Modifier.size(width = 720.dp, height = 840.dp)) {
                                    TvGuideScreen(
                                        state = st,
                                        viewModel = createdStore,
                                        isPhoneCompact = true,
                                    )
                                }
                            } else {
                                Box(Modifier.size(width = 1280.dp, height = 900.dp)) {
                                    SettingsScreen(
                                        state = st,
                                        viewModel = createdStore,
                                        isPhoneCompact = false,
                                    )
                                }
                            }
                        }
                    }
                }
                waitForIdle()
                onNodeWithText(searchBtn).performClick()
                waitForIdle()
                onNode(hasSetTextAction()).performTextInput("espn")
                waitUntil(timeoutMillis = 5_000) {
                    onAllNodesWithText(expectedChannelsHeader).fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithText(expectedChannelsHeader).assertIsDisplayed()
                assertTrue(
                    onAllNodesWithText("ESPN").fetchSemanticsNodes().size >= 2,
                )
                onNodeWithText("ESPN HD").assertDoesNotExist()

                assertTrue(
                    createdStore.uiState.value.sources.single().lastSyncError.contains("Software caused connection abort"),
                )
                showSettings = true
                waitForIdle()
                onNodeWithText(sourcesTab).performClick()
                waitUntil(timeoutMillis = 5_000) {
                    onAllNodesWithText("Software caused connection abort", substring = true).fetchSemanticsNodes().isNotEmpty()
                }
                onAllNodesWithText("Line 2 diagnostic", substring = true)[0].assertIsDisplayed()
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
}
