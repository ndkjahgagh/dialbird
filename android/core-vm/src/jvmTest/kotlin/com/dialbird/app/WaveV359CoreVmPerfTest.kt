package com.dialbird.app

import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.PreferencesEditor
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StartupCatalogCache
import com.dialbird.app.data.config.StartupCatalogSnapshot
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.mapping.ChannelGrouping
import com.dialbird.app.recording.Recording
import com.dialbird.app.sports.UserMarketPrefs
import com.dialbird.app.store.CatalogIndex
import com.dialbird.app.store.EpgGuideCoordinator
import com.dialbird.app.store.SinglePlaybackCoordinator
import com.dialbird.app.store.StoreBootstrapCoordinator
import com.dialbird.app.store.VisibleIndex
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.vm.SourceSyncController
import com.dialbird.app.vm.SourceSyncHost
import com.dialbird.app.vm.ToastController
import com.dialbird.app.vm.core.JvmDvrPlatform
import com.dialbird.app.vm.core.KeyTokenStrings
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.PreferencesSyncPrefs
import com.dialbird.app.vm.core.SourceSyncPlatform
import com.dialbird.app.vm.core.UiStateAccess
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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class WaveV359CoreVmPerfTest {

    private class CountingPreferencesStore(
        private val delegate: InMemoryPreferencesStore = InMemoryPreferencesStore(),
    ) : PreferencesStore by delegate {
        val commitEditCount = AtomicInteger(0)

        override fun edit(commit: Boolean, block: PreferencesEditor.() -> Unit): Boolean {
            if (commit) commitEditCount.incrementAndGet()
            return delegate.edit(commit, block)
        }
    }

    private fun testSource(
        id: String = "s1",
        type: SourceType = SourceType.M3U_PLAYLIST,
    ): PlaylistSourceEntity = PlaylistSourceEntity(
        id = id,
        name = "Source $id",
        sourceType = type.name,
        classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
        enabled = true,
    )

    private fun testChannel(
        id: String,
        sourceId: String = "s1",
        title: String = "Channel $id",
        bucket: String = "News",
        canonicalKey: String = "",
    ): ChannelEntity = ChannelEntity(
        channelId = id,
        sourceId = sourceId,
        title = title,
        bucket = bucket,
        streamRef = "https://example.invalid/$id.m3u8",
        canonicalKey = canonicalKey,
    )

    private fun runDeterministicStoreTest(
        block: suspend (
            store: DialbirdStore,
            engine: StoreTestPlaybackEngine,
            secrets: InMemorySecretStore,
            platform: ControllableStorePlatformHost,
        ) -> Unit,
    ) = runBlocking {
        val mainExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "dialbird-v359-test-main").apply { isDaemon = true }
        }
        val mainDisp = mainExecutor.asCoroutineDispatcher()
        val tempDir = Files.createTempDirectory("dialbird-v359-store-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(tempDir, "test.db"))
        val prefs = InMemoryPreferencesStore()
        val secrets = InMemorySecretStore()
        val platform = ControllableStorePlatformHost(elapsedMs = 10_000L)
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        val engine = StoreTestPlaybackEngine()
        var store: DialbirdStore? = null
        var offlineOkClient: okhttp3.OkHttpClient? = null
        var primaryFailure: Throwable? = null
        try {
            Dispatchers.setMain(mainDisp)
            val offlineHttp = IptvHttpClient(
                okhttp3.OkHttpClient.Builder()
                    .addInterceptor { throw java.io.IOException("Offline unit test client") }
                    .build()
                    .also { offlineOkClient = it },
            )
            val created = DialbirdStore(
                parentScope = scope,
                prefs = prefs,
                parental = ParentalControls(
                    prefs = prefs,
                    elapsed = platform::elapsedRealtimeMs,
                    wall = platform::currentTimeMs,
                    bootCount = platform::bootCount,
                ),
                secretStore = secrets,
                dbProvider = { db },
                playbackEngine = engine,
                storePlatform = platform,
                dvrPlatform = JvmDvrPlatform(prefs),
                httpClient = offlineHttp,
                ioDispatcher = Dispatchers.IO,
                defaultDispatcher = Dispatchers.Default,
                mainImmediate = mainDisp,
                autoStartStartupLoads = false,
            ).also { store = it }
            withContext(mainDisp) {
                created.hostLifecycle.isHostForeground = true
                block(created, engine, secrets, platform)
            }
        } catch (t: Throwable) {
            primaryFailure = t
            throw t
        } finally {
            var teardownFailure: Throwable? = null
            try {
                closeDatabaseAfterWork(
                    scope = scope,
                    db = db,
                    store = store,
                    onBeforeJoin = { withContext(mainDisp) { store?.onCleared() } },
                )
            } catch (t: Throwable) {
                teardownFailure = t
            } finally {
                offlineOkClient?.shutdownForTest()
                runCatching { tempDir.deleteRecursively() }
                Dispatchers.resetMain()
                mainExecutor.shutdownNow()
            }
            if (teardownFailure != null) {
                val primary = primaryFailure
                if (primary != null) primary.addSuppressed(teardownFailure) else throw teardownFailure
            }
        }
    }

    private fun seedSafeEarlyCachePrefs(prefs: PreferencesStore, profileId: String = UserProfileEntity.DEFAULT_ID) {
        prefs.edit(commit = true) {
            putString(ProfileController.PREF_ACTIVE_PROFILE_ID, profileId)
            putBoolean(ProfileController.PREF_ACTIVE_PROFILE_REQUIRES_PIN, false)
            putBoolean(StartupCatalogCache.PREF_ACTIVE_PROFILE_RESTRICTED, false)
            putString(StartupCatalogCache.PREF_ACTIVE_PROFILE_RESTRICTION_ID, profileId)
        }
    }

    // ==================== A1: Fail-closed early startup cache gating ====================

    @Test
    fun a1_canLoadStartupCatalogCacheEarly_isStrictlyFailClosed() {
        val prefs = InMemoryPreferencesStore()
        // Missing metadata prefs must fail closed.
        assertFalse(
            StoreBootstrapCoordinator.canLoadStartupCatalogCacheEarly(
                prefs = prefs,
                enabledIptvLive = true,
                cacheEnabled = true,
                parentalEnabled = false,
                isProfileSelectionRequired = false,
                activeProfileId = UserProfileEntity.DEFAULT_ID,
            ),
        )

        // Fully verified default profile passes.
        seedSafeEarlyCachePrefs(prefs)
        assertTrue(
            StoreBootstrapCoordinator.canLoadStartupCatalogCacheEarly(
                prefs = prefs,
                enabledIptvLive = true,
                cacheEnabled = true,
                parentalEnabled = false,
                isProfileSelectionRequired = false,
                activeProfileId = UserProfileEntity.DEFAULT_ID,
            ),
        )

        // D-17 PIN-required profile fails closed.
        prefs.edit(commit = true) { putBoolean(ProfileController.PREF_ACTIVE_PROFILE_REQUIRES_PIN, true) }
        assertFalse(
            StoreBootstrapCoordinator.canLoadStartupCatalogCacheEarly(
                prefs = prefs,
                enabledIptvLive = true,
                cacheEnabled = true,
                parentalEnabled = false,
                isProfileSelectionRequired = false,
                activeProfileId = UserProfileEntity.DEFAULT_ID,
            ),
        )

        // Restricted profile fails closed.
        seedSafeEarlyCachePrefs(prefs)
        prefs.edit(commit = true) { putBoolean(StartupCatalogCache.PREF_ACTIVE_PROFILE_RESTRICTED, true) }
        assertFalse(
            StoreBootstrapCoordinator.canLoadStartupCatalogCacheEarly(
                prefs = prefs,
                enabledIptvLive = true,
                cacheEnabled = true,
                parentalEnabled = false,
                isProfileSelectionRequired = false,
                activeProfileId = UserProfileEntity.DEFAULT_ID,
            ),
        )

        // Mismatched restriction ID fails closed.
        seedSafeEarlyCachePrefs(prefs)
        prefs.edit(commit = true) { putString(StartupCatalogCache.PREF_ACTIVE_PROFILE_RESTRICTION_ID, "prof_other") }
        assertFalse(
            StoreBootstrapCoordinator.canLoadStartupCatalogCacheEarly(
                prefs = prefs,
                enabledIptvLive = true,
                cacheEnabled = true,
                parentalEnabled = false,
                isProfileSelectionRequired = false,
                activeProfileId = UserProfileEntity.DEFAULT_ID,
            ),
        )

        // Non-empty ChannelGrouping fails closed.
        seedSafeEarlyCachePrefs(prefs)
        val grouping = ChannelGrouping.fromLinksOrNull(mapOf("ch2" to "ch1"))!!
        assertTrue(grouping.save(prefs, UserProfileEntity.DEFAULT_ID))
        assertFalse(
            StoreBootstrapCoordinator.canLoadStartupCatalogCacheEarly(
                prefs = prefs,
                enabledIptvLive = true,
                cacheEnabled = true,
                parentalEnabled = false,
                isProfileSelectionRequired = false,
                activeProfileId = UserProfileEntity.DEFAULT_ID,
            ),
        )

        // Parental enabled / locked picker / profile mismatch / locked placeholder all fail closed.
        val clean = InMemoryPreferencesStore()
        seedSafeEarlyCachePrefs(clean)
        assertFalse(
            StoreBootstrapCoordinator.canLoadStartupCatalogCacheEarly(
                prefs = clean,
                enabledIptvLive = true,
                cacheEnabled = true,
                parentalEnabled = true,
                isProfileSelectionRequired = false,
                activeProfileId = UserProfileEntity.DEFAULT_ID,
            ),
        )
        assertFalse(
            StoreBootstrapCoordinator.canLoadStartupCatalogCacheEarly(
                prefs = clean,
                enabledIptvLive = true,
                cacheEnabled = true,
                parentalEnabled = false,
                isProfileSelectionRequired = true,
                activeProfileId = UserProfileEntity.DEFAULT_ID,
            ),
        )
        assertFalse(
            StoreBootstrapCoordinator.canLoadStartupCatalogCacheEarly(
                prefs = clean,
                enabledIptvLive = true,
                cacheEnabled = true,
                parentalEnabled = false,
                isProfileSelectionRequired = false,
                activeProfileId = "prof_other",
            ),
        )
        seedSafeEarlyCachePrefs(clean, profileId = ProfileController.LOCKED_PROFILE_ID)
        assertFalse(
            StoreBootstrapCoordinator.canLoadStartupCatalogCacheEarly(
                prefs = clean,
                enabledIptvLive = true,
                cacheEnabled = true,
                parentalEnabled = false,
                isProfileSelectionRequired = false,
                activeProfileId = ProfileController.LOCKED_PROFILE_ID,
            ),
        )
    }

    @Test
    fun a1_profileInitializeSkipsUnchangedCommitAndReportsReachability() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-v359-prof-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(tempDir, "profile.db"))
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("wavev359-prof-main")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        try {
            val counting = CountingPreferencesStore()
            val uiFlow = MutableStateFlow(MainUiState())
            val ui = object : UiStateAccess {
                override val value: MainUiState get() = uiFlow.value
                override fun update(transform: (MainUiState) -> MainUiState) = uiFlow.update(transform)
            }
            val profiles = ProfileController(
                parent = scope,
                ui = ui,
                prefs = counting,
                parental = ParentalControls(counting),
                dbProvider = { db },
                host = object : com.dialbird.app.vm.ProfileHost {
                    override suspend fun onProfileSwitched(previous: UserProfileEntity, next: UserProfileEntity) = Unit
                },
                toasts = ToastController(scope, mainImmediate = mainDisp),
                ioDispatcher = Dispatchers.IO,
                mainImmediate = mainDisp,
            )
            // First initialize writes all 4 metadata keys once.
            assertTrue(profiles.initializeReturningReachable())
            assertEquals(1, counting.commitEditCount.get())
            assertEquals(false, counting.getBoolean(ProfileController.PREF_ACTIVE_PROFILE_REQUIRES_PIN, true))

            // Second initialize with identical profile skips prefs.edit(commit = true).
            assertTrue(profiles.initializeReturningReachable())
            assertEquals(1, counting.commitEditCount.get())

            // Changing a persisted pref triggers a rewrite.
            counting.edit(commit = false) { putBoolean(StartupCatalogCache.PREF_ACTIVE_PROFILE_RESTRICTED, true) }
            assertTrue(profiles.initializeReturningReachable())
            assertEquals(2, counting.commitEditCount.get())

            // Closed DB returns false from initializeReturningReachable().
            db.close()
            assertFalse(profiles.initializeReturningReachable())
        } finally {
            withContext(NonCancellable) { scope.coroutineContext[Job]?.cancelAndJoin() }
            runCatching { db.close() }
            mainExec.shutdownNow()
            runCatching { tempDir.deleteRecursively() }
        }
    }

    @Test
    fun a1_shouldPrunePlaybackProgress_throttlesTo24Hours() {
        val t0 = 1_796_500_000_000L
        assertTrue(StoreBootstrapCoordinator.shouldPrunePlaybackProgress(0L, t0))
        assertTrue(StoreBootstrapCoordinator.shouldPrunePlaybackProgress(-1L, t0))
        assertFalse(StoreBootstrapCoordinator.shouldPrunePlaybackProgress(t0, t0 + 1_000L))
        assertFalse(
            StoreBootstrapCoordinator.shouldPrunePlaybackProgress(
                t0,
                t0 + StoreBootstrapCoordinator.PROGRESS_PRUNE_INTERVAL_MS - 1L,
            ),
        )
        assertTrue(
            StoreBootstrapCoordinator.shouldPrunePlaybackProgress(
                t0,
                t0 + StoreBootstrapCoordinator.PROGRESS_PRUNE_INTERVAL_MS,
            ),
        )
        // Backward clock skew re-arms pruning.
        assertTrue(StoreBootstrapCoordinator.shouldPrunePlaybackProgress(t0, t0 - 1_000L))
    }

    // ==================== A4: EPG priority partitioning ====================

    @Test
    fun a4_partitionPrioritySummaryChannels_ordersTiersWithoutDuplicates() {
        val cOther = testChannel("c-other", bucket = "Entertainment")
        val cFirstBucket = testChannel("c-b1", bucket = "News")
        val cRecent = testChannel("c-rec", bucket = "News")
        val cFav = testChannel("c-fav", bucket = "Sports")
        val cActive = testChannel("c-act", bucket = "News")

        val partition = EpgGuideCoordinator.partitionPrioritySummaryChannels(
            dueChannels = listOf(cOther, cFirstBucket, cRecent, cFav, cActive),
            priorityIds = setOf("c-fav", "c-act"),
            recentIds = setOf("c-rec", "c-fav"), // overlap with priorityIds must not duplicate
            firstBucket = "News",
        )
        assertEquals(listOf("c-fav", "c-act", "c-rec", "c-b1"), partition.fastChannels.map { it.channelId })
        assertEquals(listOf("c-other"), partition.restChannels.map { it.channelId })
    }

    // ==================== A5: Launch-sync 5 s grace delay & cancellation ====================

    @Test
    fun a5_launchSyncGraceDelaysAndCancelsOnPlaybackOrManualSync() {
        val dispatcher = StandardTestDispatcher()
        Dispatchers.setMain(dispatcher)
        try {
            runTest(dispatcher) {
                val parent = CoroutineScope(SupervisorJob(backgroundScope.coroutineContext[Job]) + dispatcher)
                val uiFlow = MutableStateFlow(MainUiState(syncOnLaunch = true))
                val ui = object : UiStateAccess {
                    override val value: MainUiState get() = uiFlow.value
                    override fun update(transform: (MainUiState) -> MainUiState) = uiFlow.update(transform)
                }
                val internetChecks = AtomicInteger(0)
                val platform = object : SourceSyncPlatform {
                    var playbackActive = false
                    override fun cancelReminderAlarm(reminderId: String) = Unit
                    override fun clearVodReplayCache() = Unit
                    override fun clearStartupCache() = Unit
                    override fun saveStartupCacheWithStats(snapshot: StartupCatalogSnapshot) =
                        false to com.dialbird.app.data.config.StartupCacheStats()
                    override fun schedulePeriodicSync(
                        intervalHours: Int,
                        enabled: Boolean,
                        allowMetered: Boolean?,
                        forceUpdate: Boolean,
                    ) = Unit
                    override fun hasInternetCapability(): Boolean {
                        internetChecks.incrementAndGet()
                        return false // returns before touching Room
                    }
                    override fun isActiveNetworkMetered(): Boolean = false
                    override fun isPlaybackActiveOrRecent(): Boolean = playbackActive
                    override fun hasRunningRecordings(): Boolean = false
                }
                val controller = SourceSyncController(
                    parent = parent,
                    ui = ui,
                    host = object : SourceSyncHost {
                        override fun openSettings() = Unit
                        override fun isHostForeground(): Boolean = true
                        override fun catalogGen(): Long = 0L
                        override fun buildUserMarketPrefs(): UserMarketPrefs = UserMarketPrefs()
                        override suspend fun reloadCatalogFromDb() = Unit
                        override fun rebuildEpgAndSportsIndex() = Unit
                        override fun refreshSportsData(force: Boolean) = Unit
                        override fun evaluateAutoDvrRules() = Unit
                        override fun clearVodSourceCache(sourceId: String) = Unit
                    },
                    playback = object : PlaybackHost {
                        override var activeTarget: ActivePlaybackTarget? = null
                        override fun isSinglePlayerOpen(): Boolean = false
                        override fun closeSinglePlayer() = Unit
                        override fun openChannelInSinglePlayer(channel: ChannelEntity, gameId: String?) = Unit
                        override fun slot0PositionMs(): Long? = null
                        override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) = Unit
                    },
                    platform = platform,
                    prefs = PreferencesSyncPrefs(InMemoryPreferencesStore()),
                    secretStore = InMemorySecretStore(),
                    dbProvider = { error("Room should not be touched when offline") },
                    syncRepositoryFactory = { error("SyncRepository should not be constructed") },
                    configMutex = Mutex(),
                    toasts = ToastController(parent, mainImmediate = dispatcher),
                    strings = KeyTokenStrings,
                    ioDispatcher = dispatcher,
                    mainImmediate = dispatcher,
                    nowMs = { 1_796_500_000_000L },
                )

                // 1) Idle: must NOT fire before 5 s grace expires, fires right at 5 s.
                controller.maybeSyncOnLaunch()
                runCurrent()
                assertTrue(controller.isLaunchSyncGracePending)
                assertEquals(0, internetChecks.get())
                advanceTimeBy(SourceSyncController.LAUNCH_SYNC_GRACE_MS - 1L)
                runCurrent()
                assertEquals(0, internetChecks.get())
                advanceTimeBy(1L)
                advanceUntilIdle()
                assertEquals(1, internetChecks.get())
                assertFalse(controller.isLaunchSyncGracePending)

                // 2) Explicit cancelPendingLaunchSync() cancels before 5 s expires.
                controller.maybeSyncOnLaunch()
                runCurrent()
                assertTrue(controller.isLaunchSyncGracePending)
                advanceTimeBy(1_000L)
                runCurrent()
                controller.cancelPendingLaunchSync()
                advanceUntilIdle()
                assertEquals(1, internetChecks.get())
                assertFalse(controller.isLaunchSyncGracePending)

                // 3) Playback starting during grace window prevents launch sync even without explicit cancel.
                controller.maybeSyncOnLaunch()
                runCurrent()
                advanceTimeBy(2_000L)
                uiFlow.update { it.copy(singlePlayer = it.singlePlayer.copy(isSinglePlayerOpen = true)) }
                advanceUntilIdle()
                assertEquals(1, internetChecks.get())
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    // ==================== B1 + B9: Immediate first-press zap & O(1) lookups ====================

    @Test
    fun b1_zapChannel_firesImmediatelyWhenIdleAndDebouncesRapidRepeats() {
        runDeterministicStoreTest { store, engine, _, platform ->
            val src = testSource("s1")
            val ch1 = testChannel("c1")
            val ch2 = testChannel("c2")
            val ch3 = testChannel("c3")
            val ch4 = testChannel("c4")
            val all = listOf(ch1, ch2, ch3, ch4)
            store.catalogProjection.catalogIndex = CatalogIndex(all)
            store.catalogProjection.enabledChannelsById = all.associateBy { it.channelId }
            store.mutableUiState.update {
                it.copy(
                    sources = listOf(src),
                    allEnabledChannels = all,
                    visibleChannels = all,
                )
            }
            platform.elapsedMs = 10_000L
            store.openChannelInSinglePlayer(ch1)
            assertEquals("c1", store.uiState.value.singlePlayer.activeChannelId)

            // First press when idle fires immediately (no 130 ms wait).
            store.zapChannel(1)
            assertEquals("c2", store.uiState.value.singlePlayer.activeChannelId)
            assertNull(store.singlePlayback.pendingZapChannelId)

            // Rapid second & third presses within 350 ms debounce for 130 ms and coalesce to c4.
            platform.elapsedMs += 80L
            store.zapChannel(1)
            assertEquals("c2", store.uiState.value.singlePlayer.activeChannelId)
            assertEquals("c3", store.singlePlayback.pendingZapChannelId)
            assertTrue(store.uiState.value.singlePlayer.isBuffering)

            platform.elapsedMs += 60L
            store.zapChannel(1)
            assertEquals("c2", store.uiState.value.singlePlayer.activeChannelId)
            assertEquals("c4", store.singlePlayback.pendingZapChannelId)

            assertTrue(
                awaitCondition(timeoutMs = 2_000L) {
                    store.uiState.value.singlePlayer.activeChannelId == "c4"
                },
            )
            assertNull(store.singlePlayback.pendingZapChannelId)

            // After waiting >= 350 ms idle, next single press fires immediately again.
            platform.elapsedMs += SinglePlaybackCoordinator.ZAP_IDLE_WINDOW_MS + 50L
            store.zapChannel(-1)
            assertEquals("c3", store.uiState.value.singlePlayer.activeChannelId)
            assertNull(store.singlePlayback.pendingZapChannelId)

            // Closing single player resets rapid-zap window so next zap after reopen is immediate.
            store.closeSinglePlayer()
            platform.elapsedMs += 20L
            store.openChannelInSinglePlayer(ch1)
            store.zapChannel(1)
            assertEquals("c2", store.uiState.value.singlePlayer.activeChannelId)
            assertTrue(engine.openCalls.isNotEmpty())
        }
    }

    @Test
    fun b9_recallAndVariantSwitchUseO1MapsWithoutScanningAllEnabledChannels() {
        runDeterministicStoreTest { store, _, secrets, _ ->
            val src = testSource("s-dsp", type = SourceType.DISPATCHARR)
            secrets.setSecrets("s-dsp", SourceSecrets(dispatcharrUrl = "https://dsp.example.invalid"))
            val ch1 = testChannel("c1", sourceId = "s-dsp", title = "Live One", canonicalKey = "canon:one")
            val ch2 = testChannel("c2", sourceId = "s-dsp", title = "Live One Backup", canonicalKey = "canon:one")
            val ch3 = testChannel("c3", sourceId = "s-dsp", title = "Live Three", canonicalKey = "canon:three")

            // Intentionally leave allEnabledChannels EMPTY while populating the catalogue index
            // to prove lookups succeed via the O(1) map (not a linear allEnabledChannels scan).
            store.catalogProjection.catalogIndex = CatalogIndex(listOf(ch1, ch2, ch3))
            store.catalogProjection.enabledChannelsById = emptyMap()
            store.mutableUiState.update {
                it.copy(
                    sources = listOf(src),
                    allEnabledChannels = emptyList(),
                    visibleChannels = listOf(ch1, ch3),
                )
            }

            assertNotNull(store.singlePlayback.lookupEnabledChannelById("c2"))
            assertNull(store.singlePlayback.lookupEnabledChannelById("missing"))

            store.openChannelInSinglePlayer(ch1)
            assertEquals("c1", store.uiState.value.singlePlayer.activeChannelId)

            // Variant switch resolves peer via O(1) map.
            assertTrue(store.switchActiveChannelStreamVariant("ch:c2"))
            assertEquals("c2", store.uiState.value.singlePlayer.activeChannelId)

            // recallLastChannel resolves previous channel via O(1) map.
            store.singlePlayback.previousPlayedChannelId = "c3"
            store.recallLastChannel()
            assertEquals("c3", store.uiState.value.singlePlayer.activeChannelId)
        }
    }

    // ==================== Catalogue index ====================

    private suspend fun DialbirdStore.publishCatalog(channels: List<ChannelEntity>) {
        catalogProjection.catalogIndex = CatalogIndex(channels)
        assertTrue(catalogProjection.projectCatalogOffMain(listOf(testSource()), channels))
    }

    @Test
    fun publishedPositionsAlwaysBelongToTheirList() = runDeterministicStoreTest { store, _, _, _ ->
        val catalog = store.catalogProjection
        store.publishCatalog((1..6).map { testChannel("a$it") })
        val first = store.uiState.value.visibleChannels
        val positions = catalog.visiblePositions(first)
        assertEquals(first.withIndex().associate { it.value.channelId to it.index }, positions)

        store.mutableUiState.update { it.copy(favoriteChannelIds = setOf("a3")) }
        assertEquals(listOf("a3"), catalog.favoriteNavigationChannelsFor(store.uiState.value).map { it.channelId })
        assertSame(positions, catalog.visiblePositions(store.uiState.value.visibleChannels))

        val before = store.uiState.value
        store.publishCatalog((4..9).map { testChannel("a$it") })
        val second = store.uiState.value.visibleChannels
        assertEquals(second.withIndex().associate { it.value.channelId to it.index }, catalog.visiblePositions(second))
        // A reader that still holds the previous list keeps getting that list's channels.
        assertEquals(positions, catalog.visiblePositions(first))
        assertEquals("a1", catalog.visibleChannel("a1", before)?.channelId)
        assertNull(catalog.visibleChannel("a1", store.uiState.value))
    }

    @Test
    fun favoriteNavigationReadsOnlyVisibleMatchesInFavoriteOrder() {
        var reads = 0
        val repeated = testChannel("dup", title = "first")
        val last = testChannel("last")
        val other = testChannel("other")
        val rows = object : AbstractList<ChannelEntity>() {
            override val size = 100_000
            override fun get(index: Int): ChannelEntity {
                reads++
                return when (index) {
                    1 -> repeated
                    size - 2 -> testChannel("dup", title = "second")
                    size - 1 -> last
                    else -> other
                }
            }
        }
        val index = VisibleIndex(rows)
        reads = 0
        val ids = linkedSetOf("last", "hidden", "dup")
        val matches = index.favorites(ids)
        assertEquals(listOf(last, repeated), matches)
        assertSame(matches, index.favorites(ids))
        assertEquals(2, reads)
        assertEquals(listOf(repeated, last), index.favorites(linkedSetOf("dup", "last", "hidden")))
    }

    @Test
    fun refreshedCatalogOwnsItsOwnNavigationSlices() = runDeterministicStoreTest { store, _, _, _ ->
        val catalog = store.catalogProjection
        val ids = setOf("one")
        store.publishCatalog(listOf(testChannel("one", title = "Original"), testChannel("two", bucket = "Sport")))
        val before = store.uiState.value.copy(selectedBucket = "News", favoriteChannelIds = ids)
        val oldBucket = catalog.bucketNavigationChannelsFor(before)
        val oldFavorites = catalog.favoriteNavigationChannelsFor(before)
        assertSame(oldBucket, catalog.bucketNavigationChannelsFor(before))
        assertSame(oldFavorites, catalog.favoriteNavigationChannelsFor(before))
        store.publishCatalog(listOf(testChannel("one", title = "Updated"), testChannel("two", bucket = "Sport")))
        val after = store.uiState.value.copy(selectedBucket = "News", favoriteChannelIds = ids)
        val bucket = catalog.bucketNavigationChannelsFor(after)
        val favorites = catalog.favoriteNavigationChannelsFor(after)
        assertEquals("Updated", bucket.single().title)
        assertSame(bucket.single(), favorites.single())
        // A late read from an old UI snapshot must not replace the current projection's cache.
        assertEquals("Original", catalog.bucketNavigationChannelsFor(before).single().title)
        assertEquals("Original", catalog.favoriteNavigationChannelsFor(before).single().title)
        assertSame(bucket, catalog.bucketNavigationChannelsFor(after))
        assertSame(favorites, catalog.favoriteNavigationChannelsFor(after))
        catalog.clearProfileIndexes()
        assertTrue(catalog.enabledChannelsById.isEmpty())
        assertTrue(catalog.manualFeedGroups.isEmpty())
        assertTrue(catalog.bucketNavigationChannelsFor(after) !== bucket)
        assertTrue(catalog.favoriteNavigationChannelsFor(after) !== favorites)
    }

    @Test
    fun indexedLookupsNeverReturnBlockedOrHiddenChannels() = runDeterministicStoreTest { store, _, _, _ ->
        val all = listOf(testChannel("open"), testChannel("blocked", bucket = "Late"), testChannel("tucked", bucket = "Hidden"))
        store.mutableUiState.update {
            it.copy(
                parent = ParentRules(enabled = true, groups = setOf("Late")),
                hiddenGroups = setOf("Hidden"),
            )
        }
        store.publishCatalog(all)
        val state = store.uiState.value
        val catalog = store.catalogProjection
        assertEquals(setOf("open", "blocked", "tucked"), catalog.catalogIndex.byId.keys)
        assertNull(catalog.enabledChannel("blocked", state))
        assertNull(catalog.enabledChannel("blocked", state.copy(allEnabledChannels = all)))
        assertNotNull(catalog.enabledChannel("tucked", state))
        assertNull(catalog.visibleChannel("blocked", state))
        assertNull(catalog.visibleChannel("tucked", state))
        assertNotNull(catalog.visibleChannel("open", state))
    }

    @Test
    fun zapSkipsUnhealthyFeedsButKeepsThePlayingOne() = runDeterministicStoreTest { store, _, _, platform ->
        store.publishCatalog((1..6).map { testChannel("c$it") })
        for (active in 1..6) for (delta in listOf(1, -1, 2)) {
            store.closeSinglePlayer()
            store.mutableUiState.update { it.copy(showUnhealthyFeeds = true, unhealthyChannelIds = emptySet()) }
            store.openChannelInSinglePlayer(store.uiState.value.visibleChannels.first { it.channelId == "c$active" })
            store.mutableUiState.update { it.copy(showUnhealthyFeeds = false, unhealthyChannelIds = setOf("c2", "c3", "c6")) }
            val shown = store.getActiveChannelNavigationList().map { it.channelId }
            assertTrue("c$active" in shown)
            platform.elapsedMs += 5_000L
            store.zapChannel(delta)
            val expected = shown[(shown.indexOf("c$active") + delta).mod(shown.size)]
            assertEquals("from c$active by $delta", expected, store.uiState.value.singlePlayer.activeChannelId)
        }
    }

    @Test
    fun boundedLiveRankingMatchesAFullSort() = runDeterministicStoreTest { store, _, _, platform ->
        val random = kotlin.random.Random(7)
        val now = platform.currentTimeMs() / 1000L
        val channels = (0 until 400).map {
            testChannel("c$it", title = listOf("news", "News", "NEWS Extra", "news b")[random.nextInt(4)])
                .copy(heightPx = listOf(0, 720, 1080)[random.nextInt(3)])
        }
        fun program(id: String) = EpgProgramEntity(
            sourceId = "s1", tvgIdLower = id, startEpochSec = now - 60L, endEpochSec = now + 600L, title = "On $id",
        )
        val state = store.uiState.value.copy(
            visibleChannels = channels,
            epgByChannelId = channels.filterIndexed { i, _ -> i % 2 == 0 }.associate { it.channelId to listOf(program(it.channelId)) },
        )
        val guideHits = channels.take(3).map { EpgSearchResult(channel = it, program = program(it.channelId)) }
        val order = compareBy<ChannelEntity>({ -it.heightPx }, { it.title.lowercase() }, { it.channelId })
        for (limit in listOf(1, 3, 4, 40, 150)) {
            val hits = store.epgGuide.collectLiveNowMatches(
                state, "news", limit, precomputedEpg = guideHits, precomputedChannelIds = channels.mapTo(HashSet()) { it.channelId },
            )
            val expected = channels.take(3).sortedWith(order) + channels.drop(3).sortedWith(order)
            assertEquals(expected.take(limit).map { it.channelId }, hits.map { it.channel.channelId })
            hits.forEach { hit ->
                val expectedProgram = if (hit.matchKind == LiveSearchMatchKind.EPG_LIVE) program(hit.channel.channelId)
                else state.epgByChannelId[hit.channel.channelId]?.single()
                assertEquals(expectedProgram, hit.program)
            }
        }
    }

    @Test
    fun titleLookupIsBuiltOnceAndOnlyForRestrictedProfiles() = runDeterministicStoreTest { store, _, _, _ ->
        var scans = 0
        val rows = listOf(testChannel("kid", title = "Cartoons"), testChannel("late", title = "Late Show", bucket = "Late"))
        val raw = CatalogIndex(object : AbstractList<ChannelEntity>() {
            override val size get() = rows.size
            override fun get(index: Int) = rows[index]
            override fun iterator(): Iterator<ChannelEntity> = rows.iterator().also { scans++ }
        })
        val built = scans
        val profile = store.uiState.value.activeProfile.id
        fun shared(id: String, title: String) = Recording(
            id = id, title = id, channelId = "nas_$id", channelTitle = title, sourceId = Recording.NAS_SHARED_SOURCE_ID,
            groupKey = "Shared", feedKey = "", startMs = 1L, endMs = 2L,
        )
        val recordings = listOf(shared("r1", "Cartoons"), shared("r2", "Late Show"), shared("r3", "Unknown"))
        val items = recordings.map {
            PlaybackProgressEntity(
                itemKey = "$profile:${it.id}", itemId = it.id, itemType = "recording", title = it.title,
                positionMs = 1L, durationMs = 10L, updatedAtEpochMs = 1L, profileId = profile,
            )
        }
        fun kept(rules: ParentRules) = store.parentalSession
            .filterContinueWatchingForParent(items, rules, recordings, raw = raw).map { it.itemId }

        assertEquals(listOf("r1", "r2", "r3"), kept(ParentRules()))
        assertEquals(built, scans)
        val restricted = ParentRules(enabled = true, groups = setOf("Late"))
        assertEquals(listOf("r1"), kept(restricted))
        assertEquals(listOf("r1"), kept(restricted))
        assertEquals(built + 1, scans)
    }
}
