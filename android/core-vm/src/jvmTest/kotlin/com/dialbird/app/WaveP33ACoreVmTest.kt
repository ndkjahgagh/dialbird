package com.dialbird.app

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.dialbird.app.data.config.BackupPlaybackSettings
import com.dialbird.app.data.config.BackupProfileEntry
import com.dialbird.app.data.config.DialbirdBackupPayload
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ParentalControls
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.GroupPrefEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.recording.Recording
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.vm.core.JvmStorePlatformHost
import com.dialbird.app.vm.core.LocaleHost
import com.dialbird.app.vm.core.TvHomeHook
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WaveP33ACoreVmTest {

    private fun newInMemoryDb(): DialbirdDatabase =
        Room.inMemoryDatabaseBuilder<DialbirdDatabase>()
            .setDriver(BundledSQLiteDriver())
            .build()

    private class NoOpEngine : PlaybackEngine {
        private val _slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
        override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots
        override fun hasSlot(slotId: Int): Boolean = false
        override fun acquireSlot(slotId: Int): PlayerSlotHandle = error("not used")
        override fun releaseSlot(slotId: Int) = Unit
        override fun releaseAll() = Unit
        override fun setFocusedAudioSlot(slotId: Int) = Unit
        override fun supportsSoftwareVideoDecoder(): Boolean = false
        override fun recommendedMaxMultiViewSlots(): Int = 4
        override fun addListener(listener: PlaybackEngineListener) = Unit
        override fun removeListener(listener: PlaybackEngineListener) = Unit
    }

    private fun createStore(
        db: DialbirdDatabase,
        scope: CoroutineScope,
        mainImmediate: CoroutineDispatcher,
        prefs: InMemoryPreferencesStore = InMemoryPreferencesStore(),
        secrets: InMemorySecretStore = InMemorySecretStore(),
        localeHost: LocaleHost = LocaleHost.Default,
    ): DialbirdStore = DialbirdStore(
        parentScope = scope,
        prefs = prefs,
        parental = ParentalControls(prefs),
        secretStore = secrets,
        smbSecretStore = secrets,
        jellyfinSecretStore = secrets,
        plexSecretStore = secrets,
        dbProvider = { db },
        playbackEngine = NoOpEngine(),
        storePlatform = JvmStorePlatformHost(),
        localeHost = localeHost,
        tvHomeHook = object : TvHomeHook {
            override val isSupported: Boolean = false
            override fun invalidateCache() = Unit
            override suspend fun syncHomeChannel(
                favoriteChannels: List<ChannelEntity>,
                liveGames: List<GameEventItem>,
                allEnabledChannels: List<ChannelEntity>,
                channelPrefs: Map<String, com.dialbird.app.data.db.ChannelPrefEntity>,
            ) = Unit
            override suspend fun publishWatchNext(
                progressItems: List<PlaybackProgressEntity>,
                recordings: List<Recording>,
                allEnabledChannels: List<ChannelEntity>,
                liveReplayIds: Set<String>,
                channelPrefs: Map<String, com.dialbird.app.data.db.ChannelPrefEntity>,
                channelsByIdOverride: Map<String, ChannelEntity>?,
                channelsByFeedKey: Map<String, List<ChannelEntity>>?,
                channelsByNormTitle: Map<String, List<ChannelEntity>>?,
                canPublishDownload: (com.dialbird.app.data.db.VodDownloadEntity) -> Boolean,
            ) = Unit
        },
        ioDispatcher = Dispatchers.IO,
        defaultDispatcher = Dispatchers.Default,
        mainImmediate = mainImmediate,
        autoStartStartupLoads = false,
    )

    @Test
    fun lanEditorCatalogExposesDisplayHostWithoutStreamOrGuideSecrets() = runBlocking {
        val db = newInMemoryDb()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("wavep33a-lan")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var store: DialbirdStore? = null
        try {
            db.playlistSourceDao().upsert(PlaylistSourceEntity(
                id = "src", name = "Fixture", sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name, enabled = true,
            ))
            db.channelDao().insertBatch(listOf(ChannelEntity(
                channelId = "ch", sourceId = "src", title = "Fixture channel", bucket = "News",
                streamRef = "https://streams.example.invalid/live/sample-user/sample-password/1.ts?token=stream-token",
            )))
            db.extraEpgSourceDao().upsert(com.dialbird.app.data.db.ExtraEpgSourceEntity("guide", "Guide fixture", ""))
            val secrets = InMemorySecretStore().apply {
                setExtraEpgUrl("guide", "https://guide.example.invalid/private.xml?token=guide-token")
            }
            val created = createStore(db, scope, mainDisp, secrets = secrets).also { store = it }
            val (status, catalog, _) = created.lanEditor.buildHandler().loadCatalogForStreaming()
            assertEquals(200, status)
            val body = Json.encodeToString(requireNotNull(catalog))
            assertTrue(body.contains("Fixture channel"))
            assertTrue(body.contains("guide.example.invalid"))
            for (secret in listOf("streams.example.invalid", "sample-user", "sample-password", "stream-token", "private.xml", "guide-token")) {
                assertFalse(body.contains(secret))
            }
        } finally {
            closeDatabaseAfterWork(scope, db, store = store, onBeforeJoin = { withContext(mainDisp) { store?.onCleared() } })
            mainExec.shutdownNow()
        }
    }

    // M100: LAN editor snapshot uses Int.MAX_VALUE / 2 for unordered groups and preserves TV bucket order.
    @Test
    fun m100_lanEditorGroupsUseDefaultOrderMaxHalfAndPreserveTvBucketOrder() = runBlocking {
        val db = newInMemoryDb()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("wavep33a-m100")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var store: DialbirdStore? = null
        try {
            val src = PlaylistSourceEntity(
                id = "s1",
                name = "Main",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                enabled = true,
            )
            db.playlistSourceDao().upsert(src)
            db.channelDao().insertBatch(
                listOf(
                    ChannelEntity(channelId = "c1", sourceId = "s1", streamRef = "https://ex/1.ts", title = "A", bucket = "News"),
                    ChannelEntity(channelId = "c2", sourceId = "s1", streamRef = "https://ex/2.ts", title = "B", bucket = "Sports"),
                    ChannelEntity(channelId = "c3", sourceId = "s1", streamRef = "https://ex/3.ts", title = "C", bucket = "Action"),
                ),
            )
            // Only "Sports" has an explicit TV sortOrder = 0; "News" and "Action" have no GroupPrefEntity.
            db.groupPrefDao().upsertAll(listOf(GroupPrefEntity(groupKey = "Sports", hidden = false, sortOrder = 0)))

            val created = createStore(db, scope, mainDisp).also { store = it }
            // TV order has News before Action (non-alphabetical)
            created.mutableUiState.update { it.copy(buckets = listOf("Sports", "News", "Action")) }

            val handler = created.lanEditor.buildHandler()
            val snapshot = handler.loadCatalogForStreaming().second!!
            assertEquals(listOf("Sports", "News", "Action"), snapshot.groups.map { it.groupKey })
            assertEquals(0, snapshot.groups[0].sortOrder)
            assertEquals(Int.MAX_VALUE / 2, snapshot.groups[1].sortOrder)
            assertEquals(Int.MAX_VALUE / 2, snapshot.groups[2].sortOrder)
        } finally {
            closeDatabaseAfterWork(scope, db, store = store, onBeforeJoin = { withContext(mainDisp) { store?.onCleared() } })
            mainExec.shutdownNow()
        }
    }

    // M106: Reminder banner is suppressed during blocking overlays and tuneActiveReminderBanner does not consume it.
    @Test
    fun m106_reminderBlockedDuringOnboardingOrProfilePickerDoesNotConsumeReminder() = runBlocking {
        val db = newInMemoryDb()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("wavep33a-m106")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var store: DialbirdStore? = null
        try {
            val created = createStore(db, scope, mainDisp).also { store = it }
            val rem = ReminderEntity(
                reminderId = "rem-m106",
                title = "Big Game",
                subtitle = "ESPN",
                channelId = "ch-1",
                triggerEpochSec = System.currentTimeMillis() / 1000L,
            )
            db.reminderDao().upsert(rem)
            withContext(mainDisp) {
                created.hostLifecycle.isHostForeground = true

                // 1. Foreground alarm returns false when onboarding overlay is showing.
                created.mutableUiState.update { it.copy(showOnboardingOverlay = true, reminders = listOf(rem)) }
                assertTrue(created.uiState.value.isReminderPresentationBlocked)
                assertFalse(created.reminders.handleForegroundAlarmReminderSync(rem))
                assertNull(created.uiState.value.activeReminderBanner)

                // 2. If a banner was already visible and user opens profile picker, tuneActiveReminderBanner must NOT acknowledge/fire it.
                created.mutableUiState.update {
                    it.copy(
                        showOnboardingOverlay = false,
                        showProfilePicker = true,
                        profiles = listOf(
                            UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Default"),
                            UserProfileEntity(id = "prof_kids", name = "Kids", isKidsProfile = true),
                        ),
                        activeReminderBanner = ReminderBannerState(reminder = rem, channelTitle = "ESPN", missed = false),
                    )
                }
                created.tuneActiveReminderBanner()
                assertNull(created.uiState.value.activeReminderBanner)
                assertTrue("Reminder must remain pending (not acknowledged)", created.uiState.value.reminders.any { it.reminderId == rem.reminderId })
                assertFalse("Reminder must not be marked fired in DB", db.reminderDao().getById(rem.reminderId)?.fired == true)
            }
        } finally {
            closeDatabaseAfterWork(scope, db, store = store, onBeforeJoin = { withContext(mainDisp) { store?.onCleared() } })
            mainExec.shutdownNow()
        }
    }

    // M175: Restoring a backup with a different appLanguageTag finishes reloadProfiles before applying the language and shows a toast.
    @Test
    fun m175_backupRestoreAppliesLanguageAfterReloadProfilesAndShowsOutcomeToast() = runBlocking {
        val db = newInMemoryDb()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("wavep33a-m175")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var store: DialbirdStore? = null
        try {
            val profilesLoadedWhenLocaleApplied = java.util.concurrent.atomic.AtomicBoolean(false)
            val appliedLang = java.util.concurrent.atomic.AtomicReference<String?>(null)
            lateinit var storeRef: DialbirdStore
            val trackingLocaleHost = object : LocaleHost {
                override fun normalizeLanguageTag(tag: String): String = tag.trim()
                override fun applyApplicationLocale(normalizedTag: String) {
                    appliedLang.set(normalizedTag)
                    profilesLoadedWhenLocaleApplied.set(storeRef.uiState.value.profiles.any { it.id == "prof_restored" })
                }
            }
            val created = createStore(db, scope, mainDisp, localeHost = trackingLocaleHost).also { store = it }
            storeRef = created

            val payload = DialbirdBackupPayload(
                schemaVersion = 4,
                exportedAtEpochSec = 1_700_000_000L,
                includesCredentials = false,
                settings = BackupPlaybackSettings(appLanguageTag = "es"),
                profiles = listOf(
                    BackupProfileEntry(
                        id = "prof_restored",
                        name = "Restored User",
                        avatarColor = "#336699",
                        isKidsProfile = false,
                    ),
                ),
            )
            val json = Json { encodeDefaults = true }.encodeToString(DialbirdBackupPayload.serializer(), payload)
            val resultMsg = withContext(mainDisp) { created.importBackupJson(json, passphrase = null) }

            assertEquals("es", appliedLang.get())
            assertTrue(
                "Profiles must already be reloaded into uiState before applyApplicationLocale triggers Activity recreation",
                profilesLoadedWhenLocaleApplied.get(),
            )
            assertEquals(resultMsg, created.toastState.value?.message)
        } finally {
            closeDatabaseAfterWork(scope, db, store = store, onBeforeJoin = { withContext(mainDisp) { store?.onCleared() } })
            mainExec.shutdownNow()
        }
    }
}
