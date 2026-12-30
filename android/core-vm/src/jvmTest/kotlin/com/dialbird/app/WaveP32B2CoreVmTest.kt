package com.dialbird.app

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.ingest.IptvHttpClient
import okhttp3.ResponseBody.Companion.toResponseBody
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinPlaybackPlan
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.TrackType
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.recording.Recording
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.vm.core.CastBridge
import com.dialbird.app.vm.core.CastStoreOps
import com.dialbird.app.vm.core.JvmStorePlatformHost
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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class WaveP32B2CoreVmTest {

    private fun newInMemoryDb(): DialbirdDatabase =
        Room.inMemoryDatabaseBuilder<DialbirdDatabase>()
            .setDriver(BundledSQLiteDriver())
            .build()

    private class StubEngine : PlaybackEngine {
        private val _slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
        override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots
        val slot0Reads = AtomicInteger(0)
        override fun hasSlot(slotId: Int): Boolean = _slots.value.containsKey(slotId)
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
            override fun currentPositionMs(): Long? {
                if (slotId == 0) slot0Reads.incrementAndGet()
                return 0L
            }
            override fun durationMs(): Long? = 0L
        }
        override fun releaseSlot(slotId: Int) { _slots.update { it - slotId } }
        override fun releaseAll() { _slots.value = emptyMap() }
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
        engine: PlaybackEngine = StubEngine(),
        prefs: InMemoryPreferencesStore = InMemoryPreferencesStore(),
        secrets: InMemorySecretStore = InMemorySecretStore(),
        httpClient: IptvHttpClient = IptvHttpClient(),
        castBridgeFactory: (CastStoreOps) -> CastBridge = { CastBridge.NoOp },
    ): DialbirdStore = DialbirdStore(
        parentScope = scope,
        httpClient = httpClient,
        prefs = prefs,
        parental = ParentalControls(prefs),
        secretStore = secrets,
        smbSecretStore = secrets,
        jellyfinSecretStore = secrets,
        plexSecretStore = secrets,
        dbProvider = { db },
        playbackEngine = engine,
        storePlatform = JvmStorePlatformHost(),
        castBridgeFactory = castBridgeFactory,
        tvHomeHook = object : TvHomeHook {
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
        },
        ioDispatcher = Dispatchers.IO,
        defaultDispatcher = Dispatchers.Default,
        mainImmediate = mainImmediate,
        autoStartStartupLoads = false,
    )

    // -------------------------------------------------------------------------
    // M98: Switching to PIP syncs primaryTileIndex to audible/focused channel
    // -------------------------------------------------------------------------

    @Test
    fun lateCatalogRestartsChannelLinkWindowOnlyOncePublished() = runBlocking {
        val db = newInMemoryDb()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("wavep32b2-latecat")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var store: DialbirdStore? = null
        try {
            val created = createStore(db, scope, mainDisp).also { store = it }
            withContext(mainDisp) {
                created.hostLifecycle.isHostForeground = true
                created.mutableUiState.update {
                    it.copy(onboardingCompleted = true, showOnboardingOverlay = false, catalogFromDatabase = false)
                }
                val expired = created.storePlatform.elapsedRealtimeMs() - 16_000L
                val link = com.dialbird.app.store.DeepLinkCoordinator.PendingDeepLink.Channel("ch", createdAtMs = expired)
                created.deepLinks.pendingDeepLink = link
                // Generation advances as a projection starts, before any channels have been published.
                created.catalogProjection.catalogProjectionGen.incrementAndGet()
                assertFalse(created.deepLinks.maybeExecutePendingDeepLink())
                assertEquals(link, created.deepLinks.pendingDeepLink)
                created.mutableUiState.update { it.copy(catalogFromDatabase = true) }
                assertFalse(created.deepLinks.maybeExecutePendingDeepLink())
                assertTrue(requireNotNull(created.deepLinks.pendingDeepLink).createdAtMs > expired)
                created.deepLinks.pendingDeepLink = link
                assertFalse(created.deepLinks.maybeExecutePendingDeepLink())
                assertNull(created.deepLinks.pendingDeepLink)
            }
        } finally {
            closeDatabaseAfterWork(scope, db, store = store, onBeforeJoin = { withContext(mainDisp) { store?.onCleared() } })
            mainExec.shutdownNow()
        }
    }

    @Test
    fun channelNavigationUsesOnlyTheOriginatingScreenFilter() = runBlocking {
        val db = newInMemoryDb()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("wavep32b2-nav")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var store: DialbirdStore? = null
        try {
            val created = createStore(db, scope, mainDisp).also { store = it }
            withContext(mainDisp) {
                val channels = (1..3).map { i ->
                    ChannelEntity(channelId = "ch-$i", sourceId = "s", title = "Station $i", streamRef = "ref-$i")
                }
                created.mutableUiState.update {
                    it.copy(activeSection = NavSection.ALL_CHANNELS, visibleChannels = channels,
                        tvGuideFavoritesOnly = true, directoryFavoritesOnly = false,
                        favoriteChannelIds = setOf("ch-1", "ch-3"))
                }
                assertEquals(channels, created.getActiveChannelNavigationList())
                created.mutableUiState.update { it.copy(activeSection = NavSection.TV_GUIDE) }
                assertEquals(listOf(channels.first(), channels.last()), created.getActiveChannelNavigationList())
                created.mutableUiState.update { it.copy(tvGuideFavoritesOnly = false, directoryFavoritesOnly = true) }
                assertEquals(channels, created.getActiveChannelNavigationList())
                created.mutableUiState.update { it.copy(activeSection = NavSection.ALL_CHANNELS) }
                assertEquals(listOf(channels.first(), channels.last()), created.getActiveChannelNavigationList())
            }
        } finally {
            closeDatabaseAfterWork(scope, db, store = store, onBeforeJoin = { withContext(mainDisp) { store?.onCleared() } })
            mainExec.shutdownNow()
        }
    }

    @Test
    fun enteringPipWhileForegroundFollowsAudioOnlyOnTheInitialSwitch() = runBlocking {
        val db = newInMemoryDb()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("wavep32b2-pip")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var store: DialbirdStore? = null
        try {
            val created = createStore(db, scope, mainDisp).also { store = it }
            withContext(mainDisp) {
                created.hostLifecycle.isHostForeground = true
                val source = PlaylistSourceEntity("s", "Fixture", SourceType.M3U_PLAYLIST.name,
                    ClassificationMode.CURATED_PASSTHROUGH.name, maxConnections = 2, enabled = true)
                val channels = (1..2).map { i ->
                    ChannelEntity(channelId = "ch-$i", sourceId = "s", title = "Station $i",
                        canonicalKey = "ch-$i", streamRef = "https://example.invalid/$i.ts")
                }
                created.mutableUiState.update {
                    it.copy(activeSection = NavSection.MULTI_VIEW, sources = listOf(source), allEnabledChannels = channels,
                        visibleChannels = channels,
                        multiViewBudget = it.multiViewBudget.copy(isMultiViewSupported = true,
                            maxConcurrentTiles = 2, allowedLayouts = listOf("2-split", "pip")),
                        multiView = MultiViewUiState(layout = "2-split", tileChannels = channels,
                            focusedTileIndex = 1, audioPlayingTileIndex = 1, primaryTileIndex = 0))
                }
                created.setMultiViewLayout(MultiViewLayoutPreset.PIP.wireId)
                val pip = created.uiState.value.multiView
                assertEquals(2, pip.tileChannels.size)
                assertEquals("ch-2", pip.tileChannels[pip.primaryTileIndex].channelId)
                val manual = 1 - pip.primaryTileIndex
                created.mutableUiState.update { it.copy(multiView = it.multiView.copy(primaryTileIndex = manual)) }
                created.setMultiViewLayout(MultiViewLayoutPreset.PIP.wireId)
                assertEquals(manual, created.uiState.value.multiView.primaryTileIndex)
            }
        } finally {
            closeDatabaseAfterWork(scope, db, store = store, onBeforeJoin = { withContext(mainDisp) { store?.onCleared() } })
            mainExec.shutdownNow()
        }
    }

    @Test
    fun m98_switchToPipSynchronizesPrimaryTileIndexWithAudibleChannel() = runBlocking {
        val db = newInMemoryDb()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("wavep32b2-m98")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var store: DialbirdStore? = null
        try {
            val created = createStore(db, scope, mainDisp).also { store = it }
            withContext(mainDisp) {
                val channels = (0..3).map { i ->
                    ChannelEntity(
                        channelId = "ch-$i",
                        sourceId = "s1",
                        streamRef = "https://example.com/$i.ts",
                        title = "Channel $i",
                    )
                }
                created.mutableUiState.update { cur ->
                    cur.copy(
                        multiViewBudget = cur.multiViewBudget.copy(
                            isMultiViewSupported = true,
                            maxConcurrentTiles = 4,
                            allowedLayouts = listOf("2-split", "pip", "2x2"),
                        ),
                        multiView = MultiViewUiState(
                            layout = "2x2",
                            tileChannels = channels,
                            focusedTileIndex = 3,
                            audioPlayingTileIndex = 3,
                            primaryTileIndex = 0,
                        ),
                    )
                }
                // Switch to PIP while not actively on MULTI_VIEW section (deferred branch)
                created.setMultiViewLayout(MultiViewLayoutPreset.PIP.wireId)
                val mv = created.uiState.value.multiView
                assertEquals(MultiViewLayoutPreset.PIP.wireId, mv.layout)
                assertEquals(2, mv.tileChannels.size)
                assertEquals("ch-3", mv.tileChannels[mv.audioPlayingTileIndex].channelId)
                assertEquals(
                    "PIP primaryTileIndex must match audible/focused tile (ch-3)",
                    mv.audioPlayingTileIndex,
                    mv.primaryTileIndex,
                )
                assertEquals("ch-3", mv.tileChannels[mv.primaryTileIndex].channelId)
            }
        } finally {
            closeDatabaseAfterWork(scope, db, store = store, onBeforeJoin = { withContext(mainDisp) { store?.onCleared() } })
            mainExec.shutdownNow()
        }
    }

    // -------------------------------------------------------------------------
    // M147: buildJellyfinCastRequest attaches api_key on transcoded HLS over HTTPS/LAN,
    //       rejects cleartext WAN with strictHttps, and still strips api_key on direct play
    // -------------------------------------------------------------------------

    @Test
    fun m147_buildJellyfinCastRequest_attachesApiKeyForTranscodeOverHttpsAndFailsClosedOnCleartextWan() = runBlocking {
        val db = newInMemoryDb()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("wavep32b2-m147")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var store: DialbirdStore? = null
        try {
            val secrets = InMemorySecretStore()
            secrets.setJellyfinConfig(
                JellyfinConfig(
                    enabled = true,
                    serverUrl = "https://jf.example.com",
                    accessToken = "jf-secret-token",
                    userId = "u1",
                ),
            )
            val created = createStore(db, scope, mainDisp, secrets = secrets).also { store = it }
            withContext(mainDisp) {
                created.mutableUiState.update { it.copy(strictHttpsCredentials = true) }

                val item = JellyfinItem(id = "jf-1", name = "Test Movie", type = "Movie")
                // 1. Transcoded HLS over HTTPS -> api_key attached so Chromecast receiver can load DynamicHlsController
                val httpsTranscode = ActivePlaybackTarget.JellyfinItemTarget(
                    item = item,
                    plan = JellyfinPlaybackPlan(
                        itemId = "jf-1",
                        mediaSourceId = "ms-1",
                        playSessionId = "ps-1",
                        directPlayUrl = "https://jf.example.com/Videos/jf-1/stream?static=true",
                        transcodeHlsUrl = "https://jf.example.com/videos/jf-1/master.m3u8?MediaSourceId=ms-1",
                        authHeaderValue = "MediaBrowser Token=\"jf-secret-token\"",
                        allowPrivateLan = false,
                    ),
                    usingTranscode = true,
                )
                val httpsReq = created.castStoreOps.buildJellyfinCastRequest(httpsTranscode)
                assertNotNull(httpsReq)
                assertTrue("Transcoded HTTPS cast URL must include api_key", httpsReq!!.url.contains("api_key=jf-secret-token"))

                // 2. Transcoded HLS over cleartext WAN with strictHttps=true -> fail closed (null)
                val cleartextWanTranscode = httpsTranscode.copy(
                    plan = httpsTranscode.plan.copy(
                        transcodeHlsUrl = "http://jf.example.com/videos/jf-1/master.m3u8?MediaSourceId=ms-1",
                        allowPrivateLan = false,
                    ),
                )
                assertNull(
                    "Cleartext WAN transcode cast must fail closed when strictHttps=true",
                    created.castStoreOps.buildJellyfinCastRequest(cleartextWanTranscode),
                )

                // 3. Direct play -> api_key remains stripped (existing V340 security invariant)
                val directPlay = ActivePlaybackTarget.JellyfinItemTarget(
                    item = item,
                    plan = JellyfinPlaybackPlan(
                        itemId = "jf-1",
                        mediaSourceId = "ms-1",
                        playSessionId = "ps-2",
                        directPlayUrl = "https://jf.example.com/Videos/jf-1/stream?static=true&api_key=leaked",
                        authHeaderValue = "MediaBrowser Token=\"jf-secret-token\"",
                        allowPrivateLan = false,
                    ),
                    usingTranscode = false,
                )
                val directReq = created.castStoreOps.buildJellyfinCastRequest(directPlay)
                assertNotNull(directReq)
                assertFalse("Direct-play cast URL must keep api_key stripped", directReq!!.url.contains("api_key="))
            }
        } finally {
            closeDatabaseAfterWork(scope, db, store = store, onBeforeJoin = { withContext(mainDisp) { store?.onCleared() } })
            mainExec.shutdownNow()
        }
    }

    // -------------------------------------------------------------------------
    // M58: persistActiveNonLiveProgress does NOT read torn-down local slot 0 while casting
    // -------------------------------------------------------------------------

    @Test
    fun m58_persistActiveNonLiveProgress_skipsLocalSlot0PersistWhenCastingWithoutSlot0() = runBlocking {
        val db = newInMemoryDb()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("wavep32b2-m58")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var activeStore: DialbirdStore? = null
        var okClient: okhttp3.OkHttpClient? = null
        try {
            val engine = StubEngine()
            val jfTarget = ActivePlaybackTarget.JellyfinItemTarget(
                item = JellyfinItem(id = "jf-cast", name = "Cast Movie", type = "Movie"),
                plan = JellyfinPlaybackPlan(
                    itemId = "jf-cast",
                    mediaSourceId = "ms-1",
                    playSessionId = "ps-cast",
                    directPlayUrl = "https://jf.example.com/Videos/jf-cast/stream?static=true",
                    authHeaderValue = "MediaBrowser Token=\"tok\"",
                ),
            )
            val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
            val builtOkClient = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
                requests.add(chain.request().url.encodedPath)
                okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(204).message("No Content").body(ByteArray(0).toResponseBody(null)).build()
            }.build().also { okClient = it }
            val http = IptvHttpClient(builtOkClient)
            val secrets = InMemorySecretStore().apply {
                setJellyfinConfig(JellyfinConfig(
                    enabled = true, serverUrl = "https://jf.example.com", accessToken = "fixture", userId = "fixture",
                ))
            }
            val casting = java.util.concurrent.atomic.AtomicBoolean(true)
            val store = createStore(
                db = db, scope = scope, mainImmediate = mainDisp, engine = engine, secrets = secrets, httpClient = http,
                castBridgeFactory = {
                    object : CastBridge by CastBridge.NoOp {
                        override val activeCastTarget: ActivePlaybackTarget? get() = if (casting.get()) jfTarget else null
                    }
                },
            ).also { activeStore = it }
            withContext(mainDisp) {
                store.jellyfin.getOrCreateJellyfinClient()
                store.activeTarget = jfTarget
                assertFalse(engine.hasSlot(0))

                val owner = checkNotNull(scope.coroutineContext[kotlinx.coroutines.Job])
                suspend fun persistAndDrain() {
                    val controllers = owner.children.toList()
                    val before = controllers.flatMap { it.children.toList() }.toSet()
                    store.singlePlayback.persistActiveNonLiveProgress(includeJellyfin = true)
                    val work = controllers.flatMap { it.children.toList() } - before
                    withTimeout(5_000) { work.forEach { it.join() } }
                }
                persistAndDrain()
                assertTrue("Cast progress must not be overwritten by the released slot", requests.isEmpty())
                casting.set(false)
                persistAndDrain()
                assertEquals(1, requests.count { it.endsWith("/Sessions/Playing/Progress") })
            }
        } finally {
            closeDatabaseAfterWork(scope, db, store = activeStore, onBeforeJoin = { withContext(mainDisp) { activeStore?.onCleared() } })
            okClient?.shutdownForTest()
            mainExec.shutdownNow()
        }
    }

    // -------------------------------------------------------------------------
    // M240: 30s channel diagnostics opens channel when launched from Settings
    // -------------------------------------------------------------------------

    @Test
    fun m240_runChannelDiagnostics30s_opensChannelFromSettingsWhenNotPlaying() = runBlocking {
        val db = newInMemoryDb()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("wavep32b2-m240")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var store: DialbirdStore? = null
        try {
            val src = PlaylistSourceEntity(
                id = "s1",
                name = "Live",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
                enabled = true,
            )
            val ch = ChannelEntity(
                channelId = "ch-diag",
                sourceId = src.id,
                streamRef = "https://example.com/diag.ts",
                title = "Diag Channel",
            )
            db.playlistSourceDao().upsert(src)
            db.channelDao().insertBatch(listOf(ch))
            val created = createStore(db, scope, mainDisp).also { store = it }
            withContext(mainDisp) {
                created.hostLifecycle.isHostForeground = true
                created.catalogProjection.reloadCatalogFromDb(force = true)
                withTimeout(5_000L) { while (created.uiState.value.visibleChannels.isEmpty()) delay(15L) }
                assertFalse(created.uiState.value.singlePlayer.isSinglePlayerOpen)

                val job = created.runChannelDiagnostics30s(ch.channelId, durationSec = 1, sampleIntervalMs = 10L)
                withTimeout(3_000L) { job.join() }
                assertTrue(
                    "30s diagnostics launched from Settings must open the requested channel in single player",
                    created.uiState.value.singlePlayer.isSinglePlayerOpen,
                )
                assertEquals(ch.channelId, created.uiState.value.singlePlayer.activeChannelId)
            }
        } finally {
            closeDatabaseAfterWork(scope, db, store = store, onBeforeJoin = { withContext(mainDisp) { store?.onCleared() } })
            mainExec.shutdownNow()
        }
    }
}
