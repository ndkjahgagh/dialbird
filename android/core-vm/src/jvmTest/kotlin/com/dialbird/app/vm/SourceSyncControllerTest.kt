package com.dialbird.app.vm

import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.MainUiState
import com.dialbird.app.closeDatabaseAfterWork
import com.dialbird.app.newDaemonSingleThreadDispatcher
import com.dialbird.app.shutdownForTest
import com.dialbird.app.cast.CastConnectionState
import com.dialbird.app.cast.CastSessionUiState
import com.dialbird.app.data.config.BackgroundSyncScope
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StartupCacheStats
import com.dialbird.app.data.config.StartupCatalogCache
import com.dialbird.app.data.config.StartupCatalogSnapshot
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.ExtraEpgSourceEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.DispatcharrChangeCheckResult
import com.dialbird.app.data.ingest.DispatcharrRefreshAction
import com.dialbird.app.data.ingest.DispatcharrRefreshPolicy
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.sports.UserMarketPrefs
import com.dialbird.app.vm.core.DispatcharrChangeChecker
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.SourceSyncPlatform
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.VmPluralKey
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.core.SyncPreferenceKeys
import com.dialbird.app.vm.core.SyncPrefs
import com.dialbird.app.vm.core.UiStateAccess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.Executors

@OptIn(ExperimentalCoroutinesApi::class)
class SourceSyncControllerTest {
    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private class FakeUi(initial: MainUiState = MainUiState()) : UiStateAccess {
        val flow = MutableStateFlow(initial)
        override val value: MainUiState get() = flow.value
        override fun update(transform: (MainUiState) -> MainUiState) = flow.update(transform)
    }

    private class FakeHost : SourceSyncHost {
        var foreground = true
        var gen = 0L
        var settingsOpened = 0
        var reloads = 0
        var rebuilds = 0
        val sportsRefreshes = mutableListOf<Boolean>()
        var dvrEvals = 0
        val vodCleared = mutableListOf<String>()
        override fun openSettings() { settingsOpened++ }
        override fun isHostForeground() = foreground
        override fun catalogGen() = gen
        override fun buildUserMarketPrefs() = UserMarketPrefs()
        override suspend fun reloadCatalogFromDb() { reloads++ }
        override fun rebuildEpgAndSportsIndex() { rebuilds++ }
        override fun refreshSportsData(force: Boolean) { sportsRefreshes += force }
        var onDvrEval: () -> Unit = {}
        override fun evaluateAutoDvrRules() { dvrEvals++; onDvrEval() }
        override fun clearVodSourceCache(sourceId: String) { vodCleared += sourceId }
    }

    private class FakePlayback : PlaybackHost {
        override var activeTarget: ActivePlaybackTarget? = null
        override fun isSinglePlayerOpen() = false
        override fun closeSinglePlayer() = fail("unexpected")
        override fun openChannelInSinglePlayer(channel: ChannelEntity, gameId: String?) = fail("unexpected")
        override fun slot0PositionMs(): Long? = null
        override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) = fail("unexpected")
    }

    private class FakePlatform : SourceSyncPlatform {
        var cacheClears = 0
        val saved = mutableListOf<StartupCatalogSnapshot>()
        var savedStats = StartupCacheStats(exists = true, channelCount = 1)
        val scheduled = mutableListOf<List<Any?>>()
        var internet = true
        var metered = false
        var internetChecks = 0
        var playbackActive = false
        var recordingsRunning = false
        override fun cancelReminderAlarm(reminderId: String) = fail("unexpected")
        override fun clearVodReplayCache() = fail("unexpected")
        override fun clearStartupCache() { cacheClears++ }
        override fun saveStartupCacheWithStats(snapshot: StartupCatalogSnapshot): Pair<Boolean, StartupCacheStats> {
            saved += snapshot
            return true to savedStats
        }
        override fun schedulePeriodicSync(intervalHours: Int, enabled: Boolean, allowMetered: Boolean?, forceUpdate: Boolean) {
            scheduled += listOf(intervalHours, enabled, allowMetered, forceUpdate)
        }
        override fun hasInternetCapability(): Boolean { internetChecks++; return internet }
        override fun isActiveNetworkMetered() = metered
        override fun isPlaybackActiveOrRecent() = playbackActive
        override fun hasRunningRecordings() = recordingsRunning
    }

    private class FakePrefs : SyncPrefs {
        val values = LinkedHashMap<String, Any>()
        val removed = mutableListOf<String>()
        override fun getString(key: String): String? = values[key] as? String
        override fun remove(key: String) { removed += key; values.remove(key) }
        override fun putString(key: String, value: String) { values[key] = value }
        override fun putBoolean(key: String, value: Boolean) { values[key] = value }
        override fun putInt(key: String, value: Int) { values[key] = value }
    }

    private object FakeStrings : Strings {
        override fun str(key: VmStringKey, vararg args: Any) = if (args.isEmpty()) "${key.name}" else "${key.name}:${args.joinToString(",")}"
        override fun quantity(key: VmPluralKey, count: Int, vararg args: Any) = "${key.name}#$count"
    }

    private class Env(
        val c: SourceSyncController,
        val ui: FakeUi,
        val host: FakeHost,
        val platform: FakePlatform,
        val prefs: FakePrefs,
        val secrets: InMemorySecretStore,
        val toasts: ToastController,
        val parent: CoroutineScope,
        val repoFactoryCalls: () -> Int,
    )

    /**
     * Stands in for SyncRepository.checkDispatcharrSourcesForChanges: each tick it asks the real
     * [DispatcharrRefreshPolicy] what to do with source "d" (fingerprint [stored] vs [fresh]) under the
     * controller's live busy predicate, and reports the outcome the way the repository does.
     */
    private class FakeChecker : DispatcharrChangeChecker {
        var stored = "fp-old"
        var fresh = "fp-new"
        var lastSyncEpochSec = NOW_SEC
        var failNext: Exception? = null
        val busyPerCheck = mutableListOf<Boolean>()
        var lastBusy: (() -> Boolean)? = null
        override suspend fun check(
            globalDefaultUserAgent: String,
            marketPrefs: UserMarketPrefs,
            isBusy: () -> Boolean,
        ): DispatcharrChangeCheckResult {
            lastBusy = isBusy
            failNext?.let { failNext = null; throw it }
            val busy = isBusy()
            busyPerCheck += busy
            val action = DispatcharrRefreshPolicy.decide(stored, fresh, true, lastSyncEpochSec, NOW_SEC, busy)
            if (action == DispatcharrRefreshAction.FULL_SOURCE_SYNC) stored = fresh
            if (action == DispatcharrRefreshAction.EPG_ONLY) lastSyncEpochSec = NOW_SEC
            return DispatcharrChangeCheckResult(
                checkedSources = 1,
                refreshedSourceIds = if (action == DispatcharrRefreshAction.FULL_SOURCE_SYNC) listOf("d") else emptyList(),
                epgRefreshedSourceIds = if (action == DispatcharrRefreshAction.EPG_ONLY) listOf("d") else emptyList(),
                deferredSourceIds = if (action == DispatcharrRefreshAction.DEFER) listOf("d") else emptyList(),
                errors = emptyList(),
            )
        }
    }

    private fun TestScope.env(
        initial: MainUiState = MainUiState(),
        checker: DispatcharrChangeChecker? = null,
        database: DialbirdDatabase? = null,
        provider: com.dialbird.app.data.config.SourceSecretProvider? = null,
    ): Env {
        val parent = CoroutineScope(SupervisorJob(backgroundScope.coroutineContext[kotlinx.coroutines.Job]) + dispatcher)
        val ui = FakeUi(initial); val host = FakeHost(); val platform = FakePlatform(); val prefs = FakePrefs()
        val secrets = InMemorySecretStore()
        val toasts = ToastController(parent, mainImmediate = dispatcher)
        var repoCalls = 0
        val c = SourceSyncController(
            parent = parent,
            ui = ui,
            host = host,
            playback = FakePlayback(),
            platform = platform,
            prefs = prefs,
            secretStore = provider ?: secrets,
            dbProvider = { database ?: error("Room must not be touched by these paths") },
            syncRepositoryFactory = {
                repoCalls++
                if (provider != null && database != null) SyncRepository(database, provider)
                else throw IllegalStateException("no SyncRepository in JVM tests")
            },
            configMutex = Mutex(),
            toasts = toasts,
            strings = FakeStrings,
            ioDispatcher = dispatcher,
            mainImmediate = dispatcher,
            nowMs = { 1_700_000_000_000L },
            dispatcharrChangeCheckerOverride = checker,
        )
        return Env(c, ui, host, platform, prefs, secrets, toasts, parent) { repoCalls }
    }

    private fun source(
        id: String,
        enabled: Boolean = true,
        type: SourceType = SourceType.M3U_PLAYLIST,
        error: String = "",
    ) = PlaylistSourceEntity(
        id = id,
        name = "Source $id",
        sourceType = type.name,
        classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
        enabled = enabled,
        lastSyncError = error,
    )

    private fun channel(id: String, sourceId: String) =
        ChannelEntity(channelId = id, sourceId = sourceId, title = "Title $id", tvgIdLower = id, streamRef = "https://x/$id.ts")

    private val restricted = ParentRules(enabled = true, unlocked = false)

    @Test
    fun idleStatusTextCoversNoSourcesErrorsAndCounts() = runTest(dispatcher) {
        val e = env()
        assertEquals("${VmStringKey.COMMON_NO_IPTV_SOURCES_CONFIGURED}", e.c.computeIdleSyncStatusText(listOf(source("a", enabled = false)), 5))
        assertEquals(
            "Source b: boom",
            e.c.computeIdleSyncStatusText(listOf(source("a"), source("b", error = "boom")), 5),
        )
        assertEquals(
            "Source b: boom (+1)",
            e.c.computeIdleSyncStatusText(
                listOf(source("a"), source("b", error = "boom"), source("c", error = "HTTP 503")),
                5,
            ),
        )
        assertEquals(
            "${VmStringKey.COMMON_SOURCE_STATUS_PAIR}:${VmPluralKey.SOURCES}#2,${VmPluralKey.CHANNELS}#7",
            e.c.computeIdleSyncStatusText(listOf(source("a"), source("b"), source("c", enabled = false)), 7),
        )
    }

    @Test
    fun beginAndEndSyncAreRefCounted() = runTest(dispatcher) {
        val e = env(MainUiState(sources = listOf(source("a"))))
        e.c.beginSync("first")
        e.c.beginSync("second")
        assertTrue(e.ui.value.isSyncing)
        assertEquals("second", e.c.syncStatusText.value)
        e.c.endSync("ignored while another sync runs")
        assertTrue(e.ui.value.isSyncing)
        assertEquals("second", e.c.syncStatusText.value)
        e.c.endSync()
        assertFalse(e.ui.value.isSyncing)
        assertEquals("${VmStringKey.COMMON_SOURCE_STATUS_PAIR}:${VmPluralKey.SOURCES}#1,${VmPluralKey.CHANNELS}#0", e.c.syncStatusText.value)
        // Never goes negative.
        e.c.endSync("custom")
        assertFalse(e.ui.value.isSyncing)
        assertEquals("custom", e.c.syncStatusText.value)
        e.c.publishSyncStatusText("published")
        assertEquals("published", e.c.syncStatusText.value)
    }

    @Test
    fun fullSyncFailureEndsWithInterruptedStatusAndToast() = runTest(dispatcher) {
        val e = env()
        e.c.syncAllSources()
        assertTrue(e.c.isSyncRunning)
        // A second full sync while the first is running is ignored.
        e.c.syncAllSources()
        runCurrent()
        assertEquals(1, e.repoFactoryCalls())
        assertFalse(e.c.isSyncRunning)
        assertFalse(e.ui.value.isSyncing)
        assertEquals("${VmStringKey.ERR_SYNC_INTERRUPTED}", e.c.syncStatusText.value)
        assertEquals("${VmStringKey.ERR_SYNC_COULD_NOT_FINISH}", e.toasts.state.value?.message)
        assertTrue(e.host.sportsRefreshes.isEmpty())
        assertEquals(0, e.host.dvrEvals)
    }

    @Test
    fun queuedSingleSourceDrainsAfterFullSyncFailure() = runTest(dispatcher) {
        val e = env()
        e.c.syncAllSources()
        assertTrue(e.c.isSyncRunning)
        e.c.syncSingleSource("a")
        assertTrue("a" in e.c.queuedSyncSourceIds.value)
        runCurrent()
        assertEquals(2, e.repoFactoryCalls())
        assertTrue(e.c.queuedSyncSourceIds.value.isEmpty())
        assertFalse(e.c.isSyncRunning)
        assertFalse(e.ui.value.isSyncing)
    }

    @Test
    fun singleAndEpgOnlySyncFailuresDoNotReloadTheCatalog() = runTest(dispatcher) {
        val e = env()
        e.c.syncSingleSource("a")
        runCurrent()
        assertEquals("${VmStringKey.ERR_SYNC_INTERRUPTED}", e.c.syncStatusText.value)
        assertEquals(0, e.host.reloads)
        e.c.syncEpgOnlyNow()
        runCurrent()
        assertEquals(2, e.repoFactoryCalls())
        assertEquals("${VmStringKey.ERR_SYNC_INTERRUPTED}", e.c.syncStatusText.value)
        assertEquals("${VmStringKey.ERR_SYNC_COULD_NOT_FINISH}", e.toasts.state.value?.message)
        assertEquals(0, e.host.rebuilds)
    }

    @Test
    fun cancelSyncJobCancelsAQueuedSync() = runTest(dispatcher) {
        val e = env()
        e.c.syncAllSources()
        e.c.cancelSyncJob()
        advanceUntilIdle()
        assertEquals(0, e.repoFactoryCalls())
        assertFalse(e.c.isSyncRunning)
        assertFalse(e.ui.value.isSyncing)
    }

    @Test
    fun catchupOffsetsAreClampedPersistedAndRemoved() = runTest(dispatcher) {
        val e = env()
        e.c.setSourceCatchupOffsetMinutes("  ", 30)
        assertTrue(e.prefs.values.isEmpty())
        e.c.setSourceCatchupOffsetMinutes(" a ", 5000)
        assertEquals(mapOf("a" to 720), e.ui.value.sourceCatchupOffsets)
        assertEquals("""{"a":720}""", e.prefs.values["source_catchup_offsets_json"])
        e.c.setSourceCatchupOffsetMinutes("b", -30)
        assertEquals(mapOf("a" to 720, "b" to -30), e.ui.value.sourceCatchupOffsets)
        e.c.setSourceCatchupOffsetMinutes("a", 0)
        e.c.setSourceCatchupOffsetMinutes("b", 0)
        assertTrue(e.ui.value.sourceCatchupOffsets.isEmpty())
        assertEquals(listOf("source_catchup_offsets_json"), e.prefs.removed)
    }

    @Test
    fun backgroundSyncPrefsPersistPublishAndReschedule() = runTest(dispatcher) {
        val e = env()
        e.c.setBgSyncEnabled(false)
        assertEquals(false, e.prefs.values[SyncPreferenceKeys.PREF_BG_SYNC_ENABLED])
        assertFalse(e.ui.value.bgSyncEnabled)
        runCurrent()
        assertEquals("${VmStringKey.SETTINGS_BG_SYNC_DISABLED_TOAST}", e.toasts.state.value?.message)
        assertEquals(listOf(listOf<Any?>(e.ui.value.epgRefreshIntervalHours, false, false, true)), e.platform.scheduled)

        e.c.setBgSyncScope(BackgroundSyncScope.FULL_CATALOG_AND_EPG)
        assertEquals(BackgroundSyncScope.FULL_CATALOG_AND_EPG.name, e.prefs.values[SyncPreferenceKeys.PREF_BG_SYNC_SCOPE])
        assertEquals(BackgroundSyncScope.FULL_CATALOG_AND_EPG, e.ui.value.bgSyncScope)

        e.c.setSyncOnLaunch(false)
        assertEquals(false, e.prefs.values["sync_on_launch"])
        assertFalse(e.ui.value.syncOnLaunch)

        e.c.setSyncOnMetered(true)
        assertEquals(true, e.prefs.values["sync_on_metered"])
        runCurrent()
        assertEquals(true, e.platform.scheduled.last()[2])

        e.c.setEpgRefreshIntervalHours(10_000)
        val clamped = e.ui.value.epgRefreshIntervalHours
        assertEquals(clamped, e.prefs.values["epg_refresh_hours"])
        runCurrent()
        assertEquals("${VmStringKey.ERR_BG_REFRESH_SET}:$clamped", e.toasts.state.value?.message)
        assertEquals(clamped, e.platform.scheduled.last()[0])
        assertEquals(3, e.platform.scheduled.size)
    }

    @Test
    fun startupCacheToggleAndClear() = runTest(dispatcher) {
        val e = env(MainUiState(startupCacheStats = StartupCacheStats(exists = true)))
        e.c.setStartupCatalogCacheEnabled(false)
        assertEquals(false, e.prefs.values[StartupCatalogCache.PREF_ENABLED])
        assertFalse(e.ui.value.startupCatalogCacheEnabled)
        runCurrent()
        assertEquals(1, e.platform.cacheClears)
        assertEquals(StartupCacheStats(), e.ui.value.startupCacheStats)
        assertNull(e.toasts.state.value)

        e.c.clearStartupCatalogCache()
        runCurrent()
        assertEquals(2, e.platform.cacheClears)
        assertEquals("${VmStringKey.SETTINGS_STARTUP_CACHE_CLEARED}", e.toasts.state.value?.message)
    }

    @Test
    fun startupCacheSaveIsDebouncedAndClearsWhenParentalIsEnabled() = runTest(dispatcher) {
        val e = env(MainUiState(parent = restricted, sources = listOf(source("a"))))
        e.c.scheduleStartupCatalogCacheSave()
        advanceTimeBy(1_000L)
        e.c.scheduleStartupCatalogCacheSave()
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(0, e.platform.cacheClears)
        advanceTimeBy(600L)
        runCurrent()
        assertEquals(1, e.platform.cacheClears)
        assertTrue(e.platform.saved.isEmpty())
    }

    @Test
    fun startupCacheSaveWaitsForTheFirstProjectionThenPublishesStats() = runTest(dispatcher) {
        val ch = channel("c1", "a")
        val e = env(MainUiState(sources = listOf(source("a")), visibleChannels = listOf(ch)))
        e.c.scheduleStartupCatalogCacheSave()
        advanceUntilIdle()
        assertTrue("catalog not loaded yet", e.platform.saved.isEmpty())

        e.ui.update { it.copy(hasLoadedCatalog = true) }
        e.c.scheduleStartupCatalogCacheSave()
        advanceUntilIdle()
        assertTrue("projection gen is still 0", e.platform.saved.isEmpty())

        e.host.gen = 1L
        e.c.scheduleStartupCatalogCacheSave()
        advanceUntilIdle()
        assertEquals(1, e.platform.saved.size)
        assertEquals(e.platform.savedStats, e.ui.value.startupCacheStats)
        assertEquals(0, e.platform.cacheClears)
    }

    private fun TestScope.loadedCatalogEnv(): Env {
        val e = env(
            MainUiState(
                sources = listOf(source("a")),
                visibleChannels = listOf(channel("c1", "a")),
                hasLoadedCatalog = true,
            ),
        )
        e.host.gen = 1L
        return e
    }

    private fun Env.watch(channelId: String) {
        // The startup snapshot only retains recents represented by a visible channel.
        ui.update {
            it.copy(
                visibleChannels = it.visibleChannels + channel(channelId, "a"),
                recentChannelIds = listOf(channelId) + it.recentChannelIds,
            )
        }
        c.scheduleStartupCatalogCacheSaveForRecents()
    }

    @Test
    fun channelSurfingSavesTheStartupCacheOncePerInterval() = runTest(dispatcher) {
        val e = loadedCatalogEnv()
        repeat(10) { i ->
            e.watch("r$i")
            advanceTimeBy(5_000L)
        }
        assertTrue(e.platform.saved.isEmpty())
        advanceTimeBy(10_001L)
        runCurrent()
        assertEquals("r9", e.platform.saved.single().recentChannelIds.first())
        advanceUntilIdle()
        assertEquals(1, e.platform.saved.size)
    }

    @Test
    fun recentsNeverDelayACatalogueSaveAndAreIncludedInIt() = runTest(dispatcher) {
        val e = loadedCatalogEnv()
        e.watch("before")
        e.c.scheduleStartupCatalogCacheSave()
        advanceTimeBy(1_501L)
        runCurrent()
        assertEquals("before", e.platform.saved.single().recentChannelIds.first())
        advanceUntilIdle()
        assertEquals("the catalogue save already wrote these recents", 1, e.platform.saved.size)

        e.c.scheduleStartupCatalogCacheSave()
        advanceTimeBy(1_000L)
        e.watch("during")
        advanceTimeBy(501L)
        runCurrent()
        assertEquals(2, e.platform.saved.size)
    }

    @Test
    fun backgroundingWritesPendingRecentsUnderTheSameParentalChecks() = runTest(dispatcher) {
        val e = loadedCatalogEnv()
        e.c.flushRecentsCacheSave()
        advanceUntilIdle()
        assertTrue("nothing is pending", e.platform.saved.isEmpty())

        e.watch("c1")
        e.c.flushRecentsCacheSave()
        runCurrent()
        assertEquals(listOf("c1"), e.platform.saved.single().recentChannelIds)
        advanceUntilIdle()
        assertEquals(1, e.platform.saved.size)

        e.watch("c2")
        e.ui.update { it.copy(parent = restricted) }
        e.c.flushRecentsCacheSave()
        runCurrent()
        assertEquals(1, e.platform.saved.size)
        assertEquals(1, e.platform.cacheClears)

        e.ui.update { it.copy(parent = ParentRules()) }
        e.watch("c3")
        e.c.clearStartupCacheSilently()
        advanceUntilIdle()
        assertEquals("clearing the cache drops the pending save", 1, e.platform.saved.size)
    }

    @Test
    fun extraEpgWritesAreRedirectedWhileRestricted() = runTest(dispatcher) {
        val e = env(MainUiState(parent = restricted))
        assertEquals("${VmStringKey.PARENTAL_ACCESS_REQUIRED}", e.c.addExtraEpgSource("Guide", "https://epg.example/x.xml"))
        e.c.toggleExtraEpgSource("x")
        e.c.deleteExtraEpgSource("x")
        advanceUntilIdle()
        assertEquals(3, e.host.settingsOpened)
        assertNull(e.toasts.state.value)
    }

    @Test
    fun addExtraEpgSourceValidatesUrlAndCap() = runTest(dispatcher) {
        val e = env()
        assertEquals("${VmStringKey.ERR_EPG_URL_INVALID}", e.c.addExtraEpgSource("Guide", "  "))
        assertEquals("${VmStringKey.ERR_EPG_URL_INVALID}", e.c.addExtraEpgSource("Guide", "ftp://epg.example/x.xml"))
        val full = MainUiState(
            extraEpgSources = List(com.dialbird.app.data.config.ConfigBackupCodec.MAX_EXTRA_EPG_SOURCES) {
                com.dialbird.app.data.db.ExtraEpgSourceEntity(id = "x$it", name = "x$it", epgUrl = "")
            },
        )
        e.ui.flow.value = full
        assertEquals(
            "${VmStringKey.ERR_LIMIT_EXTRA_EPG_SOURCES}:${com.dialbird.app.data.config.ConfigBackupCodec.MAX_EXTRA_EPG_SOURCES}",
            e.c.addExtraEpgSource("Guide", "https://epg.example/x.xml"),
        )
        assertEquals(0, e.host.settingsOpened)
    }

    @Test
    fun extraEpgDisplayHostsUseOnlyTheOrigin() = runTest(dispatcher) {
        val e = env()
        e.secrets.setExtraEpgUrl("x1", "https://user:pw@epg.example:8443/path/guide.xml?token=secret")
        e.secrets.setExtraEpgUrl("x2", "not a url")
        assertEquals(mapOf("x1" to "https://epg.example"), e.c.buildExtraEpgDisplayHosts())
        assertEquals("", e.c.extractDisplayOrigin("garbage"))
    }

    @Test
    fun persistSourceDoesNotReplayAnOldProviderMirrorAfterAccountReplacement() = runTest(dispatcher) {
        val dir = Files.createTempDirectory("dialbird-source-edit-test").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(dir.resolve("dialbird.db"))
        try {
            val old = source("account", type = SourceType.XTREAM)
            db.playlistSourceDao().upsert(old)
            val fixture = env(database = db)
            val saved = SourceSecrets(
                xtreamBaseUrl = "https://primary.example.com",
                xtreamBackupBaseUrl = "https://backup.example.com/previous-path",
                xtreamFallbackBaseUrls = listOf("https://mirror.example.com/package,one;v2"),
                xtreamUsername = "fixture-old-user",
                xtreamPassword = "fixture-old-pass",
            )
            fixture.secrets.setSecrets(old.id, saved)
            fixture.c.persistSource(old.copy(name = "Renamed"), saved)
            assertEquals(saved.xtreamBackupBaseUrl, fixture.secrets.getSecrets(old.id).xtreamBackupBaseUrl)
            assertEquals(saved.xtreamFallbackBaseUrls, fixture.secrets.getSecrets(old.id).xtreamFallbackBaseUrls)

            fixture.c.persistSource(old, saved.copy(
                xtreamBaseUrl = "https://replacement.example.com",
                xtreamUsername = "fixture-new-user",
                xtreamPassword = "fixture-new-pass",
                xtreamFallbackBaseUrls = saved.xtreamFallbackBaseUrls + "https://new-mirror.example.com",
            ))
            val persisted = fixture.secrets.getSecrets(old.id)
            assertEquals("", persisted.xtreamBackupBaseUrl)
            assertEquals(listOf("https://new-mirror.example.com"), persisted.xtreamFallbackBaseUrls)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun persistSourceIsRefusedWhileRestricted() = runTest(dispatcher) {
        val e = env(MainUiState(parent = restricted))
        try {
            e.c.persistSource(source("a"), SourceSecrets())
            fail("expected the parental check to throw")
        } catch (expected: IllegalStateException) {
            assertEquals("${VmStringKey.PARENTAL_ACCESS_REQUIRED}", expected.message)
        }
        var saved: Boolean? = null
        e.c.saveSourceAndSync(source("a"), SourceSecrets()) { saved = it }
        runCurrent()
        assertEquals(false, saved)
        assertEquals("${VmStringKey.ERR_SOURCE_SAVE_FAILED}", e.toasts.state.value?.message)
        assertEquals(0, e.repoFactoryCalls())
    }

    @Test
    fun targetMatchesSourceChecksTheOwningSource() = runTest(dispatcher) {
        val e = env()
        val live = ActivePlaybackTarget.LiveChannel(channel("c1", "a"), emptyList(), 0, null, null)
        assertTrue(e.c.targetMatchesSource(live, "a"))
        assertFalse(e.c.targetMatchesSource(live, "b"))
        assertFalse(e.c.targetMatchesSource(null, "a"))
    }

    @Test
    fun probeHdHomeRunBaseRejectsInvalidBasesWithoutNetwork() = runTest(dispatcher) {
        val e = env()
        assertNull(e.c.probeHdHomeRunBase(""))
        assertNull(e.c.probeHdHomeRunBase("http://tuner host/../x"))
    }

    @Test
    fun syncOnLaunchGates() = runTest(dispatcher) {
        val off = env(MainUiState(syncOnLaunch = false))
        off.c.maybeSyncOnLaunch()
        advanceUntilIdle()
        assertEquals(0, off.platform.internetChecks)

        val playing = env(MainUiState(syncOnLaunch = true))
        playing.platform.playbackActive = true
        playing.c.maybeSyncOnLaunch()
        advanceUntilIdle()
        assertEquals(0, playing.platform.internetChecks)

        // No internet / metered: returns before Room is touched (dbProvider would throw).
        val offline = env(MainUiState(syncOnLaunch = true))
        offline.platform.internet = false
        offline.c.maybeSyncOnLaunch()
        advanceUntilIdle()
        assertEquals(1, offline.platform.internetChecks)

        val metered = env(MainUiState(syncOnLaunch = true, syncOnMetered = false))
        metered.platform.metered = true
        metered.c.maybeSyncOnLaunch()
        advanceUntilIdle()
        assertEquals(1, metered.platform.internetChecks)
        assertFalse(metered.ui.value.isSyncing)
    }

    /** D-04: desktop in-process periodic refresh honors the toggle/interval and defers (not skips) while busy. */
    @Test
    fun v343_periodicRefreshHonorsSettingsAndDefersWhileBusy() = runTest(dispatcher) {
        val dir = Files.createTempDirectory("dialbird-periodic-refresh-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(dir.resolve("dialbird.db"))
        try {
            val synced13hAgo = source("a").copy(lastSyncEpochSec = NOW_SEC - 13L * 3600L)
            db.playlistSourceDao().upsert(synced13hAgo)

            val disabled = env(MainUiState(bgSyncEnabled = false), database = db)
            assertEquals(PeriodicRefreshOutcome.DISABLED, disabled.c.runPeriodicRefresh(allowWhileBusy = false))

            val notDue = env(MainUiState(epgRefreshIntervalHours = 24), database = db)
            assertEquals(PeriodicRefreshOutcome.NOT_DUE, notDue.c.runPeriodicRefresh(allowWhileBusy = false))

            val playing = env(MainUiState(epgRefreshIntervalHours = 12), database = db)
            playing.platform.playbackActive = true
            assertEquals(PeriodicRefreshOutcome.DEFERRED_BUSY, playing.c.runPeriodicRefresh(allowWhileBusy = false))
            assertEquals(0, playing.repoFactoryCalls())

            val recording = env(MainUiState(epgRefreshIntervalHours = 12), database = db)
            recording.platform.recordingsRunning = true
            assertEquals(PeriodicRefreshOutcome.DEFERRED_BUSY, recording.c.runPeriodicRefresh(allowWhileBusy = false))

            // Once the caller's deferral budget is spent the refresh runs even though playback continues.
            assertEquals(PeriodicRefreshOutcome.STARTED, playing.c.runPeriodicRefresh(allowWhileBusy = true))
            advanceUntilIdle()
            assertEquals(1, playing.repoFactoryCalls())

            val offline = env(MainUiState(epgRefreshIntervalHours = 12), database = db)
            offline.platform.internet = false
            assertEquals(PeriodicRefreshOutcome.OFFLINE, offline.c.runPeriodicRefresh(allowWhileBusy = false))
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun dispatcharrWatcherOnlyRunsInForegroundAndChecksEnabledUnrestrictedSources() = runTest(dispatcher) {
        val e = env(MainUiState(sources = listOf(source("m3u"))))
        e.host.foreground = false
        e.c.startDispatcharrWatcherIfNeeded()
        advanceTimeBy(DispatcharrRefreshPolicy.FIRST_CHECK_DELAY_MS + 1)
        assertEquals(0, e.repoFactoryCalls())

        e.host.foreground = true
        e.c.startDispatcharrWatcherIfNeeded()
        advanceTimeBy(DispatcharrRefreshPolicy.FIRST_CHECK_DELAY_MS + 1)
        assertEquals("no Dispatcharr source", 0, e.repoFactoryCalls())

        e.ui.update { it.copy(sources = listOf(source("d", type = SourceType.DISPATCHARR)), parent = restricted) }
        advanceTimeBy(DispatcharrRefreshPolicy.FOREGROUND_CHECK_INTERVAL_MS)
        assertEquals("restricted", 0, e.repoFactoryCalls())

        e.ui.update { it.copy(parent = ParentRules()) }
        advanceTimeBy(DispatcharrRefreshPolicy.FOREGROUND_CHECK_INTERVAL_MS)
        // The check fails (no repository here): it is swallowed and nothing is reloaded.
        assertEquals(1, e.repoFactoryCalls())
        assertEquals(0, e.host.reloads)

        // Stopping the watcher ends the checks (the queued sync is cancelled before it runs).
        e.c.syncAllSources()
        assertTrue(e.c.isSyncRunning)
        e.c.cancelSyncJob()
        e.c.stopDispatcharrWatcher()
        advanceTimeBy(DispatcharrRefreshPolicy.FOREGROUND_CHECK_INTERVAL_MS * 3)
        assertEquals(1, e.repoFactoryCalls())
    }

    @Test
    fun cancellingTheParentStopsTheWatcher() = runTest(dispatcher) {
        val e = env(MainUiState(sources = listOf(source("d", type = SourceType.DISPATCHARR))))
        e.c.startDispatcharrWatcherIfNeeded()
        e.parent.cancel()
        advanceTimeBy(DispatcharrRefreshPolicy.FIRST_CHECK_DELAY_MS + DispatcharrRefreshPolicy.FOREGROUND_CHECK_INTERVAL_MS * 2)
        assertEquals(0, e.repoFactoryCalls())
    }

    // ---- Dispatcharr change watch: detection, deferral during playback, refresh scheduling ----

    private fun TestScope.dispatcharrEnv(checker: FakeChecker, rules: ParentRules = ParentRules()) =
        env(MainUiState(sources = listOf(source("d", type = SourceType.DISPATCHARR)), parent = rules), checker)

    @Test
    fun dispatcharrChangeIsDeferredWhilePlaybackIsActiveAndAppliedOnTheNextIdleTick() = runTest(dispatcher) {
        val checker = FakeChecker()
        val e = dispatcharrEnv(checker)
        e.platform.playbackActive = true
        e.c.startDispatcharrWatcherIfNeeded()
        advanceTimeBy(DispatcharrRefreshPolicy.FIRST_CHECK_DELAY_MS + 1)
        assertEquals(listOf(true), checker.busyPerCheck)
        assertEquals("a deferred change must not reload the catalogue mid-playback", 0, e.host.reloads)
        assertTrue(e.host.sportsRefreshes.isEmpty())
        assertEquals("fp-old", checker.stored)

        // Still playing on the next tick: deferred again.
        advanceTimeBy(DispatcharrRefreshPolicy.FOREGROUND_CHECK_INTERVAL_MS)
        assertEquals(listOf(true, true), checker.busyPerCheck)
        assertEquals(0, e.host.reloads)

        // Playback ends: the next tick applies the pending change exactly once.
        e.platform.playbackActive = false
        advanceTimeBy(DispatcharrRefreshPolicy.FOREGROUND_CHECK_INTERVAL_MS)
        assertEquals(listOf(true, true, false), checker.busyPerCheck)
        assertEquals(1, e.host.reloads)
        assertEquals(listOf(false), e.host.sportsRefreshes)
        assertEquals("fp-new", checker.stored)

        // Unchanged fingerprint and a fresh guide: later ticks do nothing.
        advanceTimeBy(DispatcharrRefreshPolicy.FOREGROUND_CHECK_INTERVAL_MS)
        assertEquals(4, checker.busyPerCheck.size)
        assertEquals(1, e.host.reloads)
        e.c.stopDispatcharrWatcher()
    }

    @Test
    fun dispatcharrBusyPredicateCoversPlaybackRecordingsAndCastConnection() = runTest(dispatcher) {
        val checker = FakeChecker()
        val e = dispatcharrEnv(checker)
        e.c.startDispatcharrWatcherIfNeeded()
        advanceTimeBy(DispatcharrRefreshPolicy.FIRST_CHECK_DELAY_MS + 1)
        val busy = checker.lastBusy!!
        assertFalse(busy())
        e.platform.playbackActive = true
        assertTrue("recent local playback", busy())
        e.platform.playbackActive = false
        e.platform.recordingsRunning = true
        assertTrue("a running recording", busy())
        e.platform.recordingsRunning = false
        e.ui.update { it.copy(cast = CastSessionUiState(isSupported = true, connectionState = CastConnectionState.CONNECTING)) }
        assertTrue("a Cast session that is still connecting", busy())
        e.ui.update { it.copy(cast = CastSessionUiState(isSupported = true, connectionState = CastConnectionState.CONNECTED)) }
        assertTrue("an active Cast session", busy())
        e.ui.update { it.copy(cast = CastSessionUiState(isSupported = true)) }
        assertFalse(busy())
        e.c.stopDispatcharrWatcher()
    }

    @Test
    fun dispatcharrStaleGuideIsDeferredWhileRecordingThenRefreshedEpgOnly() = runTest(dispatcher) {
        val checker = FakeChecker().apply {
            stored = "same"; fresh = "same"
            lastSyncEpochSec = NOW_SEC - DispatcharrRefreshPolicy.EPG_MAX_AGE_SEC
        }
        val e = dispatcharrEnv(checker)
        e.platform.recordingsRunning = true
        e.c.startDispatcharrWatcherIfNeeded()
        advanceTimeBy(DispatcharrRefreshPolicy.FIRST_CHECK_DELAY_MS + 1)
        assertEquals(0, e.host.reloads)
        e.platform.recordingsRunning = false
        advanceTimeBy(DispatcharrRefreshPolicy.FOREGROUND_CHECK_INTERVAL_MS)
        assertEquals("an EPG-only refresh also reloads the projected catalogue", 1, e.host.reloads)
        assertEquals(listOf(false), e.host.sportsRefreshes)
        assertEquals(NOW_SEC, checker.lastSyncEpochSec)
        assertEquals("same", checker.stored)
        e.c.stopDispatcharrWatcher()
    }

    @Test
    fun dispatcharrWatcherSurvivesAFailedCheckAndRefreshesOnTheNextTick() = runTest(dispatcher) {
        val checker = FakeChecker().apply { failNext = IllegalStateException("server offline") }
        val e = dispatcharrEnv(checker)
        e.c.startDispatcharrWatcherIfNeeded()
        advanceTimeBy(DispatcharrRefreshPolicy.FIRST_CHECK_DELAY_MS + 1)
        assertTrue(checker.busyPerCheck.isEmpty())
        assertEquals(0, e.host.reloads)
        advanceTimeBy(DispatcharrRefreshPolicy.FOREGROUND_CHECK_INTERVAL_MS)
        assertEquals(listOf(false), checker.busyPerCheck)
        assertEquals(1, e.host.reloads)
        assertNull("routine checks never toast", e.toasts.state.value)
        e.c.stopDispatcharrWatcher()
    }

    @Test
    fun dispatcharrWatcherPausesWhileParentalLockIsOnAndResumesAfterUnlock() = runTest(dispatcher) {
        val checker = FakeChecker()
        val e = dispatcharrEnv(checker, rules = restricted)
        e.c.startDispatcharrWatcherIfNeeded()
        advanceTimeBy(DispatcharrRefreshPolicy.FIRST_CHECK_DELAY_MS + DispatcharrRefreshPolicy.FOREGROUND_CHECK_INTERVAL_MS + 1)
        assertTrue("no checks while locked", checker.busyPerCheck.isEmpty())

        // PIN unlock: the next tick checks and applies the change.
        e.ui.update { it.copy(parent = restricted.copy(unlocked = true)) }
        advanceTimeBy(DispatcharrRefreshPolicy.FOREGROUND_CHECK_INTERVAL_MS)
        assertEquals(1, checker.busyPerCheck.size)
        assertEquals(1, e.host.reloads)

        // Re-locking pauses the watcher again without stopping it.
        e.ui.update { it.copy(parent = restricted) }
        checker.fresh = "fp-newer"
        advanceTimeBy(DispatcharrRefreshPolicy.FOREGROUND_CHECK_INTERVAL_MS)
        assertEquals(1, checker.busyPerCheck.size)
        assertEquals(1, e.host.reloads)

        // Turning parental controls off resumes it.
        e.ui.update { it.copy(parent = ParentRules()) }
        advanceTimeBy(DispatcharrRefreshPolicy.FOREGROUND_CHECK_INTERVAL_MS)
        assertEquals(2, checker.busyPerCheck.size)
        assertEquals(2, e.host.reloads)
        e.c.stopDispatcharrWatcher()
    }

    @Test
    fun dispatcharrWatcherStartIsIdempotentWhileRunning() = runTest(dispatcher) {
        val checker = FakeChecker()
        val e = dispatcharrEnv(checker)
        e.c.startDispatcharrWatcherIfNeeded()
        e.c.startDispatcharrWatcherIfNeeded()
        advanceTimeBy(DispatcharrRefreshPolicy.FIRST_CHECK_DELAY_MS + 1)
        assertEquals("a second start must not add a second polling loop", 1, checker.busyPerCheck.size)
        e.c.stopDispatcharrWatcher()
        e.c.startDispatcharrWatcherIfNeeded()
        advanceTimeBy(DispatcharrRefreshPolicy.FIRST_CHECK_DELAY_MS - 1)
        assertEquals("a restart waits for the first-check delay again", 1, checker.busyPerCheck.size)
        advanceTimeBy(2)
        assertEquals(2, checker.busyPerCheck.size)
        e.c.stopDispatcharrWatcher()
    }

    // ---- Sync-on-launch staleness decision ----

    private fun synced(id: String, lastSyncSec: Long) = source(id).copy(lastSyncEpochSec = lastSyncSec)
    private fun extra(id: String, lastSyncSec: Long) = ExtraEpgSourceEntity(id = id, name = id, epgUrl = "", lastSyncEpochSec = lastSyncSec)

    @Test
    fun guideOnlyMixedLaunchKeepsExistingCatalogOutOfFirstSync() {
        val plan = LaunchSyncPolicy.planDueSources(
            listOf(synced("new", 0L), synced("old", NOW_SEC - 12 * 3600L), synced("fresh", NOW_SEC)),
            listOf(extra("external", 0)), NOW_SEC, 12, BackgroundSyncScope.EPG_ONLY,
        )
        assertEquals(LaunchSyncAction.FULL_SYNC, plan.action)
        assertEquals(setOf("new"), plan.duePlaylistIds)
        assertEquals(setOf("old"), plan.guideOnlyPlaylistIds)
        assertEquals(setOf("external"), plan.dueExtraEpgIds)
    }

    @Test
    fun rejectedSourceRestartsTheRefreshItInterrupted() = runTest(dispatcher) {
        val dir = Files.createTempDirectory("dialbird-rejected-source").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(dir.resolve("dialbird.db"))
        try {
            repeat(com.dialbird.app.data.config.ConfigBackupCodec.MAX_PLAYLIST_SOURCES) {
                db.playlistSourceDao().upsert(source("existing-$it"))
            }
            val e = env(database = db)
            e.c.syncSingleSource("existing-0")
            try {
                e.c.persistSource(source("overflow"), SourceSecrets())
                fail("source limit should reject the new source")
            } catch (expected: IllegalStateException) {
                assertTrue(expected.message.orEmpty().contains(VmStringKey.ERR_BACKUP_TOO_MANY_SOURCES.name))
            }
            runCurrent()
            assertEquals(1, e.repoFactoryCalls())
            assertNull(db.playlistSourceDao().getById("overflow"))
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun theLiveTvSwitchDoesNotReadCredentialsOnTheCallersThread() = runTest(dispatcher) {
        var reads = 0
        val provider = object : com.dialbird.app.data.config.SourceSecretProvider by InMemorySecretStore() {
            override fun getSecrets(sourceId: String): SourceSecrets = SourceSecrets().also { reads++ }
        }
        val e = env(provider = provider)
        e.c.setJellyfinLiveTvEnabled(true)
        assertEquals(0, reads)
        runCurrent()
        assertTrue(reads > 0)
    }

    @Test
    fun unreadableExtraGuideRetainsCachedMetadataAndReportsFailure() = runTest(dispatcher) {
        val dir = Files.createTempDirectory("dialbird-extra-guide").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(dir.resolve("dialbird.db"))
        try {
            val provider = object : com.dialbird.app.data.config.SourceSecretProvider by InMemorySecretStore() {
                override fun getExtraEpgUrl(id: String): String = error("private storage failure")
            }
            val e = env(database = db, provider = provider)
            val prev = extra("opaque", 123).copy(etag = "original", programCount = 42)
            db.extraEpgSourceDao().upsert(prev)
            val warning = e.c.syncExtraEpgSourcesLocked(listOf(prev)).orEmpty()
            assertTrue(warning.startsWith("opaque: "))
            assertFalse(warning.contains("private storage failure"))
            val row = requireNotNull(db.extraEpgSourceDao().getById(prev.id))
            assertEquals(prev.lastSyncEpochSec, row.lastSyncEpochSec)
            assertEquals(prev.programCount, row.programCount)
            assertEquals(prev.etag, row.etag)
            assertFalse(row.lastError.isNullOrBlank())
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    private class ExtraGuideEnv(
        val c: SourceSyncController,
        val host: FakeHost,
        val ui: FakeUi,
        val requests: java.util.concurrent.CopyOnWriteArrayList<String>,
        val db: DialbirdDatabase,
        val secrets: InMemorySecretStore,
    ) {
        fun count(path: String) = requests.count { it == path }

        suspend fun await(what: String, condition: () -> Boolean) {
            val met = kotlinx.coroutines.withTimeoutOrNull(15_000) {
                while (!condition()) kotlinx.coroutines.delay(10)
                true
            }
            assertTrue("Timed out waiting for $what; requests were $requests", met == true)
        }
    }

    /** "s1" is an enabled playlist, "s2" a disabled one, and "x" an extra guide that has never been synced. */
    private fun withExtraGuide(
        blockFirstGuide: Boolean,
        concurrentMainThreads: Int = 1,
        block: suspend (ExtraGuideEnv) -> Unit,
    ) = runBlocking {
        val dir = Files.createTempDirectory("dialbird-extra-guide-resume-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(dir.resolve("dialbird.db"))
        val (mainExec, mainDisp) = if (concurrentMainThreads <= 1) {
            newDaemonSingleThreadDispatcher("src-sync-extraguide-main")
        } else {
            val idx = java.util.concurrent.atomic.AtomicInteger(0)
            val exec = Executors.newFixedThreadPool(concurrentMainThreads) { r ->
                Thread(r, "src-sync-extraguide-main-${idx.incrementAndGet()}").apply { isDaemon = true }
            }
            exec to exec.asCoroutineDispatcher()
        }
        val parent = CoroutineScope(SupervisorJob() + mainDisp)
        var okClient: okhttp3.OkHttpClient? = null
        var controller: SourceSyncController? = null
        try {
            db.playlistSourceDao().upsert(source("s1"))
            db.playlistSourceDao().upsert(source("s2", enabled = false))
            db.channelDao().insertBatch(listOf(channel("tv1", "s1")))
            db.extraEpgSourceDao().upsert(extra("x", 0L).copy(epgUrl = "https://guide.example.com/guide.xml"))
            val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
            val stamp = java.time.format.DateTimeFormatter.ofPattern("yyyyMMddHHmmss Z").withZone(java.time.ZoneOffset.UTC)
            val now = java.time.Instant.now()
            val rawClient = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
                val path = chain.request().url.encodedPath
                requests += path
                if (blockFirstGuide && path == "/guide.xml" && requests.count { it == path } == 1) {
                    while (!chain.call().isCanceled()) Thread.sleep(5)
                    throw java.io.IOException("Canceled")
                }
                val body = if (path == "/guide.xml") {
                    """<tv><programme start="${stamp.format(now.minusSeconds(300))}" stop="${stamp.format(now.plusSeconds(3600))}" channel="tv1"><title>News</title></programme></tv>"""
                } else {
                    "#EXTM3U\n#EXTINF:-1 tvg-id=\"tv1\" group-title=\"News\",Title tv1\nhttps://list.example.com/tv1.ts\n"
                }
                okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200).message("OK").body(body.toResponseBody()).build()
            }.build().also { okClient = it }
            val http = com.dialbird.app.data.ingest.IptvHttpClient(rawClient)
            val secrets = InMemorySecretStore().apply {
                setSecrets("s1", SourceSecrets(playlistUrl = "https://list.example.com/list.m3u"))
            }
            val ui = FakeUi(MainUiState(sources = db.playlistSourceDao().getAll()))
            val host = FakeHost()
            val c = SourceSyncController(
                parent = parent,
                ui = ui,
                host = host,
                playback = FakePlayback(),
                platform = FakePlatform(),
                prefs = FakePrefs(),
                secretStore = secrets,
                dbProvider = { db },
                syncRepositoryFactory = { SyncRepository(db = db, secretProvider = secrets, httpClient = http) },
                configMutex = Mutex(),
                toasts = ToastController(parent, mainImmediate = mainDisp),
                strings = FakeStrings,
                ioDispatcher = Dispatchers.IO,
                mainImmediate = mainDisp,
            )
            controller = c
            block(ExtraGuideEnv(c, host, ui, requests, db, secrets))
        } finally {
            try {
                com.dialbird.app.closeDatabaseAfterWork(
                    scope = parent,
                    db = db,
                    onBeforeJoin = { withContext(mainDisp) { controller?.onCleared() } },
                )
            } finally {
                okClient?.shutdownForTest()
                mainDisp.close()
                mainExec.shutdownNow()
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun togglingASourceRestartsTheExtraGuideSyncItInterrupted() = withExtraGuide(blockFirstGuide = true) { e ->
        e.c.syncExtraEpgSourcesNow()
        e.await("the first guide download") { e.count("/guide.xml") == 1 }
        e.c.toggleSourceEnabled(source("s2", enabled = false), true)
        e.await("the restarted guide download") { e.count("/guide.xml") == 2 }
        e.await("the restarted sync to finish") { !e.c.isSyncRunning }
        assertEquals("only the extra guide was interrupted", 0, e.count("/list.m3u"))
    }

    @Test
    fun changingASourceFilterSyncsThatSourceAndTheInterruptedExtraGuide() = withExtraGuide(blockFirstGuide = true) { e ->
        e.c.syncExtraEpgSourcesNow()
        e.await("the first guide download") { e.count("/guide.xml") == 1 }
        e.c.saveSourceWithFilterAndSync(source("s1"), SourceSecrets(playlistUrl = "https://list.example.com/list.m3u"), "News") {}
        e.await("the restarted guide download") { e.count("/guide.xml") == 2 }
        e.await("the restarted sync to finish") { !e.c.isSyncRunning }
        assertEquals(1, e.count("/list.m3u"))
        assertEquals("News", e.c.sourceFilterExpression("s1"))
    }

    @Test
    fun choosingGroupsImportsAMuchShorterLineupAtOnce() = withExtraGuide(blockFirstGuide = false) { e ->
        e.db.playlistSourceDao().upsert(source("s1").copy(lastSyncReadCount = 50))
        e.c.updateSourceIncludedGroups("s1", listOf("News"))
        e.await("the playlist download") { e.count("/list.m3u") > 0 }
        e.await("the sync to finish") { !e.c.isSyncRunning }
        assertEquals(1, e.db.playlistSourceDao().getById("s1")?.lastSyncReadCount)
    }

    @Test
    fun savingASourceFilterKeepsOtherFiltersAndDropsStaleValidators() = runTest(dispatcher) {
        val dir = Files.createTempDirectory("dialbird-source-filter-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(dir.resolve("dialbird.db"))
        try {
            val e = env(database = db)
            val key = SyncRepository.PREF_SOURCE_FILTER_DSL_JSON
            e.prefs.putString(key, """{"other":"Kids"}""")
            val login = SourceSecrets(playlistUrl = "https://list.example.com/list.m3u")
            db.playlistSourceDao().upsert(source("s1").copy(playlistEtag = "tag", epgEtag = "guide", lastSyncReadCount = 50))
            e.secrets.setSecrets("s1", login)
            suspend fun row() = requireNotNull(db.playlistSourceDao().getById("s1"))
            suspend fun save(filter: String, type: SourceType = SourceType.M3U_PLAYLIST, secrets: SourceSecrets = login): Boolean {
                val done = kotlinx.coroutines.CompletableDeferred<Boolean>()
                e.c.saveSourceWithFilterAndSync(source("s1", enabled = false, type = type), secrets, filter) { done.complete(it) }
                return done.await()
            }

            assertTrue(save(""))
            assertEquals("an unchanged filter keeps the cached playlist", "tag", row().playlistEtag)
            assertEquals(50, row().lastSyncReadCount)
            // Stream addresses can hold placeholders that only the guide address expands.
            assertTrue(save("", secrets = login.copy(epgUrl = "https://list.example.com/guide.xml?password=new")))
            assertEquals("a new guide address needs a fresh playlist", "", row().playlistEtag)
            db.playlistSourceDao().upsert(source("s1").copy(playlistEtag = "tag", epgEtag = "guide"))
            assertTrue(save(" News, -Shopping "))
            assertEquals("News, -Shopping", e.c.sourceFilterExpression("s1"))
            assertEquals("Kids", e.c.sourceFilterExpression("other"))
            assertEquals("", row().playlistEtag)
            assertEquals("", row().epgEtag)
            assertEquals("a new filter may import far fewer channels", -1, row().lastSyncReadCount)

            assertFalse("text without a rule is refused", save("-"))
            assertEquals("News, -Shopping", e.c.sourceFilterExpression("s1"))
            e.c.persistSource(source("s1", enabled = false), login)
            assertEquals("a save that has no filter field keeps it", "News, -Shopping", e.c.sourceFilterExpression("s1"))

            assertTrue(save("News", SourceType.DISPATCHARR))
            assertEquals("", e.c.sourceFilterExpression("s1"))
            assertEquals("Kids", e.c.sourceFilterExpression("other"))
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun changingTheRelayRereadsOnlyUnchangedLanPlaylists() = withExtraGuide(blockFirstGuide = false) { e ->
        e.secrets.setSecrets("s2", SourceSecrets(playlistUrl = "http://192.168.1.6/disabled.m3u"))
        e.db.playlistSourceDao().upsert(source("s1").copy(playlistEtag = "one", playlistLastModified = "day"))
        e.db.playlistSourceDao().upsert(source("s2", enabled = false).copy(playlistEtag = "two"))
        e.db.playlistSourceDao().upsert(source("xt", enabled = false, type = SourceType.XTREAM).copy(playlistEtag = "three"))
        e.c.resyncPlaylistsForRelayChange()
        val met = kotlinx.coroutines.withTimeoutOrNull(15_000) {
            while (e.db.playlistSourceDao().getById("s2")?.playlistEtag != "") kotlinx.coroutines.delay(10)
            true
        }
        assertEquals(true, met)
        assertEquals("three", e.db.playlistSourceDao().getById("xt")?.playlistEtag)
        e.await("the relay change to settle") { !e.c.isSyncRunning }
        assertEquals("one", e.db.playlistSourceDao().getById("s1")?.playlistEtag)
        assertEquals("day", e.db.playlistSourceDao().getById("s1")?.playlistLastModified)
        assertEquals("a disabled LAN playlist is invalidated without a request", 0, e.count("/disabled.m3u"))
        assertEquals("a playlist outside the local network cannot use the relay", 0, e.count("/list.m3u"))

        e.c.saveSourceWithFilterAndSync(source("s1"), SourceSecrets(playlistUrl = "http://192.168.1.5/list.m3u"), "") {}
        e.await("the local playlist download") { e.count("/list.m3u") == 1 }
        e.await("the first sync to finish") { !e.c.isSyncRunning }
        e.c.resyncPlaylistsForRelayChange()
        e.await("the local playlist to be read again") { e.count("/list.m3u") == 2 }
    }

    @Test
    fun aFinishedExtraGuideDownloadIsNotRepeatedWhenItsFollowUpWorkIsCancelled() = withExtraGuide(
        blockFirstGuide = false,
        // onDvrEval blocks its mainImmediate worker on a CountDownLatch to hold syncJob active while toggleSourceEnabled runs.
        concurrentMainThreads = 2,
    ) { e ->
        val release = java.util.concurrent.CountDownLatch(1)
        e.host.onDvrEval = { release.await(15, java.util.concurrent.TimeUnit.SECONDS) }
        try {
            e.c.syncExtraEpgSourcesNow()
            e.await("the follow-up work") { e.host.dvrEvals == 1 }
            assertTrue(e.c.isSyncRunning)
            e.c.toggleSourceEnabled(source("s2", enabled = false), true)
            e.await("the toggle") { e.host.sportsRefreshes.isNotEmpty() }
        } finally {
            release.countDown()
        }
        kotlinx.coroutines.delay(300)
        e.await("all syncs to finish") { !e.c.isSyncRunning }
        assertEquals(1, e.count("/guide.xml"))
    }

    @Test
    fun launchSyncPolicyFreshSourcesNeedNothing() {
        val fresh = NOW_SEC - 3600L
        assertEquals(
            LaunchSyncAction.NONE,
            LaunchSyncPolicy.decide(listOf(synced("a", fresh)), listOf(extra("x", fresh)), NOW_SEC, 12, BackgroundSyncScope.FULL_CATALOG_AND_EPG),
        )
        assertEquals(LaunchSyncAction.NONE, LaunchSyncPolicy.decide(emptyList(), emptyList(), NOW_SEC, 12, BackgroundSyncScope.FULL_CATALOG_AND_EPG))
    }

    @Test
    fun launchSyncPolicyNeverSyncedPlaylistForcesFullSyncEvenInEpgOnlyScope() {
        assertEquals(
            LaunchSyncAction.FULL_SYNC,
            LaunchSyncPolicy.decide(listOf(synced("a", 0L)), emptyList(), NOW_SEC, 12, BackgroundSyncScope.EPG_ONLY),
        )
    }

    @Test
    fun launchSyncPolicyStalePlaylistFollowsTheBackgroundScope() {
        val playlists = listOf(synced("a", NOW_SEC - 12 * 3600L))
        assertEquals(LaunchSyncAction.FULL_SYNC, LaunchSyncPolicy.decide(playlists, emptyList(), NOW_SEC, 12, BackgroundSyncScope.FULL_CATALOG_AND_EPG))
        assertEquals(LaunchSyncAction.EPG_ONLY, LaunchSyncPolicy.decide(playlists, emptyList(), NOW_SEC, 12, BackgroundSyncScope.EPG_ONLY))
    }

    @Test
    fun launchSyncPolicyStaleExtraEpgAloneOnlyRefreshesTheGuide() {
        assertEquals(
            LaunchSyncAction.EPG_ONLY,
            LaunchSyncPolicy.decide(listOf(synced("a", NOW_SEC - 60L)), listOf(extra("x", 0L)), NOW_SEC, 12, BackgroundSyncScope.FULL_CATALOG_AND_EPG),
        )
    }

    @Test
    fun launchSyncPolicyUsesTheClampedIntervalAndTreatsAClockRollbackAsStale() {
        // 3 h is not an option and clamps to 2 h or 4 h: 5 h old is stale either way, 1 h old is fresh.
        assertEquals(
            LaunchSyncAction.EPG_ONLY,
            LaunchSyncPolicy.decide(listOf(synced("a", NOW_SEC - 5 * 3600L)), emptyList(), NOW_SEC, 3, BackgroundSyncScope.EPG_ONLY),
        )
        assertEquals(
            LaunchSyncAction.NONE,
            LaunchSyncPolicy.decide(listOf(synced("a", NOW_SEC - 3600L)), emptyList(), NOW_SEC, 3, BackgroundSyncScope.EPG_ONLY),
        )
        // Out-of-range intervals clamp to at most 24 h.
        assertEquals(
            LaunchSyncAction.NONE,
            LaunchSyncPolicy.decide(listOf(synced("a", NOW_SEC - 20 * 3600L)), emptyList(), NOW_SEC, 1_000, BackgroundSyncScope.EPG_ONLY),
        )
        // A sync stamp in the future (the clock went backwards) counts as stale.
        assertEquals(
            LaunchSyncAction.EPG_ONLY,
            LaunchSyncPolicy.decide(listOf(synced("a", NOW_SEC + 600L)), emptyList(), NOW_SEC, 12, BackgroundSyncScope.EPG_ONLY),
        )
    }

    @Test
    fun sourceMutatorsAreRefusedWhileRestricted() = runTest(dispatcher) {
        val e = env(MainUiState(parent = restricted, sources = listOf(source("a"))))
        e.c.updateSourceIncludedGroups("a", listOf("Sports"))
        e.c.deleteSource("a")
        e.c.toggleSourceEnabled(source("a"), false)
        e.c.setSourceCatchupOffsetMinutes("a", 60)
        e.c.setBgSyncEnabled(false)
        e.c.setBgSyncScope(BackgroundSyncScope.EPG_ONLY)
        e.c.setSyncOnLaunch(false)
        e.c.setSyncOnMetered(true)
        e.c.setEpgRefreshIntervalHours(6)
        e.c.setStartupCatalogCacheEnabled(false)
        e.c.clearStartupCatalogCache()
        advanceUntilIdle()

        assertEquals(11, e.host.settingsOpened)
        assertEquals(0, e.repoFactoryCalls())
        assertTrue(e.prefs.values.isEmpty())
        assertEquals(0, e.platform.cacheClears)
        assertNull(e.toasts.state.value)
    }

    @Test
    fun syncSingleSourcePrefixesReturnedErrorWithSourceName() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-src-sync-prefix-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(dir.resolve("dialbird.db"))
        val (exec, localDispatcher) = com.dialbird.app.newDaemonSingleThreadDispatcher("src-sync-prefix-test")
        val parent = CoroutineScope(SupervisorJob() + localDispatcher)
        var controller: SourceSyncController? = null
        try {
            val failingSource = PlaylistSourceEntity(
                id = "src_dream",
                name = "Dream4k",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                enabled = true,
            )
            db.playlistSourceDao().upsert(failingSource)
            val ui = FakeUi(MainUiState(sources = listOf(failingSource)))
            val secrets = InMemorySecretStore()
            val toasts = ToastController(parent, mainImmediate = localDispatcher)
            val c = SourceSyncController(
                parent = parent,
                ui = ui,
                host = FakeHost(),
                playback = FakePlayback(),
                platform = FakePlatform(),
                prefs = FakePrefs(),
                secretStore = secrets,
                dbProvider = { db },
                syncRepositoryFactory = { SyncRepository(db = db, secretProvider = secrets) },
                configMutex = Mutex(),
                toasts = toasts,
                strings = FakeStrings,
                ioDispatcher = Dispatchers.IO,
                mainImmediate = localDispatcher,
                nowMs = { 1_700_000_000_000L },
            )
            controller = c
            c.syncSingleSource("src_dream")
            val statusText = withTimeout(10_000) {
                c.syncStatusText.first { it.startsWith("Dream4k: ") }
            }
            withTimeout(10_000) { ui.flow.first { !it.isSyncing } }
            assertTrue("Expected Dream4k prefix in status: $statusText", statusText.startsWith("Dream4k: "))
            val toastMsg = withTimeout(5_000) {
                toasts.state.first { it?.message?.contains("Dream4k: ") == true }?.message.orEmpty()
            }
            assertTrue("Expected Dream4k prefix in toast: $toastMsg", toastMsg.contains("Dream4k: "))
        } finally {
            try {
                com.dialbird.app.closeDatabaseAfterWork(
                    scope = parent,
                    db = db,
                    onBeforeJoin = { withContext(localDispatcher) { controller?.onCleared() } },
                )
            } finally {
                localDispatcher.close()
                exec.shutdownNow()
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun m25_persistSourceClearsVodCacheAndResetsSelectedSourceUiState() = runTest(dispatcher) {
        val dir = Files.createTempDirectory("dialbird-m25-test").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(dir.resolve("dialbird.db"))
        try {
            val e = env(
                initial = MainUiState(
                    iptvVod = com.dialbird.app.IptvVodUiState(
                        selectedSourceId = "src_xt",
                        categories = listOf(com.dialbird.app.vod.VodCategory(id = "c1", name = "Old Cat", kind = com.dialbird.app.vod.VodKind.MOVIE)),
                    ),
                ),
                database = db,
            )
            e.c.persistSource(
                rawSource = source("src_xt", type = SourceType.XTREAM),
                secrets = SourceSecrets(xtreamBaseUrl = "https://new-server.example.com", xtreamUsername = "u", xtreamPassword = "p"),
            )
            assertTrue(e.host.vodCleared.contains("src_xt"))
            assertEquals(null, e.ui.value.iptvVod.selectedSourceId)
            assertTrue(e.ui.value.iptvVod.categories.isEmpty())
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun a5_metadataOnlyEditTriggersNoDownloadAndPriorityRerunsDedupe() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-a5-meta-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(dir.resolve("dialbird.db"))
        val (mainExec, mainDisp) = com.dialbird.app.newDaemonSingleThreadDispatcher("src-sync-a5-meta-main")
        val parent = CoroutineScope(SupervisorJob() + mainDisp)
        var okClient: okhttp3.OkHttpClient? = null
        var controller: SourceSyncController? = null
        try {
            val s1 = source("s1").copy(priority = 10, playlistEtag = "et-1", epgEtag = "eg-1", lineupDigest = "dig-1", epgOffsetMinutes = 0)
            val s2 = source("s2").copy(priority = 20, playlistEtag = "et-2", epgEtag = "eg-2", lineupDigest = "dig-2")
            db.playlistSourceDao().upsert(s1)
            db.playlistSourceDao().upsert(s2)
            db.channelDao().insertBatch(
                listOf(
                    channel("c1", "s1").copy(title = "Shared News", tvgIdLower = "shared.news", canonicalKey = "sharednews", visibility = "visible"),
                    channel("c2", "s2").copy(title = "Shared News", tvgIdLower = "shared.news", canonicalKey = "sharednews", visibility = "standby"),
                ),
            )
            val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
            val rawClient = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
                requests += chain.request().url.encodedPath
                error("metadata-only edit must not hit network")
            }.build().also { okClient = it }
            val http = com.dialbird.app.data.ingest.IptvHttpClient(rawClient)
            val secrets = InMemorySecretStore().apply {
                setSecrets("s1", SourceSecrets(playlistUrl = "https://list.example.com/s1.m3u"))
                setSecrets("s2", SourceSecrets(playlistUrl = "https://list.example.com/s2.m3u"))
            }
            val host = FakeHost()
            val c = SourceSyncController(
                parent = parent,
                ui = FakeUi(MainUiState(sources = db.playlistSourceDao().getAll())),
                host = host,
                playback = FakePlayback(),
                platform = FakePlatform(),
                prefs = FakePrefs(),
                secretStore = secrets,
                dbProvider = { db },
                syncRepositoryFactory = { SyncRepository(db = db, secretProvider = secrets, httpClient = http) },
                configMutex = Mutex(),
                toasts = ToastController(parent, mainImmediate = mainDisp),
                strings = FakeStrings,
                ioDispatcher = Dispatchers.IO,
                mainImmediate = mainDisp,
            )
            controller = c
            val done = kotlinx.coroutines.CompletableDeferred<Boolean>()
            c.saveSourceWithFilterAndSync(
                s1.copy(name = "Primary Renamed", priority = 30, epgOffsetMinutes = 60),
                SourceSecrets(playlistUrl = "https://list.example.com/s1.m3u"),
                filterExpression = null,
            ) { done.complete(it) }
            assertTrue(withTimeout(10_000) { done.await() })
            val updated = requireNotNull(db.playlistSourceDao().getById("s1"))
            assertEquals("Primary Renamed", updated.name)
            assertEquals(30, updated.priority)
            assertEquals(60, updated.epgOffsetMinutes)
            assertEquals("et-1", updated.playlistEtag)
            assertEquals("eg-1", updated.epgEtag)
            assertEquals("dig-1", updated.lineupDigest)
            assertTrue("Expected zero network requests, got $requests", requests.isEmpty())
            assertTrue("Expected catalog reload", host.reloads >= 1)
            assertTrue("Expected EPG rebuild for offset change", host.rebuilds >= 1)
            val c1 = requireNotNull(db.channelDao().getById("c1"))
            val c2 = requireNotNull(db.channelDao().getById("c2"))
            assertEquals("Lower-priority s1 should now be standby", "standby", c1.visibility)
            assertEquals("Higher-priority s2 should now win", "visible", c2.visibility)
        } finally {
            try {
                com.dialbird.app.closeDatabaseAfterWork(
                    scope = parent,
                    db = db,
                    onBeforeJoin = { withContext(mainDisp) { controller?.onCleared() } },
                )
            } finally {
                okClient?.shutdownForTest()
                mainDisp.close()
                mainExec.shutdownNow()
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun a5_addingNewSourceDuringActiveSyncQueuesWithoutCancelling() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-a5-queue-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(dir.resolve("dialbird.db"))
        val (mainExec, mainDisp) = com.dialbird.app.newDaemonSingleThreadDispatcher("src-sync-a5-queue-main")
        val parent = CoroutineScope(SupervisorJob() + mainDisp)
        val releaseS1 = java.util.concurrent.CountDownLatch(1)
        val s1Started = java.util.concurrent.CountDownLatch(1)
        val s1Cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        var okClient: okhttp3.OkHttpClient? = null
        var controller: SourceSyncController? = null
        try {
            db.playlistSourceDao().upsert(source("s1"))
            val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
            val rawClient = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
                val path = chain.request().url.encodedPath
                requests += path
                if (path == "/s1.m3u") {
                    s1Started.countDown()
                    while (!releaseS1.await(10, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                        if (chain.call().isCanceled()) {
                            s1Cancelled.set(true)
                            throw java.io.IOException("Canceled")
                        }
                    }
                }
                val body = "#EXTM3U\n#EXTINF:-1 tvg-id=\"ch\" group-title=\"News\",Channel\nhttps://list.example.com/ch.ts\n"
                okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200).message("OK").body(body.toResponseBody()).build()
            }.build().also { okClient = it }
            val http = com.dialbird.app.data.ingest.IptvHttpClient(rawClient)
            val secrets = InMemorySecretStore().apply {
                setSecrets("s1", SourceSecrets(playlistUrl = "https://list.example.com/s1.m3u"))
            }
            val c = SourceSyncController(
                parent = parent,
                ui = FakeUi(MainUiState(sources = db.playlistSourceDao().getAll())),
                host = FakeHost(),
                playback = FakePlayback(),
                platform = FakePlatform(),
                prefs = FakePrefs(),
                secretStore = secrets,
                dbProvider = { db },
                syncRepositoryFactory = { SyncRepository(db = db, secretProvider = secrets, httpClient = http) },
                configMutex = Mutex(),
                toasts = ToastController(parent, mainImmediate = mainDisp),
                strings = FakeStrings,
                ioDispatcher = Dispatchers.IO,
                mainImmediate = mainDisp,
            )
            controller = c
            c.syncAllSources()
            assertTrue(s1Started.await(10, java.util.concurrent.TimeUnit.SECONDS))

            val saved = kotlinx.coroutines.CompletableDeferred<Boolean>()
            c.saveSourceWithFilterAndSync(
                source("s2"),
                SourceSecrets(playlistUrl = "https://list.example.com/s2.m3u"),
                filterExpression = null,
            ) { saved.complete(it) }
            assertTrue("New source save must not block on active sync", withTimeout(5_000) { saved.await() })
            withTimeout(5_000) { c.queuedSyncSourceIds.first { "s2" in it } }
            assertFalse("Adding s2 must not cancel s1", s1Cancelled.get())

            releaseS1.countDown()
            withTimeout(15_000) {
                while (requests.count { it == "/s2.m3u" } == 0 || c.isSyncRunning) {
                    kotlinx.coroutines.delay(15)
                }
            }
            assertFalse(s1Cancelled.get())
            assertEquals(1, requests.count { it == "/s1.m3u" })
            assertEquals(1, requests.count { it == "/s2.m3u" })
            assertTrue(c.queuedSyncSourceIds.value.isEmpty())
        } finally {
            releaseS1.countDown()
            try {
                com.dialbird.app.closeDatabaseAfterWork(
                    scope = parent,
                    db = db,
                    onBeforeJoin = { withContext(mainDisp) { controller?.onCleared() } },
                )
            } finally {
                okClient?.shutdownForTest()
                mainDisp.close()
                mainExec.shutdownNow()
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun a5_resumeAfterEditSkipsAlreadyFinishedPlaylists() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-a5-resume-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(dir.resolve("dialbird.db"))
        val (mainExec, mainDisp) = com.dialbird.app.newDaemonSingleThreadDispatcher("src-sync-a5-resume-main")
        val parent = CoroutineScope(SupervisorJob() + mainDisp)
        val s2Blocked = java.util.concurrent.CountDownLatch(1)
        var okClient: okhttp3.OkHttpClient? = null
        var controller: SourceSyncController? = null
        try {
            db.playlistSourceDao().upsert(source("s1").copy(priority = 1))
            db.playlistSourceDao().upsert(source("s2").copy(priority = 2))
            val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
            val rawClient = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
                val path = chain.request().url.encodedPath
                requests += path
                if (path == "/s2.m3u" && requests.count { it == "/s2.m3u" } == 1) {
                    s2Blocked.countDown()
                    while (!chain.call().isCanceled()) Thread.sleep(5)
                    throw java.io.IOException("Canceled")
                }
                val body = "#EXTM3U\n#EXTINF:-1 tvg-id=\"ch\" group-title=\"News\",Channel\nhttps://list.example.com/ch.ts\n"
                okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200).message("OK").body(body.toResponseBody()).build()
            }.build().also { okClient = it }
            val http = com.dialbird.app.data.ingest.IptvHttpClient(rawClient)
            val secrets = InMemorySecretStore().apply {
                setSecrets("s1", SourceSecrets(playlistUrl = "https://list.example.com/s1.m3u"))
                setSecrets("s2", SourceSecrets(playlistUrl = "https://list.example.com/s2.m3u"))
            }
            val c = SourceSyncController(
                parent = parent,
                ui = FakeUi(MainUiState(sources = db.playlistSourceDao().getAll())),
                host = FakeHost(),
                playback = FakePlayback(),
                platform = FakePlatform(),
                prefs = FakePrefs(),
                secretStore = secrets,
                dbProvider = { db },
                syncRepositoryFactory = { SyncRepository(db = db, secretProvider = secrets, httpClient = http) },
                configMutex = Mutex(),
                toasts = ToastController(parent, mainImmediate = mainDisp),
                strings = FakeStrings,
                ioDispatcher = Dispatchers.IO,
                mainImmediate = mainDisp,
            )
            controller = c
            c.syncAllSources()
            assertTrue(s2Blocked.await(10, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(1, requests.count { it == "/s1.m3u" })

            val saved = kotlinx.coroutines.CompletableDeferred<Boolean>()
            c.saveSourceWithFilterAndSync(
                source("s2").copy(priority = 2),
                SourceSecrets(playlistUrl = "https://list.example.com/s2-new.m3u"),
                filterExpression = null,
            ) { saved.complete(it) }
            assertTrue(withTimeout(10_000) { saved.await() })
            withTimeout(15_000) {
                while (requests.count { it == "/s2-new.m3u" } == 0 || c.isSyncRunning) {
                    kotlinx.coroutines.delay(15)
                }
            }
            assertEquals("Finished s1 playlist must not be re-downloaded on resume", 1, requests.count { it == "/s1.m3u" })
            assertEquals(1, requests.count { it == "/s2-new.m3u" })
        } finally {
            try {
                com.dialbird.app.closeDatabaseAfterWork(
                    scope = parent,
                    db = db,
                    onBeforeJoin = { withContext(mainDisp) { controller?.onCleared() } },
                )
            } finally {
                okClient?.shutdownForTest()
                mainDisp.close()
                mainExec.shutdownNow()
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun p11_03_syncEpgForEditorUsesSharedSyncJobAndSurvivesCallerCancel() = runBlocking {
        val gate = java.util.concurrent.CountDownLatch(1)
        val started = java.util.concurrent.CountDownLatch(1)
        val finished = java.util.concurrent.CountDownLatch(1)
        val customDir = Files.createTempDirectory("dialbird-p1103-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(customDir.resolve("dialbird.db"))
        val (mainExec, mainDisp) = com.dialbird.app.newDaemonSingleThreadDispatcher("src-sync-p1103-main")
        val parent = CoroutineScope(SupervisorJob() + mainDisp)
        val callerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        var okClient: okhttp3.OkHttpClient? = null
        var controller: SourceSyncController? = null
        try {
            db.playlistSourceDao().upsert(source("s1"))
            db.channelDao().insertBatch(listOf(channel("tv1", "s1")))
            db.extraEpgSourceDao().upsert(extra("x", 0L).copy(epgUrl = "https://guide.example.com/guide.xml"))
            val stamp = java.time.format.DateTimeFormatter.ofPattern("yyyyMMddHHmmss Z").withZone(java.time.ZoneOffset.UTC)
            val now = java.time.Instant.now()
            val rawClient = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
                started.countDown()
                while (!gate.await(10, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    if (chain.call().isCanceled()) {
                        cancelled.set(true)
                        throw java.io.IOException("Canceled")
                    }
                }
                val body = """<tv><programme start="${stamp.format(now.minusSeconds(300))}" stop="${stamp.format(now.plusSeconds(3600))}" channel="tv1"><title>News</title></programme></tv>"""
                finished.countDown()
                okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200).message("OK").body(body.toResponseBody()).build()
            }.build().also { okClient = it }
            val http = com.dialbird.app.data.ingest.IptvHttpClient(rawClient)
            val secrets = InMemorySecretStore()
            val c = SourceSyncController(
                parent = parent,
                ui = FakeUi(MainUiState(sources = db.playlistSourceDao().getAll())),
                host = FakeHost(),
                playback = FakePlayback(),
                platform = FakePlatform(),
                prefs = FakePrefs(),
                secretStore = secrets,
                dbProvider = { db },
                syncRepositoryFactory = { SyncRepository(db = db, secretProvider = secrets, httpClient = http) },
                configMutex = Mutex(),
                toasts = ToastController(parent, mainImmediate = mainDisp),
                strings = FakeStrings,
                ioDispatcher = Dispatchers.IO,
                mainImmediate = mainDisp,
            )
            controller = c
            val callerJob = callerScope.launch {
                c.syncEpgForEditor()
            }
            assertTrue(started.await(10, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue("syncEpgForEditor must hold shared syncJob", c.isSyncRunning)
            val refused = runCatching { c.syncEpgForEditor() }.exceptionOrNull()
            assertTrue("Second concurrent syncEpgForEditor must be refused", refused is IllegalStateException)

            callerJob.cancelAndJoin()
            gate.countDown()
            assertTrue("Caller cancel must not abort shared syncJob download", finished.await(10, java.util.concurrent.TimeUnit.SECONDS))
            assertFalse(cancelled.get())
            withTimeout(10_000) { while (c.isSyncRunning) kotlinx.coroutines.delay(10) }
        } finally {
            gate.countDown()
            try {
                withContext(NonCancellable) { callerScope.coroutineContext[Job]?.cancelAndJoin() }
                com.dialbird.app.closeDatabaseAfterWork(
                    scope = parent,
                    db = db,
                    onBeforeJoin = { withContext(mainDisp) { controller?.onCleared() } },
                )
            } finally {
                okClient?.shutdownForTest()
                mainDisp.close()
                mainExec.shutdownNow()
                customDir.deleteRecursively()
            }
        }
    }

    private companion object {
        const val NOW_SEC = 1_700_000_000L
    }
}
