package com.dialbird.app

import com.dialbird.app.data.config.BackupProfileEntry
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.DialbirdBackupPayload
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.FollowedProgrammeRule
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.TmdbConfig
import com.dialbird.app.data.config.UserSyncBackend
import com.dialbird.app.data.config.UserSyncConfig
import com.dialbird.app.data.config.UxPreferencesStore
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.vm.CatchupRef
import com.dialbird.app.vm.core.ReminderAlarms
import com.dialbird.app.vod.VodDownloadManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

@OptIn(ExperimentalCoroutinesApi::class)
class Wave2DRemediationTest {
    private val trackedOkClients = CopyOnWriteArrayList<okhttp3.OkHttpClient>()

    @After
    fun tearDown() {
        trackedOkClients.forEach { it.shutdownForTest() }
        trackedOkClients.clear()
    }

    private class NoOpPlaybackEngine : PlaybackEngine {
        override val slots: StateFlow<Map<Int, PlayerSlotState>> = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap()).asStateFlow()
        override fun acquireSlot(slotId: Int): PlayerSlotHandle = error("unused in Wave2DRemediationTest")
        override fun releaseSlot(slotId: Int) = Unit
        override fun setFocusedAudioSlot(slotId: Int) = Unit
        override fun supportsSoftwareVideoDecoder(): Boolean = false
        override fun recommendedMaxMultiViewSlots(): Int = 2
        override fun addListener(listener: PlaybackEngineListener) = Unit
        override fun removeListener(listener: PlaybackEngineListener) = Unit
        override fun releaseAll() = Unit
    }

    private class RecordingAlarms : ReminderAlarms {
        val scheduled = CopyOnWriteArrayList<ReminderEntity>()
        val cancelled = CopyOnWriteArrayList<String>()
        @Volatile var handler: ((ReminderEntity) -> Boolean)? = null
        @Volatile override var deliversWithoutAppCode: Boolean = false
        override var activeBannerReminderId: String? = null
        override fun schedule(reminder: ReminderEntity): Boolean {
            scheduled.add(reminder)
            return true
        }
        override fun cancel(reminderId: String) { cancelled.add(reminderId) }
        override fun postNotificationNow(reminder: ReminderEntity) = true
        override fun parentRules() = ParentRules()
        override fun registerForegroundEntityHandler(handler: ((ReminderEntity) -> Boolean)?) { this.handler = handler }
        override fun registerForegroundHandler(handler: ((String) -> Boolean)?) = Unit
    }

    private fun buildTestStore(
        db: DialbirdDatabase,
        prefs: InMemoryPreferencesStore,
        secrets: InMemorySecretStore,
        scope: CoroutineScope,
        mainDisp: kotlinx.coroutines.CoroutineDispatcher,
        alarms: ReminderAlarms? = null,
    ): DialbirdStore = DialbirdStore(
        parentScope = scope,
        reminderAlarms = alarms,
        prefs = prefs,
        secretStore = secrets,
        smbSecretStore = secrets,
        jellyfinSecretStore = secrets,
        plexSecretStore = secrets,
        tmdbSecretStore = secrets,
        userSyncSecretStore = secrets,
        httpClient = IptvHttpClient(
            okhttp3.OkHttpClient.Builder()
                .addInterceptor { throw java.io.IOException("Offline test") }
                .build()
                .also { trackedOkClients.add(it) },
        ),
        dbProvider = { db },
        playbackEngine = NoOpPlaybackEngine(),
        ioDispatcher = Dispatchers.IO,
        defaultDispatcher = Dispatchers.Default,
        mainImmediate = mainDisp,
        autoStartStartupLoads = false,
    )

    @Test
    fun h08_and_m11_backupRestorePreservesConfiguredServicesAndProtectedProfiles() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-w2d-bkp-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(dir.resolve("test.db"))
        val (mainExecutor, mainDisp) = newDaemonSingleThreadDispatcher("dialbird-w2d-bkp-main")
        Dispatchers.setMain(mainDisp)
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var store: DialbirdStore? = null
        try {
            val prefs = InMemoryPreferencesStore()
            val secrets = InMemorySecretStore()
            // Configure Plex, TMDB, and UserSync on the target device.
            secrets.setPlexConfig(
                PlexConfig(
                    enabled = true,
                    accountToken = "plex-acct-tok",
                    serverAccessToken = "plex-srv-tok",
                    serverMachineId = "plex-mach-1",
                    ownerUserUuid = "u-owner",
                ),
            )
            secrets.setTmdbConfig(TmdbConfig(enabled = true, apiReadAccessToken = "tmdb-tok-123"))
            secrets.setUserSyncConfig(
                UserSyncConfig(
                    enabled = true,
                    backend = UserSyncBackend.WEBDAV,
                    webDavBaseUrl = "https://sync.example.com/dav",
                    webDavUsername = "alice",
                    webDavPassword = "secret-password",
                    syncPassphrase = "strong-passphrase-123",
                ),
            )

            // Seed protected Default (admin PIN) and Kids profile.
            db.userProfileDao().upsert(
                UserProfileEntity(
                    id = UserProfileEntity.DEFAULT_ID,
                    name = "Admin",
                    isKidsProfile = false,
                    pinHash = "sha256:admin-pin-hash",
                ),
            )
            db.userProfileDao().upsert(
                UserProfileEntity(
                    id = "k1",
                    name = "Kids",
                    isKidsProfile = true,
                    pinHash = "",
                    allowedGroupsJson = "[\"Kids\"]",
                ),
            )

            val created = buildTestStore(db, prefs, secrets, scope, mainDisp)
            store = created
            // 1. H08 + M11 (credentialed): Restore payload with unconfigured Plex/TMDB/UserSync defaults
            //    and blank Default pinHash + DEFAULT_ID marked as Kids.
            val unconfiguredCredentialedPayload = DialbirdBackupPayload(
                includesCredentials = true,
                plexConfig = PlexConfig(),
                tmdbConfig = TmdbConfig(),
                userSyncConfig = UserSyncConfig(),
                profiles = listOf(
                    BackupProfileEntry(
                        id = UserProfileEntity.DEFAULT_ID,
                        name = "Admin",
                        isKidsProfile = true, // Must be forced false for DEFAULT_ID
                        pinHash = "",         // Must preserve existing admin PIN
                    ),
                    BackupProfileEntry(
                        id = "k1",
                        name = "Kids",
                        isKidsProfile = false, // Must NOT turn Kids off without admin PIN auth
                        pinHash = "",
                        allowedGroupsJson = null,
                    ),
                ),
            )
            val credJson = kotlinx.serialization.json.Json { encodeDefaults = false }
                .encodeToString(DialbirdBackupPayload.serializer(), unconfiguredCredentialedPayload)
            val summary = created.backupRestore.importBackupJson(credJson, allowPlaintextCredentials = true)
            assertTrue("Expected restore summary, got '$summary'", summary.isNotBlank())

            // H08: Configured Plex, TMDB, and UserSync must remain intact.
            val plexAfter = secrets.getPlexConfig()
            assertTrue(plexAfter.enabled)
            assertEquals("plex-acct-tok", plexAfter.accountToken)
            assertEquals("plex-mach-1", plexAfter.serverMachineId)

            val tmdbAfter = secrets.getTmdbConfig()
            assertTrue(tmdbAfter.enabled)
            assertEquals("tmdb-tok-123", tmdbAfter.apiReadAccessToken)

            val syncAfter = secrets.getUserSyncConfig()
            assertTrue(syncAfter.enabled)
            assertEquals(UserSyncBackend.WEBDAV, syncAfter.backend)
            assertEquals("strong-passphrase-123", syncAfter.syncPassphrase)

            // M11: Default profile keeps admin PIN and isKidsProfile=false; k1 stays Kids with original groups.
            val defAfter = db.userProfileDao().getById(UserProfileEntity.DEFAULT_ID)!!
            assertEquals("sha256:admin-pin-hash", defAfter.pinHash)
            assertFalse(defAfter.isKidsProfile)

            val kidsAfter = db.userProfileDao().getById("k1")!!
            assertTrue(kidsAfter.isKidsProfile)
            assertEquals("[\"Kids\"]", kidsAfter.allowedGroupsJson)
        } finally {
            try {
                closeDatabaseAfterWork(
                    scope = scope,
                    db = db,
                    store = store,
                    onBeforeJoin = { withContext(mainDisp) { store?.onCleared() } },
                )
            } finally {
                dir.deleteRecursively()
                Dispatchers.resetMain()
                mainDisp.close()
                mainExecutor.shutdownNow()
            }
        }
    }

    @Test
    fun inFlightCatalogRefreshKeepsNewlyLoadedAndClearedBookmarks() = runTest {
        val worker = StandardTestDispatcher(testScheduler)
        val store = DialbirdStore(
            parentScope = backgroundScope,
            dbProvider = { error("No database needed for an in-memory projection") },
            playbackEngine = NoOpPlaybackEngine(),
            defaultDispatcher = worker,
            mainImmediate = worker,
            autoStartStartupLoads = false,
        )
        val bookmark = PlaybackProgressEntity(
            itemKey = "recording:morning",
            itemType = "recording",
            itemId = "morning",
            title = "Morning Show",
            positionMs = 600_000L,
            durationMs = 1_800_000L,
            updatedAtEpochMs = 1L,
        )
        try {
            val catalog = store.catalogProjection
            for (progress in listOf(listOf(bookmark), emptyList())) {
                // Capture the old progress, then let the progress observer win the race
                // while the catalog computation is queued on the worker dispatcher.
                val refresh = async(start = CoroutineStart.UNDISPATCHED) {
                    catalog.projectCatalogOffMain(sources = emptyList(), rawAllEnabled = emptyList())
                }
                assertFalse(refresh.isCompleted)
                catalog.rawContinueWatching = progress
                store.uiStateHolder.update { catalog.projectWatchProgress(it, progress) }

                assertTrue(refresh.await())
                assertEquals(progress, store.uiState.value.continueWatching)
                assertEquals(progress.associateBy { it.itemKey }, store.uiState.value.progressByKey)
            }
        } finally {
            store.onCleared()
        }
    }

    @Test
    fun h16_and_h34_catalogProjectionRefiltersCatchupDownloadsAndRetainsDbTruth() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-w2d-cat-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(dir.resolve("test.db"))
        val (mainExecutor, mainDisp) = newDaemonSingleThreadDispatcher("dialbird-w2d-cat-main")
        Dispatchers.setMain(mainDisp)
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var store: DialbirdStore? = null
        try {
            val prefs = InMemoryPreferencesStore()
            val secrets = InMemorySecretStore()
            val created = buildTestStore(db, prefs, secrets, scope, mainDisp)
            store = created
            val src = PlaylistSourceEntity(
                id = "src-1",
                name = "Live TV",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                enabled = true,
            )
            val ch = ChannelEntity(
                channelId = "ch-1",
                sourceId = "src-1",
                title = "Sports 1",
                rawGroup = "Sports",
                bucket = "Sports",
                tvgIdLower = "sports1",
                streamRef = "https://example.com/ch1.ts",
                catchupDays = 3,
            )
            val catchupRef = CatchupRef(
                channelId = "ch-1",
                feedKey = 1L,
                tvgId = "sports1",
                start = 1_700_000_000L,
                end = 1_700_003_600L,
            )
            val catchupRow = VodDownloadEntity(
                downloadId = catchupRef.downloadId(UserProfileEntity.DEFAULT_ID, "src-1"),
                profileId = UserProfileEntity.DEFAULT_ID,
                sourceId = "src-1",
                itemKind = VodDownloadManager.CATCHUP,
                itemId = catchupRef.encode(),
                title = "Saved Game",
                streamRef = "https://example.com/archive.ts",
                localPath = dir.resolve("saved_game.ts").absolutePath,
                status = VodDownloadEntity.STATUS_COMPLETED,
            )

            // Simulate cold-start / profile-switch order: downloads arrive while allEnabledChannels is still empty.
            created.catalogProjection.rawVodDownloads = listOf(catchupRow)
            assertTrue(created.uiStateHolder.value.vodDownloads.isEmpty())

            // H34: Record DB truth before projecting.
            created.catalogProjection.latestDbSources = listOf(src)

            // H16: projectCatalogOffMain publishes channels AND re-filters vodDownloads so catch-up appears!
            val published = created.catalogProjection.projectCatalogOffMain(
                sources = emptyList(), // H34: empty caller sources must fall back to latestDbSources!
                rawAllEnabled = listOf(ch),
            )
            assertTrue(published)
            assertEquals(listOf(src), created.uiStateHolder.value.sources)
            assertEquals(listOf(catchupRow.downloadId), created.uiStateHolder.value.vodDownloads.map { it.downloadId })
        } finally {
            try {
                closeDatabaseAfterWork(
                    scope = scope,
                    db = db,
                    store = store,
                    onBeforeJoin = { withContext(mainDisp) { store?.onCleared() } },
                )
            } finally {
                dir.deleteRecursively()
                Dispatchers.resetMain()
                mainDisp.close()
                mainExecutor.shutdownNow()
            }
        }
    }

    @Test
    fun liveToggleRestartsForegroundRemindersWithoutAWindowResume() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-live-toggle-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(dir.resolve("test.db"))
        val (mainExecutor, mainDisp) = newDaemonSingleThreadDispatcher("dialbird-live-toggle-main")
        Dispatchers.setMain(mainDisp)
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        val alarms = RecordingAlarms()
        val store = buildTestStore(db, InMemoryPreferencesStore(), InMemorySecretStore(), scope, mainDisp, alarms)
        try {
            val enabled = EnabledAppModules(iptvLive = true, sportsHub = false, dvrRecordings = false, iptvVod = true)
            val due = ReminderEntity(
                reminderId = "epg_ch_1", title = "News", channelId = "ch", triggerEpochSec = System.currentTimeMillis() / 1_000L,
            )
            withContext(mainDisp) {
                store.hostLifecycle.isHostForeground = true
                store.uiStateHolder.update { it.copy(
                    enabledModules = enabled, showOnboardingOverlay = false, showProfilePicker = false,
                ) }
                store.reminders.syncForegroundReminderHandler()
                val before = requireNotNull(alarms.handler)
                assertTrue(before(due))
                store.setEnabledAppModules(enabled.copy(iptvLive = false))
                assertEquals(null, store.uiStateHolder.value.activeReminderBanner)
                assertEquals(null, alarms.handler)
                assertFalse(before(due))
                db.reminderDao().upsert(due)
                store.uiStateHolder.update { it.copy(reminders = listOf(due)) }
                store.setEnabledAppModules(enabled)
                assertNotNull(alarms.handler)
            }
            withTimeout(5_000L) {
                while (store.uiStateHolder.value.activeReminderBanner == null) delay(20)
            }
            assertEquals(due, store.uiStateHolder.value.activeReminderBanner?.reminder)
        } finally {
            try {
                closeDatabaseAfterWork(
                    scope = scope,
                    db = db,
                    store = store,
                    onBeforeJoin = { withContext(mainDisp) { store.onCleared() } },
                )
            } finally {
                Dispatchers.resetMain()
                mainDisp.close()
                mainExecutor.shutdownNow()
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun h13_followProgramEvaluatesSevenDayRoomHorizonAndCreatesReminder() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-w2d-follow-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(dir.resolve("test.db"))
        val (mainExecutor, mainDisp) = newDaemonSingleThreadDispatcher("dialbird-w2d-follow-main")
        Dispatchers.setMain(mainDisp)
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var store: DialbirdStore? = null
        try {
            val prefs = InMemoryPreferencesStore()
            val secrets = InMemorySecretStore()
            val nowSec = System.currentTimeMillis() / 1000L
            val futureStartSec = nowSec + 48L * 3600L // 48 hours from now (well beyond current+next summary!)
            val futureEndSec = futureStartSec + 3600L

            val src = PlaylistSourceEntity(
                id = "src-1",
                name = "Sports TV",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                enabled = true,
            )
            val ch = ChannelEntity(
                channelId = "ch-1",
                sourceId = "src-1",
                title = "Sports HD",
                rawGroup = "Sports",
                bucket = "Sports",
                tvgIdLower = "sports.hd",
                streamRef = "https://example.com/sports.ts",
            )
            db.playlistSourceDao().upsert(src)
            db.channelDao().insertBatch(listOf(ch))
            db.epgProgramDao().insertBatch(
                listOf(
                    EpgProgramEntity(
                        sourceId = "src-1",
                        tvgIdLower = "sports.hd",
                        startEpochSec = futureStartSec,
                        endEpochSec = futureEndSec,
                        title = "Premier League Final",
                    ),
                ),
            )

            val alarms = RecordingAlarms()
            val created = buildTestStore(db, prefs, secrets, scope, mainDisp, alarms)
            store = created
            // Publish catalog with EMPTY epgByChannelId (simulating normal GuideSummaryCache without 48h airing).
            created.catalogProjection.projectCatalogOffMain(
                sources = listOf(src),
                rawAllEnabled = listOf(ch),
                authoritativeFromDb = true,
            )
            assertTrue(created.uiStateHolder.value.epgByChannelId.isEmpty())

            val createdRule = created.toggleFollowProgramme(
                title = "Premier League",
                channelId = "ch-1",
                notifyBeforeMinutes = 15,
                notifyEnabled = true,
                autoRecord = false,
            )
            assertNotNull(createdRule)
            withTimeout(5_000L) {
                while (created.uiStateHolder.value.upcomingFollowedMatches.isEmpty()) {
                    delay(20L)
                }
            }
            val matches = created.uiStateHolder.value.upcomingFollowedMatches
            assertEquals(1, matches.size)
            assertEquals("Premier League Final", matches.single().programTitle)

            // Verify ReminderEntity was created in Room for the 48-hour-ahead airing.
            val remId = "follow_${createdRule!!.id}_ch-1_$futureStartSec"
            val reminder = db.reminderDao().getById(remId)
            assertNotNull("Expected ReminderEntity for future followed airing", reminder)
            assertEquals(futureStartSec - 15L * 60L, reminder!!.triggerEpochSec)
            assertEquals(listOf(reminder), alarms.scheduled.toList())

            // Re-evaluate the same Room-only provider event after source, playlist
            // and channel corrections. The alarm ID must stay stable.
            val shifted = ch.copy(tvgShiftMinutes = 20)
            created.uiStateHolder.update { it.copy(
                sources = listOf(src.copy(epgOffsetMinutes = -5)),
                allEnabledChannels = listOf(shifted),
                channelPrefs = mapOf(ch.channelId to ChannelPrefEntity(channelId = ch.channelId, epgOffsetMinutes = 45)),
            ) }
            created.uxPersonalization.evaluateFollowedProgrammesAsync()
            val shiftedStart = futureStartSec + 60L * 60L
            withTimeout(5_000L) {
                while (created.uiStateHolder.value.upcomingFollowedMatches.singleOrNull()?.startEpochSec != shiftedStart) delay(20)
            }
            assertEquals(listOf(remId, remId), alarms.scheduled.map { it.reminderId })
            assertEquals(shiftedStart - 15L * 60L, alarms.scheduled.last().triggerEpochSec)
            assertEquals(alarms.scheduled.last(), db.reminderDao().getById(remId))

            // The next guide snapshot can still carry the earlier display offset.
            val stale = EpgProgramEntity(
                sourceId = src.id, tvgIdLower = ch.tvgIdLower,
                startEpochSec = futureStartSec, endEpochSec = futureEndSec, title = "Premier League Final",
            ).withDisplayOffset(60)
            created.uiStateHolder.update { it.copy(
                epgByChannelId = mapOf(ch.channelId to listOf(stale)),
                channelPrefs = mapOf(ch.channelId to ChannelPrefEntity(channelId = ch.channelId, epgOffsetMinutes = -15)),
            ) }
            created.uxPersonalization.evaluateFollowedProgrammesAsync()
            withTimeout(5_000L) {
                while (alarms.scheduled.size < 3) delay(20)
            }
            assertEquals(reminder, alarms.scheduled.last())

            val manual = reminder.copy(reminderId = "epg_ch-1_$futureStartSec")
            db.reminderDao().upsert(manual)
            created.removeFollowedProgramme(createdRule.id)
            withTimeout(5_000L) {
                while (remId !in alarms.cancelled) delay(20)
            }
            assertEquals(null, db.reminderDao().getById(remId))
            assertEquals(manual, db.reminderDao().getById(manual.reminderId))

            // Recreate and remove via the persisted snapshot used by sync.
            val second = requireNotNull(created.toggleFollowProgramme("Premier League", channelId = ch.channelId))
            val secondId = "follow_${second.id}_${ch.channelId}_$futureStartSec"
            withTimeout(5_000L) {
                while (alarms.scheduled.none { it.reminderId == secondId }) delay(20)
            }
            val other = second.copy(id = second.id + "_other", profileId = "other")
            val otherAlarm = reminder.copy(reminderId = "follow_${other.id}_${ch.channelId}_$futureStartSec")
            db.reminderDao().upsert(otherAlarm)
            UxPreferencesStore.replaceFollowedProgrammesAll(prefs, listOf(second.copy(deleted = true), other))
            created.reloadUxAndProfilePrefs(second.profileId)
            withTimeout(5_000L) {
                while (secondId !in alarms.cancelled) delay(20)
            }
            assertEquals(null, db.reminderDao().getById(secondId))
            assertEquals(manual, db.reminderDao().getById(manual.reminderId))
            assertEquals(otherAlarm, db.reminderDao().getById(otherAlarm.reminderId))
            assertFalse(alarms.cancelled.contains(otherAlarm.reminderId))
            assertFalse(alarms.cancelled.contains(manual.reminderId))
        } finally {
            try {
                closeDatabaseAfterWork(
                    scope = scope,
                    db = db,
                    store = store,
                    onBeforeJoin = { withContext(mainDisp) { store?.onCleared() } },
                )
            } finally {
                dir.deleteRecursively()
                Dispatchers.resetMain()
                mainDisp.close()
                mainExecutor.shutdownNow()
            }
        }
    }

    @Test
    fun systemDeliveredRemindersFollowProfileSwitchesAndRelocks() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-w2d-reminder-access-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(dir.resolve("test.db"))
        val (mainExecutor, mainDisp) = newDaemonSingleThreadDispatcher("dialbird-w2d-rem-main")
        Dispatchers.setMain(mainDisp)
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var store: DialbirdStore? = null
        try {
            val secrets = InMemorySecretStore()
            db.playlistSourceDao().upsert(PlaylistSourceEntity(
                id = "src", name = "TV", sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name, enabled = true,
            ))
            db.channelDao().insertBatch(listOf("News", "Kids").map { group ->
                ChannelEntity(
                    channelId = "ch-$group", sourceId = "src", tvgId = "ch-$group", tvgIdLower = "ch-${group.lowercase()}",
                    title = "$group channel", rawGroup = group, bucket = group,
                    streamRef = "https://example.invalid/$group.ts",
                )
            })
            val trigger = System.currentTimeMillis() / 1000L + 24L * 3600L
            db.epgProgramDao().insertBatch(
                listOf(
                    EpgProgramEntity(
                        sourceId = "src", tvgIdLower = "ch-kids", startEpochSec = trigger, endEpochSec = trigger + 3600L,
                        title = "Kids show", contentRating = "TV-Y7",
                    ),
                    EpgProgramEntity(
                        sourceId = "src", tvgIdLower = "ch-news", startEpochSec = trigger, endEpochSec = trigger + 3600L,
                        title = "News show", contentRating = "TV-PG",
                    ),
                ),
            )
            for (group in listOf("News", "Kids")) {
                db.reminderDao().upsert(ReminderEntity(
                    reminderId = "r-$group", title = "$group show", subtitle = "$group channel",
                    channelId = "ch-$group", triggerEpochSec = trigger,
                ))
            }
            val alarms = RecordingAlarms().apply { deliversWithoutAppCode = true }
            val created = buildTestStore(db, InMemoryPreferencesStore(), secrets, scope, mainDisp, alarms)
            store = created
            fun scheduledCount(id: String) = alarms.scheduled.count { it.reminderId == id }
            fun cancelledCount(id: String) = alarms.cancelled.count { it == id }
            suspend fun waitUntil(condition: () -> Boolean) = withTimeout(10_000L) { while (!condition()) delay(20L) }
            withContext(mainDisp) { created.catalogProjection.observeDatabase() }
            waitUntil { created.catalogProjection.rawEnabledChannelsById.size == 2 }
            waitUntil { scheduledCount("r-News") > 0 && scheduledCount("r-Kids") > 0 }
            assertEquals(0, cancelledCount("r-News"))

            val adult = created.uiState.value.activeProfile
            val kids = UserProfileEntity(id = "k1", name = "Kids", isKidsProfile = true, allowedGroupsJson = "[\"Kids\"]")
            created.uiStateHolder.update { it.copy(activeProfile = kids) }
            waitUntil { cancelledCount("r-News") > 0 }
            assertEquals(0, cancelledCount("r-Kids"))
            assertFalse(requireNotNull(db.reminderDao().getById("r-News")).fired)
            assertTrue(created.isReminderChannelAllowed("ch-Kids"))
            assertFalse(created.isReminderChannelAllowed("ch-News"))

            val beforeReturn = scheduledCount("r-News")
            created.uiStateHolder.update { it.copy(activeProfile = adult) }
            waitUntil { scheduledCount("r-News") > beforeReturn }

            val beforeRelock = cancelledCount("r-News")
            val afterRelock = withContext(mainDisp) {
                created.parentalSession.applyParentRules(ParentRules(enabled = true, unlocked = false, groups = setOf("News")))
                cancelledCount("r-News")
            }
            assertTrue("A relock must withdraw the request before it returns", afterRelock > beforeRelock)
            assertEquals(0, cancelledCount("r-Kids"))
        } finally {
            try {
                closeDatabaseAfterWork(
                    scope = scope,
                    db = db,
                    store = store,
                    onBeforeJoin = { withContext(mainDisp) { store?.onCleared() } },
                )
            } finally {
                dir.deleteRecursively()
                Dispatchers.resetMain()
                mainDisp.close()
                mainExecutor.shutdownNow()
            }
        }
    }

    @Test
    fun inFlightCatalogRefreshKeepsNewerDownloadRows() = runTest {
        val worker = StandardTestDispatcher(testScheduler)
        val store = DialbirdStore(
            parentScope = backgroundScope,
            dbProvider = { error("No database needed for an in-memory projection") },
            playbackEngine = NoOpPlaybackEngine(),
            defaultDispatcher = worker,
            mainImmediate = worker,
            autoStartStartupLoads = false,
        )
        val running = VodDownloadEntity(
            downloadId = "dl-1",
            sourceId = "src-1",
            itemKind = "iptv_movie",
            itemId = "movie-1",
            title = "Movie",
            streamRef = "https://example.com/movie.mp4",
            localPath = "movie.mp4",
            status = VodDownloadEntity.STATUS_DOWNLOADING,
        )
        try {
            val catalog = store.catalogProjection
            fun publishRows(rows: List<VodDownloadEntity>) {
                catalog.rawVodDownloads = rows
                catalog.hasLoadedVodDownloads = true
                store.uiStateHolder.update { it.copy(vodDownloads = rows) }
            }
            publishRows(listOf(running))
            for (rows in listOf(listOf(running.copy(status = VodDownloadEntity.STATUS_COMPLETED)), emptyList())) {
                val refresh = async(start = CoroutineStart.UNDISPATCHED) {
                    catalog.projectCatalogOffMain(sources = emptyList(), rawAllEnabled = emptyList())
                }
                assertFalse(refresh.isCompleted)
                publishRows(rows)

                assertTrue(refresh.await())
                assertEquals(rows, store.uiState.value.vodDownloads)
            }
            // The last download is gone, so a later refresh must not bring it back either.
            store.uiStateHolder.update { it.copy(vodDownloads = listOf(running)) }
            assertTrue(catalog.projectCatalogOffMain(sources = emptyList(), rawAllEnabled = emptyList()))
            assertTrue(store.uiState.value.vodDownloads.isEmpty())
        } finally {
            store.onCleared()
        }
    }
}
