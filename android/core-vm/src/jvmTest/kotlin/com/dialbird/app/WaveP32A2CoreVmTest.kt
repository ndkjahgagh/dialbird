package com.dialbird.app

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.dialbird.app.data.config.BackgroundSyncScope
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.LanOnboardingEndpoint
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.WebSmbSubmission
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.ExtraEpgSourceEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.GuideHealthStore
import com.dialbird.app.data.ingest.SourceGuideHealthEntry
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinLibraryView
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
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.StreamCapacity
import com.dialbird.app.recording.forSource
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.GameFeedOption
import com.dialbird.app.sports.TeamCompetitor
import com.dialbird.app.vm.JellyfinHost
import com.dialbird.app.vm.LanOnboardingController
import com.dialbird.app.vm.LaunchSyncAction
import com.dialbird.app.vm.LaunchSyncPolicy
import com.dialbird.app.vm.ReminderController
import com.dialbird.app.vm.ReminderHost
import com.dialbird.app.vm.ToastController
import com.dialbird.app.vm.core.JellyfinPlatform
import com.dialbird.app.vm.core.JvmStorePlatformHost
import com.dialbird.app.vm.core.LanHost
import com.dialbird.app.vm.core.LanOnboardingCallbacks
import com.dialbird.app.vm.core.LanPlatform
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.ReminderAlarms
import com.dialbird.app.vm.core.ReminderStore
import com.dialbird.app.vm.core.StorePlatformHost
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.TvHomeHook
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VmPluralKey
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.core.JvmVodDownloadPlatformHost
import com.dialbird.app.vm.core.VodDownloadPlatformHost
import com.dialbird.app.vm.jellyfin.JellyfinControllerContext
import com.dialbird.app.vm.jellyfin.JellyfinLibraryDelegate
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.TimeZone
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

@OptIn(ExperimentalCoroutinesApi::class)
class WaveP32A2CoreVmTest {

    private fun newInMemoryDb(): DialbirdDatabase =
        Room.inMemoryDatabaseBuilder<DialbirdDatabase>()
            .setDriver(BundledSQLiteDriver())
            .build()

    private class FakeUi(initial: MainUiState = MainUiState()) : UiStateAccess {
        val flow = MutableStateFlow(initial)
        override val value: MainUiState get() = flow.value
        override fun update(transform: (MainUiState) -> MainUiState) = flow.update(transform)
    }

    private class StubEngine : PlaybackEngine {
        override val slots: StateFlow<Map<Int, PlayerSlotState>> = MutableStateFlow(emptyMap())
        override fun acquireSlot(slotId: Int): PlayerSlotHandle = object : PlayerSlotHandle {
            override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) = Unit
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

    private object FakeStrings : Strings {
        override fun str(key: VmStringKey, vararg args: Any): String =
            if (args.isEmpty()) key.name else "${key.name}:${args.joinToString(",")}"
        override fun quantity(key: VmPluralKey, count: Int, vararg args: Any): String =
            "${key.name}#$count"
    }

    private fun noOpTvHomeHook() = object : TvHomeHook {
        override val isSupported: Boolean = false
        override fun invalidateCache() = Unit
        override suspend fun syncHomeChannel(
            favoriteChannels: List<ChannelEntity>,
            liveGames: List<GameEventItem>,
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
    }

    private fun createStore(
        db: DialbirdDatabase,
        scope: CoroutineScope,
        mainImmediate: CoroutineDispatcher,
        prefs: InMemoryPreferencesStore = InMemoryPreferencesStore(),
        secrets: InMemorySecretStore = InMemorySecretStore(),
        storePlatform: StorePlatformHost = JvmStorePlatformHost(),
        vodDownloadPlatform: VodDownloadPlatformHost? = null,
    ): DialbirdStore = DialbirdStore(
        parentScope = scope,
        prefs = prefs,
        parental = ParentalControls(prefs),
        secretStore = secrets,
        smbSecretStore = secrets,
        jellyfinSecretStore = secrets,
        plexSecretStore = secrets,
        dbProvider = { db },
        playbackEngine = StubEngine(),
        storePlatform = storePlatform,
        tvHomeHook = noOpTvHomeHook(),
        vodDownloadPlatform = vodDownloadPlatform,
        ioDispatcher = Dispatchers.IO,
        defaultDispatcher = Dispatchers.Default,
        mainImmediate = mainImmediate,
        autoStartStartupLoads = false,
    )

    private fun source(
        id: String,
        name: String = id,
        type: SourceType = SourceType.M3U_PLAYLIST,
        enabled: Boolean = true,
        maxConnections: Int = 1,
        lastSyncEpochSec: Long = 0L,
        lastSyncError: String = "",
    ) = PlaylistSourceEntity(
        id = id,
        name = name,
        sourceType = type.name,
        classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
        maxConnections = maxConnections,
        enabled = enabled,
        lastSyncEpochSec = lastSyncEpochSec,
        lastSyncError = lastSyncError,
    )

    // -------------------------------------------------------------------------
    // M184 + P45: LaunchSyncPolicy per-source due planning & failure backoff
    // -------------------------------------------------------------------------

    @Test
    fun m184_p45_launchSyncPolicy_selectsOnlyDueSourcesAndAppliesExponentialBackoff() {
        val now = 1_700_000_000L
        val freshSrc = source(id = "src-fresh", lastSyncEpochSec = now - 600L)
        val staleSrc = source(id = "src-stale", lastSyncEpochSec = now - 7 * 3600L)
        val failingRecentSrc = source(id = "src-fail-recent", lastSyncEpochSec = 0L, lastSyncError = "HTTP 503")
        val failingReadySrc = source(id = "src-fail-ready", lastSyncEpochSec = 0L, lastSyncError = "HTTP 503")
        val health = mapOf(
            // Streak 2 => backoff is 60 min (3600s); attempted 10 min ago => NOT due yet
            "src-fail-recent" to SourceGuideHealthEntry(
                sourceId = "src-fail-recent",
                lastAttemptEpochSec = now - 600L,
                lastPlaylistError = "HTTP 503",
                consecutiveFailures = 2,
            ),
            // Streak 1 => backoff is 30 min (1800s); attempted 35 min ago => DUE now
            "src-fail-ready" to SourceGuideHealthEntry(
                sourceId = "src-fail-ready",
                lastAttemptEpochSec = now - 2100L,
                lastPlaylistError = "HTTP 503",
                consecutiveFailures = 1,
            ),
        )
        val plan = LaunchSyncPolicy.planDueSources(
            enabled = listOf(freshSrc, staleSrc, failingRecentSrc, failingReadySrc),
            extraEnabled = listOf(
                ExtraEpgSourceEntity(
                    id = "extra-fresh",
                    name = "ExtraFresh",
                    epgUrl = "https://example.com/e1.xml",
                    enabled = true,
                    lastSyncEpochSec = now - 300L,
                ),
                ExtraEpgSourceEntity(
                    id = "extra-stale",
                    name = "ExtraStale",
                    epgUrl = "https://example.com/e2.xml",
                    enabled = true,
                    lastSyncEpochSec = now - 8 * 3600L,
                ),
            ),
            nowSec = now,
            intervalHours = 6,
            scope = BackgroundSyncScope.EPG_ONLY,
            healthBySourceId = health,
        )
        assertEquals(LaunchSyncAction.FULL_SYNC, plan.action)
        assertEquals(setOf("src-fail-ready"), plan.duePlaylistIds)
        assertEquals(setOf("src-stale"), plan.guideOnlyPlaylistIds)
        assertEquals(setOf("src-stale", "src-fail-ready"), plan.duePlaylistIds.orEmpty() + plan.guideOnlyPlaylistIds)
        assertEquals(setOf("extra-stale"), plan.dueExtraEpgIds)
        assertFalse("src-fresh" in plan.duePlaylistIds.orEmpty())
        assertFalse("src-fail-recent" in plan.duePlaylistIds.orEmpty())
    }

    @Test
    fun m184_guideHealthStore_tracksConsecutiveFailuresAndResetsOnSuccess() {
        val store = GuideHealthStore(storagePath = null)
        store.recordPlaylistFailure("s1", "Source 1", "HTTP 500", nowMs = 1_000_000L)
        store.recordPlaylistFailure("s1", "Source 1", "HTTP 500", nowMs = 2_000_000L)
        val afterFail = store.snapshot()["s1"]
        assertNotNull(afterFail)
        assertEquals(2, afterFail!!.consecutiveFailures)
        assertEquals(2000L, afterFail.lastAttemptEpochSec)

        store.recordPlaylistSync("s1", "Source 1", syncEpochSec = 3000L, nowMs = 3_000_000L)
        val afterSuccess = store.snapshot()["s1"]
        assertNotNull(afterSuccess)
        assertEquals(0, afterSuccess!!.consecutiveFailures)
        assertEquals(3000L, afterSuccess.lastPlaylistSyncEpochSec)
        assertEquals(3000L, afterSuccess.lastAttemptEpochSec)
    }

    private fun planOne(source: PlaylistSourceEntity, health: Map<String, SourceGuideHealthEntry>, nowSec: Long) =
        LaunchSyncPolicy.planDueSources(
            enabled = listOf(source),
            extraEnabled = emptyList(),
            nowSec = nowSec,
            intervalHours = 12,
            scope = BackgroundSyncScope.FULL_CATALOG_AND_EPG,
            healthBySourceId = health,
        ).action

    @Test
    fun guideFailureBackoffGrowsAlthoughEveryPlaylistSyncSucceeds() {
        val store = GuideHealthStore(storagePath = null)
        fun guideResult(atSec: Long, error: String) = store.recordGuideResult(
            sourceId = "s1",
            sourceName = "Source 1",
            attemptEpochSec = atSec,
            succeeded = error.isEmpty(),
            epgConfigured = true,
            programsParsedRaw = 0,
            programsUnmatchedChannel = 0,
            programsKept = if (error.isEmpty()) 10 else 0,
            emptyFeedReturned = false,
            errorMessage = error,
            nowMs = atSec * 1000L,
        )
        val first = 1_700_000_000L
        val last = first + 3 * 3600L
        for (atSec in listOf(first, first + 3600L, last)) {
            store.recordPlaylistSync("s1", "Source 1", syncEpochSec = atSec, nowMs = atSec * 1000L)
            guideResult(atSec, "HTTP 404")
        }
        val broken = source(id = "s1", lastSyncEpochSec = first - 3600L, lastSyncError = "HTTP 404")
        assertEquals(LaunchSyncAction.NONE, planOne(broken, store.snapshot(), last + 60 * 60L))
        assertEquals(LaunchSyncAction.FULL_SYNC, planOne(broken, store.snapshot(), last + 120 * 60L))

        store.recordPlaylistSync("s1", "Source 1", syncEpochSec = last, nowMs = last * 1000L)
        guideResult(last, "")
        val healthy = source(id = "s1", lastSyncEpochSec = last)
        assertEquals(LaunchSyncAction.NONE, planOne(healthy, store.snapshot(), last + 11 * 3600L))
        assertEquals(LaunchSyncAction.FULL_SYNC, planOne(healthy, store.snapshot(), last + 12 * 3600L))
    }

    @Test
    fun warningFromASuccessfulSyncKeepsTheNormalRefreshInterval() {
        val syncedAt = 1_700_000_000L
        val warned = source(id = "s1", lastSyncEpochSec = syncedAt, lastSyncError = "Replay refresh incomplete")
        val clean = SourceGuideHealthEntry(sourceId = "s1", lastAttemptEpochSec = syncedAt)
        assertEquals(LaunchSyncAction.NONE, planOne(warned, mapOf("s1" to clean), syncedAt + 45 * 60L))
        assertEquals(LaunchSyncAction.FULL_SYNC, planOne(warned, mapOf("s1" to clean), syncedAt + 12 * 3600L))

        val guideFailed = clean.copy(lastGuideError = "HTTP 404", consecutiveFailures = 1, consecutiveGuideFailures = 1)
        assertEquals(LaunchSyncAction.FULL_SYNC, planOne(warned, mapOf("s1" to guideFailed), syncedAt + 45 * 60L))
        // Without a health entry the stored text is the only failure signal.
        assertEquals(LaunchSyncAction.FULL_SYNC, planOne(warned, emptyMap(), syncedAt + 45 * 60L))
    }

    // -------------------------------------------------------------------------
    // M185: Dispatcharr change checker defers cleanly when busy
    // -------------------------------------------------------------------------

    @Test
    fun m185_checkDispatcharrSourcesForChanges_defersWhenBusyWithoutNetworkCalls() = runBlocking {
        val db = newInMemoryDb()
        try {
            db.playlistSourceDao().upsert(source(id = "disp-1", name = "Dispatcharr", type = SourceType.DISPATCHARR))
            val secrets = InMemorySecretStore()
            val prefs = InMemoryPreferencesStore()
            val repo = SyncRepository(db = db, secretProvider = secrets, extraEpgScopePrefs = prefs)
            val result = repo.checkDispatcharrSourcesForChanges(isBusy = { true })
            assertEquals(listOf("disp-1"), result.deferredSourceIds)
            assertEquals(0, result.checkedSources)
            assertTrue(result.refreshedSourceIds.isEmpty())
            assertTrue(result.errors.isEmpty())
        } finally {
            db.close()
        }
    }

    // -------------------------------------------------------------------------
    // M79: Sports Hub corroboration rejects stale scores & out-of-window games
    // -------------------------------------------------------------------------

    @Test
    fun m79_searchLiveNowMatches_ignoresStaleScoresAndOutOfWindowGames() = runBlocking {
        val db = newInMemoryDb()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("p32a2-m79-main")
        Dispatchers.setMain(mainDisp)
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var store: DialbirdStore? = null
        try {
            val now = System.currentTimeMillis() / 1000L
            val src = source(id = "s1", name = "SportsSrc")
            val channel = ChannelEntity(
                channelId = "ch-1",
                sourceId = src.id,
                streamRef = "https://example.com/espn.ts",
                tvgId = "espn.us",
                tvgIdLower = "espn.us",
                title = "Sports 9",
                rawGroup = "Sports",
            )
            val program = EpgProgramEntity(
                sourceId = src.id,
                tvgIdLower = "espn.us",
                startEpochSec = now - 1800L,
                endEpochSec = now + 3600L,
                title = "NFL Football",
            )
            db.playlistSourceDao().upsert(src)
            db.channelDao().insertBatch(listOf(channel))
            db.epgProgramDao().insertBatch(listOf(program))

            val created = createStore(db, scope, mainDisp)
            store = created
            created.catalogProjection.reloadCatalogFromDb(force = true)
            withTimeout(5_000L) {
                while (created.uiState.value.visibleChannels.isEmpty()) delay(15L)
            }

            fun makeGame(gameId: String, startTs: Long) = GameEventItem(
                gameId = gameId,
                league = "nfl",
                leagueLabel = "NFL",
                title = "Houston Texans vs Dallas Cowboys",
                shortTitle = "HOU vs DAL",
                startTs = startTs,
                isLive = true,
                isCompleted = false,
                homeTeam = TeamCompetitor(name = "Houston Texans", shortName = "Texans", abbreviation = "HOU"),
                awayTeam = TeamCompetitor(name = "Dallas Cowboys", shortName = "Cowboys", abbreviation = "DAL"),
                feeds = listOf(
                    GameFeedOption(
                        channelId = channel.channelId,
                        sourceId = src.id,
                        title = channel.title,
                        carriageConfidence = "verified_event",
                        rankTier = 1,
                    ),
                ),
            )

            // A stale search requests a refresh. Keep it from replacing the next case's fixture.
            created.sports.setSportsForeground(false)

            // Case 1: Stale scores (> 300s old) -> must NOT match "Texans"
            created.mutableUiState.update { cur ->
                cur.copy(
                    lastScoresRefreshEpochSec = (now - 600L).toDouble(),
                    games = listOf(makeGame("g1", now - 1800L)),
                )
            }
            val staleMatches = created.searchLiveNowMatches("Texans")
            assertTrue("Stale scores (>300s) should not corroborate live search match", staleMatches.isEmpty())

            // Case 2: Fresh scores, but game startTs is 12 hours old (outside NFL duration + 1h window)
            created.mutableUiState.update { cur ->
                cur.copy(
                    lastScoresRefreshEpochSec = (now - 30L).toDouble(),
                    games = listOf(makeGame("g2", now - 12 * 3600L)),
                )
            }
            val expiredGameMatches = created.searchLiveNowMatches("Texans")
            assertTrue("Out-of-window game should not corroborate live search match", expiredGameMatches.isEmpty())

            // Case 3: Fresh scores and in-window game -> matches!
            created.mutableUiState.update { cur ->
                cur.copy(
                    lastScoresRefreshEpochSec = (now - 30L).toDouble(),
                    games = listOf(makeGame("g3", now - 1800L)),
                )
            }
            val freshMatches = created.searchLiveNowMatches("Texans")
            assertEquals(1, freshMatches.size)
            assertEquals(channel.channelId, freshMatches[0].channel.channelId)
        } finally {
            try {
                closeDatabaseAfterWork(
                    scope = scope,
                    db = db,
                    store = store,
                    onBeforeJoin = { withContext(mainDisp) { store?.onCleared() } },
                )
            } finally {
                Dispatchers.resetMain()
                mainDisp.close()
                mainExec.shutdownNow()
            }
        }
    }

    // -------------------------------------------------------------------------
    // P50: Fresh foreground return skips redundant CatalogIndex rebuild
    // -------------------------------------------------------------------------

    @Test
    fun p50_rebuildEpgAndSportsIndex_skipsRedundantRebuildOnFreshForegroundReturn() = runBlocking {
        val db = newInMemoryDb()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("p32a2-p50-main")
        Dispatchers.setMain(mainDisp)
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var store: DialbirdStore? = null
        try {
            val now = System.currentTimeMillis() / 1000L
            val src = source(id = "s1", name = "Live")
            val ch = ChannelEntity(
                channelId = "ch-p50",
                sourceId = src.id,
                streamRef = "https://example.com/1.ts",
                tvgId = "ch1",
                tvgIdLower = "ch1",
                title = "Channel 1",
                rawGroup = "News",
            )
            val prog = EpgProgramEntity(
                sourceId = src.id,
                tvgIdLower = "ch1",
                startEpochSec = now - 600L,
                endEpochSec = now + 3600L,
                title = "News Now",
            )
            db.playlistSourceDao().upsert(src)
            db.channelDao().insertBatch(listOf(ch))
            db.epgProgramDao().insertBatch(listOf(prog))

            val created = createStore(db, scope, mainDisp)
            store = created
            created.hostLifecycle.isHostForeground = true
            created.catalogProjection.reloadCatalogFromDb(force = true)
            withTimeout(5_000L) {
                while (created.uiState.value.visibleChannels.isEmpty()) delay(15L)
            }
            created.epgGuide.rebuildEpgAndSportsIndex(fromForeground = false)
            withTimeout(5_000L) {
                while (created.uiState.value.epgByChannelId.isEmpty() || created.sports.catalogIndex == null) {
                    delay(20L)
                }
            }
            val firstCatalogIndex = created.sports.catalogIndex
            assertNotNull(firstCatalogIndex)

            // Fresh foreground return (<5 min, unchanged revisions) should keep the exact same CatalogIndex instance
            created.epgGuide.rebuildEpgAndSportsIndex(fromForeground = true)
            withContext(mainDisp) {}
            delay(100L)
            assertTrue(
                "Fresh foreground rebuild should reuse existing CatalogIndex without rebuilding",
                created.sports.catalogIndex === firstCatalogIndex,
            )
        } finally {
            try {
                closeDatabaseAfterWork(
                    scope = scope,
                    db = db,
                    store = store,
                    onBeforeJoin = { withContext(mainDisp) { store?.onCleared() } },
                )
            } finally {
                Dispatchers.resetMain()
                mainDisp.close()
                mainExec.shutdownNow()
            }
        }
    }

    // -------------------------------------------------------------------------
    // M133: DeepLinkCoordinator holds deep link during startup cache until DB loads
    // -------------------------------------------------------------------------

    @Test
    fun m133_deepLink_waitsForFullCatalogProjectionBeforeRejectingMissingChannel() = runBlocking {
        val db = newInMemoryDb()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("p32a2-m133-main")
        Dispatchers.setMain(mainDisp)
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var store: DialbirdStore? = null
        try {
            val created = createStore(db, scope, mainDisp)
            store = created
            created.hostLifecycle.isHostForeground = true
            val dummyCachedCh = ChannelEntity(
                channelId = "ch-cached",
                sourceId = "s1",
                streamRef = "https://example.com/cached.ts",
                title = "Cached",
            )
            created.mutableUiState.update { cur ->
                cur.copy(
                    sources = listOf(source(id = "s1")),
                    allEnabledChannels = listOf(dummyCachedCh),
                    isSyncing = false,
                    onboardingCompleted = true,
                    showOnboardingOverlay = false,
                )
            }
            // catalogProjectionGen is still 0 (only startup cache loaded, not full DB projection)
            assertEquals(0L, created.catalogProjection.catalogProjectionGen.get())
            withContext(mainDisp) {
                created.deepLinks.handleDeepLinkChannel("ch-missing")
            }
            assertNotNull(
                "Pending deep link must remain queued while catalogProjectionGen == 0",
                created.deepLinks.pendingDeepLink,
            )

            // Starting projection is not publication. The startup cache is still incomplete.
            created.catalogProjection.catalogProjectionGen.incrementAndGet()
            withContext(mainDisp) {
                created.deepLinks.maybeExecutePendingDeepLink()
            }
            assertNotNull(created.deepLinks.pendingDeepLink)
            created.mutableUiState.update { it.copy(catalogFromDatabase = true) }
            withContext(mainDisp) {
                created.deepLinks.maybeExecutePendingDeepLink()
            }
            assertNull(
                "Pending deep link should be cleared once full DB catalog has loaded without the channel",
                created.deepLinks.pendingDeepLink,
            )
        } finally {
            try {
                closeDatabaseAfterWork(
                    scope = scope,
                    db = db,
                    store = store,
                    onBeforeJoin = { withContext(mainDisp) { store?.onCleared() } },
                )
            } finally {
                Dispatchers.resetMain()
                mainDisp.close()
                mainExec.shutdownNow()
            }
        }
    }

    // -------------------------------------------------------------------------
    // M104: Missed reminder banner superseded by on-time reminder & auto-dismissed
    // -------------------------------------------------------------------------

    @Test
    fun m104_missedBannerAutoDismissesWithoutAckDoesNotRepopAndDoesNotBlockOnTimeReminder() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        var controller: ReminderController? = null
        try {
            val nowSec = 1_700_000_000L
            val ch = ChannelEntity(
                channelId = "ch-1",
                sourceId = "s1",
                streamRef = "https://example.com/s1.ts",
                title = "Sports 1",
                rawGroup = "Sports",
            )
            val missedReminder = ReminderEntity(
                reminderId = "rem-missed",
                title = "Old Game",
                subtitle = ch.title,
                channelId = ch.channelId,
                triggerEpochSec = nowSec - 600L, // missed
                fired = false,
            )
            val onTimeReminder = ReminderEntity(
                reminderId = "rem-ontime",
                title = "New Live Game",
                subtitle = ch.title,
                channelId = ch.channelId,
                triggerEpochSec = nowSec - 5L, // due now and on-time
                fired = false,
            )
            val ui = FakeUi(MainUiState(reminders = listOf(missedReminder)))
            val firedIds = CopyOnWriteArrayList<String>()
            val store = object : ReminderStore {
                override suspend fun pruneExpired(cutoffSec: Long) = Unit
                override suspend fun getById(reminderId: String): ReminderEntity? =
                    ui.value.reminders.firstOrNull { it.reminderId == reminderId }
                override suspend fun upsert(reminder: ReminderEntity) = Unit
                override suspend fun markFired(reminderId: String) { firedIds += reminderId }
                override suspend fun deleteById(reminderId: String) = Unit
                override suspend fun channelById(channelId: String): ChannelEntity? = if (channelId == ch.channelId) ch else null
                override suspend fun customGroupFor(channelId: String): String? = null
            }
            val host = object : ReminderHost {
                override fun isHostForeground(): Boolean = true
                override fun isSavedRecordingOpen(): Boolean = false
                override fun enabledChannel(channelId: String): ChannelEntity? = if (channelId == ch.channelId) ch else null
                override fun hasEnabledChannel(channelId: String): Boolean = channelId == ch.channelId
                override fun allowsChannelId(channelId: String): Boolean = true
                override fun tune(channel: ChannelEntity, gameId: String?) = Unit
            }
            val alarms = object : ReminderAlarms {
                override fun schedule(reminder: ReminderEntity): Boolean = true
                override fun cancel(reminderId: String) = Unit
                override fun postNotificationNow(reminder: ReminderEntity): Boolean = true
                override fun parentRules(): ParentRules = ParentRules()
                override fun registerForegroundEntityHandler(handler: ((ReminderEntity) -> Boolean)?) = Unit
                override fun registerForegroundHandler(handler: ((String) -> Boolean)?) = Unit
                override var activeBannerReminderId: String? = null
            }
            val toasts = ToastController(scope, mainImmediate = dispatcher)
            val created = ReminderController(
                parent = scope,
                ui = ui,
                host = host,
                store = store,
                alarms = alarms,
                toasts = toasts,
                strings = FakeStrings,
                ioDispatcher = dispatcher,
                mainImmediate = dispatcher,
                nowMs = { nowSec * 1000L },
                missedBannerAutoDismissMs = 120L,
                watcherPollIntervalMs = 40L,
            )
            controller = created

            // 1. Trigger missed banner via watcher -> auto-dismisses after 120ms without ack AND does not re-pop
            created.startReminderWatcher()
            runCurrent()
            assertEquals("rem-missed", ui.flow.value.activeReminderBanner?.reminder?.reminderId)
            assertTrue(ui.flow.value.activeReminderBanner!!.missed)

            advanceTimeBy(121L)
            runCurrent()
            assertNull(ui.flow.value.activeReminderBanner)
            assertTrue("Auto-dismissed missed banner must NOT markFired", firedIds.isEmpty())

            // Advance > 2 watcher ticks in virtual time to verify the auto-dismissed missed banner is NOT re-popped
            advanceTimeBy(120L)
            runCurrent()
            assertNull("Auto-dismissed missed banner must not re-pop on subsequent watcher ticks", ui.flow.value.activeReminderBanner)

            // 2. Active missed banner is superseded immediately by a newly due on-time reminder
            ui.flow.update {
                it.copy(
                    reminders = listOf(missedReminder, onTimeReminder),
                    activeReminderBanner = ReminderBannerState(
                        reminder = missedReminder,
                        channelTitle = ch.title,
                        missed = true,
                    ),
                )
            }
            advanceTimeBy(45L)
            runCurrent()
            assertEquals("rem-ontime", ui.flow.value.activeReminderBanner?.reminder?.reminderId)
            assertFalse("On-time reminder should supersede missed banner", ui.flow.value.activeReminderBanner!!.missed)
        } finally {
            controller?.stopWatcher()
            withContext(NonCancellable) {
                scope.coroutineContext[Job]?.cancelAndJoin()
            }
        }
    }

    // -------------------------------------------------------------------------
    // M156: LanOnboardingController.stopLanOnboardingIfGeneration clears UI state
    // -------------------------------------------------------------------------

    @Test
    fun m156_stopLanOnboardingIfGeneration_clearsLanSetupEvenWhenEndpointIncrementsGenOnStop() = runBlocking {
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("p32a2-m156-main")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        try {
            val ui = FakeUi()
            val toasts = ToastController(scope, mainImmediate = mainDisp)
            val gen = AtomicLong(0L)
            val running = AtomicBoolean(false)
            val fakeEndpoint = object : LanOnboardingEndpoint {
                override val isRunning: Boolean get() = running.get()
                override val currentGeneration: Long get() = gen.get()
                override val boundHostIp: String = "192.168.1.50"
                override val activePin: String = "1234"
                override val certificateFingerprint: String = "AA:BB"
                override fun setDefaultLanguage(langTag: String) = Unit
                override fun start(
                    scope: CoroutineScope,
                    port: Int,
                    bindHostIp: String?,
                    langTag: String?,
                    cloneExportMode: Boolean,
                    cloneIncludeCredentials: Boolean,
                ): Int {
                    gen.incrementAndGet()
                    running.set(true)
                    return port
                }
                override fun stop(notifyTimeout: Boolean) {
                    // Matches LanOnboardingServer.stopLocked(): increments generation AND clears running
                    gen.incrementAndGet()
                    running.set(false)
                }
                override fun stopIfGeneration(expectedGen: Long, notifyTimeout: Boolean) {
                    if (gen.get() == expectedGen) stop(notifyTimeout)
                }
            }
            val lanPlatform = object : LanPlatform {
                override fun resolveLocalLanIp(): String = "192.168.1.50"
                override fun generateQrMatrix(url: String, sizePx: Int) = null
                override fun readAssetText(assetName: String): String = ""
                override fun storedLanguageTag(): String = "en"
                override fun activeLocaleTag(): String = "en"
                override fun discoverSharingTvs() = emptyList<com.dialbird.app.data.config.DiscoveredCloneTv>()
                override fun probeServerCertificateFingerprint(host: String, port: Int): String = ""
                override fun pullBackupJson(host: String, port: Int, pin: String, expectedFingerprintPrefix: String): String = ""
                override fun createOnboardingEndpoint(callbacks: LanOnboardingCallbacks): LanOnboardingEndpoint = fakeEndpoint
            }
            val lanHost = object : LanHost {
                override fun openSettings() = Unit
                override suspend fun persistSource(source: PlaylistSourceEntity, secrets: SourceSecrets) = Unit
                override fun syncSingleSource(sourceId: String) = Unit
                override suspend fun importBackupJson(raw: String, passphrase: String?, allowPlaintextCredentials: Boolean): String = "OK"
                override suspend fun exportQuickClonePayload(includeCredentials: Boolean): String = "{}"
                override suspend fun configureJellyfin(serverUrl: String, username: String, password: String): String = "OK"
                override suspend fun configureSmb(sub: WebSmbSubmission): String = "OK"
                override fun timeZone(): TimeZone = TimeZone.UTC
            }
            val controller = LanOnboardingController(
                parent = scope,
                ui = ui,
                host = lanHost,
                platform = lanPlatform,
                toasts = toasts,
                strings = FakeStrings,
                editorHandlerFactory = { null },
                ioDispatcher = Dispatchers.IO,
                mainImmediate = mainDisp,
            )

            controller.startLanOnboarding()
            withTimeout(2_000L) {
                while (!ui.flow.value.lanSetup.isActive) {
                    delay(10L)
                }
            }
            val startedGen = fakeEndpoint.currentGeneration
            controller.stopLanOnboardingIfGeneration(startedGen)
            withTimeout(2_000L) {
                while (ui.flow.value.lanSetup.isActive) {
                    delay(10L)
                }
            }
            assertFalse("lanSetup.isActive must be cleared after stopLanOnboardingIfGeneration", ui.flow.value.lanSetup.isActive)
            assertFalse("endpoint must be stopped", fakeEndpoint.isRunning)
            assertEquals("endpoint generation must have incremented on stop", startedGen + 1L, fakeEndpoint.currentGeneration)
        } finally {
            withContext(NonCancellable) {
                scope.coroutineContext[Job]?.cancelAndJoin()
            }
            mainDisp.close()
            mainExec.shutdownNow()
        }
    }

    // -------------------------------------------------------------------------
    // M85: JellyfinLibraryDelegate auto-advances across parental-filtered empty pages
    // -------------------------------------------------------------------------

    @Test
    fun m85_jellyfinLibraryDelegate_autoAdvancesAcrossParentalFilteredPages() = runBlocking {
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("p32a2-m85-main")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        val fetchedStarts = CopyOnWriteArrayList<Int>()
        val mockHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val startIdx = req.url.queryParameter("StartIndex")?.toIntOrNull() ?: 0
                fetchedStarts += startIdx
                val body = when (startIdx) {
                    0 -> """{"Items":[{"Id":"r1","Name":"Adult 1","Type":"Movie","OfficialRating":"R"}],"TotalRecordCount":180}"""
                    1 -> """{"Items":[{"Id":"r2","Name":"Adult 2","Type":"Movie","OfficialRating":"NC-17"}],"TotalRecordCount":180}"""
                    2 -> """{"Items":[{"Id":"g1","Name":"Family Film","Type":"Movie","OfficialRating":"G"}],"TotalRecordCount":180}"""
                    else -> """{"Items":[],"TotalRecordCount":180}"""
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        try {
            val jellyfinClient = JellyfinClient(mockHttp)
            val cfg = JellyfinConfig(
                enabled = true,
                serverUrl = "https://jf.example.com",
                accessToken = "tok-123",
                userId = "user-1",
                serverName = "Home JF",
            )
            val secrets = InMemorySecretStore()
            secrets.setJellyfinConfig(cfg)
            val kidsProfile = UserProfileEntity(
                id = "kids-1",
                name = "Kids",
                isKidsProfile = true,
            )
            val ui = FakeUi(
                MainUiState(
                    activeProfile = kidsProfile,
                    parent = ParentRules(
                        enabled = true,
                        unlocked = false,
                        maxRating = "PG",
                    ),
                    jellyfin = JellyfinUiState(
                        enabled = true,
                        isConfigured = true,
                        serverUrl = cfg.serverUrl,
                        views = listOf(JellyfinLibraryView(id = "v1", name = "Movies", collectionType = "movies")),
                    ),
                ),
            )
            val fakeHost = object : JellyfinHost {
                override var activeCastTarget: ActivePlaybackTarget? = null
                override var pendingCastTarget: ActivePlaybackTarget? = null
                override fun isHostForeground(): Boolean = true
                override fun castPositionMs(): Long = 0L
                override fun slot0Status(): SlotPlaybackStatus? = null
                override fun refreshActiveConfiguredSecrets() = Unit
                override fun cancelCastCredentialWarning() = Unit
                override fun disconnectCast() = Unit
                override fun openJellyfinPlayback(
                    item: JellyfinItem,
                    nextEpisode: JellyfinItem?,
                    episodeQueue: List<JellyfinItem>,
                    startOver: Boolean,
                    forceTranscode: Boolean,
                    overrideStartPositionMs: Long,
                ) = Unit
            }
            val fakePlayback = object : PlaybackHost {
                override var activeTarget: ActivePlaybackTarget? = null
                override fun isSinglePlayerOpen(): Boolean = false
                override fun closeSinglePlayer() = Unit
                override fun openChannelInSinglePlayer(channel: ChannelEntity, gameId: String?) = Unit
                override fun slot0PositionMs(): Long? = null
                override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) = Unit
            }
            val fakePlatform = object : JellyfinPlatform {
                override fun deviceModel(): String = "TestBox"
                override fun elapsedRealtime(): Long = 0L
                override fun shutdownJellyfinImageLoader() = Unit
                override fun clearJellyfinArtworkAuth() = Unit
                override fun setJellyfinArtworkAuth(origin: ParsedHttpUrl, authHeader: String) = Unit
                override fun isOnLocalLanNetwork(): Boolean = true
            }
            val ctx = JellyfinControllerContext(
                scope = scope,
                ui = ui,
                host = fakeHost,
                playback = fakePlayback,
                platform = fakePlatform,
                secretStore = secrets,
                configMutex = Mutex(),
                toasts = ToastController(scope, mainImmediate = mainDisp),
                strings = FakeStrings,
                clientFactory = { jellyfinClient },
                ioDispatcher = Dispatchers.IO,
                mainImmediate = mainDisp,
                prefs = null,
            )
            val delegate = JellyfinLibraryDelegate(ctx)
            delegate.selectJellyfinView("v1")
            withTimeout(3_000L) {
                while (ui.flow.value.jellyfin.isLoadingItems || ui.flow.value.jellyfin.browseItems.isEmpty()) {
                    delay(15L)
                }
            }
            assertEquals(listOf(0, 1, 2), fetchedStarts.toList())
            assertEquals(listOf("g1"), ui.flow.value.jellyfin.browseItems.map { it.id })
            assertEquals(3, ui.flow.value.jellyfin.browseNextStartIndex)
            assertTrue(ui.flow.value.jellyfin.browseHasMore)
        } finally {
            withContext(NonCancellable) {
                scope.coroutineContext[Job]?.cancelAndJoin()
            }
            mockHttp.shutdownForTest()
            mainDisp.close()
            mainExec.shutdownNow()
        }
    }

    // -------------------------------------------------------------------------
    // M105: Catch-up download pauses instead of failing on single-connection contention
    // -------------------------------------------------------------------------

    @Test
    fun m105_catchupSave_pausesWhenSingleConnectionViewerCapacityIsSaturated() = runBlocking {
        val db = newInMemoryDb()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("p32a2-m105-main")
        Dispatchers.setMain(mainDisp)
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        val tempDir = File(System.getProperty("java.io.tmpdir"), "dialbird-m105-${System.nanoTime()}").apply { mkdirs() }
        val viewerOwner = Any()
        var store: DialbirdStore? = null
        try {
            val now = System.currentTimeMillis() / 1000L
            val src = source(
                id = "s-single-m105",
                name = "SingleConn",
                type = SourceType.XTREAM,
                maxConnections = 1,
            )
            val ch = ChannelEntity(
                channelId = "ch-cu",
                sourceId = src.id,
                streamRef = "https://provider.example.com/live/u/p/101.ts",
                tvgId = "news.epg",
                tvgIdLower = "news.epg",
                title = "News HD",
                rawGroup = "News",
                hasCatchup = true,
                catchupDays = 3,
                catchupType = "xc",
            )
            val prog = EpgProgramEntity(
                sourceId = src.id,
                tvgIdLower = "news.epg",
                startEpochSec = now - 3600L,
                endEpochSec = now - 1800L,
                title = "Evening News",
                feedKey = 101L,
            )
            db.playlistSourceDao().upsert(src)
            db.channelDao().insertBatch(listOf(ch))
            db.epgProgramDao().insertBatch(listOf(prog))

            val prefs = InMemoryPreferencesStore()
            val secrets = InMemorySecretStore()
            secrets.setSecrets(
                src.id,
                SourceSecrets(
                    xtreamBaseUrl = "https://provider.example.com",
                    xtreamUsername = "u",
                    xtreamPassword = "p",
                ),
            )
            val dlPlatform = JvmVodDownloadPlatformHost(tempDir.absolutePath)
            val created = createStore(
                db = db,
                scope = scope,
                mainImmediate = mainDisp,
                prefs = prefs,
                secrets = secrets,
                vodDownloadPlatform = dlPlatform,
            )
            store = created
            created.catalogProjection.reloadCatalogFromDb(force = true)
            withTimeout(5_000L) {
                while (
                    created.uiState.value.visibleChannels.isEmpty() ||
                    created.uiState.value.sources.isEmpty() ||
                    created.uiState.value.isProfileSelectionRequired
                ) {
                    delay(15L)
                }
            }
            created.mutableUiState.update { cur ->
                cur.copy(
                    iptvVodEnabled = true,
                    onboardingCompleted = true,
                    showOnboardingOverlay = false,
                )
            }
            val stDiag = created.uiState.value
            assertTrue(
                "Catch-up archive must be eligible before save " +
                    "(showOnDemand=${stDiag.showOnDemandTab}, restricted=${stDiag.isMutationRestricted}, " +
                    "profileReq=${stDiag.isProfileSelectionRequired}, profile=${stDiag.activeProfile.id}, " +
                    "sources=${stDiag.sources.size}, channels=${stDiag.visibleChannels.size})",
                created.canSaveCatchup(ch, prog),
            )

            // Occupy the single provider connection with an active viewer
            val quota = ProviderQuota.forSource(src.id, listOf(src), emptyMap())
            assertTrue(StreamCapacity.device.watch(viewerOwner, quota, { true }) {})

            created.saveCatchup(ch, prog)
            withTimeout(3_000L) {
                while (true) {
                    val rows = db.vodDownloadDao().getForProfile(created.uiState.value.activeProfile.id)
                    if (rows.isNotEmpty() && rows[0].status == VodDownloadEntity.STATUS_PAUSED) break
                    delay(20L)
                }
            }
            val saved = db.vodDownloadDao().getForProfile(created.uiState.value.activeProfile.id).single()
            assertEquals(
                "Catch-up save under viewer capacity contention should PAUSE rather than FAIL",
                VodDownloadEntity.STATUS_PAUSED,
                saved.status,
            )
        } finally {
            StreamCapacity.device.release(viewerOwner)
            try {
                closeDatabaseAfterWork(
                    scope = scope,
                    db = db,
                    store = store,
                    onBeforeJoin = { withContext(mainDisp) { store?.onCleared() } },
                )
            } finally {
                tempDir.deleteRecursively()
                Dispatchers.resetMain()
                mainDisp.close()
                mainExec.shutdownNow()
            }
        }
    }
}
