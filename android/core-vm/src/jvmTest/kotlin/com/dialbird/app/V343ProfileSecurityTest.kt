package com.dialbird.app

import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ModuleGatingPolicy
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.ingest.IptvHttpClient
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
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.vm.ProfileHost
import com.dialbird.app.vm.ToastController
import com.dialbird.app.vm.core.EspnFetcher
import com.dialbird.app.data.config.StartupCacheStats
import com.dialbird.app.data.config.StartupCatalogSnapshot
import com.dialbird.app.data.config.FollowedProgrammeRule
import com.dialbird.app.data.config.UxPreferencesStore
import com.dialbird.app.data.config.VodWatchlistItem
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinLibraryView
import com.dialbird.app.sports.LiveScoreAlert
import com.dialbird.app.vm.DvrController
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodCategory
import com.dialbird.app.vod.VodKind
import com.dialbird.app.vm.core.JvmSourceSyncPlatform
import com.dialbird.app.vm.core.JvmStorePlatformHost
import com.dialbird.app.vm.core.SourceSyncPlatform
import com.dialbird.app.vm.core.StorePlatformHost
import com.dialbird.app.vm.core.TvHomeHook
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.FavoriteChannelEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.recording.Recording
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.vm.core.UiStateAccess
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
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
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** v3.4.3 regression tests for D-17, D-18, D-19 and D-42 (household profiles and PIN gates). */
@OptIn(ExperimentalCoroutinesApi::class)
class V343ProfileSecurityTest {
    private suspend fun drainPickerWork(store: DialbirdStore) = withTimeout(10_000) {
        withContext(testDispatcher) {}
        for (key in listOf(
            com.dialbird.app.store.HostLifecycleCoordinator.JOB_BACKGROUND_INIT,
            com.dialbird.app.store.HostLifecycleCoordinator.JOB_OPEN_SLOT0,
            com.dialbird.app.store.ParentalSessionCoordinator.JOB_GUIDE_PREVIEW,
            com.dialbird.app.store.SettingsCoordinator.JOB_TV_HOME_SYNC,
            com.dialbird.app.store.SettingsCoordinator.JOB_TV_HOME_WATCH_NEXT,
        )) {
            store.jobs.get(key)?.join()
        }
        withContext(testDispatcher) {}
    }


    private val offlineOkClient = okhttp3.OkHttpClient.Builder().addInterceptor { throw IOException("Offline test") }.build()
    private val offlineHttp = IptvHttpClient(offlineOkClient)
    private val mainExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dialbird-v343-profile-main").apply { isDaemon = true }
    }
    private val testDispatcher = mainExecutor.asCoroutineDispatcher()

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @AfterTest
    fun tearDown() {
        StreamUrlResolver.resetConfiguredSecretsForTest()
        offlineOkClient.shutdownForTest()
        Dispatchers.resetMain()
        runCatching { testDispatcher.close() }
        mainExecutor.shutdownNow()
    }

    private class FakePlaybackEngine : PlaybackEngine {
        val openedChannelIds = CopyOnWriteArrayList<String>()
        private val listeners = CopyOnWriteArrayList<PlaybackEngineListener>()
        private val _slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
        override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots.asStateFlow()

        fun showFirstFrame(slot: PlayerSlotState) {
            listeners.forEach { it.onFirstVideoFrame(slot.slotId, slot.currentStreamUrl) }
        }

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

    private class ControllerHarness(
        val controller: ProfileController,
        val ui: MutableStateFlow<MainUiState>,
        val prefs: InMemoryPreferencesStore,
        val parental: ParentalControls,
        val db: DialbirdDatabase,
    )

    private fun withController(
        prefs: InMemoryPreferencesStore = InMemoryPreferencesStore(),
        db: DialbirdDatabase? = null,
        block: suspend (ControllerHarness, () -> ControllerHarness) -> Unit,
    ) = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-v343-profiles-").toFile()
        val openedDb = db ?: DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dialbird.db"))
        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        try {
            val parental = ParentalControls(prefs)
            fun build(): ControllerHarness {
                val uiFlow = MutableStateFlow(MainUiState())
                val ui = object : UiStateAccess {
                    override val value: MainUiState get() = uiFlow.value
                    override fun update(transform: (MainUiState) -> MainUiState) = uiFlow.update(transform)
                }
                val controller = ProfileController(
                    parent = scope,
                    ui = ui,
                    prefs = prefs,
                    parental = parental,
                    dbProvider = { openedDb },
                    host = object : ProfileHost {
                        override suspend fun onProfileSwitched(previous: UserProfileEntity, next: UserProfileEntity) = Unit
                    },
                    toasts = ToastController(scope, mainImmediate = testDispatcher),
                    ioDispatcher = Dispatchers.IO,
                    mainImmediate = testDispatcher,
                    defaultDispatcher = Dispatchers.Default,
                )
                return ControllerHarness(controller, uiFlow, prefs, parental, openedDb)
            }
            val first = build()
            first.controller.initialize()
            block(first, ::build)
        } finally {
            withContext(NonCancellable) { scope.coroutineContext[Job]?.cancelAndJoin() }
            if (db == null) openedDb.close()
            tempDir.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------- D-19

    @Test
    fun kidsExitToPinProtectedProfileTakesParentPinThenTargetPin() = withController { h, _ ->
        val c = h.controller
        c.updateProfile(UserProfileEntity.DEFAULT_ID, pin = "1111")
        val mom = c.createProfile(name = "Mom", pin = "2222")
        val kids = c.createProfile(name = "Kids", isKidsProfile = true)
        assertTrue(c.switchProfile(kids.id))

        val toMom = ProfileController.profileSwitchPinSteps(h.ui.value, mom)
        assertTrue(toMom.kidsExitPin)
        assertTrue(toMom.targetPin)
        val toDefault = ProfileController.profileSwitchPinSteps(
            h.ui.value,
            h.ui.value.profiles.first { it.id == UserProfileEntity.DEFAULT_ID },
        )
        assertTrue(toDefault.kidsExitPin)
        assertFalse(toDefault.targetPin, "Default is authorized by the Kids-exit (admin) PIN itself")

        // Each PIN is checked only against its own gate.
        assertFalse(c.switchProfile(mom.id, pinInput = "1111", targetPinInput = "9999"))
        assertEquals(kids.id, c.activeProfile.id)
        assertFalse(c.switchProfile(mom.id, pinInput = "2222", targetPinInput = "2222"))
        assertEquals(kids.id, c.activeProfile.id)
        assertTrue(c.switchProfile(mom.id, pinInput = "1111", targetPinInput = "2222"))
        assertEquals(mom.id, c.activeProfile.id)
        assertEquals(0, h.prefs.getInt("profile_pin_attempts", -1), "full success clears the shared counter")

        // A correct step-1 PIN must not reset the lockout while step 2 is brute-forced.
        assertTrue(c.switchProfile(kids.id))
        repeat(5) { assertFalse(c.switchProfile(mom.id, pinInput = "1111", targetPinInput = "0000")) }
        assertEquals(1, h.prefs.getInt("profile_pin_lockout_level", 0))
        assertFalse(c.switchProfile(mom.id, pinInput = "1111", targetPinInput = "2222"), "locked out")
    }

    @Test
    fun correctAdminPinDoesNotCountAsParentalFailure() = withController { h, _ ->
        val c = h.controller
        h.parental.setPin("3333")
        c.updateProfile(UserProfileEntity.DEFAULT_ID, pin = "1111")
        val kids = c.createProfile(name = "Kids", isKidsProfile = true)
        assertTrue(c.switchProfile(kids.id))
        assertTrue(c.switchProfile(UserProfileEntity.DEFAULT_ID, pinInput = "1111"))
        assertEquals(0, h.prefs.getInt("attempts", 0), "admin PIN match must not touch the parental counter")
        assertTrue(c.switchProfile(kids.id))
        assertTrue(c.switchProfile(UserProfileEntity.DEFAULT_ID, pinInput = "3333"))
    }

    // ---------------------------------------------------------------- D-18

    @Test
    fun protectedPinAndKidsFlagChangesNeedAnAuthorizingPin() = withController { h, _ ->
        val c = h.controller
        c.updateProfile(UserProfileEntity.DEFAULT_ID, pin = "1234")
        val teen = c.createProfile(name = "Teen")
        val kid = c.createProfile(name = "Kid", isKidsProfile = true)
        val mom = c.createProfile(name = "Mom", pin = "5555")
        assertTrue(c.switchProfile(teen.id))

        // Clearing or replacing the admin PIN from another unrestricted profile needs a PIN.
        assertFailsWith<IllegalStateException> { c.updateProfile(UserProfileEntity.DEFAULT_ID, clearPin = true) }
        assertFailsWith<IllegalStateException> { c.updateProfile(UserProfileEntity.DEFAULT_ID, pin = "0000", authPin = "9999") }
        assertTrue(h.db.userProfileDao().getById(UserProfileEntity.DEFAULT_ID)!!.pinHash.isNotBlank())
        // Non-sensitive edits stay free.
        assertEquals("Admin", c.updateProfile(UserProfileEntity.DEFAULT_ID, name = "Admin")?.name)

        // Turning Kids Mode off needs the admin/parent PIN; the target's own PIN is not enough.
        assertFailsWith<IllegalStateException> { c.updateProfile(kid.id, isKidsProfile = false) }
        assertTrue(h.db.userProfileDao().getById(kid.id)!!.isKidsProfile)
        assertFalse(c.updateProfile(kid.id, isKidsProfile = false, authPin = "1234")!!.isKidsProfile)

        // Another profile's PIN: its own PIN or the admin PIN authorizes.
        assertFailsWith<IllegalStateException> { c.updateProfile(mom.id, clearPin = true, authPin = "0000") }
        assertTrue(c.updateProfile(mom.id, clearPin = true, authPin = "5555")!!.pinHash.isBlank())
        c.updateProfile(mom.id, pin = "5555")
        assertFalse(c.deleteProfile(mom.id))
        assertFalse(c.deleteProfile(mom.id, authPin = "0000"))
        assertTrue(c.deleteProfile(mom.id, authPin = "1234"))
        assertTrue(c.updateProfile(UserProfileEntity.DEFAULT_ID, clearPin = true, authPin = "1234")!!.pinHash.isBlank())
    }

    @Test
    fun manageAuthRequirementMatrix() {
        val protectedAdult = UserProfileEntity(id = "a", name = "A", pinHash = "pbkdf2_sha256:x")
        val kid = UserProfileEntity(id = "k", name = "K", isKidsProfile = true, pinHash = "pbkdf2_sha256:y")
        fun req(p: UserProfileEntity, pin: Boolean, kidsOff: Boolean, del: Boolean, admin: Boolean, parental: Boolean, verified: Boolean) =
            ProfileController.manageAuthRequirement(p, pin, kidsOff, del, admin, parental, verified)
        assertEquals(ProfileController.ProfileManageAuth.TARGET_OR_ADMIN, req(protectedAdult, true, false, false, false, false, false))
        assertEquals(ProfileController.ProfileManageAuth.TARGET_OR_ADMIN, req(protectedAdult, false, false, true, false, false, false))
        assertEquals(ProfileController.ProfileManageAuth.NONE, req(protectedAdult, false, false, false, true, true, false))
        assertEquals(ProfileController.ProfileManageAuth.ADMIN_ONLY, req(kid, true, true, false, true, false, false))
        assertEquals(ProfileController.ProfileManageAuth.TARGET_OR_ADMIN, req(kid, true, true, false, false, false, false))
        assertEquals(ProfileController.ProfileManageAuth.NONE, req(kid, true, true, true, true, true, true))
        // A PIN-less Kids-settings unlock proves nothing: another profile's PIN still needs that PIN.
        assertEquals(ProfileController.ProfileManageAuth.TARGET_OR_ADMIN, req(protectedAdult, true, false, false, false, false, true))
    }

    // ---------------------------------------------------------------- D-17 (controller) + D-42

    @Test
    fun restoredPinProfileStartsLockedAndLastChannelIsPerProfile() {
        val prefs = InMemoryPreferencesStore()
        val tempDir = Files.createTempDirectory("dialbird-v343-coldstart-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dialbird.db"))
        try {
            var momId = ""
            withController(prefs = prefs, db = db) { h, rebuild ->
                val c = h.controller
                val mom = c.createProfile(name = "Mom", pin = "2222")
                momId = mom.id
                // Pre-3.4.3 global key written while Mom was active.
                assertTrue(c.switchProfile(mom.id, pinInput = "2222"))
                prefs.edit(commit = true) { putString(ProfileController.LEGACY_PREF_LAST_CHANNEL_ID, "ch-mom") }

                // Cold start: the PIN-protected profile is not re-activated, the picker is mandatory.
                val cold = rebuild()
                cold.controller.initialize()
                val st = cold.ui.value
                assertTrue(st.isProfileSelectionRequired)
                assertTrue(st.showProfilePicker)
                assertTrue(st.isProfilePickerVisible)
                assertNull(st.lastChannelId)
                cold.controller.dismissProfilePicker()
                assertTrue(cold.ui.value.showProfilePicker, "startup picker must not be dismissible")
                cold.controller.reloadProfiles()
                assertTrue(cold.ui.value.isProfileSelectionRequired, "reload must not fall back to Default")
                assertFalse(cold.controller.switchProfile(mom.id, pinInput = "0000"))
                assertTrue(cold.ui.value.isProfileSelectionRequired)

                // Legacy last channel migrated onto the profile that was active.
                assertNull(prefs.getString(ProfileController.LEGACY_PREF_LAST_CHANNEL_ID, null))
                assertEquals("ch-mom", prefs.getString(ProfileController.lastChannelPrefKey(mom.id), null))

                assertTrue(cold.controller.switchProfile(mom.id, pinInput = "2222"))
                assertFalse(cold.ui.value.isProfileSelectionRequired)
                assertFalse(cold.ui.value.showProfilePicker)
                assertEquals("ch-mom", cold.ui.value.lastChannelId)

                // Switching profiles swaps the last channel; Default never saw Mom's channel.
                assertTrue(cold.controller.switchProfile(UserProfileEntity.DEFAULT_ID))
                assertNull(cold.ui.value.lastChannelId)
                prefs.edit(commit = true) { putString(ProfileController.lastChannelPrefKey(UserProfileEntity.DEFAULT_ID), "ch-default") }
                assertTrue(cold.controller.switchProfile(mom.id, pinInput = "2222"))
                assertEquals("ch-mom", cold.ui.value.lastChannelId)
                assertTrue(cold.controller.switchProfile(UserProfileEntity.DEFAULT_ID))
                assertEquals("ch-default", cold.ui.value.lastChannelId)
            }
            // A restored Kids profile (even with a PIN) stays active: leaving it is gated instead.
            withController(prefs = prefs, db = db) { h, _ ->
                val kids = h.controller.createProfile(name = "Kids", isKidsProfile = true, pin = "4444")
                assertTrue(h.controller.switchProfile(kids.id, pinInput = "4444"))
            }
            withController(prefs = prefs, db = db) { h, _ ->
                assertFalse(h.ui.value.isProfileSelectionRequired)
                assertTrue(h.ui.value.activeProfile.isKidsProfile)
                // Leaving the locked placeholder is not a Kids exit.
                val locked = h.ui.value.copy(activeProfile = ProfileController.lockedPlaceholderProfile())
                val steps = ProfileController.profileSwitchPinSteps(locked, h.ui.value.profiles.first { it.id == momId })
                assertFalse(steps.kidsExitPin)
                assertTrue(steps.targetPin)
            }
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------- D-17 (store) + D-42 (store)

    @Test
    fun coldStartOnPinProfileDefersAutoResumeUntilVerifiedAndWritesPerProfileLastChannel(): Unit = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-v343-store-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dialbird.db"))
        val parentScope = CoroutineScope(SupervisorJob() + testDispatcher)
        var store: DialbirdStore? = null
        try {
            val prefs = InMemoryPreferencesStore()
            ModuleGatingPolicy.persistModules(prefs, EnabledAppModules(iptvLive = true))
            val momPinHash = ProfileController.hashPin("2222")
            prefs.edit(commit = true) {
                putBoolean("modules_configured", true)
                putBoolean("onboarding_completed", true)
                putBoolean("auto_resume_last_channel", true)
                putString(ProfileController.PREF_ACTIVE_PROFILE_ID, "prof_mom")
                putString(ProfileController.lastChannelPrefKey("prof_mom"), "ch-a")
            }
            db.userProfileDao().upsert(UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Default"))
            db.userProfileDao().upsert(UserProfileEntity(id = "prof_mom", name = "Mom", pinHash = momPinHash))
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "src-1",
                    name = "Test Source",
                    sourceType = SourceType.XTREAM.name,
                    classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
                    maxConnections = 2,
                    enabled = true,
                ),
            )
            db.channelDao().insertBatch(
                listOf(
                    ChannelEntity(
                        channelId = "ch-a", sourceId = "src-1", streamRef = "xtream:live:101",
                        title = "Alpha HD", rawGroup = "News", bucket = "News", visibility = "visible",
                    ),
                    ChannelEntity(
                        channelId = "ch-b", sourceId = "src-1", streamRef = "xtream:live:102",
                        title = "Bravo HD", rawGroup = "News", bucket = "News", visibility = "visible",
                    ),
                ),
            )
            val secretStore = InMemorySecretStore().apply {
                setSecrets(
                    "src-1",
                    SourceSecrets(
                        xtreamBaseUrl = "http://192.168.1.50:8080",
                        xtreamUsername = "tester",
                        xtreamPassword = "test-only",
                    ),
                )
            }
            val engine = FakePlaybackEngine()
            val created = DialbirdStore(
                httpClient = offlineHttp,
                parentScope = parentScope,
                prefs = prefs,
                parental = ParentalControls(prefs),
                secretStore = secretStore,
                dbProvider = { db },
                playbackEngine = engine,
                storePlatform = JvmStorePlatformHost(),
                espnFetcher = EspnFetcher { _, _, _, _, _ ->
                    EspnFetchSnapshot(
                        scoreboardEventsByLeague = emptyMap(),
                        teamSchedules = emptyMap(),
                        allEvents = emptyList(),
                        scoresStale = false,
                        lastSuccessEpochSec = 0.0,
                    )
                },
                mainImmediate = testDispatcher,
            )
            store = created
            withContext(testDispatcher) { created.onForegroundStart() }

            withTimeout(10_000) {
                created.uiState.first { it.isProfileSelectionRequired && it.allEnabledChannels.size == 2 }
            }
            drainPickerWork(created)
            assertFalse(created.uiState.value.singlePlayer.isSinglePlayerOpen, "no auto-resume behind the picker")
            assertTrue(engine.openedChannelIds.isEmpty())
            withContext(testDispatcher) { created.dismissProfilePicker() }
            drainPickerWork(created)
            assertTrue(created.uiState.value.isProfileSelectionRequired)
            assertFalse(created.uiState.value.singlePlayer.isSinglePlayerOpen)

            // A due reminder's auto-tune (and any direct tune) must not start playback behind the picker
            // or persist history under the synthetic locked-placeholder id.
            val lockedChA = created.uiState.value.allEnabledChannels.first { it.channelId == "ch-a" }
            withContext(testDispatcher) {
                created.reminders.handleForegroundAlarmReminderSync(
                    ReminderEntity(
                        reminderId = "rem-locked",
                        title = "Alpha News",
                        channelId = "ch-a",
                        triggerEpochSec = System.currentTimeMillis() / 1000L,
                    ),
                )
                created.tuneActiveReminderBanner()
                created.openChannelInSinglePlayer(lockedChA)
            }
            drainPickerWork(created)
            assertFalse(created.uiState.value.singlePlayer.isSinglePlayerOpen, "reminder auto-tune behind the picker")
            assertTrue(engine.openedChannelIds.isEmpty())
            assertNull(prefs.getString(ProfileController.lastChannelPrefKey(ProfileController.LOCKED_PROFILE_ID), null))
            assertTrue(
                db.recentChannelDao().getAllAcrossProfiles().none { it.profileId == ProfileController.LOCKED_PROFILE_ID },
                "no recent-channel rows under the locked placeholder",
            )

            assertTrue(created.switchProfile("prof_mom", pinInput = "2222"))
            withTimeout(10_000) {
                created.uiState.first { it.singlePlayer.isSinglePlayerOpen && it.singlePlayer.activeChannelId == "ch-a" }
            }
            assertEquals("prof_mom", created.uiState.value.activeProfile.id)

            // D-42: the Default profile neither sees nor overwrites Mom's last channel.
            assertTrue(created.switchProfile(UserProfileEntity.DEFAULT_ID))
            withTimeout(10_000) { created.uiState.first { it.activeProfile.id == UserProfileEntity.DEFAULT_ID } }
            assertNull(created.uiState.value.lastChannelId)
            val chB = created.uiState.value.allEnabledChannels.first { it.channelId == "ch-b" }
            withContext(testDispatcher) { created.openChannelInSinglePlayer(chB) }
            val slot = withTimeout(10_000) { engine.slots.first { it[0]?.channelId == "ch-b" }.getValue(0) }
            assertNull(created.uiState.value.lastChannelId)
            assertNull(prefs.getString(ProfileController.lastChannelPrefKey(UserProfileEntity.DEFAULT_ID), null))
            withContext(testDispatcher) { engine.showFirstFrame(slot) }
            withTimeout(10_000) { created.uiState.first { it.lastChannelId == "ch-b" } }
            assertEquals("ch-b", prefs.getString(ProfileController.lastChannelPrefKey(UserProfileEntity.DEFAULT_ID), null))
            assertEquals("ch-a", prefs.getString(ProfileController.lastChannelPrefKey("prof_mom"), null))
            assertNull(prefs.getString(ProfileController.LEGACY_PREF_LAST_CHANNEL_ID, null))
            assertTrue(created.switchProfile("prof_mom", pinInput = "2222"))
            withTimeout(10_000) { created.uiState.first { it.activeProfile.id == "prof_mom" && it.lastChannelId == "ch-a" } }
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
    fun switchStepsIgnoreParentRulesWhenNotLeavingKids() {
        val adult = UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Adult")
        val other = UserProfileEntity(id = "o", name = "Other")
        val st = MainUiState(activeProfile = adult, profiles = listOf(adult, other), parent = ParentRules(enabled = true))
        assertFalse(ProfileController.profileSwitchPinSteps(st, other).requiresAnyPin)
    }

    // ---------------------------------------------------------------- Android/TV parity follow-ups

    /** Fake platform: adjustable elapsed clock and startup-cache call counters. */
    private class ParityPlatform : StorePlatformHost {
        @Volatile var offsetMs = 0L
        val cacheClears = AtomicInteger()
        val cacheLoads = AtomicInteger()
        override fun elapsedRealtimeMs(): Long = System.nanoTime() / 1_000_000L + offsetMs
        override fun clearStartupCatalogCache() {
            cacheClears.incrementAndGet()
        }
        override fun loadStartupCatalog(enabled: Boolean, parentalEnabled: Boolean): Pair<StartupCatalogSnapshot?, StartupCacheStats> {
            cacheLoads.incrementAndGet()
            return null to StartupCacheStats()
        }
    }

    /** Fake Android TV launcher bridge that records what would be published. */
    private class RecordingTvHomeHook : TvHomeHook {
        override val isSupported: Boolean = true
        val homeSyncs = CopyOnWriteArrayList<List<String>>()
        val watchNextSyncs = AtomicInteger()
        override fun invalidateCache() = Unit
        override suspend fun syncHomeChannel(
            favoriteChannels: List<ChannelEntity>,
            liveGames: List<GameEventItem>,
            allEnabledChannels: List<ChannelEntity>,
            channelPrefs: Map<String, ChannelPrefEntity>,
        ) {
            homeSyncs += favoriteChannels.map { it.channelId }
        }
        override suspend fun publishWatchNext(
            progressItems: List<PlaybackProgressEntity>,
            recordings: List<Recording>,
            allEnabledChannels: List<ChannelEntity>,
            liveReplayIds: Set<String>,
            channelPrefs: Map<String, ChannelPrefEntity>,
            channelsByIdOverride: Map<String, ChannelEntity>?,
            channelsByFeedKey: Map<String, List<ChannelEntity>>?,
            channelsByNormTitle: Map<String, List<ChannelEntity>>?,
            canPublishDownload: (com.dialbird.app.data.db.VodDownloadEntity) -> Boolean,
        ) {
            watchNextSyncs.incrementAndGet()
        }
    }

    private class StoreFixture(
        val store: DialbirdStore,
        val engine: FakePlaybackEngine,
        val platform: ParityPlatform,
        val syncClears: AtomicInteger,
        val prefs: InMemoryPreferencesStore,
        val tvHome: RecordingTvHomeHook,
    )

    /** Two channels (ch-a, ch-b), Default + optional Mom profile; [configure] seeds prefs before the store starts. */
    private fun withStore(
        momPin: String?,
        activeProfileId: String,
        configure: (InMemoryPreferencesStore) -> Unit = {},
        seedDb: suspend (DialbirdDatabase) -> Unit = {},
        block: suspend (StoreFixture) -> Unit,
    ): Unit = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-v343-parity-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dialbird.db"))
        val parentScope = CoroutineScope(SupervisorJob() + testDispatcher)
        var store: DialbirdStore? = null
        try {
            val prefs = InMemoryPreferencesStore()
            ModuleGatingPolicy.persistModules(prefs, EnabledAppModules(iptvLive = true))
            prefs.edit(commit = true) {
                putBoolean("modules_configured", true)
                putBoolean("onboarding_completed", true)
                putBoolean("auto_resume_last_channel", false)
                putString(ProfileController.PREF_ACTIVE_PROFILE_ID, activeProfileId)
            }
            configure(prefs)
            db.userProfileDao().upsert(UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Default"))
            db.userProfileDao().upsert(
                UserProfileEntity(id = "prof_mom", name = "Mom", pinHash = momPin?.let { ProfileController.hashPin(it) }.orEmpty()),
            )
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "src-1",
                    name = "Test Source",
                    sourceType = SourceType.XTREAM.name,
                    classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
                    maxConnections = 2,
                    enabled = true,
                ),
            )
            db.channelDao().insertBatch(
                listOf(
                    ChannelEntity(
                        channelId = "ch-a", sourceId = "src-1", streamRef = "xtream:live:101",
                        title = "Alpha HD", rawGroup = "News", bucket = "News", visibility = "visible",
                    ),
                    ChannelEntity(
                        channelId = "ch-b", sourceId = "src-1", streamRef = "xtream:live:102",
                        title = "Bravo HD", rawGroup = "News", bucket = "News", visibility = "visible",
                    ),
                ),
            )
            val secretStore = InMemorySecretStore().apply {
                setSecrets(
                    "src-1",
                    SourceSecrets(
                        xtreamBaseUrl = "http://192.168.1.50:8080",
                        xtreamUsername = "tester",
                        xtreamPassword = "test-only",
                    ),
                )
            }
            seedDb(db)
            val engine = FakePlaybackEngine()
            val platform = ParityPlatform()
            val tvHome = RecordingTvHomeHook()
            val syncClears = AtomicInteger()
            val syncPlatform = object : SourceSyncPlatform by JvmSourceSyncPlatform() {
                override fun clearStartupCache() {
                    syncClears.incrementAndGet()
                }
            }
            val created = DialbirdStore(
                httpClient = offlineHttp,
                parentScope = parentScope,
                prefs = prefs,
                parental = ParentalControls(prefs),
                secretStore = secretStore,
                dbProvider = { db },
                playbackEngine = engine,
                storePlatform = platform,
                tvHomeHook = tvHome,
                sourceSyncPlatform = syncPlatform,
                espnFetcher = EspnFetcher { _, _, _, _, _ ->
                    EspnFetchSnapshot(
                        scoreboardEventsByLeague = emptyMap(),
                        teamSchedules = emptyMap(),
                        allEvents = emptyList(),
                        scoresStale = false,
                        lastSuccessEpochSec = 0.0,
                    )
                },
                mainImmediate = testDispatcher,
            )
            store = created
            withContext(testDispatcher) { created.onForegroundStart() }
            block(StoreFixture(created, engine, platform, syncClears, prefs, tvHome))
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

    // AND-1 + PAR-01: a launcher deep link held behind the PIN picker does not expire while the PIN is typed,
    // and the startup catalog cache is neither cleared nor saved for the locked placeholder.
    @Test
    fun heldDeepLinkSurvivesSlowPinEntryAndStartupCacheIsKeptBehindPicker() = withStore(
        momPin = "2222",
        activeProfileId = "prof_mom",
    ) { f ->
        val store = f.store
        withTimeout(10_000) { store.uiState.first { it.isProfileSelectionRequired && it.allEnabledChannels.size == 2 } }
        withContext(testDispatcher) { store.handleDeepLinkChannel("ch-b") }
        // The catalog projection and the delayed (1.5 s) cache save both run while the picker is up.
        drainPickerWork(store)
        val parent = checkNotNull(store.parentScope.coroutineContext[Job])
        val owners = parent.children.toList()
        val before = owners.flatMap { it.children.toList() }.toSet()
        store.sync.scheduleStartupCatalogCacheSave()
        val scheduled = owners.flatMap { it.children.toList() } - before
        assertTrue(scheduled.isNotEmpty())
        withTimeout(10_000) { scheduled.forEach { it.join() } }
        assertFalse(store.uiState.value.singlePlayer.isSinglePlayerOpen, "held behind the picker")
        assertEquals(0, f.platform.cacheClears.get(), "cache load must not delete the cache behind the picker")
        assertEquals(0, f.syncClears.get(), "cache save must not delete the cache behind the picker")
        assertEquals(0, f.platform.cacheLoads.get(), "no cached catalog is shown behind the picker")

        // The user needs well over 15 s to pick a profile and type the PIN with a remote.
        f.platform.offsetMs += 60_000L
        assertTrue(store.switchProfile("prof_mom", pinInput = "2222"))
        withTimeout(10_000) {
            store.uiState.first { it.singlePlayer.isSinglePlayerOpen && it.singlePlayer.activeChannelId == "ch-b" }
            while (f.engine.openedChannelIds.isEmpty()) delay(20)
        }
        assertEquals(listOf("ch-b"), f.engine.openedChannelIds.toList())
        withTimeout(10_000) { while (f.platform.cacheLoads.get() == 0) delay(20) }
    }

    // AND-2: no guide/channel-list live preview behind the profile picker.
    @Test
    fun guidePreviewNeverStartsBehindTheProfilePicker() = withStore(
        momPin = "2222",
        activeProfileId = "prof_mom",
        configure = { it.edit(commit = true) { putBoolean("preview_in_guide", true) } },
    ) { f ->
        val store = f.store
        withTimeout(10_000) { store.uiState.first { it.isProfileSelectionRequired && it.allEnabledChannels.size == 2 } }
        val chA = store.uiState.value.allEnabledChannels.first { it.channelId == "ch-a" }
        withContext(testDispatcher) { store.previewChannelInGuide(chA) }
        drainPickerWork(store)
        assertNull(store.uiState.value.guidePreviewChannelId)
        assertTrue(f.engine.openedChannelIds.isEmpty(), "no provider connection before a profile is chosen")

        assertTrue(store.switchProfile("prof_mom", pinInput = "2222"))
        withTimeout(10_000) { store.uiState.first { !it.isProfileSelectionRequired && it.allEnabledChannels.size == 2 } }
        val verifiedChA = store.uiState.value.allEnabledChannels.first { it.channelId == "ch-a" }
        withContext(testDispatcher) { store.previewChannelInGuide(verifiedChA) }
        withTimeout(10_000) {
            store.uiState.first { it.guidePreviewChannelId == "ch-a" }
            while (f.engine.openedChannelIds.isEmpty()) {
                delay(20)
            }
        }
        assertEquals(listOf("ch-a"), f.engine.openedChannelIds.toList())

        // Opening the picker again stops the running preview.
        withContext(testDispatcher) { store.openProfilePicker() }
        assertTrue(store.uiState.value.isProfilePickerVisible)
        assertNull(store.uiState.value.guidePreviewChannelId)
    }

    // AND-7: an explicit launch while the optional startup picker is up confirms the restored profile.
    @Test
    fun launcherDeepLinkClosesTheOptionalStartupPickerInsteadOfPlayingBehindIt() = withStore(
        momPin = null,
        activeProfileId = UserProfileEntity.DEFAULT_ID,
    ) { f ->
        val store = f.store
        withTimeout(10_000) {
            store.uiState.first { it.isProfilePickerVisible && !it.isProfileSelectionRequired && it.allEnabledChannels.size == 2 }
        }
        withContext(testDispatcher) { store.handleDeepLinkChannel("ch-b") }
        withTimeout(10_000) {
            store.uiState.first { it.singlePlayer.isSinglePlayerOpen && it.singlePlayer.activeChannelId == "ch-b" }
        }
        assertFalse(store.uiState.value.isProfilePickerVisible, "the player must not run behind the picker")
        assertEquals(UserProfileEntity.DEFAULT_ID, store.uiState.value.activeProfile.id)
    }

    // AND-7 follow-up: a launch that opens nothing (unknown channel / missing replay) keeps the optional picker.
    @Test
    fun deepLinkThatOpensNothingKeepsTheOptionalStartupPicker() = withStore(
        momPin = null,
        activeProfileId = UserProfileEntity.DEFAULT_ID,
    ) { f ->
        val store = f.store
        withTimeout(10_000) {
            store.uiState.first { it.isProfilePickerVisible && !it.isProfileSelectionRequired && it.allEnabledChannels.size == 2 }
        }
        withContext(testDispatcher) {
            store.handleDeepLinkChannel("ch-missing")
            store.handleDeepLinkReplay("replay-missing")
        }
        drainPickerWork(store)
        assertTrue(store.uiState.value.isProfilePickerVisible, "nothing was launched, so the picker stays")
        assertFalse(store.uiState.value.singlePlayer.isSinglePlayerOpen)
        assertTrue(f.engine.openedChannelIds.isEmpty())

        // A launch that does play still closes it.
        withContext(testDispatcher) { store.handleDeepLinkChannel("ch-a") }
        withTimeout(10_000) {
            store.uiState.first { it.singlePlayer.isSinglePlayerOpen && it.singlePlayer.activeChannelId == "ch-a" }
        }
        assertFalse(store.uiState.value.isProfilePickerVisible)
    }

    // AND-3: the locked placeholder accepts the admin (Default) or parent PIN, so a forgotten PIN is recoverable.
    @Test
    fun lockedPlaceholderAcceptsTheAdminOrParentPinForTheTarget() {
        val prefs = InMemoryPreferencesStore()
        val tempDir = Files.createTempDirectory("dialbird-v343-recovery-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dialbird.db"))
        try {
            var momId = ""
            withController(prefs = prefs, db = db) { h, rebuild ->
                h.parental.setPin("3333")
                h.controller.updateProfile(UserProfileEntity.DEFAULT_ID, pin = "1111")
                momId = h.controller.createProfile(name = "Mom", pin = "2222").id

                // Default-only style household: the Default PIN was set as the admin PIN and then forgotten.
                val cold = rebuild()
                cold.controller.initialize()
                assertTrue(cold.ui.value.isProfileSelectionRequired)
                assertNull(cold.controller.pinLockoutRemainingSeconds(ProfileController.PinGate.TARGET_PROFILE))
                assertFalse(cold.controller.switchProfile(UserProfileEntity.DEFAULT_ID, pinInput = "9999"))
                assertTrue(cold.ui.value.isProfileSelectionRequired)
                assertTrue(cold.controller.switchProfile(UserProfileEntity.DEFAULT_ID, pinInput = "3333"), "parent PIN")
                assertEquals(UserProfileEntity.DEFAULT_ID, cold.ui.value.activeProfile.id)
                assertEquals(0, prefs.getInt("profile_pin_attempts", -1), "success clears the profile-PIN counter")
            }
            withController(prefs = prefs, db = db) { h, _ ->
                assertTrue(h.ui.value.isProfileSelectionRequired, "Default has a PIN: still locked on the next cold start")
                assertTrue(h.controller.switchProfile(momId, pinInput = "1111"), "admin PIN opens another profile")
                assertEquals(momId, h.ui.value.activeProfile.id)
                // Outside the placeholder a plain switch still needs the target's own PIN.
                assertTrue(h.controller.switchProfile(UserProfileEntity.DEFAULT_ID, pinInput = "1111"))
                assertFalse(h.controller.switchProfile(momId, pinInput = "3333"))
                assertTrue(h.controller.switchProfile(momId, pinInput = "2222"))
            }
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    // AND-6: clearing or growing a Kids profile's allow-list is admin-gated like turning Kids Mode off.
    @Test
    fun wideningAKidsProfileNeedsTheAdminOrParentPin() = withController { h, _ ->
        val c = h.controller
        c.updateProfile(UserProfileEntity.DEFAULT_ID, pin = "1234")
        val teen = c.createProfile(name = "Teen")
        val kid = c.createProfile(
            name = "Kid",
            isKidsProfile = true,
            allowedGroupsJson = """["Kids","Movies"]""",
            pin = "4444",
        )
        assertTrue(c.switchProfile(teen.id))

        assertFailsWith<IllegalStateException> { c.updateProfile(kid.id, clearAllowedGroups = true) }
        assertFailsWith<IllegalStateException> { c.updateProfile(kid.id, allowedGroupsJson = """["Kids","Sports"]""") }
        assertFailsWith<IllegalStateException> {
            c.updateProfile(kid.id, clearAllowedGroups = true, authPin = "4444")
        }
        assertEquals(
            setOf("Kids", "Movies"),
            ProfileController.parseAllowedGroups(h.db.userProfileDao().getById(kid.id)!!.allowedGroupsJson),
        )
        // Narrowing and unrelated edits stay free.
        assertEquals("""["Kids"]""", c.updateProfile(kid.id, allowedGroupsJson = """["Kids"]""")!!.allowedGroupsJson)
        assertEquals("Kiddo", c.updateProfile(kid.id, name = "Kiddo")!!.name)
        // The admin PIN authorizes widening.
        assertNull(c.updateProfile(kid.id, clearAllowedGroups = true, authPin = "1234")!!.allowedGroupsJson)

        val restricted = UserProfileEntity(id = "k", name = "K", isKidsProfile = true, allowedGroupsJson = """["Kids"]""")
        assertTrue(ProfileController.widensKidsScope(restricted, null, null, clearAllowedGroups = true, clearCountryFilter = false))
        assertTrue(ProfileController.widensKidsScope(restricted, """["Kids","News"]""", null, false, false))
        assertFalse(ProfileController.widensKidsScope(restricted, """["Kids"]""", null, false, false))
        assertFalse(ProfileController.widensKidsScope(restricted, null, null, false, false))
        assertFalse(ProfileController.widensKidsScope(restricted.copy(isKidsProfile = false), null, null, true, true))
        assertFalse(
            ProfileController.widensKidsScope(restricted.copy(allowedGroupsJson = null), """["Kids"]""", null, false, false),
            "adding a first allow-list narrows",
        )
        assertEquals(
            ProfileController.ProfileManageAuth.ADMIN_ONLY,
            ProfileController.manageAuthRequirement(restricted, false, false, true, false, true, false, false),
        )
        assertEquals(
            ProfileController.ProfileManageAuth.NONE,
            ProfileController.manageAuthRequirement(restricted, false, false, true, false, false, false, false),
            "no admin or parent PIN exists: nothing to ask for",
        )
    }

    // AND-4: the locked placeholder's empty favorites never reach the Android TV launcher rows.
    @Test
    fun tvHomeRowsAreNotRepublishedForTheLockedPlaceholder() = withStore(
        momPin = "2222",
        activeProfileId = "prof_mom",
        seedDb = { db -> db.favoriteDao().upsert(FavoriteChannelEntity(channelId = "ch-a", profileId = "prof_mom")) },
    ) { f ->
        val store = f.store
        withTimeout(10_000) { store.uiState.first { it.isProfileSelectionRequired && it.allEnabledChannels.size == 2 } }
        drainPickerWork(store)
        assertTrue(f.tvHome.homeSyncs.isEmpty(), "launcher row must not be rewritten while locked: ${f.tvHome.homeSyncs}")
        assertEquals(0, f.tvHome.watchNextSyncs.get())

        assertTrue(store.switchProfile("prof_mom", pinInput = "2222"))
        withTimeout(10_000) { while (f.tvHome.homeSyncs.isEmpty()) delay(20) }
        assertEquals(listOf("ch-a"), f.tvHome.homeSyncs.last())
    }

    @Test
    fun p0_01_processRestartWithHighDeviceUptimeDoesNotBypassProfilePinLockout(): Unit = runBlocking {
        val prefs = InMemoryPreferencesStore()
        val tempDir = Files.createTempDirectory("dialbird-p0-01-lockout-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dialbird.db"))
        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        try {
            val now = AtomicLong(1_750_000_000_000L)
            val uptime = AtomicLong(2L * 3_600_000L) // 2 hours of Android/Apple device uptime (> 30 min max lockout)
            val parental = ParentalControls(prefs, elapsed = { uptime.get() }, wall = { now.get() })
            fun buildProcess(): Pair<ProfileController, MutableStateFlow<MainUiState>> {
                val flow = MutableStateFlow(MainUiState())
                val ui = object : UiStateAccess {
                    override val value: MainUiState get() = flow.value
                    override fun update(transform: (MainUiState) -> MainUiState) = flow.update(transform)
                }
                // Deliberately omit bootCount to exercise ProfileController's default ({ -1 }):
                // force-closing & relaunching with high device uptime must NEVER wipe the active lockout.
                val controller = ProfileController(
                    parent = scope,
                    ui = ui,
                    prefs = prefs,
                    parental = parental,
                    dbProvider = { db },
                    host = object : ProfileHost {
                        override suspend fun onProfileSwitched(previous: UserProfileEntity, next: UserProfileEntity) = Unit
                    },
                    toasts = ToastController(scope, mainImmediate = testDispatcher),
                    ioDispatcher = Dispatchers.IO,
                    mainImmediate = testDispatcher,
                    nowMs = { now.get() },
                    defaultDispatcher = Dispatchers.Default,
                    elapsedMs = { uptime.get() },
                )
                return controller to flow
            }
            val (proc1, _) = buildProcess()
            proc1.initialize()
            val mom = proc1.createProfile(name = "Mom", pin = "2222")
            repeat(5) {
                assertFalse(proc1.switchProfile(mom.id, pinInput = "9999"))
            }
            val lockBeforeRestart = proc1.pinLockoutRemainingSeconds(ProfileController.PinGate.TARGET_PROFILE)
            assertTrue((lockBeforeRestart ?: 0) > 30, "expected active 60s lockout, got $lockBeforeRestart")

            // Simulate process kill & immediate reopen 2s later on same device boot (high uptime).
            now.addAndGet(2_000L)
            uptime.addAndGet(2_000L)
            val (proc2, _) = buildProcess()
            proc2.initialize()
            val lockAfterRestart = proc2.pinLockoutRemainingSeconds(ProfileController.PinGate.TARGET_PROFILE)
            assertTrue((lockAfterRestart ?: 0) > 30, "process restart must preserve lockout, got $lockAfterRestart")
            assertFalse(proc2.switchProfile(mom.id, pinInput = "2222"), "correct PIN must still be blocked during lockout")
        } finally {
            closeDatabaseAfterWork(scope, db)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun p0_04_p1_30_p2_12_forProfileClearsTransientStateAndUpdateProfileDistinguishesPolicyVsCosmetic(): Unit = runBlocking {
        val prefs = InMemoryPreferencesStore()
        val tempDir = Files.createTempDirectory("dialbird-p0-04-profile-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dialbird.db"))
        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        try {
            val beforeCalls = CopyOnWriteArrayList<Pair<UserProfileEntity, UserProfileEntity>>()
            val switchedCalls = CopyOnWriteArrayList<Pair<UserProfileEntity, UserProfileEntity>>()
            val flow = MutableStateFlow(MainUiState())
            val ui = object : UiStateAccess {
                override val value: MainUiState get() = flow.value
                override fun update(transform: (MainUiState) -> MainUiState) = flow.update(transform)
            }
            val controller = ProfileController(
                parent = scope,
                ui = ui,
                prefs = prefs,
                parental = ParentalControls(prefs),
                dbProvider = { db },
                host = object : ProfileHost {
                    override suspend fun onBeforeProfileSwitchCommitted(previous: UserProfileEntity, next: UserProfileEntity) {
                        beforeCalls += previous to next
                    }
                    override suspend fun onProfileSwitched(previous: UserProfileEntity, next: UserProfileEntity) {
                        switchedCalls += previous to next
                    }
                },
                toasts = ToastController(scope, mainImmediate = testDispatcher),
                ioDispatcher = Dispatchers.IO,
                mainImmediate = testDispatcher,
                defaultDispatcher = Dispatchers.Default,
            )
            controller.initialize()
            val kid = controller.createProfile(name = "Kid", isKidsProfile = true)

            // Populate profile-scoped transient fields that previously leaked across profile switches.
            flow.update {
                it.copy(
                    jellyfin = JellyfinUiState(
                        isConfigured = true,
                        serverUrl = "https://jf.example.com",
                        views = listOf(JellyfinLibraryView("v1", "Movies")),
                        resumeItems = listOf(JellyfinItem("jf1", "Adult Movie", "Movie")),
                        nextUpItems = listOf(JellyfinItem("jf2", "Next Up", "Episode")),
                        latestItems = listOf(JellyfinItem("jf3", "Latest", "Movie")),
                        browseItems = listOf(JellyfinItem("jf4", "Browse", "Movie")),
                    ),
                    iptvVod = IptvVodUiState(
                        categories = listOf(VodCategory("c1", "Action", VodKind.MOVIE)),
                        items = listOf(VodCatalogItem("m1", "src1", VodKind.MOVIE, "Action Film", "c1", "Action")),
                    ),
                    upcomingFollowedMatches = listOf(
                        FollowedProgrammeMatch("r1", "ch1", "Ch 1", "Show Ep 1", 100L, 200L),
                    ),
                    activeReminderBanner = ReminderBannerState(
                        reminder = ReminderEntity(
                            reminderId = "rem1",
                            title = "Show",
                            channelId = "ch1",
                            triggerEpochSec = 100L,
                        ),
                        channelTitle = "Ch 1",
                    ),
                    activeScoreAlert = LiveScoreAlert("g1", "NBA", "BOS 100", "Q4"),
                    catchupDiagnostics = CatchupDiagnosticsState(isLoading = true, channelId = "ch1"),
                )
            }

            // Cosmetic edit on active profile must NOT run forProfile teardown or onProfileSwitched (P2-12).
            beforeCalls.clear()
            switchedCalls.clear()
            controller.updateProfile(UserProfileEntity.DEFAULT_ID, name = "Family Admin", avatarColor = "#F59E0B")
            assertTrue(beforeCalls.isEmpty(), "cosmetic edit must not invoke onBeforeProfileSwitchCommitted")
            assertTrue(switchedCalls.isEmpty(), "cosmetic edit must not invoke onProfileSwitched")
            assertEquals(1, flow.value.jellyfin.resumeItems.size, "cosmetic edit must keep loaded catalog intact")

            // Policy edit on active profile MUST invoke onBeforeProfileSwitchCommitted + forProfile + onProfileSwitched (P1-30).
            controller.updateProfile(UserProfileEntity.DEFAULT_ID, allowedGroupsJson = """["News"]""")
            assertEquals(1, beforeCalls.size, "policy edit must invoke onBeforeProfileSwitchCommitted")
            assertEquals(1, switchedCalls.size, "policy edit must invoke onProfileSwitched")
            assertTrue(flow.value.jellyfin.resumeItems.isEmpty(), "forProfile must synchronously clear jellyfin resumeItems")
            assertTrue(flow.value.jellyfin.views.isEmpty(), "forProfile must synchronously clear jellyfin views")
            assertTrue(flow.value.jellyfin.isConfigured, "forProfile must preserve jellyfin server connection metadata")
            assertTrue(flow.value.iptvVod.items.isEmpty(), "forProfile must synchronously clear iptvVod")
            assertTrue(flow.value.upcomingFollowedMatches.isEmpty(), "forProfile must clear upcomingFollowedMatches")
            assertNull(flow.value.activeReminderBanner, "forProfile must clear activeReminderBanner")
            assertNull(flow.value.activeScoreAlert, "forProfile must clear activeScoreAlert")
            assertEquals("", flow.value.catchupDiagnostics.channelId, "forProfile must clear catchupDiagnostics")

            // deleteProfile must remove all orphaned profile-scoped preference keys (P1-30).
            prefs.edit(commit = true) {
                putString(ProfileController.lastChannelPrefKey(kid.id), "ch-kid")
                putStringSet(DvrController.localTrashPrefKey(kid.id), setOf("rec-1"))
                putString("vod_watchlist_${kid.id}", "legacy")
                putString("followed_programmes_${kid.id}", "legacy")
            }
            UxPreferencesStore.toggleVodWatchlistItem(
                prefs,
                kid.id,
                VodWatchlistItem(profileId = kid.id, itemKey = "movie:1", itemKind = "MOVIE", itemId = "1", title = "Kid Movie"),
                effectiveKey = "movie:1",
            )
            UxPreferencesStore.toggleFollowedProgramme(
                prefs,
                kid.id,
                titleQuery = "Cartoon",
                channelId = null,
                createRule = { FollowedProgrammeRule(id = "fp-kid", profileId = kid.id, titleQuery = "Cartoon") },
            )
            assertTrue(controller.deleteProfile(kid.id))
            assertNull(prefs.getString(ProfileController.lastChannelPrefKey(kid.id), null))
            assertTrue(prefs.getStringSet(DvrController.localTrashPrefKey(kid.id)).isEmpty())
            assertNull(prefs.getString("vod_watchlist_${kid.id}", null))
            assertNull(prefs.getString("followed_programmes_${kid.id}", null))
            assertTrue(UxPreferencesStore.readVodWatchlist(prefs, profileId = kid.id, includeDeleted = true).isEmpty())
            assertTrue(UxPreferencesStore.readFollowedProgrammes(prefs, profileId = kid.id, includeDeleted = true).isEmpty())
        } finally {
            closeDatabaseAfterWork(scope, db)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun p2_01_allowsChannelEnforcesKidsRulesWithAllowedGroupsAndRespectsCustomGroup() {
        val kidsWithGroups = UserProfileEntity(
            id = "kid-g",
            name = "Kid",
            isKidsProfile = true,
            allowedGroupsJson = """["Kids","Adult XXX"]""",
        )
        val adultChannel = ChannelEntity(
            channelId = "ch-adult",
            sourceId = "s1",
            streamRef = "https://example.invalid/adult.ts",
            title = "XXX Late Night",
            bucket = "Adult XXX",
            rawGroup = "Adult XXX",
        )
        assertFalse(
            ProfileController.allowsChannel(adultChannel, kidsWithGroups),
            "Kids profile must still apply Kids parental rules even when allowedGroupsJson is non-empty",
        )
        assertFalse(
            ProfileController.allowsVodCategory("Adult XXX", kidsWithGroups),
            "Kids profile VOD category check must enforce Kids rules even when allowedGroupsJson is non-empty",
        )

        val scopedAdult = UserProfileEntity(
            id = "scoped",
            name = "Scoped",
            isKidsProfile = false,
            allowedGroupsJson = """["Kids"]""",
        )
        val movedChannel = ChannelEntity(
            channelId = "ch-moved",
            sourceId = "s1",
            streamRef = "https://example.invalid/ch.ts",
            title = "Moved Channel",
            bucket = "Kids",
            rawGroup = "Kids",
        )
        assertTrue(ProfileController.allowsChannel(movedChannel, scopedAdult, customGroup = null))
        assertFalse(
            ProfileController.allowsChannel(movedChannel, scopedAdult, customGroup = "Late Night"),
            "Stale rawGroup must NOT bypass allowedGroupsJson once moved to a disallowed customGroup",
        )
    }
}
