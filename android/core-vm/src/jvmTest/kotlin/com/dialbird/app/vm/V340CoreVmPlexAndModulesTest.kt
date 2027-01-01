package com.dialbird.app.vm

import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexDownloadMode
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.PlexDownloadRuleEntity
import com.dialbird.app.data.db.PlexOfflineProgressOutboxEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.HttpBufferedResponse
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.jellyfin.MediaSegmentType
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
import com.dialbird.app.plex.PlexMarker
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexMediaStream
import com.dialbird.app.plex.PlexMediaVersion
import com.dialbird.app.plex.PlexPartSpan
import com.dialbird.app.sports.EspnFetchSnapshot
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodDownloadManager
import com.dialbird.app.vod.VodKind
import com.dialbird.app.vm.core.EspnFetcher
import com.dialbird.app.vm.core.JvmStorePlatformHost
import com.dialbird.app.vm.core.KeyTokenStrings
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.PlexPlatform
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.core.VodDownloadPlatformHost
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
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
import java.util.concurrent.Executors
import kotlinx.serialization.encodeToString
import com.dialbird.app.closeDatabaseAfterWork
import com.dialbird.app.shutdownForTest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.Json
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Path.Companion.toPath
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class V340CoreVmPlexAndModulesTest {

    private val mainExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dialbird-v340-test-main").apply { isDaemon = true }
    }
    private val testDispatcher = mainExecutor.asCoroutineDispatcher()
    private val trackedOkClients = CopyOnWriteArrayList<okhttp3.OkHttpClient>()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private fun trackOkClient(client: okhttp3.OkHttpClient): okhttp3.OkHttpClient =
        client.also { trackedOkClients.add(it) }

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        StreamUrlResolver.resetConfiguredSecretsForTest()
        trackedOkClients.forEach { it.shutdownForTest() }
        trackedOkClients.clear()
        Dispatchers.resetMain()
        runCatching { testDispatcher.close() }
        mainExecutor.shutdownNow()
    }

    private fun createTempDb(): Pair<DialbirdDatabase, File> {
        val dir = Files.createTempDirectory("dialbird-v340-vm").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(dir, "test.db"))
        return db to dir
    }

    private class FakePlaybackEngine : PlaybackEngine {
        val openedCalls = CopyOnWriteArrayList<Pair<ResolvedPlaybackRequest, SlotPlaybackConfig>>()
        private val listeners = CopyOnWriteArrayList<PlaybackEngineListener>()
        private val handles = ConcurrentHashMap<Int, FakeSlotHandle>()
        private val _slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
        override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots.asStateFlow()

        override fun acquireSlot(slotId: Int): PlayerSlotHandle = handles.getOrPut(slotId) { FakeSlotHandle(slotId) }
        override fun releaseSlot(slotId: Int) {
            handles.remove(slotId)
            _slots.update { it - slotId }
        }
        override fun setFocusedAudioSlot(slotId: Int) = Unit
        override fun supportsSoftwareVideoDecoder(): Boolean = false
        override fun recommendedMaxMultiViewSlots(): Int = 2
        override fun addListener(listener: PlaybackEngineListener) { listeners.addIfAbsent(listener) }
        override fun removeListener(listener: PlaybackEngineListener) { listeners.remove(listener) }

        private inner class FakeSlotHandle(private val slotId: Int) : PlayerSlotHandle {
            @Volatile var posMs = 0L
            @Volatile var durMs = 100_000L
            @Volatile var playWhenReadyState = true

            override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {
                openedCalls.add(request to config)
                posMs = (config.startPositionMs ?: 0L).coerceAtLeast(0L)
                playWhenReadyState = config.playWhenReady
                _slots.update { cur ->
                    cur + (
                        slotId to PlayerSlotState(
                            slotId = slotId,
                            channelId = config.channelId,
                            isLive = config.isLive,
                            isMultiView = config.isMultiView,
                            format = config.forcedFormat,
                            status = SlotPlaybackStatus.READY,
                            playWhenReady = config.playWhenReady,
                            isPlaying = config.playWhenReady,
                            isSeekable = true,
                            currentStreamUrl = request.url,
                            prepGen = 1L,
                        )
                    )
                }
            }
            override fun setPlayWhenReady(playWhenReady: Boolean) { playWhenReadyState = playWhenReady }
            override fun play() { playWhenReadyState = true }
            override fun pause() { playWhenReadyState = false }
            override fun stop() { playWhenReadyState = false }
            override fun seekTo(positionMs: Long) { posMs = positionMs }
            override fun jumpToLiveEdge(): Boolean = true
            override fun setPlaybackSpeed(speed: Float) = Unit
            override fun setVolume(volume: Float) = Unit
            override fun setAudioDelayMs(delayMs: Long) = Unit
            override fun setLoudnessMode(mode: BroadcastLoudnessMode) = Unit
            override fun selectTrack(type: TrackType, trackId: String?) = Unit
            override fun setVideoDecoderOverride(mode: VideoDecoderMode?) = Unit
            override fun snapshotDiagnostics(): StreamDiagnosticsSnapshot = StreamDiagnosticsSnapshot.EMPTY
            override fun markFormatFlipAttempted() = Unit
            override fun markAudioExtensionRetryAttempted() = Unit
            override fun markCodecRetryAttempted() = Unit
            override fun markJellyfinTranscodeFallbackAttempted() = Unit
            override fun resetRetryFlags() = Unit
            override fun currentPositionMs(): Long? = posMs
            override fun durationMs(): Long? = durMs
        }
    }

    private fun buildPlexMockOkHttp(
        pinPollsBeforeAuth: Int = 1,
        onTimeline: (String) -> Unit = {},
        onScrobble: (String) -> Unit = {},
        online: () -> Boolean = { true },
        serverViewOffsetMs: Long = 0L,
        serverViewCount: Int = 0,
        failHomeSwitchWithoutPin: Boolean = false,
        managedUserReplyUuid: String = "u-kids",
        onRoster: () -> Unit = {},
    ): Pair<okhttp3.OkHttpClient, CopyOnWriteArrayList<Pair<String, Map<String, String>>>> {
        val fakeDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = when {
                hostname == "plex.tv" -> listOf(InetAddress.getByName("203.0.113.10"))
                hostname.startsWith("192-168-0-50.") -> listOf(InetAddress.getByName("192.168.0.50"))
                hostname.startsWith("100-64-0-10.") -> listOf(InetAddress.getByName("100.64.0.10"))
                else -> listOf(InetAddress.getByName("203.0.113.20"))
            }
        }
        val recorded = CopyOnWriteArrayList<Pair<String, Map<String, String>>>()
        val pinPolls = AtomicInteger(0)
        val okClient = IptvHttpClient.createGuardedClient(upstreamDns = fakeDns, defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val headersMap = req.headers.names().associateWith { req.header(it).orEmpty() }
                val urlStr = req.url.toString()
                recorded.add(urlStr to headersMap)
                if (!online() && !urlStr.contains("plex.tv")) {
                    throw IOException("simulated offline")
                }
                val body = when {
                    "/api/v2/pins?" in urlStr ->
                        """{"id":99123,"code":"ABCD","authToken":null,"expiresAt":"2026-12-05T00:00:00Z"}"""
                    "/api/v2/pins/99123" in urlStr -> {
                        val n = pinPolls.incrementAndGet()
                        val tok = if (n >= pinPollsBeforeAuth) "\"plex-acct-tok-1\"" else "null"
                        """{"id":99123,"code":"ABCD","authToken":$tok,"expiresAt":"2026-12-05T00:00:00Z"}"""
                    }
                    "/api/v2/user" in urlStr ->
                        """{"id":1,"uuid":"u-admin","username":"Noah","title":"Noah"}"""
                    "/api/v2/resources" in urlStr ->
                        """[{
                            "name":"HomeNAS",
                            "clientIdentifier":"srv-machine-1",
                            "provides":"server",
                            "accessToken":"srv-tok-1",
                            "owned":true,
                            "connections":[
                                {"uri":"https://192-168-0-50.abc.plex.direct:32400","local":true,"relay":false},
                                {"uri":"https://100-64-0-10.abc.plex.direct:32400","local":true,"relay":false},
                                {"uri":"https://203-0-113-20.abc.plex.direct:32400","local":false,"relay":false}
                            ]
                        }]"""
                    "/home/users/u-kids/switch" in urlStr -> {
                        if (failHomeSwitchWithoutPin && "pin=1234" !in urlStr) {
                            return@addInterceptor Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(403)
                                .message("Forbidden: PIN required")
                                .body("""{"errors":[{"code":1016,"message":"PIN required"}]}""".toResponseBody("application/json".toMediaType()))
                                .build()
                        }
                        """{"id":2,"uuid":"$managedUserReplyUuid","title":"Kids","username":"kids","authToken":"kids-tok-77"}"""
                    }
                    "/home/users/u-admin/switch" in urlStr ->
                        """{"id":1,"uuid":"u-admin","title":"Noah","username":"Noah","authToken":"admin-tok-99"}"""
                    "/home/users" in urlStr -> {
                        onRoster()
                        """{"users":[
                            {"id":1,"uuid":"u-admin","title":"Noah","username":"Noah","admin":true,"protected":false,"thumb":""},
                            {"id":2,"uuid":"u-kids","title":"Kids","username":"kids","admin":false,"protected":true,"thumb":""}
                        ]}"""
                    }
                    "/identity" in urlStr ->
                        """{"MediaContainer":{"machineIdentifier":"srv-machine-1","version":"1.40.0"}}"""
                    "/library/sections" in urlStr && "/all" !in urlStr ->
                        """{"MediaContainer":{"Directory":[
                            {"key":"1","title":"Movies","type":"movie"},
                            {"key":"2","title":"TV Shows","type":"show"}
                        ]}}"""
                    "/hubs" in urlStr ->
                        """{"MediaContainer":{"Hub":[
                            {"hubIdentifier":"home.continue","title":"Continue Watching","type":"mixed","Metadata":[
                                {"ratingKey":"555","key":"/library/metadata/555","type":"episode","title":"Pilot","grandparentTitle":"Severance","grandparentRatingKey":"500","parentIndex":1,"index":1,"duration":2700000,"viewOffset":$serverViewOffsetMs,"viewCount":$serverViewCount,"librarySectionID":"2","librarySectionTitle":"TV Shows"}
                            ]}
                        ]}}"""
                    "/library/metadata/555" in urlStr ->
                        """{"MediaContainer":{"Metadata":[{
                            "ratingKey":"555","key":"/library/metadata/555","type":"episode","title":"Pilot","grandparentTitle":"Severance","grandparentRatingKey":"500","parentIndex":1,"index":1,"duration":2700000,"viewOffset":$serverViewOffsetMs,"viewCount":$serverViewCount,"librarySectionID":"2","librarySectionTitle":"TV Shows",
                            "Marker":[
                                {"id":10,"type":"intro","startTimeOffset":30000,"endTimeOffset":90000,"final":false},
                                {"id":11,"type":"credits","startTimeOffset":2600000,"endTimeOffset":2700000,"final":true}
                            ],
                            "Media":[{
                                "id":100,"bitrate":25000,"container":"mkv","videoCodec":"hevc","audioCodec":"truehd",
                                "Part":[{"id":200,"key":"/library/parts/200/file.mkv","file":"/media/tv/Severance/S01E01.mkv","duration":2700000,"size":4000000000,"container":"mkv","Stream":[
                                    {"id":1,"streamType":1,"codec":"hevc","DOVIPresent":true,"DOVIProfile":7},
                                    {"id":2,"streamType":2,"codec":"truehd","channels":8,"languageCode":"eng"}
                                ]}]
                            }]
                        }]}}"""
                    "/library/metadata/777" in urlStr ->
                        """{"MediaContainer":{"Metadata":[{
                            "ratingKey":"777","key":"/library/metadata/777","type":"episode","title":"Offline Ep","duration":1000000,"viewOffset":$serverViewOffsetMs,"viewCount":$serverViewCount,"librarySectionID":"2","librarySectionTitle":"TV Shows"
                        }]}}"""
                    "/:/timeline" in urlStr -> {
                        onTimeline(urlStr)
                        """{"MediaContainer":{"size":0}}"""
                    }
                    "/:/scrobble" in urlStr -> {
                        onScrobble(urlStr)
                        """{"MediaContainer":{"size":0}}"""
                    }
                    "/download/file.mp4" in urlStr -> "FAKE_MP4_DATA"
                    else -> """{"MediaContainer":{}}"""
                }
                val mediaType = if ("/download/file.mp4" in urlStr) "video/mp4" else "application/json"
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody(mediaType.toMediaType()))
                    .build()
            }
            .build()
        return trackOkClient(okClient) to recorded
    }

    // -------------------------------------------------------------------------
    // Test 1: v3.3.0 -> v3.4.0 upgrade inference preserves existing setup
    // -------------------------------------------------------------------------
    @Test
    fun v330ToV340UpgradeInferencePreservesIptvVodAndConfiguredJellyfinWithoutWipingOnboarding() = runBlocking {
        val (db, dir) = createTempDb()
        val prefs = InMemoryPreferencesStore()
        prefs.edit {
            putBoolean("onboarding_completed", true)
            putBoolean("iptv_vod_enabled", true)
            // Intentionally NO "modules_configured" and NO "enabled_app_modules_json"
        }
        val secrets = InMemorySecretStore()
        secrets.setJellyfinConfig(
            JellyfinConfig(
                enabled = true,
                serverUrl = "https://jf.example.com",
                accessToken = "jf-tok-1",
                userId = "u1",
                username = "Alex",
                serverName = "Home JF",
            ),
        )
        val engine = FakePlaybackEngine()
        val storeScope = CoroutineScope(SupervisorJob() + testDispatcher)
        val store = DialbirdStore(
            parentScope = storeScope,
            prefs = prefs,
            secretStore = secrets,
            jellyfinSecretStore = secrets,
            plexSecretStore = secrets,
            dbProvider = { db },
            playbackEngine = engine,
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher,
            mainImmediate = testDispatcher,
            autoStartStartupLoads = true,
        )
        try {
            val st = withTimeout(5_000L) {
                store.uiState.first { it.modulesConfigured && it.jellyfin.isConfigured }
            }
            assertTrue(st.onboardingCompleted)
            assertFalse(st.showOnboardingOverlay)
            assertTrue(st.modulesConfigured)
            assertEquals(
                EnabledAppModules(
                    iptvLive = true,
                    sportsHub = true,
                    dvrRecordings = true,
                    iptvVod = true,
                    jellyfin = true,
                    plex = false,
                ),
                st.enabledModules,
            )
            assertTrue(prefs.getBoolean("modules_configured", false))
            assertTrue(st.jellyfin.isConfigured)
            assertTrue(st.showOnDemandTab)
        } finally {
            closeDatabaseAfterWork(
                scope = storeScope,
                db = db,
                store = store,
                onBeforeJoin = { withContext(testDispatcher) { store.onCleared() } },
            )
            dir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // Test 2: Fresh Plex-only install keeps IPTV / Sports / Jellyfin dormant
    // -------------------------------------------------------------------------
    @Test
    fun freshPlexOnlyModulesKeepIptvSportsAndJellyfinDormantWithZeroRequests() = runBlocking {
        val (db, dir) = createTempDb()
        db.playlistSourceDao().upsert(
            PlaylistSourceEntity(
                id = "src-1",
                name = "Live IPTV",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
                enabled = true,
                lastSyncEpochSec = 0L, // stale/never synced - must NOT trigger sync!
            ),
        )
        val plexOnly = EnabledAppModules(
            iptvLive = false,
            sportsHub = false,
            dvrRecordings = false,
            iptvVod = false,
            jellyfin = false,
            plex = true,
        )
        val prefs = InMemoryPreferencesStore()
        prefs.edit {
            putBoolean("onboarding_completed", true)
            putBoolean("modules_configured", true)
            putString("enabled_app_modules_json", json.encodeToString(plexOnly))
        }
        val secrets = InMemorySecretStore()
        secrets.setJellyfinConfig(
            JellyfinConfig(
                enabled = true,
                serverUrl = "https://jf.example.com",
                accessToken = "jf-tok-1",
                userId = "u1",
                username = "Alex",
                serverName = "Home JF",
            ),
        )
        secrets.setSecrets("src-1", com.dialbird.app.data.config.SourceSecrets(
            playlistUrl = "https://iptv.example.invalid/channels.m3u",
        ))
        val nonPlexRequests = CopyOnWriteArrayList<String>()
        val okClient = trackOkClient(
            IptvHttpClient.createGuardedClient(defaultAllowPrivateLan = false)
                .newBuilder()
                .addInterceptor { chain ->
                    val url = chain.request().url.toString()
                    nonPlexRequests.add(url)
                    throw IOException("Should not execute any HTTP call when dormant: $url")
                }
                .build(),
        )
        val espnCalls = AtomicInteger(0)
        val espnFetcher = EspnFetcher { _, _, _, _, _ ->
            espnCalls.incrementAndGet()
            EspnFetchSnapshot(
                scoreboardEventsByLeague = emptyMap(),
                teamSchedules = emptyMap(),
                allEvents = emptyList(),
                scoresStale = false,
                lastSuccessEpochSec = 0.0,
            )
        }
        val engine = FakePlaybackEngine()
        val storeScope = CoroutineScope(SupervisorJob() + testDispatcher)
        val store = DialbirdStore(
            parentScope = storeScope,
            prefs = prefs,
            secretStore = secrets,
            jellyfinSecretStore = secrets,
            plexSecretStore = secrets,
            dbProvider = { db },
            playbackEngine = engine,
            httpClient = IptvHttpClient(okClient),
            espnFetcher = espnFetcher,
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher,
            mainImmediate = testDispatcher,
            autoStartStartupLoads = true,
        )
        try {
            store.configureDeviceFormFactor(isTv = true, pipSupported = false)
            withTimeout(10_000) {
                store.jobs.get(com.dialbird.app.store.HostLifecycleCoordinator.JOB_BACKGROUND_INIT)?.join()
            }
            store.mutableUiState.update { it.copy(syncOnLaunch = true) }
            withContext(testDispatcher) {
                store.sync.maybeSyncOnLaunch(graceDelayMs = 0L)
                assertFalse(store.sync.isLaunchSyncGracePending)
            }
            assertFalse(store.sync.isSyncRunning)
            val persisted = db.playlistSourceDao().getAll().single { it.id == "src-1" }
            assertEquals(0L, persisted.lastSyncEpochSec)
            assertTrue(persisted.lastSyncError.isNullOrBlank())
            val st = store.uiState.value
            assertTrue(st.enabledModules.isPlexOnly)
            assertEquals(NavSection.VOD_LIBRARY, st.activeSection)
            assertTrue(st.showOnDemandTab)
            assertEquals(0, nonPlexRequests.size)
            assertEquals(0, espnCalls.get())
            assertFalse(st.jellyfin.isConfigured)

            // Navigating to disabled IPTV / Sports sections redirects back to VOD_LIBRARY cleanly.
            store.selectSection(NavSection.TV_GUIDE)
            assertEquals(NavSection.VOD_LIBRARY, store.uiState.value.activeSection)
            store.selectSection(NavSection.SPORTS)
            assertEquals(NavSection.VOD_LIBRARY, store.uiState.value.activeSection)
        } finally {
            closeDatabaseAfterWork(
                scope = storeScope,
                db = db,
                store = store,
                onBeforeJoin = { withContext(testDispatcher) { store.onCleared() } },
            )
            dir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // Test 3: Live toggling modules cancels active jobs & normalizes invalid
    // -------------------------------------------------------------------------
    @Test
    fun liveTogglingModuleOffCancelsActiveWorkAndRedirectsNavigation() = runBlocking {
        val (db, dir) = createTempDb()
        val prefs = InMemoryPreferencesStore()
        prefs.edit {
            putBoolean("onboarding_completed", true)
            putBoolean("modules_configured", true)
            putString(
                "enabled_app_modules_json",
                json.encodeToString(
                    EnabledAppModules(
                        iptvLive = true,
                        sportsHub = true,
                        dvrRecordings = true,
                        iptvVod = false,
                        jellyfin = false,
                        plex = true,
                    ),
                ),
            )
        }
        val secrets = InMemorySecretStore()
        secrets.setPlexConfig(
            PlexConfig(
                enabled = true,
                accountToken = "acct-tok",
                serverName = "HomeNAS",
                serverMachineId = "srv-1",
                lanBaseUrls = listOf("https://192-168-0-50.abc.plex.direct:32400"),
                serverAccessToken = "srv-tok",
            ),
        )
        val reportedModules = CopyOnWriteArrayList<EnabledAppModules>()
        val delegatePlatform = JvmStorePlatformHost()
        val platform = object : com.dialbird.app.vm.core.StorePlatformHost by delegatePlatform {
            override fun onEnabledAppModulesChanged(modules: EnabledAppModules) {
                reportedModules.add(modules)
            }
        }
        val engine = FakePlaybackEngine()
        val storeScope = CoroutineScope(SupervisorJob() + testDispatcher)
        val store = DialbirdStore(
            parentScope = storeScope,
            prefs = prefs,
            secretStore = secrets,
            plexSecretStore = secrets,
            dbProvider = { db },
            playbackEngine = engine,
            storePlatform = platform,
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher,
            mainImmediate = testDispatcher,
            autoStartStartupLoads = false,
        )
        try {
            store.selectSection(NavSection.TV_GUIDE)
            assertEquals(NavSection.TV_GUIDE, store.uiState.value.activeSection)

            // Disable IPTV + Sports + DVR live -> active section redirects to VOD_LIBRARY (Plex-only)
            store.setEnabledAppModules(
                EnabledAppModules(
                    iptvLive = false,
                    sportsHub = true,
                    dvrRecordings = true,
                    plex = true,
                ),
            )
            val after = store.uiState.value
            assertTrue(after.enabledModules.isPlexOnly)
            assertFalse(after.enabledModules.effectiveSports)
            assertEquals(NavSection.VOD_LIBRARY, after.activeSection)
            assertEquals(after.enabledModules, reportedModules.last())

            // Turning ALL modules off normalizes back to iptvLive=true (P2-31) + shows toast warning
            store.setEnabledAppModules(
                EnabledAppModules(
                    iptvLive = false,
                    sportsHub = false,
                    dvrRecordings = false,
                    iptvVod = false,
                    jellyfin = false,
                    plex = false,
                ),
            )
            assertTrue(store.uiState.value.enabledModules.iptvLive)
            assertTrue(store.toastState.value?.message?.contains(VmStringKey.MODULES_AT_LEAST_ONE_REQUIRED.name) == true)

            // Re-enable IPTV and turn Plex off -> saved Plex credentials remain preserved in store
            store.setEnabledAppModules(EnabledAppModules(iptvLive = true, plex = false))
            assertFalse(store.uiState.value.enabledModules.plex)
            assertEquals("", store.uiState.value.plex.serverName)
            assertTrue(secrets.getPlexConfig().isConfigured)
        } finally {
            closeDatabaseAfterWork(
                scope = storeScope,
                db = db,
                store = store,
                onBeforeJoin = { withContext(testDispatcher) { store.onCleared() } },
            )
            dir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // Test 4: PlexController OAuth PIN, Resource Discovery, Racing & Home PIN Switch
    // -------------------------------------------------------------------------
    @Test
    fun plexOAuthPinResourceDiscoveryEndpointRacingAndProfileLinkedHomeSwitch() = runBlocking {
        val (db, dir) = createTempDb()
        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        val (okClient, requests) = buildPlexMockOkHttp(pinPollsBeforeAuth = 2)
        val secrets = InMemorySecretStore()
        val uiFlow = MutableStateFlow(
            MainUiState(
                enabledModules = EnabledAppModules(iptvLive = false, plex = true),
                modulesConfigured = true,
            ),
        )
        val ui = object : UiStateAccess {
            override val value: MainUiState get() = uiFlow.value
            override fun update(transform: (MainUiState) -> MainUiState) = uiFlow.update(transform)
        }
        val fakePlatform = object : PlexPlatform {
            var artworkOrigin: ParsedHttpUrl? = null
            var artworkToken: String? = null
            override fun clearPlexArtworkAuth() { artworkOrigin = null; artworkToken = null }
            override fun setPlexArtworkAuth(origin: ParsedHttpUrl, token: String) {
                artworkOrigin = origin
                artworkToken = token
            }
            override fun deviceModel(): String? = "PixelTest"
            override fun elapsedRealtime(): Long = 1_000L
        }
        val fakeHost = object : PlexHost {
            override fun isHostForeground() = true
            override val activeCastTarget: ActivePlaybackTarget? = null
            override val pendingCastTarget: ActivePlaybackTarget? = null
            override fun castPositionMs() = 0L
            override fun slot0Status(): SlotPlaybackStatus? = null
            var refreshed = 0
            override fun refreshActiveConfiguredSecrets() { refreshed++ }
            override fun cancelCastCredentialWarning() = Unit
            override fun disconnectCast() = Unit
            override fun openPlexPlayback(
                item: PlexMediaItem,
                nextEpisode: PlexMediaItem?,
                episodeQueue: List<PlexMediaItem>,
                startOver: Boolean,
                modeOverride: PlexPlaybackMode?,
                overrideStartPositionMs: Long,
            ) = Unit
        }
        val controller = PlexController(
            parent = scope,
            ui = ui,
            host = fakeHost,
            playback = object : PlaybackHost {
                override val activeTarget: ActivePlaybackTarget? = null
                override fun isSinglePlayerOpen() = false
                override fun closeSinglePlayer() = Unit
                override fun openChannelInSinglePlayer(channel: ChannelEntity, gameId: String?) = Unit
                override fun slot0PositionMs(): Long? = null
                override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) = Unit
            },
            platform = fakePlatform,
            secretStore = secrets,
            dbProvider = { db },
            configMutex = Mutex(),
            toasts = ToastController(scope, mainImmediate = testDispatcher),
            strings = KeyTokenStrings,
            clientFactory = { PlexClient(IptvHttpClient(okClient)) },
            ioDispatcher = Dispatchers.IO,
            mainImmediate = testDispatcher,
            pinPollIntervalMs = 10L,
        )

        try {
            controller.startPinAuth()
            val plexSt = withTimeout(5_000L) {
                uiFlow.first {
                    check(it.plex.errorMessage == null) { "Plex sign-in failed before loading Home: ${it.plex.errorMessage}" }
                    it.plex.isConfigured && it.plex.hubs.isNotEmpty() && it.plex.sections.isNotEmpty()
                }.plex
            }
            assertTrue(plexSt.isConfigured)
            assertFalse(plexSt.isSigningIn)
            assertEquals("HomeNAS", plexSt.serverName)
            assertEquals("srv-machine-1", plexSt.serverMachineId)
            assertEquals(PlexRouteTier.LAN_HTTP, plexSt.activeRouteTier)
            assertTrue(plexSt.activeBaseUrl.contains("192-168-0-50"))
            assertEquals(2, plexSt.sections.size)
            assertEquals(1, plexSt.hubs.size)
            assertEquals(2, plexSt.homeUsers.size)
            assertTrue(fakeHost.refreshed >= 1)
            assertNotNull(fakePlatform.artworkToken)

            // Switch Home user via 4-digit PIN
            val switched = controller.switchHomeUser(userUuid = "u-kids", pin = "1234")
            assertTrue(switched)
            assertEquals("u-kids", ui.value.plex.activeHomeUserUuid)
            assertEquals("kids-tok-77", secrets.getPlexConfig().effectiveTokenForUser("u-kids"))
            assertTrue(requests.any { it.first.contains("/home/users/u-kids/switch?pin=1234") })

            // Switch back via ProfileHost.onProfileSwitched linking UserProfileEntity.plexHomeUserUuid
            controller.onAppProfileSwitched(
                UserProfileEntity(
                    id = "prof-admin",
                    name = "Noah",
                    plexHomeUserUuid = "u-admin",
                ),
            )
            assertEquals("u-admin", ui.value.plex.activeHomeUserUuid)
        } finally {
            withContext(NonCancellable) {
                controller.shutdownForModuleDisabled()
                scope.coroutineContext[Job]?.cancelAndJoin()
            }
            db.close()
            dir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // Test 5: 10s /:/timeline heartbeat, 90% /:/scrobble dedup, markers ->
    //         activeMediaSegments, and conflict-safe offline progress outbox
    // -------------------------------------------------------------------------
    @Test
    fun plexTimelineHeartbeatScrobbleDedupMarkersAndConflictSafeOfflineOutbox() = runBlocking {
        val (db, dir) = createTempDb()
        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        val timelineCalls = CopyOnWriteArrayList<String>()
        val scrobbleCalls = CopyOnWriteArrayList<String>()
        var isOnline = true
        var serverOffset = 0L
        var serverViewCount = 0
        val (okClient, _) = buildPlexMockOkHttp(
            onTimeline = { timelineCalls.add(it) },
            onScrobble = { scrobbleCalls.add(it) },
            online = { isOnline },
            serverViewOffsetMs = serverOffset,
            serverViewCount = serverViewCount,
        )

        val secrets = InMemorySecretStore()
        secrets.setPlexConfig(
            PlexConfig(
                enabled = true,
                accountToken = "acct-tok",
                serverName = "HomeNAS",
                serverMachineId = "srv-machine-1",
                lanBaseUrls = listOf("https://192-168-0-50.abc.plex.direct:32400"),
                serverAccessToken = "srv-tok-1",
                ownerUserUuid = "u-admin",
                activeHomeUserUuid = "u-admin",
                clientIdentifier = "dialbird-test",
                preferredPlaybackMode = PlexPlaybackMode.FORCE_DIRECT_PLAY,
            ),
        )
        val uiFlow = MutableStateFlow(
            MainUiState(
                enabledModules = EnabledAppModules(iptvLive = false, plex = true),
                modulesConfigured = true,
                activeProfile = UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Default", plexHomeUserUuid = "u-admin"),
            ),
        )
        val ui = object : UiStateAccess {
            override val value: MainUiState get() = uiFlow.value
            override fun update(transform: (MainUiState) -> MainUiState) = uiFlow.update(transform)
        }
        var currentNowMs = 1_000_000L
        val controller = PlexController(
            parent = scope,
            ui = ui,
            host = object : PlexHost {
                override fun isHostForeground() = true
                override val activeCastTarget: ActivePlaybackTarget? = null
                override val pendingCastTarget: ActivePlaybackTarget? = null
                override fun castPositionMs() = 0L
                override fun slot0Status(): SlotPlaybackStatus? = SlotPlaybackStatus.READY
                override fun refreshActiveConfiguredSecrets() = Unit
                override fun cancelCastCredentialWarning() = Unit
                override fun disconnectCast() = Unit
                override fun openPlexPlayback(
                    item: PlexMediaItem,
                    nextEpisode: PlexMediaItem?,
                    episodeQueue: List<PlexMediaItem>,
                    startOver: Boolean,
                    modeOverride: PlexPlaybackMode?,
                    overrideStartPositionMs: Long,
                ) = Unit
            },
            playback = object : PlaybackHost {
                override val activeTarget: ActivePlaybackTarget? = null
                override fun isSinglePlayerOpen() = true
                override fun closeSinglePlayer() = Unit
                override fun openChannelInSinglePlayer(channel: ChannelEntity, gameId: String?) = Unit
                override fun slot0PositionMs(): Long? = null
                override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) = Unit
            },
            platform = PlexPlatform.NoOp,
            secretStore = secrets,
            dbProvider = { db },
            configMutex = Mutex(),
            toasts = ToastController(scope, mainImmediate = testDispatcher),
            strings = KeyTokenStrings,
            clientFactory = { PlexClient(IptvHttpClient(okClient)) },
            ioDispatcher = Dispatchers.IO,
            mainImmediate = testDispatcher,
            clock = { currentNowMs },
            timelineHeartbeatIntervalMs = 20L,
        )

        try {
            controller.initializeFromStore()
            val episode = PlexMediaItem(
                ratingKey = "555",
                key = "/library/metadata/555",
                type = "episode",
                title = "Pilot",
                durationMs = 1_000_000L,
                markers = listOf(
                    PlexMarker(id = 10L, type = "intro", startTimeOffsetMs = 30_000L, endTimeOffsetMs = 90_000L),
                    PlexMarker(id = 11L, type = "credits", startTimeOffsetMs = 950_000L, endTimeOffsetMs = 1_000_000L),
                ),
            )
            // Markers map cleanly into activeMediaSegments
            val segments = controller.markersToMediaSegments(episode.markers, episode.ratingKey)
            assertEquals(2, segments.size)
            assertEquals(MediaSegmentType.INTRO, segments[0].type)
            assertEquals(MediaSegmentType.OUTRO, segments[1].type)

            // Timeline heartbeat fires repeatedly and scrobbles ONCE upon >= 90% threshold
            var positionMs = 200_000L
            controller.startTimelineHeartbeat(
                item = episode,
                positionMsProvider = { positionMs },
                durationMsProvider = { 1_000_000L },
                pausedProvider = { false },
                sessionIdentifier = "sess-1",
            )
            withTimeout(5_000L) {
                while (timelineCalls.isEmpty()) delay(15L)
            }
            assertEquals(0, scrobbleCalls.size)

            // Cross 90% -> scrobble fires once and dedups on subsequent beats
            positionMs = 920_000L
            withTimeout(5_000L) {
                while (scrobbleCalls.isEmpty()) delay(15L)
            }
            delay(80L)
            controller.stopTimelineHeartbeat()
            assertEquals(1, scrobbleCalls.size)

            // Two viewers completing the same server-local item must both be marked watched.
            val ownerCfg = secrets.getPlexConfig()
            secrets.setPlexConfig(ownerCfg.copy(activeHomeUserUuid = "second", homeUserTokens = mapOf("second" to "second-token")))
            controller.reportTimelineTransition(episode, "second-session", "playing", 920_000L, 1_000_000L)
            withTimeout(5_000L) { while (scrobbleCalls.size < 2) delay(15L) }
            secrets.setPlexConfig(ownerCfg.copy(lanBaseUrls = listOf("https://replacement.invalid")))
            assertFalse(controller.persistSelectedPartStreams(partId = 1L, audioStreamId = 2L))
            secrets.setPlexConfig(ownerCfg)

            // Go offline -> queue progress + conflict-safe watched preservation
            isOnline = false
            currentNowMs = 2_000_000L
            controller.queueOfflineProgress(
                ratingKey = "777",
                positionMs = 950_000L,
                durationMs = 1_000_000L,
                markedWatched = true,
            )
            currentNowMs = 2_005_000L
            // A later partial rewatch must retain its resume position without a stale completion event.
            controller.queueOfflineProgress(
                ratingKey = "777",
                positionMs = 120_000L,
                durationMs = 1_000_000L,
                markedWatched = false,
            )
            val queued = db.plexOfflineProgressOutboxDao().getPending()
            assertEquals(1, queued.size)
            assertFalse(queued.single().markedWatched)
            assertEquals(120_000L, queued.single().positionMs)

            // Reconnect and replay the new position without ending the rewatch.
            isOnline = true
            timelineCalls.clear()
            scrobbleCalls.clear()
            val flushed = controller.flushOfflineProgressOutbox()
            assertEquals(1, flushed)
            assertTrue(timelineCalls.any { "ratingKey=777" in it })
            assertFalse(scrobbleCalls.any { "key=777" in it })
            assertTrue(db.plexOfflineProgressOutboxDao().getPending().isEmpty())
        } finally {
            withContext(NonCancellable) {
                controller.shutdownForModuleDisabled()
                scope.coroutineContext[Job]?.cancelAndJoin()
            }
            db.close()
            dir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // Test 6: VodDownloadController Plex download, smart rules & sync-gated prune
    // -------------------------------------------------------------------------
    @Test
    fun vodDownloadControllerPlexDownloadSmartRulesAndSyncGatedAutoPrune() = runBlocking {
        val (db, dir) = createTempDb()
        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        val dlDir = File(dir, "offline_downloads").apply { mkdirs() }
        val (okClient, _) = buildPlexMockOkHttp()
        val uiFlow = MutableStateFlow(
            MainUiState(
                enabledModules = EnabledAppModules(iptvLive = false, plex = true),
                modulesConfigured = true,
            ),
        )
        val ui = object : UiStateAccess {
            override val value: MainUiState get() = uiFlow.value
            override fun update(transform: (MainUiState) -> MainUiState) = uiFlow.update(transform)
        }
        val controller = VodDownloadController(
            parent = scope,
            ui = ui,
            dbProvider = { db },
            secretStore = InMemorySecretStore(),
            httpClient = IptvHttpClient(okClient),
            platform = object : VodDownloadPlatformHost {
                override fun downloadsDirPath(): String = dlDir.absolutePath
            },
            toasts = ToastController(scope, mainImmediate = testDispatcher),
            playback = object : PlaybackHost {
                override val activeTarget: ActivePlaybackTarget? = null
                override fun isSinglePlayerOpen() = false
                override fun closeSinglePlayer() = Unit
                override fun openChannelInSinglePlayer(channel: ChannelEntity, gameId: String?) = Unit
                override fun slot0PositionMs(): Long? = null
                override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) = Unit
            },
            openOfflineFile = {},
            ioDispatcher = Dispatchers.IO,
            mainImmediate = testDispatcher,
        )

        try {
            val ep = PlexMediaItem(
                ratingKey = "555",
                key = "/library/metadata/555",
                type = "episode",
                title = "Pilot",
                grandparentRatingKey = "500",
                grandparentTitle = "Severance",
                parentIndex = 1,
                index = 1,
                librarySectionTitle = "TV Shows",
                markers = listOf(PlexMarker(id = 1L, type = "intro", startTimeOffsetMs = 10_000L, endTimeOffsetMs = 40_000L)),
                media = listOf(
                    PlexMediaVersion(
                        container = "mp4",
                        parts = listOf(
                            PlexMediaPart(
                                id = 200L,
                                key = "/library/parts/200/file.mp4",
                                container = "mp4",
                                streams = listOf(PlexMediaStream(id = 1L, streamType = 1, codec = "h264")),
                            ),
                        ),
                    ),
                ),
            )
            val dlId = controller.enqueuePlexDownload(
                item = ep,
                mode = PlexDownloadMode.TRANSCODED_1080P_8M,
                subtitleSidecarsJson = """[{"streamId":9,"url":"https://192-168-0-50.abc.plex.direct:32400/sub.srt"}]""",
                resolvedRequest = ResolvedPlaybackRequest(
                    url = "https://203-0-113-20.abc.plex.direct:32400/download/file.mp4",
                    userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
                ),
                serverMachineId = "srv-machine-1",
                plexUserUuid = "u-admin",
                markAsManual = false,
            )
            val savedDl = withTimeout(5_000L) {
                var row: VodDownloadEntity? = null
                while (row == null || row.status != VodDownloadEntity.STATUS_COMPLETED) {
                    delay(15L)
                    row = db.vodDownloadDao().getById(dlId)
                }
                row
            }
            assertEquals(VodDownloadEntity.STATUS_COMPLETED, savedDl.status)
            assertEquals(PlexDownloadMode.TRANSCODED_1080P_8M.name, savedDl.downloadMode)
            assertTrue(savedDl.markersJson.contains("intro"))
            assertTrue(savedDl.subtitleSidecarsJson.contains("sub.srt"))
            assertTrue(File(savedDl.localPath).exists())

            controller.upsertPlexSmartRule(
                PlexDownloadRuleEntity(
                    profileId = "default",
                    serverMachineId = "srv-machine-1",
                    seriesRatingKey = "500",
                    seriesTitle = "Severance",
                    keepNextUnwatchedCount = 3,
                    downloadMode = PlexDownloadMode.TRANSCODED_1080P_8M.name,
                    autoDeleteWatchedAndSynced = true,
                    enabled = true,
                ),
            )
            assertEquals(1, ui.value.plex.smartRules.size)

            // Unsynced watched progress in outbox MUST block auto-prune deletion!
            db.plexOfflineProgressOutboxDao().upsert(
                PlexOfflineProgressOutboxEntity(
                    profileId = "default",
                    plexUserUuid = "u-admin",
                    serverMachineId = "srv-machine-1",
                    ratingKey = "555",
                    positionMs = 2_600_000L,
                    durationMs = 2_700_000L,
                    markedWatched = true,
                    updatedAtEpochMs = 1_000L,
                    syncedAtEpochMs = null,
                ),
            )
            assertEquals(0, controller.pruneWatchedPlexDownloadsIfSynced(profileId = "default", watchedRatingKeys = setOf("555")))
            assertTrue(File(savedDl.localPath).exists())
            assertNotNull(db.vodDownloadDao().getById(dlId))

            // Once outbox row is marked synced, auto-prune deletes DB row and local file!
            val queuedRev = db.plexOfflineProgressOutboxDao()
                .getByKey("default", "u-admin", "srv-machine-1", "555")
                ?.queueRevision
                ?: 0L
            db.plexOfflineProgressOutboxDao().markSyncedIfRevisionMatches(
                profileId = "default",
                plexUserUuid = "u-admin",
                serverMachineId = "srv-machine-1",
                ratingKey = "555",
                expectedUpdatedAtEpochMs = 1_000L,
                expectedQueueRevision = queuedRev,
                syncedAtEpochMs = 2_000L,
            )
            assertEquals(1, controller.pruneWatchedPlexDownloadsIfSynced(profileId = "default", watchedRatingKeys = setOf("555")))
            assertFalse(File(savedDl.localPath).exists())
            assertNull(db.vodDownloadDao().getById(dlId))
        } finally {
            withContext(NonCancellable) {
                controller.onCleared()
                scope.coroutineContext[Job]?.cancelAndJoin()
                db.close()
                dir.deleteRecursively()
            }
        }
    }

    // -------------------------------------------------------------------------
    // Test 7: P0 PlexController enhancements (identity headers, termination,
    //         transcode teardown, persistSelectedPartStreams, commercial markers)
    // -------------------------------------------------------------------------
    @Test
    fun plexControllerP0IdentityHeadersTerminationTranscodeTeardownTrackPersistenceAndCommercialMarkers() = runBlocking {
        val (db, dir) = createTempDb()
        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        val recorded = CopyOnWriteArrayList<Triple<String, String, Map<String, String>>>()
        val terminateNextTimeline = AtomicBoolean(false)
        val fakeDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("192.168.0.50"))
        }
        val okClient = trackOkClient(
            IptvHttpClient.createGuardedClient(upstreamDns = fakeDns, defaultAllowPrivateLan = false)
                .newBuilder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    val hdrs = req.headers.names().associateWith { req.header(it).orEmpty() }
                    val urlStr = req.url.toString()
                    recorded.add(Triple(req.method, urlStr, hdrs))
                    val body = when {
                        "/identity" in urlStr ->
                            """{"MediaContainer":{"machineIdentifier":"srv-machine-1","version":"1.41.0"}}"""
                        "/video/:/transcode/universal/decision" in urlStr ->
                            """{"MediaContainer":{"generalDecisionCode":1001,"mdeDecisionCode":1001,"transcodeDecisionCode":1001,"Metadata":[{"Media":[{"container":"mpegts","bitrate":25000,"Part":[{"Stream":[{"streamType":1,"codec":"hevc","decision":"copy"},{"streamType":2,"codec":"aac","decision":"transcode"}]}]}]}]}}"""
                        "/:/timeline" in urlStr && terminateNextTimeline.get() ->
                        """{"MediaContainer":{"size":0,"terminationCode":2006,"terminationText":"Stopped by server admin"}}"""
                    "/library/metadata/555" in urlStr ->
                        """{"MediaContainer":{"Metadata":[{
                            "ratingKey":"555","key":"/library/metadata/555","type":"episode","title":"Pilot","duration":2700000,
                            "Marker":[
                                {"id":10,"type":"intro","startTimeOffset":30000,"endTimeOffset":90000},
                                {"id":11,"type":"commercial","startTimeOffset":600000,"endTimeOffset":720000},
                                {"id":12,"type":"credits","startTimeOffset":2600000,"endTimeOffset":2700000,"final":true}
                            ],
                            "Media":[{"id":100,"bitrate":25000,"container":"mkv","Part":[{"id":200,"key":"/library/parts/200/file.mkv","file":"/media/tv/Show/S01E01.mkv","duration":2700000,"container":"mkv","Stream":[
                                {"id":1,"streamType":1,"codec":"hevc"},
                                {"id":2,"streamType":2,"codec":"truehd","channels":8,"languageCode":"eng"}
                            ]}]}]
                        }]}}"""
                    else -> """{"MediaContainer":{"size":0}}"""
                }
                val mediaType = if ("/download/file.mp4" in urlStr) "video/mp4" else "application/json"
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody(mediaType.toMediaType()))
                    .build()
            }
            .build(),
        )

        val secrets = InMemorySecretStore()
        secrets.setPlexConfig(
            PlexConfig(
                enabled = true,
                accountToken = "acct-tok",
                serverName = "HomeNAS",
                serverMachineId = "srv-machine-1",
                lanBaseUrls = listOf("https://192-168-0-50.abc.plex.direct:32400"),
                serverAccessToken = "srv-tok-1",
                ownerUserUuid = "u-admin",
                activeHomeUserUuid = "u-admin",
                clientIdentifier = "dialbird-test",
                preferredPlaybackMode = PlexPlaybackMode.FORCE_DIRECT_STREAM,
            ),
        )
        val uiFlow = MutableStateFlow(
            MainUiState(
                enabledModules = EnabledAppModules(iptvLive = false, plex = true),
                modulesConfigured = true,
                activeProfile = UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Default", plexHomeUserUuid = "u-admin"),
            ),
        )
        val ui = object : UiStateAccess {
            override val value: MainUiState get() = uiFlow.value
            override fun update(transform: (MainUiState) -> MainUiState) = uiFlow.update(transform)
        }
        val toasts = ToastController(scope, mainImmediate = testDispatcher)
        var closeSinglePlayerCount = 0
        var activeTargetRef: ActivePlaybackTarget? = null
        val customPlatform = object : PlexPlatform {
            override fun deviceModel(): String? = "Pixel9Pro"
            override fun platformName(): String = "Android TV"
            override fun platformVersion(): String = "14"
        }
        val controller = PlexController(
            parent = scope,
            ui = ui,
            host = object : PlexHost {
                override fun isHostForeground() = true
                override val activeCastTarget: ActivePlaybackTarget? = null
                override val pendingCastTarget: ActivePlaybackTarget? = null
                override fun castPositionMs() = 0L
                override fun slot0Status(): SlotPlaybackStatus? = SlotPlaybackStatus.READY
                override fun refreshActiveConfiguredSecrets() = Unit
                override fun cancelCastCredentialWarning() = Unit
                override fun disconnectCast() = Unit
                override fun openPlexPlayback(
                    item: PlexMediaItem,
                    nextEpisode: PlexMediaItem?,
                    episodeQueue: List<PlexMediaItem>,
                    startOver: Boolean,
                    modeOverride: PlexPlaybackMode?,
                    overrideStartPositionMs: Long,
                ) = Unit
            },
            playback = object : PlaybackHost {
                override val activeTarget: ActivePlaybackTarget? get() = activeTargetRef
                override fun isSinglePlayerOpen() = activeTargetRef != null
                override fun closeSinglePlayer() {
                    closeSinglePlayerCount++
                    activeTargetRef = null
                }
                override fun openChannelInSinglePlayer(channel: ChannelEntity, gameId: String?) = Unit
                override fun slot0PositionMs(): Long? = 120_000L
                override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) = Unit
            },
            platform = customPlatform,
            secretStore = secrets,
            dbProvider = { db },
            configMutex = Mutex(),
            toasts = toasts,
            strings = KeyTokenStrings,
            clientFactory = { PlexClient(IptvHttpClient(okClient)) },
            ioDispatcher = Dispatchers.IO,
            mainImmediate = testDispatcher,
            timelineHeartbeatIntervalMs = 20L,
        )

        try {
            controller.initializeFromStore()

            // P0-9: Commercial marker maps to MediaSegmentType.COMMERCIAL
            val segments = controller.markersToMediaSegments(
                listOf(
                    PlexMarker(id = 1L, type = "intro", startTimeOffsetMs = 10_000L, endTimeOffsetMs = 40_000L),
                    PlexMarker(id = 2L, type = "commercial", startTimeOffsetMs = 300_000L, endTimeOffsetMs = 360_000L),
                    PlexMarker(id = 3L, type = "credits", startTimeOffsetMs = 900_000L, endTimeOffsetMs = 960_000L),
                ),
            )
            assertEquals(3, segments.size)
            assertEquals(MediaSegmentType.INTRO, segments[0].type)
            assertEquals(MediaSegmentType.COMMERCIAL, segments[1].type)
            assertEquals(MediaSegmentType.OUTRO, segments[2].type)

            // P0-7: persistSelectedPartStreams issues PUT /library/parts/200
            val persisted = controller.persistSelectedPartStreams(
                partId = 200L,
                audioStreamId = 2L,
                subtitleStreamId = 0L,
                allParts = true,
            )
            assertTrue(persisted)
            val putReq = recorded.last { it.first == "PUT" }
            assertTrue(putReq.second.contains("/library/parts/200?"))
            assertTrue(putReq.second.contains("audioStreamID=2"))
            assertTrue(putReq.second.contains("subtitleStreamID=0"))
            assertTrue(putReq.second.contains("allParts=1"))
            assertEquals("Android TV", putReq.third["X-Plex-Platform"])
            assertEquals("14", putReq.third["X-Plex-Platform-Version"])
            assertEquals("Pixel9Pro", putReq.third["X-Plex-Device"])
            assertEquals("Dialbird (Pixel9Pro)", putReq.third["X-Plex-Device-Name"])
            assertEquals("player", putReq.third["X-Plex-Provides"])

            // P0-5: Plan Direct Stream #1, then replace with Plan #2 -> Plan #1 transcode session is torn down!
            val baseItem = PlexMediaItem(ratingKey = "555", key = "/library/metadata/555", type = "episode", title = "Pilot")
            val (item1, plan1) = controller.planPlayback(baseItem, modeOverride = PlexPlaybackMode.FORCE_DIRECT_STREAM)
            assertTrue(plan1.isDirectStream)
            assertTrue(plan1.playbackId.isNotBlank())
            assertEquals("Android TV", plan1.headers["X-Plex-Platform"])
            assertEquals("Dialbird (Pixel9Pro)", plan1.headers["X-Plex-Device-Name"])
            assertEquals(plan1.playbackId, plan1.headers["X-Plex-Playback-Id"])

            val (_, plan2) = controller.planPlayback(item1, modeOverride = PlexPlaybackMode.CONTROLLED_TRANSCODE)
            assertTrue(plan2.isTranscode)
            assertTrue(
                recorded.any {
                    it.first == "GET" && it.second.contains("/video/:/transcode/universal/stop?session=${plan1.sessionIdentifier}")
                },
            )

            // P0-3 + P0-5: Server-terminated timeline response surfaces toast, stops playback & transcode, queues ZERO offline retries!
            activeTargetRef = ActivePlaybackTarget.PlexItemTarget(item = item1, plan = plan2)
            terminateNextTimeline.set(true)
            controller.reportTimelineTransition(
                item = item1,
                sessionIdentifier = plan2.sessionIdentifier,
                state = "playing",
                positionMs = 120_000L,
                durationMs = 2_700_000L,
            )
            withTimeout(5_000L) {
                while (closeSinglePlayerCount == 0 || toasts.state.value == null) delay(15L)
            }
            assertEquals(1, closeSinglePlayerCount)
            assertTrue(toasts.state.value?.message?.contains("Stopped by server admin") == true)
            assertTrue(db.plexOfflineProgressOutboxDao().getPending().isEmpty())
            val termTlReq = recorded.last { "/:/timeline" in it.second }
            assertEquals("Android TV", termTlReq.third["X-Plex-Platform"])
            assertEquals("Dialbird (Pixel9Pro)", termTlReq.third["X-Plex-Device-Name"])
            assertEquals(plan2.playbackId, termTlReq.third["X-Plex-Playback-Id"])
            assertTrue(
                recorded.any {
                    it.first == "GET" && it.second.contains("/video/:/transcode/universal/stop?session=${plan2.sessionIdentifier}")
                },
            )

            // P0-5: Playback stop & disconnectPlex also tear down active transcode sessions
            terminateNextTimeline.set(false)
            val (_, plan3) = controller.planPlayback(item1, modeOverride = PlexPlaybackMode.CONTROLLED_TRANSCODE)
            controller.reportTimelineTransition(
                item = item1,
                sessionIdentifier = plan3.sessionIdentifier,
                state = "stopped",
                positionMs = 300_000L,
                durationMs = 2_700_000L,
            )
            withTimeout(5_000L) {
                while (recorded.none { "/video/:/transcode/universal/stop?session=${plan3.sessionIdentifier}" in it.second }) {
                    delay(15L)
                }
            }

            val (_, plan4) = controller.planPlayback(item1, modeOverride = PlexPlaybackMode.CONTROLLED_TRANSCODE)
            activeTargetRef = ActivePlaybackTarget.PlexItemTarget(item = item1, plan = plan4)
            controller.disconnectPlex()
            withTimeout(5_000L) {
                while (recorded.none { "/video/:/transcode/universal/stop?session=${plan4.sessionIdentifier}" in it.second }) {
                    delay(15L)
                }
            }
        } finally {
            withContext(NonCancellable) {
                controller.shutdownForModuleDisabled()
                scope.coroutineContext[Job]?.cancelAndJoin()
            }
            db.close()
            dir.deleteRecursively()
        }
    }

    private class HomePlatform : PlexPlatform {
        @Volatile var artworkToken: String? = null
        override fun clearPlexArtworkAuth() { artworkToken = null }
        override fun setPlexArtworkAuth(origin: ParsedHttpUrl, token: String) { artworkToken = token }
        override fun elapsedRealtime(): Long = 1_000L
    }

    private class HomeFixture(
        val controller: PlexController,
        val uiFlow: MutableStateFlow<MainUiState>,
        val ui: UiStateAccess,
        val secrets: InMemorySecretStore,
        val fakePlatform: HomePlatform,
        val requests: List<Pair<String, Map<String, String>>>,
    ) {
        // The controller's roster refresh may itself re-evaluate a profile. Wait for
        // that dispatch to complete before asserting that the session stayed open.
        suspend fun awaitPlexJobs() = withTimeout(5_000L) {
            val job = checkNotNull(controller.playbackPlanScope.coroutineContext[Job])
            while (true) {
                val children = job.children.toList()
                if (children.isEmpty()) break
                for (child in children) child.join()
            }
        }

        suspend fun activateProfile(profile: UserProfileEntity) {
            uiFlow.update { it.copy(activeProfile = profile) }
            controller.onAppProfileSwitched(profile)
        }

        suspend fun coldStart() {
            secrets.setPlexConfig(PlexConfig(
                enabled = true,
                clientIdentifier = "fixture-client",
                accountToken = "acct-owner",
                serverAccessToken = "srv-owner",
                serverMachineId = "srv-machine-1",
                lanBaseUrls = listOf("https://192-168-0-50.abc.plex.direct:32400"),
                ownerUserUuid = "u-admin",
                activeHomeUserUuid = "u-admin",
            ))
            controller.initializeFromStore()
            awaitPlexJobs()
            assertNull(ui.value.activeProfile.plexHomeUserUuid)
            assertTrue(ui.value.plex.homeSessionLocked)
            assertEquals(2, ui.value.plex.homeUsers.size)
            assertNull(controller.currentEndpoint)
            assertNull(fakePlatform.artworkToken)
            assertTrue(requests.none { "/identity" in it.first || "/hubs" in it.first })
        }
    }

    private suspend fun withPlexHomeController(
        managedUserReplyUuid: String = "u-kids",
        onRoster: () -> Unit = {},
        exercise: suspend HomeFixture.() -> Unit,
    ) {
        val (db, dir) = createTempDb()
        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        val (okClient, requests) = buildPlexMockOkHttp(
            failHomeSwitchWithoutPin = true,
            managedUserReplyUuid = managedUserReplyUuid,
            onRoster = onRoster,
        )
        val secrets = InMemorySecretStore()
        val uiFlow = MutableStateFlow(
            MainUiState(
                enabledModules = EnabledAppModules(iptvLive = false, plex = true),
                modulesConfigured = true,
            ),
        )
        val ui = object : UiStateAccess {
            override val value: MainUiState get() = uiFlow.value
            override fun update(transform: (MainUiState) -> MainUiState) = uiFlow.update(transform)
        }
        val fakePlatform = HomePlatform()
        val controller = PlexController(
            parent = scope,
            ui = ui,
            host = object : PlexHost {
                override fun isHostForeground() = true
                override val activeCastTarget: ActivePlaybackTarget? = null
                override val pendingCastTarget: ActivePlaybackTarget? = null
                override fun castPositionMs() = 0L
                override fun slot0Status(): SlotPlaybackStatus? = null
                override fun refreshActiveConfiguredSecrets() = Unit
                override fun cancelCastCredentialWarning() = Unit
                override fun disconnectCast() = Unit
                override fun openPlexPlayback(
                    item: PlexMediaItem,
                    nextEpisode: PlexMediaItem?,
                    episodeQueue: List<PlexMediaItem>,
                    startOver: Boolean,
                    modeOverride: PlexPlaybackMode?,
                    overrideStartPositionMs: Long,
                ) = Unit
            },
            playback = object : PlaybackHost {
                override val activeTarget: ActivePlaybackTarget? = null
                override fun isSinglePlayerOpen() = false
                override fun closeSinglePlayer() = Unit
                override fun openChannelInSinglePlayer(channel: ChannelEntity, gameId: String?) = Unit
                override fun slot0PositionMs(): Long? = null
                override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) = Unit
            },
            platform = fakePlatform,
            secretStore = secrets,
            dbProvider = { db },
            configMutex = Mutex(),
            toasts = ToastController(scope, mainImmediate = testDispatcher),
            strings = KeyTokenStrings,
            clientFactory = { PlexClient(IptvHttpClient(okClient)) },
            ioDispatcher = Dispatchers.IO,
            mainImmediate = testDispatcher,
            pinPollIntervalMs = 10L,
        )

        try {
            HomeFixture(controller, uiFlow, ui, secrets, fakePlatform, requests).exercise()
        } finally {
            withContext(NonCancellable) {
                controller.shutdownForModuleDisabled()
                scope.coroutineContext[Job]?.cancelAndJoin()
            }
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun concurrentHomeRosterRequestsShareOneCallAndAllowLaterRefresh() = runBlocking {
        val calls = AtomicInteger()
        val started = CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        withPlexHomeController(onRoster = {
            if (calls.incrementAndGet() == 2) {
                started.complete(Unit)
                check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
            }
        }) {
            coldStart()
            assertEquals(1, calls.get())
            try {
                controller.loadHomeUsers()
                withTimeout(5_000L) { started.await() }
                repeat(5) { controller.loadHomeUsers() }
            } finally {
                release.countDown()
            }
            awaitPlexJobs()
            assertEquals(2, calls.get())
            controller.loadHomeUsers()
            awaitPlexJobs()
            assertEquals(3, calls.get())
            assertTrue(ui.value.plex.homeSessionLocked)
        }
    }

    @Test
    fun authorizedParentCanChangeHomeUserUntilRelocked() = runBlocking {
        withPlexHomeController {
            coldStart()
            val bound = UserProfileEntity(id = "bound", name = "Bound", plexHomeUserUuid = "u-kids")
            uiFlow.update { it.copy(activeProfile = bound, parent = it.parent.copy(enabled = true, unlocked = true)) }
            assertTrue(controller.switchHomeUser("u-admin", "1234"))
            awaitPlexJobs()
            assertTrue(ui.value.plex.hubs.isNotEmpty())
            uiFlow.update { it.copy(parent = it.parent.copy(unlocked = false)) }
            controller.onParentAccessRevoked()
            awaitPlexJobs()
            assertTrue(ui.value.plex.homeSessionLocked)
            assertTrue(ui.value.plex.hubs.isEmpty())
            assertNull(fakePlatform.artworkToken)
            assertNull(controller.raceEndpoints(forceRefresh = false))
            assertFalse(controller.switchHomeUser("u-admin", "1234"))
        }
    }

    @Test
    fun explicitOwnerUnlockLoadsColdLibraryAndSurvivesSameProcessHydration() = runBlocking {
        withPlexHomeController {
            coldStart()
            assertTrue(controller.switchHomeUser("u-admin", "1234"))
            awaitPlexJobs()
            assertEquals("Noah", ui.value.plex.activeHomeUserTitle)
            assertTrue(ui.value.plex.hubs.isNotEmpty())
            assertEquals("admin-tok-99", fakePlatform.artworkToken)
            controller.initializeFromStore()
            awaitPlexJobs()
            assertFalse(ui.value.plex.homeSessionLocked)
            assertNotNull(controller.currentEndpoint)
            assertEquals(2, ui.value.plex.sections.size)
            assertNull(ui.value.plex.errorMessage)
            assertTrue(requests.any { "/hubs" in it.first && it.second["X-Plex-Token"] == "admin-tok-99" })
        }
    }

    @Test
    fun manualHomeUnlockOnColdLaunchSurvivesRouteAndRosterRefreshOnlyForThatProfile() = runBlocking {
        withPlexHomeController {
            coldStart()
            assertTrue(controller.switchHomeUser("u-kids", "1234"))
            awaitPlexJobs()
            assertEquals("u-kids", ui.value.plex.activeHomeUserUuid)
            assertFalse(ui.value.plex.homeSessionLocked)
            assertEquals("srv-machine-1", controller.currentEndpoint?.machineIdentifier)
            assertEquals(PlexRouteTier.LAN_HTTP, ui.value.plex.activeRouteTier)
            assertEquals("kids-tok-77", fakePlatform.artworkToken)
            assertEquals(2, ui.value.plex.sections.size)
            assertTrue(ui.value.plex.hubs.any { row -> row.items.any { it.ratingKey == "555" } })
            assertNull(ui.value.plex.errorMessage)

            val beforeRefresh = requests.size
            controller.loadHomeUsers()
            awaitPlexJobs()
            assertTrue(requests.drop(beforeRefresh).any { "/home/users" in it.first })
            assertFalse(ui.value.plex.homeSessionLocked)
            assertNotNull(controller.raceEndpoints(forceRefresh = true))
            controller.loadHomeHubs(forceRefresh = true)
            awaitPlexJobs()
            val refresh = requests.drop(beforeRefresh)
            assertTrue(refresh.any { "/identity" in it.first })
            assertTrue(refresh.any { "/hubs" in it.first })
            assertTrue(ui.value.plex.hubs.isNotEmpty())
            assertTrue(requests.filter { "/hubs" in it.first || "/library/sections" in it.first }
                .all { it.second["X-Plex-Token"] == "kids-tok-77" })

            // Publish the profile first, just as ProfileController does. A cached route
            // must not bridge the interval before onAppProfileSwitched clears the old UI.
            val guest = UserProfileEntity(id = "second-guest", name = "Guest")
            val beforeGuest = requests.size
            uiFlow.update { it.copy(activeProfile = guest) }
            assertNull(controller.raceEndpoints(forceRefresh = false))
            controller.onAppProfileSwitched(guest)
            controller.loadHomeHubs(forceRefresh = true)
            awaitPlexJobs()
            assertTrue(ui.value.plex.homeSessionLocked)
            assertTrue(ui.value.plex.hubs.isEmpty())
            assertTrue(ui.value.plex.sections.isEmpty())
            assertNull(fakePlatform.artworkToken)
            assertNull(controller.raceEndpoints(forceRefresh = true))
            assertTrue(requests.drop(beforeGuest).none { "/identity" in it.first || "/hubs" in it.first })
        }
    }

    @Test
    fun manualHomeUnlockRejectsAResponseForAnotherUserWithoutChangingCredentials() = runBlocking {
        withPlexHomeController(managedUserReplyUuid = "u-admin") {
            coldStart()
            val locked = secrets.getPlexConfig()
            assertFalse(controller.switchHomeUser("u-kids", "1234"))
            awaitPlexJobs()
            assertTrue(requests.any { "/home/users/u-kids/switch" in it.first })
            assertEquals(locked, secrets.getPlexConfig())
            assertTrue(ui.value.plex.homeSessionLocked)
            assertTrue(ui.value.plex.activeHomeUserUuid.isBlank())
            assertNull(fakePlatform.artworkToken)
            assertNull(controller.raceEndpoints(forceRefresh = true))
            assertTrue(requests.none { "/identity" in it.first || "/hubs" in it.first })
        }
    }

    @Test
    fun plexHomeIsolationFailsClosedOnUnboundAndFailedTokenProfileSwitch() = runBlocking {
        withPlexHomeController {
            // Strict token lookup MUST fail closed when a non-owner Home user lacks a cached token
            val strictCfg = PlexConfig(
                enabled = true,
                accountToken = "acct-owner",
                serverAccessToken = "srv-owner",
                ownerUserUuid = "u-admin",
                activeHomeUserUuid = "u-kids",
                homeUserTokens = mapOf("u-admin" to "tok-admin"),
            )
            assertEquals("", strictCfg.effectiveTokenForUser("u-kids", strict = true))
            assertEquals("", strictCfg.effectiveTokenForUser(strict = true))
            assertEquals("", strictCfg.copy(activeHomeUserUuid = "").effectiveTokenForUser(strict = true))
            assertEquals("tok-admin", strictCfg.effectiveTokenForUser("u-admin", strict = true))
            // P1-09: Non-owner Home users must fail closed without falling back to owner tokens
            assertEquals("", strictCfg.effectiveTokenForUser("u-kids"))
            assertEquals("", strictCfg.effectiveTokenForUser("u-kids", strict = false))

            // Sign in as User A (u-admin) and verify hubs/sections/artwork are populated
            controller.startPinAuth()
            withTimeout(5_000L) {
                uiFlow.first {
                    check(it.plex.errorMessage == null) { "Plex sign-in failed before loading Home: ${it.plex.errorMessage}" }
                    it.plex.isConfigured && it.plex.hubs.isNotEmpty() && it.plex.sections.isNotEmpty()
                }
            }
            assertEquals("u-admin", ui.value.plex.activeHomeUserUuid)
            assertNotNull(fakePlatform.artworkToken)
            val ownerCatalog = ui.value.plex

            // Switch to an unbound local profile (plexHomeUserUuid = null) -> clears active Home user, hubs, artwork & locks session
            activateProfile(
                UserProfileEntity(
                    id = "prof-unbound",
                    name = "Guest",
                    plexHomeUserUuid = null,
                ),
            )
            assertEquals("", ui.value.plex.activeHomeUserUuid)
            assertEquals("", secrets.getPlexConfig().activeHomeUserUuid)
            assertTrue(ui.value.plex.hubs.isEmpty())
            assertTrue(ui.value.plex.sections.isEmpty())
            assertTrue(ui.value.plex.sectionItems.isEmpty())
            assertNull(ui.value.plex.detailItem)
            assertTrue(ui.value.plex.searchResults.isEmpty())
            assertTrue(ui.value.plex.homeSessionLocked)
            assertNull(fakePlatform.artworkToken)

            // Hydrating the unbound saved Home must reject previously cached owner rows.
            uiFlow.update { it.copy(plex = ownerCatalog.copy(homeSessionLocked = false)) }
            controller.initializeFromStore()
            assertTrue(ui.value.plex.homeSessionLocked)
            assertTrue(ui.value.plex.hubs.isEmpty())
            assertNull(fakePlatform.artworkToken)

            // Switch back to u-admin first, then switch to PIN-protected u-kids without a PIN (fails online, no cached token)
            activateProfile(
                UserProfileEntity(id = "prof-admin", name = "Noah", plexHomeUserUuid = "u-admin"),
            )
            assertEquals("u-admin", ui.value.plex.activeHomeUserUuid)
            withTimeout(5_000L) {
                uiFlow.first { it.plex.hubs.isNotEmpty() }
            }

            // A managed user's missing token must also invalidate rows already visible to a live controller.
            val ownerConfig = secrets.getPlexConfig()
            secrets.setPlexConfig(ownerConfig.copy(activeHomeUserUuid = "u-kids"))
            controller.loadHomeHubs(forceRefresh = true)
            withTimeout(5_000L) { uiFlow.first { it.plex.homeSessionLocked } }
            assertTrue(ui.value.plex.hubs.isEmpty())
            assertTrue(ui.value.plex.sections.isEmpty())
            assertNull(fakePlatform.artworkToken)
            secrets.setPlexConfig(ownerConfig)

            activateProfile(
                UserProfileEntity(id = "prof-kids", name = "Kids", plexHomeUserUuid = "u-kids"),
            )
            // Must fail closed: zero lingering u-admin identity, hubs, or artwork token!
            assertEquals("", ui.value.plex.activeHomeUserUuid)
            assertEquals("", secrets.getPlexConfig().activeHomeUserUuid)
            assertTrue(ui.value.plex.hubs.isEmpty())
            assertTrue(ui.value.plex.sections.isEmpty())
            assertTrue(ui.value.plex.homeSessionLocked)
            assertNull(fakePlatform.artworkToken)
            assertFalse(ui.value.plex.errorMessage.isNullOrBlank())
        }
    }

    @Test
    fun vodDownloadControllerScopedIdsAndReplacementSafeJobCleanup() = runBlocking {
        val (db, dir) = createTempDb()
        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        val dlDir = File(dir, "dl").apply { mkdirs() }
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        val releaseSecond = CompletableDeferred<Unit>()
        val callCount = AtomicInteger(0)

        val fakeManager = VodDownloadManager(
            dao = db.vodDownloadDao(),
            downloadsDir = dlDir.absolutePath.toPath(),
            streamOpener = { _, _, _, _ ->
                val idx = callCount.incrementAndGet()
                val buf = Buffer().writeUtf8("PAYLOAD_$idx")
                if (idx == 1) {
                    firstStarted.complete(Unit)
                    try {
                        releaseFirst.await()
                    } catch (t: Throwable) {
                        throw t
                    }
                } else {
                    secondStarted.complete(Unit)
                    releaseSecond.await()
                }
                HttpBufferedResponse(
                    source = buf,
                    code = 200,
                    finalUrl = "https://203.0.113.10/movie.mp4",
                    contentLength = buf.size,
                )
            },
        )
        val uiFlow = MutableStateFlow(
            MainUiState(
                enabledModules = EnabledAppModules(iptvLive = true, iptvVod = true, plex = true),
                modulesConfigured = true,
            ),
        )
        val ui = object : UiStateAccess {
            override val value: MainUiState get() = uiFlow.value
            override fun update(transform: (MainUiState) -> MainUiState) = uiFlow.update(transform)
        }
        val controller = VodDownloadController(
            parent = scope,
            ui = ui,
            dbProvider = { db },
            secretStore = InMemorySecretStore(),
            httpClient = IptvHttpClient(),
            platform = object : VodDownloadPlatformHost {
                override fun downloadsDirPath(): String = dlDir.absolutePath
            },
            toasts = ToastController(scope, mainImmediate = testDispatcher),
            playback = object : PlaybackHost {
                override val activeTarget: ActivePlaybackTarget? = null
                override fun isSinglePlayerOpen() = false
                override fun closeSinglePlayer() = Unit
                override fun openChannelInSinglePlayer(channel: ChannelEntity, gameId: String?) = Unit
                override fun slot0PositionMs(): Long? = null
                override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) = Unit
            },
            openOfflineFile = {},
            ioDispatcher = Dispatchers.IO,
            mainImmediate = testDispatcher,
            managerOverride = fakeManager,
        )

        try {
            // 1. Scoped IDs isolate sources/servers/users
            val iptvA = controller.buildScopedIptvDownloadId("default", "src-a", "iptv_movie", "100")
            val iptvB = controller.buildScopedIptvDownloadId("default", "src-b", "iptv_movie", "100")
            assertNotEquals(iptvA, iptvB)
            val plexA = controller.buildScopedPlexDownloadId("default", "mach-1", "u-1", "plex_movie", "42")
            val plexB = controller.buildScopedPlexDownloadId("default", "mach-2", "u-1", "plex_movie", "42")
            val plexC = controller.buildScopedPlexDownloadId("default", "mach-1", "u-2", "plex_movie", "42")
            assertNotEquals(plexA, plexB)
            assertNotEquals(plexA, plexC)

            // 2. Replacement-safe startDownloadJob: old job's finally must NOT remove new replacement job!
            val item = VodCatalogItem(
                id = "999",
                sourceId = "src-a",
                kind = VodKind.MOVIE,
                title = "Scoped Movie",
                categoryId = "cat-action",
                categoryName = "Action",
                streamRef = "https://203.0.113.10/movie.mp4",
            )
            val id1 = controller.enqueueIptvVodDownload(
                item = item,
                resolvedRequest = ResolvedPlaybackRequest(
                    url = "https://203.0.113.10/movie.mp4",
                    userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
                ),
            )
            assertEquals(iptvA.replace("100", "999"), id1)
            withTimeout(5_000L) { firstStarted.await() }
            val job1 = controller.activeJobForTest(id1)!!

            // Enqueue duplicate tap for the exact same downloadId while job1 is running:
            // VM-L-10 short-circuits without cancelling or restarting the active job.
            val id2 = controller.enqueueIptvVodDownload(
                item = item,
                resolvedRequest = ResolvedPlaybackRequest(
                    url = "https://203.0.113.10/movie.mp4",
                    userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
                ),
            )
            assertEquals(id1, id2)
            val job2 = controller.activeJobForTest(id1)!!
            assertTrue(job1 === job2)
            assertEquals(1, callCount.get())

            releaseFirst.complete(Unit)
            withTimeout(5_000L) { job1.join() }
            assertNull(controller.activeJobForTest(id1))
            assertEquals(1, callCount.get())

            // A distinct item enqueues and cleans up its active job cleanly after completion.
            val id3 = controller.enqueueIptvVodDownload(
                item = item.copy(id = "998", title = "Scoped Movie 2"),
                resolvedRequest = ResolvedPlaybackRequest(
                    url = "https://203.0.113.10/movie2.mp4",
                    userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
                ),
            )
            assertNotEquals(id1, id3)
            withTimeout(5_000L) { secondStarted.await() }
            val job3 = controller.activeJobForTest(id3)!!
            assertFalse(job1 === job3)
            releaseSecond.complete(Unit)
            withTimeout(5_000L) { job3.join() }
            assertNull(controller.activeJobForTest(id3))
        } finally {
            releaseFirst.cancel()
            releaseSecond.cancel()
            withContext(NonCancellable) {
                controller.onCleared()
                scope.coroutineContext[Job]?.cancelAndJoin()
            }
            db.close()
            dir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // L225: disconnectPlex converts multi-part movie position to title time
    // -------------------------------------------------------------------------
    @Test
    fun l225_disconnectPlexReportsTitleTimeAcrossMultiPartMovie() = runBlocking {
        val (db, dir) = createTempDb()
        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        val recorded = CopyOnWriteArrayList<Triple<String, String, Map<String, String>>>()
        val fakeDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("192.168.0.51"))
        }
        val okClient = IptvHttpClient.createGuardedClient(upstreamDns = fakeDns, defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val hdrs = req.headers.names().associateWith { req.header(it).orEmpty() }
                val urlStr = req.url.toString()
                recorded.add(Triple(req.method, urlStr, hdrs))
                val body = when {
                    "/identity" in urlStr ->
                        """{"MediaContainer":{"machineIdentifier":"srv-machine-1","version":"1.41.0"}}"""
                    "/video/:/transcode/universal/decision" in urlStr ->
                        """{"MediaContainer":{"generalDecisionCode":1001,"mdeDecisionCode":1001,"transcodeDecisionCode":1001,"Metadata":[{"Media":[{"container":"mpegts","bitrate":15000,"Part":[{"Stream":[{"streamType":1,"codec":"hevc","decision":"copy"},{"streamType":2,"codec":"aac","decision":"transcode"}]}]}]}]}}"""
                    "/library/metadata/777" in urlStr ->
                        """{"MediaContainer":{"Metadata":[{
                            "ratingKey":"777","key":"/library/metadata/777","type":"movie","title":"Epic Parted Film","duration":2500000,
                            "Media":[{"id":101,"bitrate":15000,"container":"mkv","Part":[
                                {"id":201,"key":"/library/parts/201/file1.mkv","duration":1000000,"container":"mkv"},
                                {"id":202,"key":"/library/parts/202/file2.mkv","duration":1500000,"container":"mkv"}
                            ]}]
                        }]}}"""
                    else -> """{"MediaContainer":{"size":0}}"""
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

        val secrets = InMemorySecretStore()
        secrets.setPlexConfig(
            PlexConfig(
                enabled = true,
                accountToken = "acct-tok",
                serverName = "HomeNAS",
                serverMachineId = "srv-machine-1",
                lanBaseUrls = listOf("https://192-168-0-51.abc.plex.direct:32400"),
                serverAccessToken = "srv-tok-1",
                ownerUserUuid = "u-admin",
                activeHomeUserUuid = "u-admin",
                clientIdentifier = "dialbird-test",
                preferredPlaybackMode = PlexPlaybackMode.FORCE_DIRECT_STREAM,
            ),
        )
        val uiFlow = MutableStateFlow(
            MainUiState(
                enabledModules = EnabledAppModules(iptvLive = false, plex = true),
                modulesConfigured = true,
                activeProfile = UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Default", plexHomeUserUuid = "u-admin"),
            ),
        )
        val ui = object : UiStateAccess {
            override val value: MainUiState get() = uiFlow.value
            override fun update(transform: (MainUiState) -> MainUiState) = uiFlow.update(transform)
        }
        var activeTargetRef: ActivePlaybackTarget? = null
        val controller = PlexController(
            parent = scope,
            ui = ui,
            host = object : PlexHost {
                override fun isHostForeground() = true
                override val activeCastTarget: ActivePlaybackTarget? = null
                override val pendingCastTarget: ActivePlaybackTarget? = null
                override fun castPositionMs() = 0L
                override fun slot0Status(): SlotPlaybackStatus? = SlotPlaybackStatus.READY
                override fun refreshActiveConfiguredSecrets() = Unit
                override fun cancelCastCredentialWarning() = Unit
                override fun disconnectCast() = Unit
                override fun openPlexPlayback(
                    item: PlexMediaItem,
                    nextEpisode: PlexMediaItem?,
                    episodeQueue: List<PlexMediaItem>,
                    startOver: Boolean,
                    modeOverride: PlexPlaybackMode?,
                    overrideStartPositionMs: Long,
                ) = Unit
            },
            playback = object : PlaybackHost {
                override val activeTarget: ActivePlaybackTarget? get() = activeTargetRef
                override fun isSinglePlayerOpen() = activeTargetRef != null
                override fun closeSinglePlayer() { activeTargetRef = null }
                override fun openChannelInSinglePlayer(channel: ChannelEntity, gameId: String?) = Unit
                // Part-local position 200,000 ms inside Part 2 (startMs = 1,000,000 ms) -> title time 1,200,000 ms!
                override fun slot0PositionMs(): Long? = 200_000L
                override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) = Unit
            },
            platform = object : PlexPlatform {},
            secretStore = secrets,
            dbProvider = { db },
            configMutex = Mutex(),
            toasts = ToastController(scope, mainImmediate = testDispatcher),
            strings = KeyTokenStrings,
            clientFactory = { PlexClient(IptvHttpClient(okClient)) },
            ioDispatcher = Dispatchers.IO,
            mainImmediate = testDispatcher,
            timelineHeartbeatIntervalMs = 20L,
        )

        try {
            controller.initializeFromStore()
            val multiPartItem = PlexMediaItem(
                ratingKey = "777",
                key = "/library/metadata/777",
                type = "movie",
                title = "Epic Parted Film",
                durationMs = 2_500_000L,
                media = listOf(
                    PlexMediaVersion(
                        id = 101L,
                        parts = listOf(
                            PlexMediaPart(id = 201L, key = "/library/parts/201/file1.mkv", durationMs = 1_000_000L),
                            PlexMediaPart(id = 202L, key = "/library/parts/202/file2.mkv", durationMs = 1_500_000L),
                        ),
                    ),
                ),
            )
            val (resolvedItem, plan) = controller.planPlayback(
                multiPartItem,
                part = multiPartItem.media[0].parts[1],
                positionForItem = { 1_200_000L },
            )
            assertEquals(PlexPartSpan(mediaId = 101L, partId = 202L, startMs = 1_000_000L, durationMs = 1_500_000L, totalMs = 2_500_000L), plan.partSpan)
            activeTargetRef = ActivePlaybackTarget.PlexItemTarget(item = resolvedItem, plan = plan)

            controller.disconnectPlex()
            withTimeout(5_000L) {
                while (recorded.none { "/:/timeline" in it.second && "state=stopped" in it.second }) {
                    delay(15L)
                }
            }
            val stoppedUrl = recorded.last { "/:/timeline" in it.second && "state=stopped" in it.second }.second
            assertTrue("Expected title-time time=1200000 in stopped timeline, got: $stoppedUrl", "time=1200000" in stoppedUrl)
        } finally {
            withContext(NonCancellable) {
                controller.shutdownForModuleDisabled()
                scope.coroutineContext[Job]?.cancelAndJoin()
            }
            okClient.shutdownForTest()
            db.close()
            dir.deleteRecursively()
        }
    }
}
