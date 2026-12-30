package com.dialbird.app

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.dialbird.app.data.config.CachedChannelProjection
import com.dialbird.app.data.config.CachedSourceSummary
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ModuleGatingPolicy
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.StartupCacheStats
import com.dialbird.app.data.config.StartupCatalogCache
import com.dialbird.app.data.config.StartupCatalogSnapshot
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.mapping.ChannelGrouping
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.TrackType
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.plex.PlexHub
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.recording.Recording
import com.dialbird.app.store.StoreBootstrapCoordinator
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.vm.core.DvrPlatform
import com.dialbird.app.vm.core.JvmDvrPlatform
import com.dialbird.app.vm.core.JvmStorePlatformHost
import com.dialbird.app.vm.core.StorePlatformHost
import com.dialbird.app.vm.core.TvHomeHook
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class WaveP32A1CoreVmTest {

    private fun newInMemoryDb(): DialbirdDatabase =
        Room.inMemoryDatabaseBuilder<DialbirdDatabase>()
            .setDriver(BundledSQLiteDriver())
            .build()

    private class RecordingStubEngine : PlaybackEngine {
        val openedUrls = CopyOnWriteArrayList<String>()
        override val slots: StateFlow<Map<Int, PlayerSlotState>> = MutableStateFlow(emptyMap())
        override fun acquireSlot(slotId: Int): PlayerSlotHandle = object : PlayerSlotHandle {
            override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {
                openedUrls += request.url
            }
            override fun play() = Unit
            override fun pause() = Unit
            override fun stop() = Unit
            override fun seekTo(positionMs: Long) = Unit
            override fun setVolume(volume: Float) = Unit
            override fun setPlaybackSpeed(speed: Float) = Unit
            override fun setAudioDelayMs(delayMs: Long) = Unit
            override fun setLoudnessMode(mode: BroadcastLoudnessMode) = Unit
            override fun selectTrack(type: TrackType, trackId: String?) = Unit
            override fun setVideoDecoderOverride(mode: VideoDecoderMode?) = Unit
            override fun snapshotDiagnostics(): StreamDiagnosticsSnapshot = StreamDiagnosticsSnapshot.EMPTY
            override fun currentPositionMs(): Long? = null
            override fun durationMs(): Long? = null
        }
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
        engine: PlaybackEngine = RecordingStubEngine(),
        storePlatform: StorePlatformHost = JvmStorePlatformHost(),
        tvHomeHook: TvHomeHook? = null,
        dvrPlatform: DvrPlatform? = null,
    ): DialbirdStore {
        val secrets = InMemorySecretStore()
        return DialbirdStore(
            parentScope = scope,
            prefs = prefs,
            parental = ParentalControls(prefs),
            secretStore = secrets,
            smbSecretStore = secrets,
            jellyfinSecretStore = secrets,
            plexSecretStore = secrets,
            dbProvider = { db },
            playbackEngine = engine,
            storePlatform = storePlatform,
            tvHomeHook = tvHomeHook ?: object : TvHomeHook {
                override val isSupported: Boolean = false
                override fun invalidateCache() = Unit
                override suspend fun syncHomeChannel(
                    favoriteChannels: List<ChannelEntity>,
                    liveGames: List<com.dialbird.app.sports.GameEventItem>,
                    allEnabledChannels: List<ChannelEntity>,
                    channelPrefs: Map<String, ChannelPrefEntity>,
                ) = Unit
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
                ) = Unit
            },
            dvrPlatform = dvrPlatform,
            ioDispatcher = Dispatchers.IO,
            defaultDispatcher = Dispatchers.Default,
            mainImmediate = mainImmediate,
            autoStartStartupLoads = false,
        )
    }

    // ==================== M09: Kids profile delete requires ADMIN_ONLY ====================

    @Test
    fun m09_deletingKidsProfileRequiresAdminPinWhenAdminOrParentPinExists() {
        val kidsNoOwnPin = UserProfileEntity(id = "kids1", name = "Kids", isKidsProfile = true, pinHash = "")
        val authWithAdminPin = ProfileController.manageAuthRequirement(
            existing = kidsNoOwnPin,
            changesPin = false,
            turnsOffKids = false,
            deleting = true,
            adminPinSet = true,
            parentalEnabled = false,
            parentPinVerified = false,
        )
        assertEquals(ProfileController.ProfileManageAuth.ADMIN_ONLY, authWithAdminPin)

        val authWithParental = ProfileController.manageAuthRequirement(
            existing = kidsNoOwnPin,
            changesPin = false,
            turnsOffKids = false,
            deleting = true,
            adminPinSet = false,
            parentalEnabled = true,
            parentPinVerified = false,
        )
        assertEquals(ProfileController.ProfileManageAuth.ADMIN_ONLY, authWithParental)

        val authUnprotectedHousehold = ProfileController.manageAuthRequirement(
            existing = kidsNoOwnPin,
            changesPin = false,
            turnsOffKids = false,
            deleting = true,
            adminPinSet = false,
            parentalEnabled = false,
            parentPinVerified = false,
        )
        assertEquals(ProfileController.ProfileManageAuth.NONE, authUnprotectedHousehold)
    }

    // ==================== M78: Synced modules apply to running app ====================

    @Test
    fun m78_applySyncedModulesUpdatesLiveUiStateEvenWhenAlreadyConfigured() = runBlocking {
        val db = newInMemoryDb()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("wavep32a1-m78")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        val prefs = InMemoryPreferencesStore()
        val initialModules = EnabledAppModules(iptvLive = true, jellyfin = false, plex = false)
        ModuleGatingPolicy.persistModules(prefs, initialModules)
        prefs.edit(commit = true) { putBoolean("modules_configured", true) }
        val store = createStore(db, scope, mainDisp, prefs)
        try {
            withContext(mainDisp) {
                assertTrue(store.uiState.value.modulesConfigured)
                assertFalse(store.uiState.value.enabledModules.jellyfin)

                // Simulate UserSyncRepository.applyMergedPayload persisting incoming synced modules.
                val synced = EnabledAppModules(iptvLive = true, jellyfin = true, plex = true)
                ModuleGatingPolicy.persistModules(prefs, synced)

                store.bootstrap.applySyncedModules()
                assertEquals(synced, store.uiState.value.enabledModules)
                assertTrue(store.uiState.value.enabledModules.jellyfin)
                assertTrue(store.uiState.value.enabledModules.plex)
            }
        } finally {
            closeDatabaseAfterWork(scope, db, store = store, onBeforeJoin = { withContext(mainDisp) { store.onCleared() } })
            mainExec.shutdownNow()
        }
    }

    // ==================== M28 & M155: Backup export/restore groupings, searches, score alerts & caller cancellation ====================

    @Test
    fun m28_m155_backupExportAndImportRoundTripsNewPrefsAndSurvivesCallerCancellation() = runBlocking {
        val dbExport = newInMemoryDb()
        val dbImport = newInMemoryDb()
        val (execExport, dispExport) = newDaemonSingleThreadDispatcher("wavep32a1-export")
        val (execImport, dispImport) = newDaemonSingleThreadDispatcher("wavep32a1-import")
        val scopeExport = CoroutineScope(SupervisorJob() + dispExport)
        val scopeImport = CoroutineScope(SupervisorJob() + dispImport)
        val prefsExport = InMemoryPreferencesStore()
        val prefsImport = InMemoryPreferencesStore()
        val storeExport = createStore(dbExport, scopeExport, dispExport, prefsExport)
        val commitStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val releaseCommit = java.util.concurrent.CountDownLatch(1)
        val host = object : StorePlatformHost by JvmStorePlatformHost() {
            override fun clearStartupCatalogCache() {
                // Called inside the commit after the DB changes and before preference reconciliation.
                commitStarted.complete(Unit)
                check(releaseCommit.await(10, java.util.concurrent.TimeUnit.SECONDS))
            }
        }
        val storeImport = createStore(dbImport, scopeImport, dispImport, prefsImport, storePlatform = host)
        try {
            dbExport.userProfileDao().upsert(UserProfileEntity(id = "default", name = "Default"))
            ChannelGrouping.fromLinksOrNull(mapOf("ch2" to "ch1"))!!.save(prefsExport, "default")
            assertTrue(
                storeExport.savedGuideSearches.save(
                    "default",
                    SavedGuideSearch(name = "NFL", query = "Texans", category = "Sports", time = GuideSearchTime.WEEKENDS, excludeRecorded = true),
                ),
            )
            withContext(dispExport) {
                storeExport.setScoreAlertsEnabled(true)
                storeExport.setScoreAlertsSpoilerSafe(true)
            }

            val json = storeExport.exportBackupJson(includeCredentials = false)

            // M155: cancel the caller while the commit is suspended, then await reconciliation.
            val parent = checkNotNull(scopeImport.coroutineContext[kotlinx.coroutines.Job])
            val previousJobs = parent.children.toSet()
            val callerJob = launch(Dispatchers.Default) {
                storeImport.importBackupJson(json, passphrase = null, allowPlaintextCredentials = false)
            }
            val commitJobs = try {
                withTimeout(5_000) { commitStarted.await() }
                callerJob.cancel()
                parent.children.filterNot { it in previousJobs }.toList()
            } finally {
                releaseCommit.countDown()
            }
            withTimeout(10_000) {
                callerJob.join()
                commitJobs.forEach { it.join() }
            }
            assertTrue(callerJob.isCancelled)
            assertTrue(commitJobs.isNotEmpty())

            assertEquals(mapOf("ch2" to "ch1"), ChannelGrouping.read(prefsImport, "default").toLinksMap())
            val restoredSearches = storeImport.savedGuideSearches.list("default")
            assertEquals(1, restoredSearches.size)
            assertEquals("NFL", restoredSearches.first().name)
            assertEquals(GuideSearchTime.WEEKENDS, restoredSearches.first().time)
            assertTrue(storeImport.uiState.value.scoreAlertsEnabled)
            assertTrue(storeImport.uiState.value.scoreAlertsSpoilerSafe)
        } finally {
            closeDatabaseAfterWork(scopeExport, dbExport, store = storeExport, onBeforeJoin = { withContext(dispExport) { storeExport.onCleared() } })
            closeDatabaseAfterWork(scopeImport, dbImport, store = storeImport, onBeforeJoin = { withContext(dispImport) { storeImport.onCleared() } })
            execExport.shutdownNow()
            execImport.shutdownNow()
        }
    }

    // ==================== M102: Hiding a group defaults sortOrder to Int.MAX_VALUE / 2 ====================

    @Test
    fun m102_toggleGroupHiddenPreservesDefaultSortOrder() = runBlocking {
        val db = newInMemoryDb()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("wavep32a1-m102")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        val store = createStore(db, scope, mainDisp)
        try {
            withContext(mainDisp) {
                store.toggleGroupHidden("News")
                val hiddenPref = withTimeout(5_000) {
                    while (true) {
                        val found = db.groupPrefDao().getAll().firstOrNull { it.groupKey == "News" && it.hidden }
                        if (found != null) return@withTimeout found
                        delay(10L)
                    }
                    @Suppress("UNREACHABLE_CODE")
                    error("unreachable")
                }
                assertTrue(hiddenPref.hidden)
                assertEquals(Int.MAX_VALUE / 2, hiddenPref.sortOrder)

                // Un-hiding keeps Int.MAX_VALUE / 2 instead of promoting to 0.
                store.toggleGroupHidden("News")
                val shownPref = withTimeout(5_000) {
                    while (true) {
                        val found = db.groupPrefDao().getAll().firstOrNull { it.groupKey == "News" && !it.hidden }
                        if (found != null) return@withTimeout found
                        delay(10L)
                    }
                    @Suppress("UNREACHABLE_CODE")
                    error("unreachable")
                }
                assertFalse(shownPref.hidden)
                assertEquals(Int.MAX_VALUE / 2, shownPref.sortOrder)
            }
        } finally {
            closeDatabaseAfterWork(scope, db, store = store, onBeforeJoin = { withContext(mainDisp) { store.onCleared() } })
            mainExec.shutdownNow()
        }
    }

    // ==================== M18 & M90: Trashed recordings filtered & Plex/Jellyfin Continue Watching sort ====================

    @Test
    fun m18_m90_trashedRecordingsExcludedAndPlexJellyfinSortedByLastPlayed() = runBlocking {
        val db = newInMemoryDb()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("wavep32a1-m18")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        val prefs = InMemoryPreferencesStore()
        val publishedWatchNextRecIds = CopyOnWriteArrayList<List<String>>()
        val tvHook = object : TvHomeHook {
            override val isSupported: Boolean = true
            override fun invalidateCache() = Unit
            override suspend fun syncHomeChannel(
                favoriteChannels: List<ChannelEntity>,
                liveGames: List<com.dialbird.app.sports.GameEventItem>,
                allEnabledChannels: List<ChannelEntity>,
                channelPrefs: Map<String, ChannelPrefEntity>,
            ) = Unit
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
                publishedWatchNextRecIds += recordings.map { it.id }
            }
        }
        val baseDvr = JvmDvrPlatform(prefs)
        val dvrPlatform = object : DvrPlatform by baseDvr {
            override fun hasLocalMediaParts(recording: Recording): Boolean = true
        }
        val store = createStore(db, scope, mainDisp, prefs, tvHomeHook = tvHook, dvrPlatform = dvrPlatform)
        try {
            withContext(mainDisp) {
                val rec = Recording(
                    id = "rec_trash_1",
                    sourceId = "src1",
                    channelId = "ch1",
                    channelTitle = "ESPN",
                    groupKey = "Sports",
                    feedKey = "espn",
                    title = "Big Game",
                    startMs = 1_000L,
                    endMs = 2_000L,
                    status = Recording.COMPLETE,
                )
                db.recordingDao().upsert(rec)
                val recProgress = PlaybackProgressEntity(
                    itemKey = PlaybackProgressEntity.buildKey("recording", rec.id),
                    itemType = "recording",
                    itemId = rec.id,
                    title = rec.title,
                    positionMs = 60_000L,
                    durationMs = 600_000L,
                    updatedAtEpochMs = 1_000_000L,
                    profileId = "default",
                )
                val plexItem = PlexMediaItem(
                    ratingKey = "px1",
                    key = "/library/metadata/px1",
                    title = "Plex Movie",
                    type = "movie",
                    viewOffsetMs = 120_000L,
                    durationMs = 3_600_000L,
                    lastViewedAt = 3_000L, // 3_000_000 ms (newest)
                )
                val jfItem = JellyfinItem(
                    id = "jf1",
                    name = "Jellyfin Movie",
                    type = "Movie",
                    runTimeTicks = 36_000_000_000L,
                    playbackPositionTicks = 1_200_000_000L,
                    lastPlayedEpochMs = 2_000_000L, // middle
                )
                store.mutableUiState.update {
                    it.copy(
                        enabledModules = EnabledAppModules(iptvLive = true, dvrRecordings = true, plex = true, jellyfin = true),
                        hasLoadedCatalog = true,
                        recordings = listOf(rec),
                        continueWatching = listOf(recProgress),
                        progressByKey = mapOf(recProgress.itemKey to recProgress),
                        plex = it.plex.copy(
                            hubs = listOf(PlexHub(hubIdentifier = "home.continue", title = "Continue Watching", items = listOf(plexItem))),
                        ),
                        jellyfin = it.jellyfin.copy(resumeItems = listOf(jfItem)),
                    )
                }

                // M90: Order must be Plex (3M) -> Jellyfin (2M) -> Local Recording (1M).
                val beforeTrash = store.uxPersonalization.refreshUnifiedContinueWatching()
                assertEquals(listOf("plex:px1", "jellyfin:jf1", recProgress.itemKey), beforeTrash.map { it.key })

                // M18: Trash the recording -> excluded from Unified Continue Watching & deep links.
                assertTrue(store.dvr.setLocalTrashed(prefs, "default", rec, trashed = true))
                assertTrue(rec.id in store.uiState.value.trashedRecordingIds)
                val afterTrash = store.uiState.value.unifiedContinueWatching
                assertFalse(afterTrash.any { it.key == recProgress.itemKey })

                // Deep link to trashed recording must be rejected after every startup gate is open.
                store.hostLifecycle.isHostForeground = true
                store.catalogProjection.hasLoadedRecordings = true
                store.mutableUiState.update { it.copy(onboardingCompleted = true) }
                store.handleDeepLinkRecording(rec.id)
                assertNull(store.uiState.value.pendingOpenRecordingId)
            }
        } finally {
            closeDatabaseAfterWork(scope, db, store = store, onBeforeJoin = { withContext(mainDisp) { store.onCleared() } })
            mainExec.shutdownNow()
        }
    }

    // ==================== M250: savedRecordingPlaying flow tracks playback & resets on close ====================

    @Test
    fun m250_savedRecordingPlayingTracksStateAndResetsOnClose() = runBlocking {
        val db = newInMemoryDb()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("wavep32a1-m250")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        val store = createStore(db, scope, mainDisp)
        try {
            withContext(mainDisp) {
                assertFalse(store.savedRecordingPlaying.value)
                store.setSavedRecordingOpen(true)
                store.setSavedRecordingPlaying(true)
                assertTrue(store.savedRecordingPlaying.value)
                store.setSavedRecordingOpen(false)
                assertFalse(store.savedRecordingPlaying.value)
            }
        } finally {
            closeDatabaseAfterWork(scope, db, store = store, onBeforeJoin = { withContext(mainDisp) { store.onCleared() } })
            mainExec.shutdownNow()
        }
    }

    // ==================== P38: Startup cache triggers auto-resume without waiting for Room ====================

    @Test
    fun p38_startupCacheAutoResumesLastChannelImmediately() = runBlocking {
        val db = newInMemoryDb()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("wavep32a1-p38")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        val prefs = InMemoryPreferencesStore()
        prefs.edit(commit = true) {
            putBoolean("auto_resume_last_channel", true)
            putString(ProfileController.lastChannelPrefKey("default"), "ch_cached")
        }
        val engine = RecordingStubEngine()
        val snap = StartupCatalogSnapshot(
            version = StartupCatalogCache.CURRENT_VERSION,
            savedAtEpochSec = 1_700_000_000L,
            profileId = "default",
            totalVisibleCount = 1,
            sources = listOf(
                CachedSourceSummary(
                    id = "s1",
                    name = "Src1",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
                ),
            ),
            channels = listOf(
                CachedChannelProjection(
                    channelId = "ch_cached",
                    sourceId = "s1",
                    title = "Cached ESPN",
                    bucket = "Sports",
                ),
            ),
            buckets = listOf("Sports"),
        )
        db.channelDao().insertBatch(
            listOf(
                ChannelEntity(
                    channelId = "ch_cached",
                    sourceId = "s1",
                    title = "Cached ESPN",
                    bucket = "Sports",
                    streamRef = "https://example.com/live.m3u8",
                ),
            ),
        )
        val baseHost = JvmStorePlatformHost()
        val platformHost = object : StorePlatformHost by baseHost {
            override fun loadStartupCatalog(enabled: Boolean, parentalEnabled: Boolean): Pair<StartupCatalogSnapshot?, StartupCacheStats> =
                snap to StartupCacheStats(
                    exists = true,
                    channelCount = 1,
                )
        }
        val store = createStore(db, scope, mainDisp, prefs, engine = engine, storePlatform = platformHost)
        try {
            withContext(mainDisp) {
                store.hostLifecycle.isHostForeground = true
                store.mutableUiState.update {
                    it.copy(
                        onboardingCompleted = true,
                        showOnboardingOverlay = false,
                        autoResumeLastChannel = true,
                        lastChannelId = "ch_cached",
                    )
                }
                store.catalogProjection.loadStartupCatalogCacheNow()
                withTimeout(5_000) {
                    while (engine.openedUrls.isEmpty() && store.uiState.value.singlePlayer.activeChannelId != "ch_cached") {
                        delay(10L)
                    }
                }
                assertTrue(
                    "Expected startup cache to auto-resume ch_cached",
                    engine.openedUrls.isNotEmpty() || store.uiState.value.singlePlayer.activeChannelId == "ch_cached",
                )
                assertTrue(store.hostLifecycle.autoResumedOnce)
            }
        } finally {
            closeDatabaseAfterWork(scope, db, store = store, onBeforeJoin = { withContext(mainDisp) { store.onCleared() } })
            mainExec.shutdownNow()
        }
    }

    // ==================== P48 & P22: Deduplicated catalog reload + quick_check gate ====================

    @Test
    fun p48_reloadCatalogFromDbSkipsRedundantProjectionForSameSnapshot() = runBlocking {
        val db = newInMemoryDb()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("wavep32a1-p48")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        val store = createStore(db, scope, mainDisp)
        try {
            withContext(mainDisp) {
                db.playlistSourceDao().upsert(
                    PlaylistSourceEntity(
                        id = "s1",
                        name = "S1",
                        sourceType = SourceType.M3U_PLAYLIST.name,
                        classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
                        enabled = true,
                    ),
                )
                db.channelDao().insertBatch(
                    listOf(ChannelEntity(channelId = "c1", sourceId = "s1", title = "News 1", bucket = "News", streamRef = "http://a")),
                )
                store.catalogProjection.reloadCatalogFromDb()
                val genAfterFirst = store.catalogProjection.catalogProjectionGen.get()
                assertTrue(genAfterFirst > 0L)

                // Identical DB snapshot -> P48 skips redundant load & projection.
                store.catalogProjection.reloadCatalogFromDb()
                assertEquals(genAfterFirst, store.catalogProjection.catalogProjectionGen.get())

                // Changing parent rules invalidates the fingerprint and runs a fresh projection.
                store.mutableUiState.update { it.copy(parent = ParentRules(enabled = true, unlocked = false, channels = setOf("c1"))) }
                store.catalogProjection.reloadCatalogFromDb()
                assertTrue(store.catalogProjection.catalogProjectionGen.get() > genAfterFirst)
            }
        } finally {
            closeDatabaseAfterWork(scope, db, store = store, onBeforeJoin = { withContext(mainDisp) { store.onCleared() } })
            mainExec.shutdownNow()
        }
    }

    @Test
    fun p22_shouldRunIntegrityQuickCheckGatesColdStartProperly() {
        val now = 100L * 86_400_000L
        assertFalse(StoreBootstrapCoordinator.shouldRunIntegrityQuickCheck(hadCleanShutdown = true, lastCheckAtMs = now - 86_400_000L, nowMs = now))
        assertTrue(StoreBootstrapCoordinator.shouldRunIntegrityQuickCheck(hadCleanShutdown = false, lastCheckAtMs = now - 1_000L, nowMs = now))
        assertTrue(StoreBootstrapCoordinator.shouldRunIntegrityQuickCheck(hadCleanShutdown = true, lastCheckAtMs = 0L, nowMs = now))
        assertTrue(StoreBootstrapCoordinator.shouldRunIntegrityQuickCheck(hadCleanShutdown = true, lastCheckAtMs = now - StoreBootstrapCoordinator.QUICK_CHECK_INTERVAL_MS, nowMs = now))
    }
}
