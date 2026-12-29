package com.dialbird.app

import kotlinx.coroutines.async
import com.dialbird.app.vod.OfflineDownloadMetadataCodec
import com.dialbird.app.data.config.CachedChannelProjection
import com.dialbird.app.data.config.CachedSourceSummary
import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.FollowedProgrammeRule
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.ModuleGatingPolicy
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexDownloadMode
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StartupCacheStats
import com.dialbird.app.data.config.StartupCatalogCache
import com.dialbird.app.data.config.StartupCatalogSnapshot
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.SyncedUxSettings
import com.dialbird.app.data.config.TmdbConfig
import com.dialbird.app.data.config.UserSyncBackend
import com.dialbird.app.data.config.UserSyncConfig
import com.dialbird.app.data.config.UxPreferencesStore
import com.dialbird.app.data.config.VodWatchlistItem
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.PlexDownloadRuleEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.DohProvider
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.mapping.CountryFilterConfig
import com.dialbird.app.data.mapping.CountryFilterMode
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinMediaSegment
import com.dialbird.app.jellyfin.JellyfinPlaybackPlan
import com.dialbird.app.jellyfin.MediaSegmentType
import com.dialbird.app.player.AudioOutputMode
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
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexPlaybackPlan
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodKind
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingRemoveResult
import com.dialbird.app.recording.SmbTestResult
import com.dialbird.app.sports.EspnFetchSnapshot
import com.dialbird.app.vm.DvrController
import com.dialbird.app.vm.DvrHost
import com.dialbird.app.vm.JellyfinController
import com.dialbird.app.vm.JellyfinHost
import com.dialbird.app.vm.PlexController
import com.dialbird.app.vm.PlexHost
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.vm.ProfileHost
import com.dialbird.app.vm.ToastController
import com.dialbird.app.vm.VodDownloadController
import com.dialbird.app.vm.core.DvrPlatform
import com.dialbird.app.vm.core.EspnFetcher
import com.dialbird.app.vm.core.JellyfinPlatform
import com.dialbird.app.vm.core.JvmStorePlatformHost
import com.dialbird.app.vm.core.KeyTokenStrings
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.PlexPlatform
import com.dialbird.app.vm.core.StorePlatformHost
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VodDownloadPlatformHost
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

@OptIn(ExperimentalCoroutinesApi::class)
class V340RemediationCoreVmTest {

    private val offlineOkClient = okhttp3.OkHttpClient.Builder()
        .addInterceptor { throw IOException("Offline test") }
        .build()
    private val offlineHttp = IptvHttpClient(offlineOkClient)

    private val mainExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dialbird-v340-vm-main").apply { isDaemon = true }
    }
    private val testDispatcher = mainExecutor.asCoroutineDispatcher()

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @AfterTest
    fun tearDown() {
        IptvHttpClient.configureDoh(false, "cloudflare")
        StreamUrlResolver.resetConfiguredSecretsForTest()
        offlineOkClient.shutdownForTest()
        Dispatchers.resetMain()
        mainExecutor.shutdownNow()
    }

    private class FakePlaybackEngine : PlaybackEngine {
        val openedChannelIds = CopyOnWriteArrayList<String>()
        val stopCount = AtomicInteger(0)
        private val listeners = CopyOnWriteArrayList<PlaybackEngineListener>()
        private val _slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
        override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots.asStateFlow()

        override fun acquireSlot(slotId: Int): PlayerSlotHandle = object : PlayerSlotHandle {
            override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {
                openedChannelIds.add(config.channelId)
                _slots.update {
                    it + (
                        slotId to PlayerSlotState(
                            slotId = slotId,
                            channelId = config.channelId,
                            isLive = config.isLive,
                            isMultiView = config.isMultiView,
                            status = SlotPlaybackStatus.READY,
                            playWhenReady = config.playWhenReady,
                            isPlaying = config.playWhenReady,
                            currentStreamUrl = request.url,
                            hasMediaItem = true,
                        )
                        )
                }
            }
            override fun play() = Unit
            override fun pause() = Unit
            override fun seekTo(positionMs: Long) = Unit
            override fun stop() {
                stopCount.incrementAndGet()
                _slots.update { cur ->
                    val prev = cur[slotId] ?: return@update cur
                    cur + (slotId to prev.copy(status = SlotPlaybackStatus.IDLE, isPlaying = false, hasMediaItem = false))
                }
            }
            override fun setVolume(volume: Float) = Unit
            override fun setPlaybackSpeed(speed: Float) = Unit
            override fun setAudioDelayMs(delayMs: Long) = Unit
            override fun setLoudnessMode(mode: BroadcastLoudnessMode) = Unit
            override fun selectTrack(type: TrackType, trackId: String?) = Unit
            override fun setVideoDecoderOverride(mode: VideoDecoderMode?) = Unit
            override fun snapshotDiagnostics(): StreamDiagnosticsSnapshot = StreamDiagnosticsSnapshot.EMPTY
            override fun markFormatFlipAttempted() = Unit
            override fun markAudioExtensionRetryAttempted() = Unit
            override fun markCodecRetryAttempted() = Unit
            override fun resetRetryFlags() = Unit
        }

        override fun releaseSlot(slotId: Int) {
            stopCount.incrementAndGet()
            _slots.update { it - slotId }
        }
        override fun setFocusedAudioSlot(slotId: Int) = Unit
        override fun supportsSoftwareVideoDecoder(): Boolean = false
        override fun recommendedMaxMultiViewSlots(): Int = 2
        override fun addListener(listener: PlaybackEngineListener) {
            listeners.addIfAbsent(listener)
        }
        override fun removeListener(listener: PlaybackEngineListener) {
            listeners.remove(listener)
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

    private fun noOpPlaybackHost(): PlaybackHost = object : PlaybackHost {
        override val activeTarget: ActivePlaybackTarget? = null
        override fun isSinglePlayerOpen(): Boolean = false
        override fun closeSinglePlayer() = Unit
        override fun openChannelInSinglePlayer(channel: com.dialbird.app.data.db.ChannelEntity, gameId: String?) = Unit
        override fun slot0PositionMs(): Long? = null
        override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) = Unit
    }

    // -------------------------------------------------------------------------
    // 1. ProfileController: Kids exit PIN gate, persistent PIN lockout,
    //    4-mode effectiveCountryFilter, deleteProfile -> onPurgeProfileDownloads
    // -------------------------------------------------------------------------
    @Test
    fun profileControllerKidsExitGateLockoutCountryFilterCombinationsAndDownloadPurge() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-prof-v340-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dialbird.db"))
        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        try {
            val prefs = InMemoryPreferencesStore()
            val parental = ParentalControls(prefs)
            val uiFlow = MutableStateFlow(MainUiState())
            val ui = object : UiStateAccess {
                override val value: MainUiState get() = uiFlow.value
                override fun update(transform: (MainUiState) -> MainUiState) = uiFlow.update(transform)
            }
            var nowWallMs = 1_000_000L
            var elapsedClockMs = 50_000L
            val purgedProfileIds = CopyOnWriteArrayList<String>()
            val switchedEvents = CopyOnWriteArrayList<Pair<String, String>>()

            fun buildController(): ProfileController = ProfileController(
                parent = scope,
                ui = ui,
                prefs = prefs,
                parental = parental,
                dbProvider = { db },
                host = object : ProfileHost {
                    override suspend fun onProfileSwitched(previous: UserProfileEntity, next: UserProfileEntity) {
                        switchedEvents.add(previous.id to next.id)
                    }
                    override suspend fun onPurgeProfileDownloads(profileId: String) {
                        purgedProfileIds.add(profileId)
                    }
                },
                toasts = ToastController(scope, mainImmediate = testDispatcher),
                ioDispatcher = Dispatchers.IO,
                mainImmediate = testDispatcher,
                nowMs = { nowWallMs },
                defaultDispatcher = Dispatchers.Default,
                elapsedMs = { elapsedClockMs },
            )

            val controller = buildController()
            controller.initialize()

            // Set parent/admin PIN on default profile and create a Kids profile WITH its own PIN ("1234")
            controller.updateProfile(profileId = UserProfileEntity.DEFAULT_ID, pin = "9999")
            val kidsProfile = controller.createProfile(
                name = "Kids",
                isKidsProfile = true,
                pin = "1234",
                allowedGroupsJson = """["Kids","Cartoons"]""",
            )
            uiFlow.update { it.copy(plex = it.plex.copy(searchQuery = "owner title"), favoriteChannelIds = setOf("owner-channel")) }
            // Switch into Kids profile using its PIN
            assertTrue(controller.switchProfile(kidsProfile.id, pinInput = "1234"))
            assertEquals(kidsProfile.id, controller.activeProfile.id)
            assertTrue(controller.activeProfile.isKidsProfile)
            assertTrue(uiFlow.value.plex.searchQuery.isEmpty())
            assertTrue(uiFlow.value.favoriteChannelIds.isEmpty())

            // Kids Mode exit MUST reject the child's own PIN ("1234") and accept ONLY the parent/admin PIN ("9999")
            assertFalse(controller.switchProfile(UserProfileEntity.DEFAULT_ID, pinInput = "1234"))
            assertEquals(kidsProfile.id, controller.activeProfile.id)
            assertFalse(controller.unlockKidsSettings("1234"))
            assertFalse(uiFlow.value.kidsSettingsUnlocked)

            assertTrue(controller.switchProfile(UserProfileEntity.DEFAULT_ID, pinInput = "9999"))
            assertEquals(UserProfileEntity.DEFAULT_ID, controller.activeProfile.id)

            // Persistent failed-attempt PIN lockout (5 failures -> lockout persisted in prefs across controller recreation)
            val lockedAdult = controller.createProfile(name = "LockedAdult", pin = "7777")
            repeat(5) {
                assertFalse(controller.switchProfile(lockedAdult.id, pinInput = "0000"))
            }
            assertTrue(prefs.getLong("profile_pin_retry", 0L) > nowWallMs)
            assertEquals(1, prefs.getInt("profile_pin_lockout_level", 0))

            // Recreate ProfileController backed by same prefs (simulates app restart)
            val restartedController = buildController()
            restartedController.initialize()
            // Even the CORRECT PIN must be rejected while lockout window is active
            assertFalse(restartedController.switchProfile(lockedAdult.id, pinInput = "7777"))

            // Advance wall & elapsed clocks past 60s lockout -> correct PIN now succeeds and clears lockout
            nowWallMs += 65_000L
            elapsedClockMs += 65_000L
            assertTrue(restartedController.switchProfile(lockedAdult.id, pinInput = "7777"))
            assertEquals(0, prefs.getInt("profile_pin_lockout_level", 0))
            assertEquals(0L, prefs.getLong("profile_pin_retry", 0L))

            // Switch back to default so lockedAdult can be deleted, then verify deleteProfile invokes onPurgeProfileDownloads
            assertTrue(restartedController.switchProfile(UserProfileEntity.DEFAULT_ID, pinInput = "9999"))
            // D-18: deleting a PIN-protected profile needs its PIN or the admin PIN.
            assertFalse(restartedController.deleteProfile(lockedAdult.id))
            assertTrue(restartedController.deleteProfile(lockedAdult.id, authPin = "9999"))
            assertTrue(lockedAdult.id in purgedProfileIds)
            assertNull(db.userProfileDao().getById(lockedAdult.id))

            // All 4 (global.mode, prof.mode) combinations in effectiveCountryFilter
            // ("GB" in persisted JSON normalizes to canonical "UK" via CountryChannelFilter)
            // 1. (INCLUDE_ONLY, INCLUDE_ONLY)
            val profInc = UserProfileEntity(
                id = "p_inc",
                name = "Inc",
                countryFilterJson = """{"allowedCountries":["CA","GB","AU"],"includeUntagged":false,"mode":"INCLUDE_ONLY"}""",
            )
            val comb1 = ProfileController.effectiveCountryFilter(
                CountryFilterConfig(allowedCountries = setOf("US", "CA", "UK"), includeUntagged = true, mode = CountryFilterMode.INCLUDE_ONLY),
                profInc,
            )
            assertEquals(CountryFilterMode.INCLUDE_ONLY, comb1.mode)
            assertEquals(setOf("CA", "UK"), comb1.allowedCountries)
            assertFalse(comb1.includeUntagged)

            // Disjoint (INCLUDE_ONLY, INCLUDE_ONLY) -> sentinel blocking all countries
            val profIncDisjoint = UserProfileEntity(
                id = "p_inc_disjoint",
                name = "IncDisjoint",
                countryFilterJson = """{"allowedCountries":["JP"],"includeUntagged":true,"mode":"INCLUDE_ONLY"}""",
            )
            val comb1Disjoint = ProfileController.effectiveCountryFilter(
                CountryFilterConfig(allowedCountries = setOf("US"), includeUntagged = true, mode = CountryFilterMode.INCLUDE_ONLY),
                profIncDisjoint,
            )
            assertEquals(CountryFilterMode.INCLUDE_ONLY, comb1Disjoint.mode)
            assertEquals(setOf("__NONE__"), comb1Disjoint.allowedCountries)

            // 2. (EXCLUDE_SELECTED, INCLUDE_ONLY)
            val comb2 = ProfileController.effectiveCountryFilter(
                CountryFilterConfig(allowedCountries = setOf("CA", "MX"), includeUntagged = true, mode = CountryFilterMode.EXCLUDE_SELECTED),
                profInc,
            )
            assertEquals(CountryFilterMode.INCLUDE_ONLY, comb2.mode)
            assertEquals(setOf("UK", "AU"), comb2.allowedCountries)
            assertFalse(comb2.includeUntagged)

            // 3. (INCLUDE_ONLY, EXCLUDE_SELECTED)
            val profExc = UserProfileEntity(
                id = "p_exc",
                name = "Exc",
                countryFilterJson = """{"allowedCountries":["CA","RU"],"includeUntagged":false,"mode":"EXCLUDE_SELECTED"}""",
            )
            val comb3 = ProfileController.effectiveCountryFilter(
                CountryFilterConfig(allowedCountries = setOf("US", "CA", "UK"), includeUntagged = true, mode = CountryFilterMode.INCLUDE_ONLY),
                profExc,
            )
            assertEquals(CountryFilterMode.INCLUDE_ONLY, comb3.mode)
            assertEquals(setOf("US", "UK"), comb3.allowedCountries)
            assertTrue(comb3.includeUntagged)

            // 4. (EXCLUDE_SELECTED, EXCLUDE_SELECTED)
            val comb4 = ProfileController.effectiveCountryFilter(
                CountryFilterConfig(allowedCountries = setOf("KP", "RU"), includeUntagged = true, mode = CountryFilterMode.EXCLUDE_SELECTED),
                profExc,
            )
            assertEquals(CountryFilterMode.EXCLUDE_SELECTED, comb4.mode)
            assertEquals(setOf("KP", "RU", "CA"), comb4.allowedCountries)
            assertFalse(comb4.includeUntagged)
        } finally {
            withContext(NonCancellable) {
                scope.coroutineContext[Job]?.cancelAndJoin()
            }
            db.close()
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 2. DialbirdStore: cold-start profileController.initialize() + onProfileSwitched
    //    before Plex hydration, StartupCatalogSnapshot.profileId bypass/clear,
    //    and ActivePlaybackState.activeSkipSegment (COMMERCIAL / RECAP / PREVIEW)
    // -------------------------------------------------------------------------
    @Test
    fun dialbirdStoreAwaitsProfileInitBeforePlexHydrationBypassesMismatchedAndKidsStartupCacheAndSurfacesAllSkipSegments() = runBlocking {
        // A) ActivePlaybackState.activeSkipSegment surfaces INTRO, OUTRO, COMMERCIAL, RECAP, PREVIEW (and skips UNKNOWN)
        val segments = listOf(
            JellyfinMediaSegment("s-intro", MediaSegmentType.INTRO, 1_000L, 5_000L),
            JellyfinMediaSegment("s-recap", MediaSegmentType.RECAP, 6_000L, 10_000L),
            JellyfinMediaSegment("s-comm", MediaSegmentType.COMMERCIAL, 12_000L, 18_000L),
            JellyfinMediaSegment("s-preview", MediaSegmentType.PREVIEW, 20_000L, 25_000L),
            JellyfinMediaSegment("s-outro", MediaSegmentType.OUTRO, 30_000L, 35_000L),
            JellyfinMediaSegment("s-unk", MediaSegmentType.UNKNOWN, 40_000L, 45_000L),
        )
        val playbackState = ActivePlaybackState(activeMediaSegments = segments)
        assertEquals(MediaSegmentType.INTRO, playbackState.activeSkipSegment(2_000L)?.type)
        assertEquals(MediaSegmentType.RECAP, playbackState.activeSkipSegment(7_500L)?.type)
        assertEquals(MediaSegmentType.COMMERCIAL, playbackState.activeSkipSegment(15_000L)?.type)
        assertEquals(MediaSegmentType.PREVIEW, playbackState.activeSkipSegment(22_000L)?.type)
        assertEquals(MediaSegmentType.OUTRO, playbackState.activeSkipSegment(32_000L)?.type)
        assertNull(playbackState.activeSkipSegment(5_000L))
        assertNull(playbackState.activeSkipSegment(42_000L))

        // B) Cold start awaits profileController.initialize() & onProfileSwitched before Plex hydration & startup cache load
        val tempDir = Files.createTempDirectory("dialbird-store-v340-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dialbird.db"))
        val parentScope = CoroutineScope(SupervisorJob() + testDispatcher)
        var store: DialbirdStore? = null
        try {
            val prefs = InMemoryPreferencesStore()
            ModuleGatingPolicy.persistModules(prefs, EnabledAppModules(iptvLive = true, plex = true))
            prefs.edit(commit = true) {
                putBoolean("modules_configured", true)
                putBoolean("onboarding_completed", true)
                putString(ProfileController.PREF_ACTIVE_PROFILE_ID, "prof_home_kid")
            }

            db.userProfileDao().upsert(
                UserProfileEntity(
                    id = UserProfileEntity.DEFAULT_ID,
                    name = "Admin",
                ),
            )
            db.userProfileDao().upsert(
                UserProfileEntity(
                    id = "prof_home_kid",
                    name = "Home Kid",
                    isKidsProfile = false,
                    plexHomeUserUuid = "u-kid-home",
                ),
            )

            val secretStore = InMemorySecretStore().apply {
                setPlexConfig(
                    PlexConfig(
                        enabled = true,
                        accountToken = "tok-owner",
                        serverAccessToken = "tok-owner",
                        ownerUserUuid = "u-owner",
                        activeHomeUserUuid = "u-owner",
                        homeUserTokens = mapOf(
                            "u-owner" to "tok-owner",
                            "u-kid-home" to "tok-kid-home",
                        ),
                        clientIdentifier = "cid-store",
                        serverMachineId = "mach-store",
                        wanBaseUrls = listOf("https://203-0-113-20.abc.plex.direct:32400"),
                    ),
                )
            }

            val mismatchedSnapshot = StartupCatalogSnapshot(
                version = StartupCatalogCache.CURRENT_VERSION,
                savedAtEpochSec = 1_700_000_000L,
                totalVisibleCount = 1,
                sources = listOf(
                    CachedSourceSummary(
                        id = "src-1",
                        name = "Cached Source",
                        sourceType = SourceType.M3U_PLAYLIST.name,
                        classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
                    ),
                ),
                buckets = listOf("News"),
                channels = listOf(
                    CachedChannelProjection(
                        channelId = "cached-ch-1",
                        sourceId = "src-1",
                        title = "Cached News HD",
                        bucket = "News",
                    ),
                ),
                profileId = "default",
            )
            val clearedCalls = AtomicInteger(0)
            val delegatePlatform = JvmStorePlatformHost()
            val platformHost = object : StorePlatformHost by delegatePlatform {
                override fun loadStartupCatalog(enabled: Boolean, parentalEnabled: Boolean): Pair<StartupCatalogSnapshot?, StartupCacheStats> =
                    mismatchedSnapshot to StartupCacheStats(exists = true, sizeBytes = 512L, channelCount = 1, savedAtEpochSec = 1_700_000_000L)

                override fun clearStartupCatalogCache() {
                    clearedCalls.incrementAndGet()
                }
            }

            val createdStore = DialbirdStore(
                httpClient = offlineHttp,
                parentScope = parentScope,
                prefs = prefs,
                parental = ParentalControls(prefs),
                secretStore = secretStore,
                dbProvider = { db },
                playbackEngine = FakePlaybackEngine(),
                storePlatform = platformHost,
                espnFetcher = noOpEspnFetcher(),
                mainImmediate = testDispatcher,
            )
            store = createdStore

            withTimeout(10_000) {
                createdStore.uiState.first { st ->
                    st.activeProfile.id == "prof_home_kid" &&
                        st.plex.activeHomeUserUuid == "u-kid-home"
                }
            }
            // Wait briefly for startup cache check to settle
            withTimeout(10_000) {
                while (clearedCalls.get() == 0) {
                    delay(15)
                }
            }
            assertTrue(clearedCalls.get() >= 1)
            assertTrue(createdStore.uiState.value.visibleChannels.isEmpty())
            assertEquals("u-kid-home", createdStore.uiState.value.plex.activeHomeUserUuid)

            // Verify DialbirdStore.activeSkipSegment also surfaces COMMERCIAL, RECAP, and PREVIEW
            createdStore.mutableUiState.update { cur ->
                cur.copy(singlePlayer = cur.singlePlayer.copy(activeMediaSegments = segments))
            }
            assertEquals(MediaSegmentType.COMMERCIAL, createdStore.activeSkipSegment(13_000L)?.type)
            assertEquals(MediaSegmentType.RECAP, createdStore.activeSkipSegment(8_000L)?.type)
            assertEquals(MediaSegmentType.PREVIEW, createdStore.activeSkipSegment(21_000L)?.type)
        } finally {
            closeDatabaseAfterWork(
                scope = parentScope,
                db = db,
                store = store,
                onBeforeJoin = { withContext(testDispatcher) { store?.onCleared() } },
            )
            tempDir.deleteRecursively()
        }

        // C) Kids profile active on cold start MUST clear & bypass StartupCatalogSnapshot even if snapshot.profileId matches
        val kidsDir = Files.createTempDirectory("dialbird-store-kids-v340-").toFile()
        val kidsDb = DialbirdDatabase.buildJvmDatabase(kidsDir.resolve("dialbird.db"))
        val kidsScope = CoroutineScope(SupervisorJob() + testDispatcher)
        var kidsStore: DialbirdStore? = null
        try {
            val prefs = InMemoryPreferencesStore()
            ModuleGatingPolicy.persistModules(prefs, EnabledAppModules(iptvLive = true))
            prefs.edit(commit = true) {
                putBoolean("modules_configured", true)
                putBoolean("onboarding_completed", true)
                putString(ProfileController.PREF_ACTIVE_PROFILE_ID, "prof_kids")
            }
            kidsDb.userProfileDao().upsert(
                UserProfileEntity(
                    id = "prof_kids",
                    name = "Kids",
                    isKidsProfile = true,
                ),
            )
            val kidsSnap = StartupCatalogSnapshot(
                version = StartupCatalogCache.CURRENT_VERSION,
                savedAtEpochSec = 1_700_000_000L,
                totalVisibleCount = 1,
                sources = listOf(
                    CachedSourceSummary(
                        id = "src-k",
                        name = "K",
                        sourceType = SourceType.M3U_PLAYLIST.name,
                        classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                    ),
                ),
                buckets = listOf("Kids"),
                channels = listOf(
                    CachedChannelProjection(channelId = "k-1", sourceId = "src-k", title = "Cartoons", bucket = "Kids"),
                ),
                profileId = "prof_kids",
            )
            val kidsCacheCleared = AtomicInteger(0)
            val delegatePlatform = JvmStorePlatformHost()
            val host = object : StorePlatformHost by delegatePlatform {
                override fun loadStartupCatalog(enabled: Boolean, parentalEnabled: Boolean): Pair<StartupCatalogSnapshot?, StartupCacheStats> =
                    kidsSnap to StartupCacheStats(exists = true, sizeBytes = 256L, channelCount = 1)
                override fun clearStartupCatalogCache() {
                    kidsCacheCleared.incrementAndGet()
                }
            }
            kidsStore = DialbirdStore(
                httpClient = offlineHttp,
                parentScope = kidsScope,
                prefs = prefs,
                parental = ParentalControls(prefs),
                secretStore = InMemorySecretStore(),
                dbProvider = { kidsDb },
                playbackEngine = FakePlaybackEngine(),
                storePlatform = host,
                espnFetcher = noOpEspnFetcher(),
                mainImmediate = testDispatcher,
            )
            withTimeout(10_000) {
                kidsStore.uiState.first { it.activeProfile.id == "prof_kids" }
            }
            withTimeout(10_000) {
                while (kidsCacheCleared.get() == 0) delay(15)
            }
            assertTrue(kidsStore.uiState.value.visibleChannels.isEmpty())
        } finally {
            closeDatabaseAfterWork(
                scope = kidsScope,
                db = kidsDb,
                store = kidsStore,
                onBeforeJoin = { withContext(testDispatcher) { kidsStore?.onCleared() } },
            )
            kidsDir.deleteRecursively()
        }

        // D) Matching unrestricted profileId ("default") DOES hydrate from StartupCatalogSnapshot
        val matchDir = Files.createTempDirectory("dialbird-store-match-v340-").toFile()
        val matchDb = DialbirdDatabase.buildJvmDatabase(matchDir.resolve("dialbird.db"))
        val matchScope = CoroutineScope(SupervisorJob() + testDispatcher)
        var matchStore: DialbirdStore? = null
        try {
            val prefs = InMemoryPreferencesStore()
            ModuleGatingPolicy.persistModules(prefs, EnabledAppModules(iptvLive = true))
            prefs.edit(commit = true) {
                putBoolean("modules_configured", true)
                putBoolean("onboarding_completed", true)
            }
            val matchingSnap = StartupCatalogSnapshot(
                version = StartupCatalogCache.CURRENT_VERSION,
                savedAtEpochSec = 1_700_000_000L,
                totalVisibleCount = 1,
                sources = listOf(
                    CachedSourceSummary(
                        id = "src-m",
                        name = "M",
                        sourceType = SourceType.M3U_PLAYLIST.name,
                        classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                    ),
                ),
                buckets = listOf("News"),
                channels = listOf(
                    CachedChannelProjection(channelId = "m-1", sourceId = "src-m", title = "News 1", bucket = "News"),
                ),
                profileId = "default",
            )
            val delegatePlatform = JvmStorePlatformHost()
            val host = object : StorePlatformHost by delegatePlatform {
                override fun loadStartupCatalog(enabled: Boolean, parentalEnabled: Boolean): Pair<StartupCatalogSnapshot?, StartupCacheStats> =
                    matchingSnap to StartupCacheStats(exists = true, sizeBytes = 256L, channelCount = 1)
            }
            matchStore = DialbirdStore(
                httpClient = offlineHttp,
                parentScope = matchScope,
                prefs = prefs,
                parental = ParentalControls(prefs),
                secretStore = InMemorySecretStore(),
                dbProvider = { matchDb },
                playbackEngine = FakePlaybackEngine(),
                storePlatform = host,
                espnFetcher = noOpEspnFetcher(),
                mainImmediate = testDispatcher,
                autoStartStartupLoads = false,
            )
            // The empty database replaces the startup snapshot immediately. Subscribe
            // before initialization and observe the emission on the writer's thread
            // so StateFlow cannot conflate it away while the test thread is queued.
            val observedCached = async(Dispatchers.Unconfined, start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                matchStore.uiState.first { st -> st.visibleChannels.any { it.channelId == "m-1" } }
            }
            matchStore.startBackgroundInitialization()
            withTimeout(10_000) {
                observedCached.await()
            }
            assertEquals("default", matchStore.uiState.value.activeProfile.id)
        } finally {
            closeDatabaseAfterWork(
                scope = matchScope,
                db = matchDb,
                store = matchStore,
                onBeforeJoin = { withContext(testDispatcher) { matchStore?.onCleared() } },
            )
            matchDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 3. VodDownloadController: playOfflineDownload enforces profile ownership / allowsVodCategory
    // -------------------------------------------------------------------------
    @Test
    fun vodDownloadControllerPlayOfflineDownloadEnforcesProfileOwnershipAndCategoryGate() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-vodctrl-v340-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dialbird.db"))
        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        val dlDir = tempDir.resolve("downloads").apply { mkdirs() }
        try {
            val activeKid = UserProfileEntity(
                id = "prof_kid",
                name = "Kid",
                isKidsProfile = true,
                allowedGroupsJson = """["Cartoons"]""",
            )
            val otherProfileDl = VodDownloadEntity(
                downloadId = "dl_other_profile",
                profileId = "prof_other",
                sourceId = "iptv",
                itemKind = "iptv_movie",
                itemId = "m1",
                title = "Adult Movie",
                subtitle = "Cartoons",
                streamRef = "https://example.com/1.mp4",
                localPath = dlDir.resolve("1.mp4").absolutePath,
                status = VodDownloadEntity.STATUS_COMPLETED,
            )
            val restrictedCategoryDl = VodDownloadEntity(
                downloadId = "dl_restricted_cat",
                profileId = "prof_kid",
                sourceId = "iptv",
                itemKind = "iptv_movie",
                itemId = "m2",
                title = "Horror Movie",
                markersJson = OfflineDownloadMetadataCodec.encode(contentRating = "G", ratingKnown = true),
                subtitle = "Horror",
                streamRef = "https://example.com/2.mp4",
                localPath = dlDir.resolve("2.mp4").absolutePath,
                status = VodDownloadEntity.STATUS_COMPLETED,
            )
            val allowedDl = VodDownloadEntity(
                downloadId = "dl_allowed_cat",
                profileId = "prof_kid",
                sourceId = "iptv",
                itemKind = "iptv_movie",
                itemId = "m3",
                title = "Cartoon Movie",
                markersJson = OfflineDownloadMetadataCodec.encode(contentRating = "G", ratingKnown = true),
                subtitle = "Cartoons",
                streamRef = "https://example.com/3.mp4",
                localPath = dlDir.resolve("3.mp4").absolutePath,
                status = VodDownloadEntity.STATUS_COMPLETED,
            )
            val dbOnlyOtherProfileDl = otherProfileDl.copy(downloadId = "dl_db_other")
            val dbOnlyRestrictedDl = restrictedCategoryDl.copy(downloadId = "dl_db_restricted")
            val dbOnlyAllowedDl = allowedDl.copy(downloadId = "dl_db_allowed")
            for (row in listOf(otherProfileDl, restrictedCategoryDl, allowedDl, dbOnlyOtherProfileDl, dbOnlyRestrictedDl, dbOnlyAllowedDl)) {
                db.vodDownloadDao().upsert(row)
            }

            val uiFlow = MutableStateFlow(
                MainUiState(
                    activeProfile = activeKid,
                    vodDownloads = listOf(otherProfileDl, restrictedCategoryDl, allowedDl),
                ),
            )
            val ui = object : UiStateAccess {
                override val value: MainUiState get() = uiFlow.value
                override fun update(transform: (MainUiState) -> MainUiState) = uiFlow.update(transform)
            }
            val openedIds = CopyOnWriteArrayList<String>()
            val toasts = ToastController(scope, mainImmediate = testDispatcher)
            val controller = VodDownloadController(
                parent = scope,
                ui = ui,
                dbProvider = { db },
                secretStore = InMemorySecretStore(),
                httpClient = IptvHttpClient(),
                platform = object : VodDownloadPlatformHost {
                    override fun downloadsDirPath(): String = dlDir.absolutePath
                },
                toasts = toasts,
                playback = noOpPlaybackHost(),
                openOfflineFile = { entity -> openedIds.add(entity.downloadId) },
                ioDispatcher = Dispatchers.IO,
                mainImmediate = testDispatcher,
            )

            // Fast path (in-state vodDownloads)
            controller.playOfflineDownload("dl_other_profile")
            controller.playOfflineDownload("dl_restricted_cat")
            controller.playOfflineDownload("dl_allowed_cat")
            assertEquals(listOf("dl_allowed_cat"), openedIds)

            // Async Room DB fallback path
            toasts.dismissToast()
            controller.playOfflineDownload("dl_db_other")
            withTimeout(5_000) {
                while (toasts.state.value == null) delay(15)
            }
            assertEquals(
                KeyTokenStrings.str(com.dialbird.app.vm.core.VmStringKey.ERR_OFFLINE_DOWNLOAD_UNAVAILABLE_PROFILE),
                toasts.state.value?.message,
            )
            toasts.dismissToast()
            controller.playOfflineDownload("dl_db_restricted")
            withTimeout(5_000) {
                while (toasts.state.value == null) delay(15)
            }
            assertEquals(
                KeyTokenStrings.str(com.dialbird.app.vm.core.VmStringKey.ERR_VOD_PLAYBACK_PARENTAL),
                toasts.state.value?.message,
            )
            controller.playOfflineDownload("dl_db_allowed")
            withTimeout(5_000) {
                while (openedIds.size < 2) delay(15)
            }
            assertEquals(listOf("dl_allowed_cat", "dl_db_allowed"), openedIds)
        } finally {
            withContext(NonCancellable) {
                scope.coroutineContext[Job]?.cancelAndJoin()
            }
            db.close()
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 4. Wave G Iteration 1: DialbirdStore mutation guards, Jellyfin cast header
    //    enforcement, Jellyfin/Plex loading state cleanup, DvrController error surfacing
    // -------------------------------------------------------------------------
    @Test
    fun dialbirdStoreMutationGuardsJellyfinCastAuthNoQuerySecretAndBackupResetTombstone() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-iter1-store-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dialbird.db"))
        val parentScope = CoroutineScope(SupervisorJob() + testDispatcher)
        var store: DialbirdStore? = null
        try {
            val prefs = InMemoryPreferencesStore()
            ModuleGatingPolicy.persistModules(prefs, EnabledAppModules(iptvLive = true, jellyfin = true))
            prefs.edit(commit = true) {
                putBoolean("modules_configured", true)
                putBoolean("onboarding_completed", true)
            }
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "src-1",
                    name = "Test",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                ),
            )
            db.channelDao().insertBatch(
                listOf(
                    ChannelEntity(
                        channelId = "ch-1",
                        sourceId = "src-1",
                        streamRef = "https://cdn.example.com/1.ts",
                        title = "Channel One",
                        visibility = "visible",
                    ),
                ),
            )
            db.channelPrefDao().upsert(ChannelPrefEntity(channelId = "ch-1"))

            val secretStore = InMemorySecretStore().apply {
                setJellyfinConfig(
                    JellyfinConfig(
                        enabled = true,
                        serverUrl = "https://jf.example.com",
                        accessToken = "jf-secret-token",
                        userId = "u-1",
                        deviceId = "dev-1",
                    ),
                )
            }
            val parental = ParentalControls(prefs)
            val createdStore = DialbirdStore(
                httpClient = offlineHttp,
                parentScope = parentScope,
                prefs = prefs,
                parental = parental,
                secretStore = secretStore,
                dbProvider = { db },
                playbackEngine = FakePlaybackEngine(),
                storePlatform = JvmStorePlatformHost(),
                espnFetcher = noOpEspnFetcher(),
                mainImmediate = testDispatcher,
            )
            store = createdStore
            withTimeout(5_000) {
                createdStore.uiState.first { it.visibleChannels.any { ch -> ch.channelId == "ch-1" } }
            }

            // A) isMutationRestricted blocks channel override mutators (persist via ParentalControls so init cannot reset it)
            parental.setPin("1234")
            createdStore.mutableUiState.update { cur ->
                cur.copy(parent = parental.rules(unlocked = false))
            }
            val priorOverrides = createdStore.jobs.activeTrackedSnapshot().toSet()
            createdStore.setChannelDecoderOverride("ch-1", VideoDecoderMode.SOFTWARE)
            createdStore.setChannelEpgOffset("ch-1", 60)
            createdStore.setChannelAudioModeOverride("ch-1", AudioOutputMode.HDMI_PASSTHROUGH)
            createdStore.setChannelAudioOffsetMs("ch-1", 250)
            (createdStore.jobs.activeTrackedSnapshot() - priorOverrides).forEach { it.join() }
            val prefAfterRestricted = db.channelPrefDao().getById("ch-1")!!
            assertEquals("AUTO", prefAfterRestricted.preferredVideoDecoder)
            assertEquals(0, prefAfterRestricted.epgOffsetMinutes)
            assertEquals("AUTO", prefAfterRestricted.preferredAudioMode)
            assertEquals(0, prefAfterRestricted.audioOffsetMs)

            // B) buildJellyfinCastRequest strips api_key and fails closed when authHeaderValue is blank
            val blankAuthTarget = ActivePlaybackTarget.JellyfinItemTarget(
                item = JellyfinItem(id = "jf-1", name = "Test Movie", type = "Movie"),
                plan = JellyfinPlaybackPlan(
                    itemId = "jf-1",
                    mediaSourceId = "ms-1",
                    playSessionId = "ps-1",
                    directPlayUrl = "https://jf.example.com/Videos/jf-1/stream?static=true&api_key=leaked",
                    authHeaderValue = "",
                    allowPrivateLan = false,
                ),
            )
            assertNull(createdStore.castStoreOps.buildJellyfinCastRequest(blankAuthTarget))

            val validAuthTarget = blankAuthTarget.copy(
                plan = blankAuthTarget.plan.copy(authHeaderValue = "MediaBrowser Token=\"jf-secret-token\""),
            )
            val castReq = createdStore.castStoreOps.buildJellyfinCastRequest(validAuthTarget)
            assertNotNull(castReq)
            assertFalse(castReq.url.contains("api_key="))
            assertEquals("MediaBrowser Token=\"jf-secret-token\"", castReq.headers["Authorization"])

            // C) Backup restore with resetChannelPrefIds records UserSync deletion tombstones
            parental.disable()
            createdStore.mutableUiState.update { cur ->
                cur.copy(parent = parental.rules(unlocked = true))
            }
            val resetBackupJson = """
                {
                  "schemaVersion": 7,
                  "exportedAtEpochSec": 1700000000,
                  "sources": [],
                  "settings": {},
                  "favoriteChannelIds": [],
                  "resetChannelPrefIds": ["ch-1"]
                }
            """.trimIndent()
            createdStore.importBackupJson(resetBackupJson, passphrase = null, allowPlaintextCredentials = false)
            assertNull(db.channelPrefDao().getById("ch-1"))
            val rawTombstones = prefs.getString("user_sync_tombstones_v1", null).orEmpty()
            assertTrue(rawTombstones.contains("ch-1"), "resetChannelPrefIds must record UserSync tombstone for ch-1")
        } finally {
            closeDatabaseAfterWork(
                scope = parentScope,
                db = db,
                store = store,
                onBeforeJoin = { withContext(testDispatcher) { store?.onCleared() } },
            )
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun jellyfinAndPlexLoadingStateResetsOnAbortAndDvrLaunchSurfacesErrors() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        val tempDir = Files.createTempDirectory("dialbird-iter1-ctrl-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dialbird.db"))
        try {
            // A) JellyfinController.selectJellyfinView resets isLoadingItems when cancelled/aborted
            val jfUiFlow = MutableStateFlow(
                MainUiState(
                    enabledModules = EnabledAppModules(jellyfin = true),
                    jellyfin = JellyfinUiState(isConfigured = true, isLoadingItems = false),
                ),
            )
            val jfUi = object : UiStateAccess {
                override val value: MainUiState get() = jfUiFlow.value
                override fun update(transform: (MainUiState) -> MainUiState) = jfUiFlow.update(transform)
            }
            val jfSecrets = InMemorySecretStore().apply {
                setJellyfinConfig(
                    JellyfinConfig(
                        enabled = true,
                        serverUrl = "https://203-0-113-20.jf.example:8920",
                        accessToken = "tok",
                        userId = "u1",
                        deviceId = "d1",
                    ),
                )
            }
            val jfRequestStarted = CountDownLatch(1)
            val jfRequestReleased = CountDownLatch(1)
            val mockJfClient = IptvHttpClient.createGuardedClient(
                upstreamDns = object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("203.0.113.20"))
                },
            ).newBuilder()
                .eventListener(
                    object : okhttp3.EventListener() {
                        override fun canceled(call: okhttp3.Call) {
                            jfRequestReleased.countDown()
                        }
                    },
                )
                .addInterceptor { chain ->
                    jfRequestStarted.countDown()
                    jfRequestReleased.await(5, TimeUnit.SECONDS)
                    if (chain.call().isCanceled()) throw IOException("Canceled")
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("""{"Items":[],"TotalRecordCount":0}""".toResponseBody("application/json".toMediaType()))
                        .build()
                }
                .build()
            val jfController = JellyfinController(
                parent = scope,
                ui = jfUi,
                host = object : JellyfinHost {
                    override fun isHostForeground(): Boolean = true
                    override val activeCastTarget: ActivePlaybackTarget? = null
                    override val pendingCastTarget: ActivePlaybackTarget? = null
                    override fun castPositionMs(): Long = 0L
                    override fun slot0Status(): SlotPlaybackStatus? = null
                    override fun refreshActiveConfiguredSecrets() {}
                    override fun cancelCastCredentialWarning() {}
                    override fun disconnectCast() {}
                    override fun openJellyfinPlayback(
                        item: JellyfinItem,
                        nextEpisode: JellyfinItem?,
                        episodeQueue: List<JellyfinItem>,
                        startOver: Boolean,
                        forceTranscode: Boolean,
                        overrideStartPositionMs: Long,
                    ) {}
                },
                playback = noOpPlaybackHost(),
                platform = object : JellyfinPlatform {
                    override fun shutdownJellyfinImageLoader() {}
                    override fun clearJellyfinArtworkAuth() {}
                    override fun setJellyfinArtworkAuth(origin: ParsedHttpUrl, authHeader: String) {}
                    override fun deviceModel(): String? = "Test"
                    override fun elapsedRealtime(): Long = 1_000L
                },
                secretStore = jfSecrets,
                configMutex = Mutex(),
                toasts = ToastController(scope, mainImmediate = testDispatcher),
                strings = KeyTokenStrings,
                clientFactory = { JellyfinClient(IptvHttpClient(mockJfClient)) },
                ioDispatcher = Dispatchers.IO,
                mainImmediate = testDispatcher,
            )
            try {
                jfController.selectJellyfinView("view-1")
                assertTrue(jfRequestStarted.await(5, TimeUnit.SECONDS))
                // Immediately trigger parental lock / session generation increment before browse completes
                jfUiFlow.update { it.copy(parent = it.parent.copy(enabled = true, unlocked = false, lockReplays = true)) }
                jfController.jellyfinSessionGen.incrementAndGet()
                jfRequestReleased.countDown()
                withTimeout(5_000) {
                    jfUiFlow.first { !it.jellyfin.isLoadingItems }
                }
                assertFalse(jfUiFlow.value.jellyfin.isLoadingItems)
            } finally {
                jfRequestReleased.countDown()
                mockJfClient.dispatcher.executorService.shutdownNow()
            }

            // B) PlexController.loadHomeHubs resets isLoadingHome when session resets mid-flight
            val plexUiFlow = MutableStateFlow(
                MainUiState(
                    enabledModules = EnabledAppModules(plex = true),
                    plex = PlexUiState(isConfigured = true, isLoadingHome = false),
                ),
            )
            val plexUi = object : UiStateAccess {
                override val value: MainUiState get() = plexUiFlow.value
                override fun update(transform: (MainUiState) -> MainUiState) = plexUiFlow.update(transform)
            }
            val plexRequestStarted = CountDownLatch(1)
            val plexRequestReleased = CountDownLatch(1)
            val mockPlexClient = IptvHttpClient.createGuardedClient(
                upstreamDns = object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("203.0.113.21"))
                },
            ).newBuilder()
                .eventListener(
                    object : okhttp3.EventListener() {
                        override fun canceled(call: okhttp3.Call) {
                            plexRequestReleased.countDown()
                        }
                    },
                )
                .addInterceptor { chain ->
                    if (chain.request().url.encodedPath == "/identity") {
                        return@addInterceptor Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                            .code(200).message("OK")
                            .body("""{"MediaContainer":{"machineIdentifier":"test-plex"}}""".toResponseBody("application/json".toMediaType()))
                            .build()
                    }
                    plexRequestStarted.countDown()
                    plexRequestReleased.await(5, TimeUnit.SECONDS)
                    if (chain.call().isCanceled()) throw IOException("Canceled")
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("""{"MediaContainer":{"Hub":[]}}""".toResponseBody("application/json".toMediaType()))
                        .build()
                }
                .build()
            val plexController = PlexController(
                parent = scope,
                ui = plexUi,
                host = object : PlexHost {
                    override fun isHostForeground(): Boolean = true
                    override val activeCastTarget: ActivePlaybackTarget? = null
                    override val pendingCastTarget: ActivePlaybackTarget? = null
                    override fun castPositionMs(): Long = 0L
                    override fun slot0Status(): SlotPlaybackStatus? = null
                    override fun refreshActiveConfiguredSecrets() {}
                    override fun cancelCastCredentialWarning() {}
                    override fun disconnectCast() {}
                    override fun openPlexPlayback(
                        item: com.dialbird.app.plex.PlexMediaItem,
                        nextEpisode: com.dialbird.app.plex.PlexMediaItem?,
                        episodeQueue: List<com.dialbird.app.plex.PlexMediaItem>,
                        startOver: Boolean,
                        modeOverride: com.dialbird.app.data.config.PlexPlaybackMode?,
                        overrideStartPositionMs: Long,
                    ) {}
                },
                playback = noOpPlaybackHost(),
                platform = PlexPlatform.NoOp,
                secretStore = InMemorySecretStore().apply {
                    setPlexConfig(PlexConfig(enabled = true, accountToken = "account", serverAccessToken = "server",
                        serverMachineId = "test-plex", wanBaseUrls = listOf("https://plex.example.test")))
                },
                dbProvider = { db },
                configMutex = Mutex(),
                toasts = ToastController(scope, mainImmediate = testDispatcher),
                strings = KeyTokenStrings,
                clientFactory = { PlexClient(IptvHttpClient(mockPlexClient)) },
                ioDispatcher = Dispatchers.IO,
                mainImmediate = testDispatcher,
            )
            try {
                plexController.loadHomeHubs(forceRefresh = true)
                assertTrue(plexRequestStarted.await(5, TimeUnit.SECONDS), "Plex browse did not start")
                plexUiFlow.update { it.copy(parent = it.parent.copy(enabled = true, unlocked = false, lockReplays = true)) }
                plexController.plexSessionGen.incrementAndGet()
                plexRequestReleased.countDown()
                withTimeout(5_000) {
                    plexUiFlow.first { !it.plex.isLoadingHome }
                }
                assertFalse(plexUiFlow.value.plex.isLoadingHome)
            } finally {
                plexRequestReleased.countDown()
                mockPlexClient.dispatcher.executorService.shutdownNow()
            }

            // C) DvrController.launchDvr surfaces exceptions instead of silently swallowing
            val dvrToasts = ToastController(scope, mainImmediate = testDispatcher)
            val dvrUiFlow = MutableStateFlow(MainUiState())
            val dvrUi = object : UiStateAccess {
                override val value: MainUiState get() = dvrUiFlow.value
                override fun update(transform: (MainUiState) -> MainUiState) = dvrUiFlow.update(transform)
            }
            val dvrController = DvrController(
                parent = scope,
                ui = dvrUi,
                host = object : DvrHost {
                    override fun openSettings() {}
                    override fun refreshActiveConfiguredSecrets() {}
                    override fun resolveAuthoritativeChannel(channel: ChannelEntity) = channel
                    override suspend fun strictestBroadcastRating(channel: ChannelEntity, startSec: Long, endSec: Long) = ""
                    override fun allowsChannelWithPrefs(
                        channel: ChannelEntity,
                        rules: ParentRules,
                        channelPrefs: Map<String, ChannelPrefEntity>,
                        profile: UserProfileEntity,
                    ) = true
                    override fun catalogIndex() = com.dialbird.app.store.CatalogIndex.EMPTY
                },
                platform = object : DvrPlatform {
                    override fun putDvrPadding(pre: Int, post: Int) {}
                    override fun putCommercialSkipMode(mode: CommercialSkipMode) {}
                    override fun putCommercialJumpSec(sec: Int) {}
                    override suspend fun scheduleRecording(item: Recording, prePaddingMinutes: Int, postPaddingMinutes: Int) = item
                    override fun stopRecordingService(recordingId: String) {}
                    override suspend fun removeRecording(item: Recording, forceRemoveRowOnly: Boolean): RecordingRemoveResult {
                        throw IllegalStateException("Disk remove boom")
                    }
                    override fun clearSafTreeUri() {}
                    override fun isSafTreeWritable(treeUri: String) = false
                    override fun persistSafTreeUri(treeUri: String) = false
                    override fun saveSafTreeUri(treeUri: String) {}
                    override fun describeConfiguredTree(): String? = null
                    override fun resolvePlaybackUris(item: Recording) = emptyList<String>()
                    override fun isChasePlayReady(item: Recording) = false
                    override fun testSmbConnection(config: SmbDvrConfig) = SmbTestResult(ok = false)
                },
                secretStore = InMemorySecretStore(),
                dbProvider = { db },
                configMutex = Mutex(),
                toasts = dvrToasts,
                strings = KeyTokenStrings,
                ioDispatcher = Dispatchers.IO,
                mainImmediate = testDispatcher,
            )
            dvrController.removeRecording(
                Recording(
                    id = "rec-err",
                    channelId = "ch-1",
                    sourceId = "src-1",
                    channelTitle = "One",
                    groupKey = "News",
                    feedKey = "one",
                    title = "Show",
                    startMs = 1_000L,
                    endMs = 2_000L,
                ),
            )
            val toast = withTimeout(5_000) {
                dvrToasts.state.first { it != null }
            }
            assertTrue(toast?.message?.contains("Disk remove boom") == true)
        } finally {
            withContext(NonCancellable) {
                scope.coroutineContext[Job]?.cancelAndJoin()
            }
            db.close()
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 5. Wave 2A: P0-1 Desktop/Store parental rules + Kids mode + P0-2 Offline/Plex Home + v3.4 Backup + Nav
    // -------------------------------------------------------------------------
    @Test
    fun p01DesktopStoreParentalAndKidsRulesAcrossAllTargetTypes() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-w2a-p01-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dialbird.db"))
        val parentScope = CoroutineScope(SupervisorJob() + testDispatcher)
        var store: DialbirdStore? = null
        try {
            val prefs = InMemoryPreferencesStore()
            ModuleGatingPolicy.persistModules(
                prefs,
                EnabledAppModules(iptvLive = true, iptvVod = true, jellyfin = true, plex = true, sportsHub = true),
            )
            prefs.edit(commit = true) {
                putBoolean("modules_configured", true)
                putBoolean("onboarding_completed", true)
            }
            val createdStore = DialbirdStore(
                httpClient = offlineHttp,
                parentScope = parentScope,
                prefs = prefs,
                parental = ParentalControls(prefs),
                secretStore = InMemorySecretStore(),
                dbProvider = { db },
                playbackEngine = FakePlaybackEngine(),
                storePlatform = JvmStorePlatformHost(),
                espnFetcher = noOpEspnFetcher(),
                mainImmediate = testDispatcher,
            )
            store = createdStore

            val familyChannel = ChannelEntity(
                channelId = "ch-fam",
                sourceId = "src-1",
                streamRef = "https://cdn.example.com/fam.ts",
                title = "PBS Kids",
                rawGroup = "Kids",
                bucket = "Kids",
                visibility = "visible",
            )
            val adultChannel = ChannelEntity(
                channelId = "ch-adult",
                sourceId = "src-1",
                streamRef = "https://cdn.example.com/adult.ts",
                title = "Adult XXX Late Night",
                rawGroup = "Adult",
                bucket = "Adult",
                visibility = "visible",
            )
            val horrorVod = ActivePlaybackTarget.IptvVodItem(
                item = VodCatalogItem(
                    id = "vod-1",
                    sourceId = "src-1",
                    kind = VodKind.MOVIE,
                    title = "Slasher",
                    categoryId = "cat-horror",
                    categoryName = "Horror",
                    rating = "R",
                ),
            )
            val kidsVod = ActivePlaybackTarget.IptvVodItem(
                item = VodCatalogItem(
                    id = "vod-2",
                    sourceId = "src-1",
                    kind = VodKind.MOVIE,
                    title = "Cartoon",
                    categoryId = "cat-family",
                    categoryName = "Family",
                    rating = "G",
                ),
            )
            val matureJellyfin = ActivePlaybackTarget.JellyfinItemTarget(
                item = JellyfinItem(
                    id = "jf-ma",
                    name = "Mature Show",
                    type = "Movie",
                    officialRating = "TV-MA",
                    libraryViewName = "Movies",
                ),
                plan = JellyfinPlaybackPlan(
                    itemId = "jf-ma",
                    mediaSourceId = "ms",
                    playSessionId = "ps",
                    directPlayUrl = "https://jf.example.com/video.mp4",
                    authHeaderValue = "MediaBrowser Token=\"t\"",
                ),
            )
            val rPlex = ActivePlaybackTarget.PlexItemTarget(
                item = PlexMediaItem(
                    ratingKey = "px-r",
                    key = "/library/metadata/px-r",
                    type = "movie",
                    title = "R Movie",
                    contentRating = "R",
                    librarySectionTitle = "Movies",
                ),
                plan = PlexPlaybackPlan(
                    ratingKey = "px-r",
                    sessionIdentifier = "sess",
                    playbackMode = PlexPlaybackMode.FORCE_DIRECT_PLAY,
                    routeTier = PlexRouteTier.LAN_HTTP,
                    primaryUrl = "https://plex.example.com/v.mp4",
                ),
            )
            val replayTarget = ActivePlaybackTarget.ReplayVod(
                replay = SportsReplayEntity(
                    replayId = "rep-1",
                    sourceId = "src-1",
                    categoryName = "Sports",
                    title = "Replay Game",
                    streamRef = "https://cdn.example.com/rep.mp4",
                ),
                gameId = null,
                originTeamKey = null,
            )
            val catchupTarget = ActivePlaybackTarget.CatchupProgram(
                channel = familyChannel,
                program = EpgProgramEntity(
                    sourceId = "src-1",
                    tvgIdLower = "pbs",
                    startEpochSec = 100L,
                    endEpochSec = 200L,
                    title = "Cartoon Hour",
                ),
                gameId = null,
                originTeamKey = null,
            )

            val lockedRules = ParentRules(
                enabled = true,
                unlocked = false,
                blockAdult = true,
                lockReplays = true,
                groups = setOf("Horror"),
                maxRating = "TV-PG",
            )
            val famTarget = ActivePlaybackTarget.LiveChannel(familyChannel, emptyList(), 0, null, null)
            val adultTarget = ActivePlaybackTarget.LiveChannel(adultChannel, emptyList(), 0, null, null)
            // CastStoreOps delegates directly to DialbirdStore (even with CastBridge.NoOp on Desktop)
            assertTrue(createdStore.castStoreOps.isTargetAllowedByRules(famTarget, lockedRules))
            assertFalse(createdStore.castStoreOps.isTargetAllowedByRules(adultTarget, lockedRules))
            assertFalse(createdStore.castStoreOps.isTargetAllowedByRules(horrorVod, lockedRules))
            assertFalse(createdStore.castStoreOps.isTargetAllowedByRules(kidsVod, lockedRules)) // lockReplays = true
            assertFalse(createdStore.castStoreOps.isTargetAllowedByRules(matureJellyfin, lockedRules))
            assertFalse(createdStore.castStoreOps.isTargetAllowedByRules(rPlex, lockedRules))
            assertFalse(createdStore.castStoreOps.isTargetAllowedByRules(replayTarget, lockedRules))
            assertFalse(createdStore.castStoreOps.isTargetAllowedByRules(catchupTarget, lockedRules))

            val selective = lockedRules.copy(lockReplays = false)
            val groupOnly = ActivePlaybackTarget.IptvVodItem(item = horrorVod.item.copy(rating = "G"))
            val ratingOnly = ActivePlaybackTarget.IptvVodItem(item = kidsVod.item.copy(rating = "R"))
            assertTrue(createdStore.castStoreOps.isTargetAllowedByRules(kidsVod, selective))
            assertFalse(createdStore.castStoreOps.isTargetAllowedByRules(groupOnly, selective))
            assertFalse(createdStore.castStoreOps.isTargetAllowedByRules(ratingOnly, selective))
            val replayRules = selective.copy(maxRating = null)
            assertTrue(createdStore.castStoreOps.isTargetAllowedByRules(replayTarget, replayRules))
            assertFalse(createdStore.castStoreOps.isTargetAllowedByRules(replayTarget, replayRules.copy(groups = setOf("Sports"))))

            // Kids profile WITHOUT explicit allowedGroupsJson still blocks adult & mature content when parent lock is off
            val kidsNoGroups = UserProfileEntity(
                id = "kids-1",
                name = "Kiddo",
                isKidsProfile = true,
                allowedGroupsJson = null,
            )
            val permissiveGlobal = ParentRules(enabled = false, unlocked = true)
            createdStore.mutableUiState.update { it.copy(activeProfile = kidsNoGroups, parent = permissiveGlobal) }
            assertTrue(createdStore.isTargetAllowedByRules(famTarget, permissiveGlobal))
            assertFalse(createdStore.isTargetAllowedByRules(adultTarget, permissiveGlobal))
            assertFalse(createdStore.isTargetAllowedByRules(matureJellyfin, permissiveGlobal))
            assertFalse(createdStore.isTargetAllowedByRules(rPlex, permissiveGlobal))
        } finally {
            closeDatabaseAfterWork(
                scope = parentScope,
                db = db,
                store = store,
                onBeforeJoin = { withContext(testDispatcher) { store?.onCleared() } },
            )
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun p02OfflineVodContinueWatchingPlexHomeLockAndMutationGuards() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-w2a-p02-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dialbird.db"))
        val parentScope = CoroutineScope(SupervisorJob() + testDispatcher)
        var store: DialbirdStore? = null
        try {
            val prefs = InMemoryPreferencesStore()
            ModuleGatingPolicy.persistModules(
                prefs,
                EnabledAppModules(iptvLive = true, iptvVod = true, jellyfin = true, plex = true),
            )
            prefs.edit(commit = true) {
                putBoolean("modules_configured", true)
                putBoolean("onboarding_completed", true)
            }
            val secretStore = InMemorySecretStore().apply {
                setPlexConfig(
                    PlexConfig(
                        enabled = true,
                        accountToken = "plex-acct",
                        serverName = "HomePlex",
                        serverMachineId = "srv-1",
                        serverAccessToken = "plex-srv",
                        ownerUserUuid = "owner-uuid",
                        activeHomeUserUuid = "user-a",
                    ),
                )
                setJellyfinConfig(
                    JellyfinConfig(
                        enabled = true,
                        serverUrl = "https://jf.example.com",
                        accessToken = "jf-tok",
                        userId = "jf-u",
                    ),
                )
            }
            val source = PlaylistSourceEntity(
                id = "src-1", name = "IPTV", sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name, enabled = true,
            )
            db.playlistSourceDao().upsert(source)
            secretStore.setSecrets(source.id, SourceSecrets())
            val createdStore = DialbirdStore(
                vodDownloadPlatform = object : VodDownloadPlatformHost {
                    override fun downloadsDirPath() = tempDir.resolve("downloads").apply { mkdirs() }.absolutePath
                    override fun isWifiConnected() = true
                },
                httpClient = offlineHttp,
                parentScope = parentScope,
                prefs = prefs,
                parental = ParentalControls(prefs),
                secretStore = secretStore,
                dbProvider = { db },
                playbackEngine = FakePlaybackEngine(),
                storePlatform = JvmStorePlatformHost(),
                espnFetcher = noOpEspnFetcher(),
                mainImmediate = testDispatcher,
            )
            store = createdStore
            withTimeout(5_000) {
                createdStore.uiState.first { it.plex.isConfigured && it.jellyfin.isConfigured }
            }

            val dlUserA = VodDownloadEntity(
                downloadId = "dl-a",
                profileId = UserProfileEntity.DEFAULT_ID,
                sourceId = "plex",
                itemKind = "plex_movie",
                itemId = "m-a",
                title = "Plex User A Movie",
                subtitle = "Family",
                streamRef = "https://plex.example.com/a.mp4",
                localPath = tempDir.resolve("a.mp4").absolutePath,
                status = VodDownloadEntity.STATUS_COMPLETED,
                plexServerMachineId = "srv-1",
                plexUserUuid = "user-a",
            )
            val dlUserB = dlUserA.copy(
                downloadId = "dl-b",
                itemId = "m-b",
                title = "Plex User B Movie",
                plexUserUuid = "user-b",
            )
            val dlAdultIptv = VodDownloadEntity(
                downloadId = "dl-adult",
                profileId = UserProfileEntity.DEFAULT_ID,
                sourceId = "src-1",
                itemKind = "iptv_movie",
                itemId = "v-adult",
                title = "Adult VOD",
                subtitle = "Adult XXX",
                streamRef = "https://cdn.example.com/adult.mp4",
                localPath = tempDir.resolve("adult.mp4").absolutePath,
                status = VodDownloadEntity.STATUS_COMPLETED,
            )
            val progA = PlaybackProgressEntity(
                itemKey = PlaybackProgressEntity.buildKey("offline_vod", "dl-a"),
                itemType = "offline_vod",
                itemId = "dl-a",
                title = "Plex User A Movie",
                positionMs = 30_000L,
                durationMs = 120_000L,
                updatedAtEpochMs = 5_000L,
            )
            val progB = progA.copy(
                itemKey = PlaybackProgressEntity.buildKey("offline_vod", "dl-b"),
                itemId = "dl-b",
                title = "Plex User B Movie",
            )

            val baseState = createdStore.uiState.value.copy(
                vodDownloads = listOf(dlUserA, dlUserB, dlAdultIptv),
                continueWatching = listOf(progA, progB),
                plex = createdStore.uiState.value.plex.copy(
                    homeSessionLocked = false,
                    serverMachineId = "srv-1",
                    activeHomeUserUuid = "user-a",
                ),
            )
            val cwUnlocked = createdStore.computeUnifiedContinueWatching(baseState)
            assertEquals(listOf(progA.itemKey), cwUnlocked.map { it.key })

            // Locking Plex Home session blocks dl-a too
            val cwLocked = createdStore.computeUnifiedContinueWatching(
                baseState.copy(plex = baseState.plex.copy(homeSessionLocked = true)),
            )
            assertTrue(cwLocked.isEmpty())

            // Parental lockReplays blocks all offline_vod Continue Watching entries
            val cwParentalLocked = createdStore.computeUnifiedContinueWatching(
                baseState.copy(parent = ParentRules(enabled = true, unlocked = false, lockReplays = true)),
            )
            assertTrue(cwParentalLocked.isEmpty())

            // Adult download blocked for Kids profile without explicit allowlist
            val kidsState = baseState.copy(
                activeProfile = UserProfileEntity(id = "kids-p", name = "Kids", isKidsProfile = true),
            )
            val kidsMovie = dlAdultIptv.copy(
                profileId = kidsState.activeProfile.id,
                markersJson = OfflineDownloadMetadataCodec.encode(contentRating = "G", ratingKnown = true),
            )
            assertFalse(createdStore.canAccessOfflineDownload(kidsMovie, kidsState))
            assertTrue(createdStore.canAccessOfflineDownload(kidsMovie.copy(subtitle = "Family"), kidsState))

            // A playable source, URL, offline transport and downloads directory make the guard observable.
            val movie = VodCatalogItem(
                id = "r-movie", sourceId = source.id, kind = VodKind.MOVIE, title = "Restricted Film",
                categoryId = "cat-action", categoryName = "Action", rating = "TV-MA",
                streamRef = "https://media.example.invalid/allowed.mp4", containerExt = "mp4",
            )
            createdStore.mutableUiState.update {
                it.copy(
                    enabledModules = it.enabledModules.copy(iptvVod = true),
                    iptvVodEnabled = true, sources = listOf(source),
                    parent = ParentRules(enabled = true, unlocked = true, blockAdult = true, maxRating = "TV-PG"),
                )
            }
            assertTrue(createdStore.enqueueIptvVodDownload(movie).isNotBlank())
            createdStore.mutableUiState.update { it.copy(parent = it.parent.copy(unlocked = false)) }
            assertEquals("", createdStore.enqueueIptvVodDownload(movie.copy(id = "another-movie")))

            // disconnectPlex / disconnectJellyfin blocked when mutation restricted:
            // verify parental guard toast fires AND drain any async jobs before checking secretStore.
            val priorJobs = createdStore.jobs.activeTrackedSnapshot().toSet()
            createdStore.dismissToast()
            createdStore.disconnectPlex()
            assertNotNull(withTimeout(5_000) { createdStore.toastState.first { it != null } })

            createdStore.dismissToast()
            createdStore.disconnectJellyfin()
            assertNotNull(withTimeout(5_000) { createdStore.toastState.first { it != null } })

            withContext(testDispatcher) {}
            withTimeout(5_000) { (createdStore.jobs.activeTrackedSnapshot() - priorJobs).forEach { it.join() } }
            withContext(Dispatchers.IO) {}
            assertTrue(secretStore.getPlexConfig().isConfigured)
            assertTrue(secretStore.getJellyfinConfig().isConfigured)
        } finally {
            closeDatabaseAfterWork(
                scope = parentScope,
                db = db,
                store = store,
                onBeforeJoin = { withContext(testDispatcher) { store?.onCleared() } },
            )
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun wave2AR8SafeCastOpsNavigationAndV34BackupRoundTrip() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-w2a-backup-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dialbird.db"))
        val parentScope = CoroutineScope(SupervisorJob() + testDispatcher)
        var store: DialbirdStore? = null
        try {
            val prefs = InMemoryPreferencesStore()
            ModuleGatingPolicy.persistModules(
                prefs,
                EnabledAppModules(iptvLive = true, iptvVod = true, jellyfin = true, plex = true, sportsHub = true),
            )
            prefs.edit(commit = true) {
                putBoolean("modules_configured", true)
                putBoolean("onboarding_completed", true)
            }
            val secretStore = InMemorySecretStore().apply {
                setPlexConfig(
                    PlexConfig(
                        enabled = true,
                        accountToken = "plex-secret-tok",
                        clientIdentifier = "cid-1",
                        serverName = "PlexSrv",
                        serverMachineId = "mach-1",
                        serverAccessToken = "plex-srv-tok",
                        lanBaseUrls = listOf("https://192.168.1.50:32400"),
                    ),
                )
                setTmdbConfig(TmdbConfig(enabled = true, apiReadAccessToken = "tmdb-secret-tok"))
                setUserSyncConfig(
                    UserSyncConfig(
                        enabled = true,
                        backend = UserSyncBackend.WEBDAV,
                        webDavBaseUrl = "https://dav.example.com/sync",
                        webDavUsername = "alice",
                        webDavPassword = "pw",
                        syncPassphrase = "long-passphrase-123",
                    ),
                )
            }
            db.userProfileDao().upsert(
                UserProfileEntity(
                    id = "prof-2",
                    name = "Guest",
                    isKidsProfile = false,
                    pinHash = "sha256:existing-hash",
                    createdAtEpochMs = 1_000L,
                ),
            )
            UxPreferencesStore.writeUxSettings(
                prefs,
                SyncedUxSettings(
                    dohEnabled = true,
                    dohProvider = DohProvider.QUAD9.id,
                    showFormatBadges = false,
                    subUseMargins = true,
                    simpleTvMode = true,
                    rewindOnResumeSec = 15,
                    watchedThresholdPercent = 85,
                ),
                updatedAtMs = 1_000L,
            )
            UxPreferencesStore.toggleVodWatchlistItem(
                prefs,
                UserProfileEntity.DEFAULT_ID,
                VodWatchlistItem(
                    profileId = UserProfileEntity.DEFAULT_ID,
                    itemKey = "plex:101",
                    itemKind = "plex_movie",
                    itemId = "101",
                    sourceId = "plex",
                    title = "Watchlist Movie",
                ),
                effectiveKey = "plex:101",
                nowMs = 1_000L,
            )
            UxPreferencesStore.toggleFollowedProgramme(
                prefs,
                UserProfileEntity.DEFAULT_ID,
                titleQuery = "Evening News",
                channelId = null,
                createRule = {
                    FollowedProgrammeRule(
                        id = "fp-1",
                        profileId = UserProfileEntity.DEFAULT_ID,
                        titleQuery = "Evening News",
                        notifyBeforeMinutes = 15,
                        notifyEnabled = true,
                        autoRecord = false,
                    )
                },
                nowMs = 1_000L,
            )
            val createdStore = DialbirdStore(
                httpClient = offlineHttp,
                parentScope = parentScope,
                prefs = prefs,
                parental = ParentalControls(prefs),
                secretStore = secretStore,
                dbProvider = { db },
                playbackEngine = FakePlaybackEngine(),
                storePlatform = JvmStorePlatformHost(),
                espnFetcher = noOpEspnFetcher(),
                mainImmediate = testDispatcher,
            )
            store = createdStore
            withTimeout(5_000) {
                createdStore.uiState.first { it.plex.isConfigured && it.tmdbConfigured }
            }

            // Navigation helpers + unclamped OnboardingStepKind
            createdStore.openOnboardingWizard(OnboardingStepKind.PLEX_SIGN_IN)
            assertTrue(createdStore.uiState.value.showOnboardingOverlay)
            assertEquals(OnboardingStepKind.PLEX_SIGN_IN, createdStore.uiState.value.onboardingInitialStepKind)
            createdStore.finishOnboarding()
            createdStore.openOnboardingWizard(6)
            assertEquals(6, createdStore.uiState.value.onboardingInitialStep)

            createdStore.openChannelSearch("espn")
            assertEquals(NavSection.TV_GUIDE, createdStore.uiState.value.activeSection)
            assertEquals("espn", createdStore.uiState.value.guideSearchQuery)
            createdStore.clearGuideSearchQuery()
            assertEquals("", createdStore.uiState.value.guideSearchQuery)

            createdStore.openWatchlistEntry(
                VodWatchlistItem(
                    profileId = UserProfileEntity.DEFAULT_ID,
                    itemKey = "plex:101",
                    itemKind = "plex_movie",
                    itemId = "101",
                    sourceId = "plex",
                    title = "Watchlist Movie",
                ),
            )
            assertEquals(NavSection.VOD_LIBRARY, createdStore.uiState.value.activeSection)

            // R8-safe CastStoreOps Plex helpers (empty before endpoint race, non-throwing calls)
            assertEquals("", createdStore.castStoreOps.currentPlexEndpointBaseUrl())
            createdStore.castStoreOps.reportPlexTimelineTransition(
                item = PlexMediaItem(
                    ratingKey = "101",
                    key = "/library/metadata/101",
                    type = "movie",
                    title = "Watchlist Movie",
                ),
                sessionIdentifier = "",
                state = "stopped",
                positionMs = 0L,
                durationMs = 10_000L,
                owner = null,
            )

            // Export encrypted v3.4 backup and restore after clearing state
            val exported = createdStore.exportBackupJson(includeCredentials = true, passphrase = "backup-passphrase-99")
            val sanitizedExport = createdStore.exportBackupJson(includeCredentials = false)

            // Wipe state on secondary store / same store
            secretStore.clearPlexConfig()
            secretStore.clearTmdbConfig()
            secretStore.clearUserSyncConfig()
            db.userProfileDao().deleteById("prof-2")
            UxPreferencesStore.replaceVodWatchlistAll(prefs, emptyList())
            UxPreferencesStore.replaceFollowedProgrammesAll(prefs, emptyList())
            UxPreferencesStore.writeUxSettings(prefs, SyncedUxSettings(), updatedAtMs = 2_000L)

            createdStore.importBackupJson(exported, passphrase = "backup-passphrase-99")
            assertEquals("plex-secret-tok", secretStore.getPlexConfig().accountToken)
            assertEquals("tmdb-secret-tok", secretStore.getTmdbConfig().apiReadAccessToken)
            assertEquals("long-passphrase-123", secretStore.getUserSyncConfig().syncPassphrase)
            val restoredProf = db.userProfileDao().getById("prof-2")
            assertNotNull(restoredProf)
            assertEquals("sha256:existing-hash", restoredProf.pinHash)
            val restoredUx = UxPreferencesStore.readUxSettings(prefs)
            assertTrue(restoredUx.dohEnabled)
            assertEquals(DohProvider.QUAD9.id, restoredUx.dohProvider)
            assertFalse(restoredUx.showFormatBadges)
            assertTrue(restoredUx.simpleTvMode)
            assertEquals(15, restoredUx.rewindOnResumeSec)
            assertEquals(85, restoredUx.watchedThresholdPercent)
            assertTrue(UxPreferencesStore.readVodWatchlist(prefs).any { it.itemKey == "plex:101" })
            assertTrue(UxPreferencesStore.readFollowedProgrammes(prefs).any { it.id == "fp-1" })

            // Sanitized restore preserves existing profile PIN hash rather than wiping it
            createdStore.importBackupJson(sanitizedExport, passphrase = null, allowPlaintextCredentials = false)
            assertEquals("sha256:existing-hash", db.userProfileDao().getById("prof-2")?.pinHash)
        } finally {
            closeDatabaseAfterWork(
                scope = parentScope,
                db = db,
                store = store,
                onBeforeJoin = { withContext(testDispatcher) { store?.onCleared() } },
            )
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun p01DesktopStoreParentalBlocksAndClosesActivePlaybackWithoutCastBridge() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-w6b-p01-live-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dialbird.db"))
        val parentScope = CoroutineScope(SupervisorJob() + testDispatcher)
        var store: DialbirdStore? = null
        try {
            val prefs = InMemoryPreferencesStore()
            ModuleGatingPolicy.persistModules(
                prefs,
                EnabledAppModules(iptvLive = true, iptvVod = true, jellyfin = true, plex = true, sportsHub = true),
            )
            prefs.edit(commit = true) {
                putBoolean("modules_configured", true)
                putBoolean("onboarding_completed", true)
            }
            val parental = ParentalControls(prefs)

            val secretStore = InMemorySecretStore().apply {
                setSecrets("src-1", SourceSecrets())
            }
            val adultChannel = ChannelEntity(
                channelId = "ch-adult-live",
                sourceId = "src-1",
                streamRef = "https://cdn.example.com/adult.ts",
                title = "Adult XXX Channel",
                rawGroup = "Adult",
                bucket = "Adult",
                visibility = "visible",
            )
            val replay = SportsReplayEntity(
                replayId = "rep-live",
                sourceId = "src-1",
                categoryName = "Sports",
                title = "Match Replay",
                streamRef = "https://cdn.example.com/rep.mp4",
            )
            val vodMovie = VodCatalogItem(
                id = "vod-r",
                sourceId = "src-1",
                kind = VodKind.MOVIE,
                title = "Restricted Movie",
                categoryId = "cat-drama",
                categoryName = "Drama",
                rating = "R",
                streamRef = "https://cdn.example.com/movie.mp4",
            )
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
            db.channelDao().insertBatch(listOf(adultChannel))

            val engine = FakePlaybackEngine()
            // Desktop uses default CastBridge.NoOp (castBridgeFactory omitted)
            val createdStore = DialbirdStore(
                httpClient = offlineHttp,
                parentScope = parentScope,
                prefs = prefs,
                parental = parental,
                secretStore = secretStore,
                dbProvider = { db },
                playbackEngine = engine,
                storePlatform = JvmStorePlatformHost(),
                espnFetcher = noOpEspnFetcher(),
                mainImmediate = testDispatcher,
            )
            store = createdStore
            createdStore.onForegroundStart()
            assertEquals(null, createdStore.submitParentPin("1234", create = true))
            assertTrue(createdStore.uiState.value.parent.unlocked)
            createdStore.changeParentRules(
                ParentRules(enabled = true, unlocked = true, blockAdult = true, lockReplays = true),
            )
            withTimeout(5_000) {
                createdStore.uiState.first { it.allEnabledChannels.any { ch -> ch.channelId == "ch-adult-live" } }
            }

            // 1. Play adult channel while unlocked -> opens cleanly
            createdStore.openChannelInSinglePlayer(adultChannel)
            withTimeout(5_000) {
                createdStore.uiState.first { it.singlePlayer.isSinglePlayerOpen && it.singlePlayer.activeChannelId == "ch-adult-live" }
                engine.slots.first { it[0]?.channelId == "ch-adult-live" }
            }
            assertTrue("ch-adult-live" in engine.openedChannelIds)

            // 2. Relock parental controls mid-playback -> closes single player immediately even with CastBridge.NoOp
            val stopsBeforeLock = engine.stopCount.get()
            createdStore.lockParentalControls()
            assertFalse(createdStore.uiState.value.singlePlayer.isSinglePlayerOpen)
            assertFalse(0 in engine.slots.value)
            assertTrue(engine.stopCount.get() > stopsBeforeLock)

            // 3. Attempting to open restricted channel / replay / VOD while locked must NOT open PlaybackEngine
            val openedBeforeBlocked = engine.openedChannelIds.size
            createdStore.openChannelInSinglePlayer(adultChannel)
            createdStore.openSportsReplay(replay)
            createdStore.openIptvVodPlayback(vodMovie)
            withContext(testDispatcher) { }
            assertEquals(openedBeforeBlocked, engine.openedChannelIds.size)
            assertFalse(createdStore.uiState.value.singlePlayer.isSinglePlayerOpen)
        } finally {
            closeDatabaseAfterWork(
                scope = parentScope,
                db = db,
                store = store,
                onBeforeJoin = { withContext(testDispatcher) { store?.onCleared() } },
            )
            tempDir.deleteRecursively()
        }
    }


    @Test
    fun profileProjectionCannotRollBackANewerWatchlistEdit() = runBlocking {
        val dir = Files.createTempDirectory("watchlist-reload-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(dir.resolve("dialbird.db"))
        val parent = CoroutineScope(SupervisorJob() + testDispatcher)
        val paused = CompletableDeferred<Runnable>()
        val projection = CoroutineName("pause-profile-projection")
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                if (context[CoroutineName] == projection && paused.complete(block)) return
                Dispatchers.Default.dispatch(context, block)
            }
        }
        val prefs = InMemoryPreferencesStore()
        ModuleGatingPolicy.persistModules(prefs, EnabledAppModules(iptvLive = true, iptvVod = true))
        prefs.edit(commit = true) {
            putBoolean("modules_configured", true)
            putBoolean("onboarding_completed", true)
        }
        val store = DialbirdStore(
            httpClient = offlineHttp, parentScope = parent, prefs = prefs,
            parental = ParentalControls(prefs), secretStore = InMemorySecretStore(),
            dbProvider = { db }, playbackEngine = FakePlaybackEngine(),
            storePlatform = JvmStorePlatformHost(), espnFetcher = noOpEspnFetcher(),
            mainImmediate = testDispatcher, defaultDispatcher = dispatcher,
        )
        try {
            withTimeout(10_000) {
                store.jobs.get(com.dialbird.app.store.HostLifecycleCoordinator.JOB_BACKGROUND_INIT)?.join()
                val profile = store.uiState.value.activeProfile.id
                fun toggle(id: String) = store.toggleVodWatchlist(id, "iptv_movie", "source", id)
                assertTrue(toggle("old"))
                // Pause this reload after reading preferences and before publishing the result.
                val reload = async(projection) { store.catalogProjection.reloadProfileScopedState(profile) }
                val resume = paused.await()
                try {
                    assertFalse(toggle("old"))
                    assertTrue(toggle("new"))
                    assertNotNull(store.toggleFollowProgramme("New Show"))
                } finally {
                    resume.run()
                }
                reload.await()
                assertEquals(listOf("new"), store.uiState.value.vodWatchlist.map { it.itemId })
                assertEquals(listOf("New Show"), store.uiState.value.followedProgrammes.map { it.titleQuery })
            }
        } finally {
            closeDatabaseAfterWork(
                scope = parent,
                db = db,
                store = store,
                onBeforeJoin = { withContext(testDispatcher) { store.onCleared() } },
            )
            dir.deleteRecursively()
        }
    }

    @Test
    fun p02WatchlistFilteringAndSmartRuleEvaluationTrigger() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-w6b-p02-smart-").toFile()
        val downloadsDir = File(tempDir, "downloads").apply { mkdirs() }
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dialbird.db"))
        val parentScope = CoroutineScope(SupervisorJob() + testDispatcher)
        var store: DialbirdStore? = null
        var mockOkClient: okhttp3.OkHttpClient? = null
        try {
            db.userProfileDao().upsert(
                UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Default", plexHomeUserUuid = "u-owner"),
            )
            val prefs = InMemoryPreferencesStore()
            ModuleGatingPolicy.persistModules(
                prefs,
                EnabledAppModules(iptvLive = true, iptvVod = true, jellyfin = true, plex = true),
            )
            prefs.edit(commit = true) {
                putBoolean("modules_configured", true)
                putBoolean("onboarding_completed", true)
            }

            val secretStore = InMemorySecretStore().apply {
                setPlexConfig(
                    PlexConfig(
                        enabled = true,
                        accountToken = "plex-acct",
                        serverName = "HomePlex",
                        serverMachineId = "srv-smart-1",
                        serverAccessToken = "plex-srv",
                        ownerUserUuid = "u-owner",
                        activeHomeUserUuid = "u-owner",
                        homeUserTokens = mapOf("u-owner" to "plex-srv"),
                        lanBaseUrls = listOf("https://192-168-0-50.abc.plex.direct:32400"),
                    ),
                )
            }
            val createdStore = DialbirdStore(
                httpClient = offlineHttp,
                parentScope = parentScope,
                prefs = prefs,
                parental = ParentalControls(prefs),
                secretStore = secretStore,
                dbProvider = { db },
                playbackEngine = FakePlaybackEngine(),
                storePlatform = JvmStorePlatformHost(),
                espnFetcher = noOpEspnFetcher(),
                mainImmediate = testDispatcher,
            )
            store = createdStore
            withTimeout(5_000) {
                createdStore.uiState.first {
                    it.plex.isConfigured && !it.plex.homeSessionLocked && it.activeProfile.plexHomeUserUuid == "u-owner"
                }
            }

            // 1. Watchlist respects profile isolation, Plex Home lock, and parental lockReplays
            assertTrue(
                createdStore.toggleVodWatchlist(
                    itemId = "511",
                    itemKind = "plex_episode",
                    sourceId = "plex",
                    title = "Severance S1E2",
                ),
            )
            assertTrue(
                createdStore.toggleVodWatchlist(
                    itemId = "jf-1",
                    itemKind = "jellyfin_movie",
                    sourceId = "jellyfin",
                    title = "JF Documentary",
                ),
            )
            assertEquals(2, createdStore.uiState.value.vodWatchlist.size, "A startup projection lost a watchlist edit")

            // Locking Plex Home hides Plex watchlist entries on reload/profile sync while keeping Jellyfin.
            // Bump plexSessionGen on testDispatcher so any in-flight startup initializeFromStore() cannot overwrite the lock.
            withContext(testDispatcher) {
                createdStore.plexController.plexSessionGen.incrementAndGet()
                secretStore.setPlexConfig(secretStore.getPlexConfig()!!.copy(homeSessionLocked = true))
                createdStore.uiStateHolder.update { it.copy(plex = it.plex.copy(homeSessionLocked = true)) }
                createdStore.toggleVodWatchlist(
                    itemId = "vod-9",
                    itemKind = "iptv_movie",
                    sourceId = "src-1",
                    title = "IPTV Movie",
                )
            }
            assertFalse(createdStore.uiState.value.vodWatchlist.any { it.sourceId == "plex" })
            assertTrue(createdStore.uiState.value.vodWatchlist.any { it.sourceId == "jellyfin" })

            // Parental lockReplays blocks new watchlist mutations
            createdStore.uiStateHolder.update {
                it.copy(parent = ParentRules(enabled = true, unlocked = false, lockReplays = true))
            }
            assertFalse(
                createdStore.toggleVodWatchlist(
                    itemId = "vod-blocked",
                    itemKind = "iptv_movie",
                    sourceId = "src-1",
                    title = "Blocked Movie",
                ),
            )

            // 2. VodDownloadController.upsertPlexSmartRule(enabled = true) triggers evaluatePlexSmartRules
            secretStore.setPlexConfig(secretStore.getPlexConfig()!!.copy(homeSessionLocked = false))
            val payloadBytes = "SMART_RULE_EPISODE_PAYLOAD".encodeToByteArray()
            val smartOkClient = IptvHttpClient.createGuardedClient(
                upstreamDns = object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("192.168.0.50"))
                },
                defaultAllowPrivateLan = true,
            ).newBuilder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    val url = req.url.toString()
                    when {
                        "/library/metadata/500/children" in url -> Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(
                                """{"MediaContainer":{"Metadata":[{"ratingKey":"501","key":"/library/metadata/501/children","type":"season","title":"Season 1","index":1}]}}"""
                                    .toResponseBody("application/json".toMediaType()),
                            )
                            .build()
                        "/library/metadata/501/children" in url -> Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(
                                """{"MediaContainer":{"Metadata":[{"ratingKey":"511","key":"/library/metadata/511","type":"episode","title":"Unwatched Ep","grandparentRatingKey":"500","grandparentTitle":"Severance","parentIndex":1,"index":1,"viewCount":0,"Media":[{"container":"mp4","Part":[{"id":1,"key":"/library/parts/1/file.mp4","container":"mp4","size":${payloadBytes.size}}]}]}]}}"""
                                    .toResponseBody("application/json".toMediaType()),
                            )
                            .build()
                        "/library/parts/1/file.mp4" in url -> Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .header("Content-Length", payloadBytes.size.toString())
                            .body(payloadBytes.toResponseBody("video/mp4".toMediaType()))
                            .build()
                        else -> Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body("""{"MediaContainer":{}}""".toResponseBody("application/json".toMediaType()))
                            .build()
                    }
                }
                .build()
                .also { mockOkClient = it }

            val controllerUiFlow = MutableStateFlow(
                MainUiState(
                    enabledModules = EnabledAppModules(plex = true),
                    plex = PlexUiState(
                        isConfigured = true,
                        serverMachineId = "srv-smart-1",
                        activeHomeUserUuid = "u-owner",
                        homeSessionLocked = false,
                    ),
                ),
            )
            val controllerUi = object : UiStateAccess {
                override val value: MainUiState get() = controllerUiFlow.value
                override fun update(transform: (MainUiState) -> MainUiState) = controllerUiFlow.update(transform)
            }
            val mockIptvHttp = IptvHttpClient(smartOkClient)
            val vodController = VodDownloadController(
                parent = parentScope,
                ui = controllerUi,
                dbProvider = { db },
                secretStore = secretStore,
                httpClient = mockIptvHttp,
                platform = object : VodDownloadPlatformHost {
                    override fun downloadsDirPath(): String = downloadsDir.absolutePath
                    override fun isWifiConnected(): Boolean = true
                    override fun maxOfflineStorageBytes(): Long = 10_000_000L
                    override fun deleteLocalFile(path: String): Boolean = File(path).delete()
                },
                toasts = ToastController(parentScope, mainImmediate = testDispatcher),
                playback = noOpPlaybackHost(),
                openOfflineFile = {},
                ioDispatcher = Dispatchers.IO,
                mainImmediate = testDispatcher,
                plexClientFactory = { PlexClient(mockIptvHttp) },
                plexConfigProvider = { secretStore.getPlexConfig() },
                plexRouteProvider = { "https://192-168-0-50.abc.plex.direct:32400" to PlexRouteTier.LAN_HTTP },
            )

            // Upserting an enabled smart rule must automatically trigger evaluatePlexSmartRules
            vodController.upsertPlexSmartRule(
                PlexDownloadRuleEntity(
                    profileId = UserProfileEntity.DEFAULT_ID,
                    serverMachineId = "srv-smart-1",
                    seriesRatingKey = "500",
                    seriesTitle = "Severance",
                    keepNextUnwatchedCount = 1,
                    downloadMode = PlexDownloadMode.ORIGINAL.name,
                    wifiOnly = true,
                    enabled = true,
                ),
            )
            val completedSmartEp = withTimeout(5_000) {
                controllerUiFlow.first { st ->
                    st.vodDownloads.any { it.itemId == "511" && it.status == VodDownloadEntity.STATUS_COMPLETED }
                }.vodDownloads.first { it.itemId == "511" }
            }
            assertEquals("u-owner", completedSmartEp.plexUserUuid)
            assertTrue(File(completedSmartEp.localPath).isFile, "Smart download completed without a local file")
        } finally {
            closeDatabaseAfterWork(
                scope = parentScope,
                db = db,
                store = store,
                onBeforeJoin = { withContext(testDispatcher) { store?.onCleared() } },
            )
            mockOkClient?.shutdownForTest()
            tempDir.deleteRecursively()
        }
    }
}
