package com.dialbird.app

import com.dialbird.app.cast.CastConnectionState
import com.dialbird.app.data.config.BackupPlaybackSettings
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.CustomSeedImporter
import com.dialbird.app.data.config.CustomSeedRecoveryStore
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.JellyfinSecretStore
import com.dialbird.app.data.config.ModuleGatingPolicy
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexDownloadMode
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.PlexSecretStore
import com.dialbird.app.data.config.PlexSmbPathMapping
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SmbDvrSecretStore
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.TmdbSecretStore
import com.dialbird.app.data.config.UserSyncRepository
import com.dialbird.app.data.config.UserSyncSecretStore
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.PlexDownloadRuleEntity
import com.dialbird.app.data.db.PlexOfflineProgressOutboxEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinLibraryView
import com.dialbird.app.jellyfin.JellyfinPlaybackPlan
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.MultiViewBudget
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.StreamFormat
import com.dialbird.app.player.TrackType
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexMediaVersion
import com.dialbird.app.plex.PlexPlaybackPlan
import com.dialbird.app.recording.Recording
import com.dialbird.app.sports.EspnFetchSnapshot
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.GameFeedOption
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.vm.core.CastBridge
import com.dialbird.app.vm.core.CastStoreOps
import com.dialbird.app.vm.core.DvrPlatform
import com.dialbird.app.vm.core.EspnFetcher
import com.dialbird.app.vm.core.JvmDvrPlatform
import com.dialbird.app.vm.core.JvmStorePlatformHost
import com.dialbird.app.vm.core.PlexPlatform
import com.dialbird.app.vm.core.StorePlatformHost
import com.dialbird.app.vm.core.VodDownloadPlatformHost
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodDetailInfo
import com.dialbird.app.vod.VodEpisodeItem
import com.dialbird.app.vod.VodKind
import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class DialbirdV340AuditRemediationCoreVmTest {

    private val mainExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dialbird-audit-corevm-main").apply { isDaemon = true }
    }
    private val testDispatcher = mainExecutor.asCoroutineDispatcher()
    private val trackedOkHttpClients = CopyOnWriteArrayList<OkHttpClient>()

    private fun trackOkClient(client: OkHttpClient): OkHttpClient = client.also { trackedOkHttpClients.add(it) }

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @AfterTest
    fun tearDown() {
        trackedOkHttpClients.forEach { it.shutdownForTest() }
        trackedOkHttpClients.clear()
        Dispatchers.resetMain()
        runCatching { testDispatcher.close() }
        mainExecutor.shutdownNow()
    }

    private data class OpenedCall(
        val slotId: Int,
        val request: ResolvedPlaybackRequest,
        val config: SlotPlaybackConfig,
    )

    private class FakePlaybackEngine : PlaybackEngine {
        val openedCalls = CopyOnWriteArrayList<OpenedCall>()
        val releasedSlots = CopyOnWriteArrayList<Int>()
        @Volatile var slot0PositionMs: Long = 0L
        @Volatile var slot0DurationMs: Long = 0L
        private val listeners = CopyOnWriteArrayList<PlaybackEngineListener>()
        private val handles = ConcurrentHashMap<Int, FakeSlotHandle>()
        private val _slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
        private val nextPrepGen = AtomicLong(1L)
        override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots.asStateFlow()

        override fun acquireSlot(slotId: Int): PlayerSlotHandle =
            handles.computeIfAbsent(slotId) { FakeSlotHandle(slotId) }

        override fun releaseSlot(slotId: Int) {
            handles.remove(slotId)
            releasedSlots.add(slotId)
            _slots.update { it - slotId }
            listeners.forEach { it.onPoolChanged() }
        }

        override fun setFocusedAudioSlot(slotId: Int) = Unit
        override fun supportsSoftwareVideoDecoder(): Boolean = false
        override fun recommendedMaxMultiViewSlots(): Int = 4
        override fun addListener(listener: PlaybackEngineListener) { listeners.addIfAbsent(listener) }
        override fun removeListener(listener: PlaybackEngineListener) { listeners.remove(listener) }

        private inner class FakeSlotHandle(private val slotId: Int) : PlayerSlotHandle {
            override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {
                openedCalls.add(OpenedSlotCallCompat(slotId, request, config).toOpenedCall())
                val gen = nextPrepGen.getAndIncrement()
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
                            prepGen = gen,
                            currentStreamUrl = request.url,
                            hasMediaItem = true,
                            hasMediaSession = config.enableMediaSession,
                        )
                    )
                }
                listeners.forEach {
                    it.onPoolChanged()
                    it.onPlaybackActivityChanged()
                    it.onPlaybackStatusChanged(slotId, SlotPlaybackStatus.READY)
                }
            }

            override fun play() = Unit
            override fun pause() = Unit
            override fun seekTo(positionMs: Long) { if (slotId == 0) slot0PositionMs = positionMs }
            override fun stop() {
                _slots.update { cur ->
                    val existing = cur[slotId] ?: return@update cur
                    cur + (slotId to existing.copy(playWhenReady = false, isPlaying = false, status = SlotPlaybackStatus.IDLE))
                }
                listeners.forEach { it.onPlaybackActivityChanged() }
            }
            override fun setVolume(volume: Float) = Unit
            override fun setPlaybackSpeed(speed: Float) = Unit
            override fun setAudioDelayMs(delayMs: Long) = Unit
            override fun setLoudnessMode(mode: BroadcastLoudnessMode) = Unit
            override fun selectTrack(type: TrackType, trackId: String?) = Unit
            override fun setVideoDecoderOverride(mode: VideoDecoderMode?) = Unit
            override fun snapshotDiagnostics(): StreamDiagnosticsSnapshot = StreamDiagnosticsSnapshot.EMPTY
            override fun currentPositionMs(): Long? = if (slotId == 0) slot0PositionMs else null
            override fun durationMs(): Long? = if (slotId == 0) slot0DurationMs else null
        }
    }

    private data class OpenedSlotCallCompat(
        val slotId: Int,
        val request: ResolvedPlaybackRequest,
        val config: SlotPlaybackConfig,
    ) {
        fun toOpenedCall() = OpenedCall(slotId, request, config)
    }

    private fun jsonResponse(request: Request, code: Int, jsonBody: String): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("OK")
            .body(jsonBody.toResponseBody("application/json".toMediaType()))
            .build()

    private fun noOpEspn(): EspnFetcher = EspnFetcher { _, _, _, _, _ ->
        EspnFetchSnapshot(
            scoreboardEventsByLeague = emptyMap(),
            teamSchedules = emptyMap(),
            allEvents = emptyList(),
            scoresStale = false,
            lastSuccessEpochSec = 0.0,
        )
    }

    private fun fullModulesPrefs(): InMemoryPreferencesStore = InMemoryPreferencesStore().also { prefs ->
        ModuleGatingPolicy.persistModules(
            prefs,
            EnabledAppModules(
                iptvLive = true,
                sportsHub = true,
                dvrRecordings = true,
                iptvVod = true,
                jellyfin = true,
                plex = true,
            ),
            configured = true,
        )
    }

    private suspend fun withStore(
        prefs: InMemoryPreferencesStore = fullModulesPrefs(),
        secretStore: SourceSecretProvider = InMemorySecretStore(),
        smbSecretStore: SmbDvrSecretStore = (secretStore as? SmbDvrSecretStore) ?: InMemorySecretStore(),
        jellyfinSecretStore: JellyfinSecretStore = (secretStore as? JellyfinSecretStore) ?: InMemorySecretStore(),
        plexSecretStore: PlexSecretStore = (secretStore as? PlexSecretStore) ?: InMemorySecretStore(),
        httpClient: IptvHttpClient? = null,
        storePlatform: StorePlatformHost = JvmStorePlatformHost(),
        dvrPlatform: DvrPlatform? = null,
        plexPlatform: PlexPlatform? = null,
        vodDownloadPlatform: VodDownloadPlatformHost? = null,
        castBridgeFactory: (CastStoreOps) -> CastBridge = { CastBridge.NoOp },
        autoStartStartupLoads: Boolean = false,
        initialCustomSeedPresent: Boolean = false,
        runCustomSeedBootstrap: (suspend () -> CustomSeedBootstrapResult)? = null,
        seedDb: suspend (DialbirdDatabase) -> Unit = {},
        block: suspend (DialbirdStore, DialbirdDatabase, FakePlaybackEngine) -> Unit,
    ) {
        val dir: File = Files.createTempDirectory("dialbird-audit-corevm-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(dir.resolve("dialbird.db"))
        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        val engine = FakePlaybackEngine()
        var store: DialbirdStore? = null
        val effectiveHttp = httpClient ?: IptvHttpClient(
            trackOkClient(OkHttpClient.Builder().addInterceptor { throw IOException("Offline test") }.build()),
        )
        try {
            seedDb(db)
            val defaultDlDir = dir.resolve("downloads").apply { mkdirs() }
            val resolvedVodDownloadPlatform = vodDownloadPlatform ?: object : VodDownloadPlatformHost {
                override fun downloadsDirPath(): String = defaultDlDir.absolutePath
                override fun isWifiConnected(): Boolean = true
                override fun maxOfflineStorageBytes(): Long = 50_000_000L
                override fun deleteLocalFile(path: String): Boolean = File(path).delete()
            }
            val created = DialbirdStore(
                parentScope = scope,
                prefs = prefs,
                parental = ParentalControls(prefs),
                secretStore = secretStore,
                smbSecretStore = smbSecretStore,
                jellyfinSecretStore = jellyfinSecretStore,
                plexSecretStore = plexSecretStore,
                dbProvider = { db },
                playbackEngine = engine,
                storePlatform = storePlatform,
                dvrPlatform = dvrPlatform,
                plexPlatform = plexPlatform,
                vodDownloadPlatform = resolvedVodDownloadPlatform,
                espnFetcher = noOpEspn(),
                httpClient = effectiveHttp,
                castBridgeFactory = castBridgeFactory,
                ioDispatcher = Dispatchers.IO,
                defaultDispatcher = Dispatchers.Default,
                mainImmediate = testDispatcher,
                autoStartStartupLoads = autoStartStartupLoads,
                initialCustomSeedPresent = initialCustomSeedPresent,
                runCustomSeedBootstrap = runCustomSeedBootstrap,
            ).also { store = it }
            withContext(testDispatcher) {
                block(created, db, engine)
            }
        } finally {
            closeDatabaseAfterWork(
                scope = scope,
                db = db,
                store = store,
                onBeforeJoin = { withContext(testDispatcher) { store?.onCleared() } },
            )
            dir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // D08: Xtream password change must not be treated as sameXtream
    // -------------------------------------------------------------------------

    @Test
    fun d08_saveSourceAndSyncPasswordChangeUpdatesSecretsAndClearsOldEpgValidators() = runBlocking {
        val secretStore = InMemorySecretStore()
        val initialSource = PlaylistSourceEntity(
            id = "src-xt",
            name = "Xtream Primary",
            sourceType = SourceType.XTREAM.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            maxConnections = 2,
            providerConnectionLimit = 5,
            epgEtag = "\"etag-old\"",
            epgLastModified = "Mon, 01 Jan 2026 00:00:00 GMT",
            enabled = true,
        )
        secretStore.setSecrets(
            "src-xt",
            SourceSecrets(
                xtreamBaseUrl = "https://primary.example.com:8443",
                xtreamUsername = "demo-user",
                xtreamPassword = "secret",
                epgCacheScope = "scope-v1",
            ),
        )
        withStore(
            secretStore = secretStore,
            autoStartStartupLoads = true,
            seedDb = { db -> db.playlistSourceDao().upsert(initialSource) },
        ) { store, db, _ ->
            withTimeout(5_000) {
                store.uiState.first { st -> st.sources.any { it.id == "src-xt" } }
            }
            val saved = CompletableDeferred<Boolean>()
            store.saveSourceAndSync(
                source = initialSource,
                secrets = SourceSecrets(
                    xtreamBaseUrl = "https://primary.example.com:8443",
                    xtreamUsername = "demo-user",
                    xtreamPassword = "updated-secret",
                    epgCacheScope = "scope-v1",
                ),
            ) { ok -> saved.complete(ok) }

            assertTrue(withTimeout(5_000) { saved.await() })
            val updatedSecrets = secretStore.getSecrets("src-xt")
            assertEquals("updated-secret", updatedSecrets.xtreamPassword)
            assertEquals("", updatedSecrets.epgCacheScope)
            val updatedEntity = withContext(Dispatchers.IO) { db.playlistSourceDao().getById("src-xt") }!!
            assertNull(updatedEntity.providerConnectionLimit)
            assertEquals("", updatedEntity.epgEtag)
            assertEquals("", updatedEntity.epgLastModified)
        }
    }

    // -------------------------------------------------------------------------
    // D09: configurePlexServerManually preserves unchanged SMB pref, clears on host/server/token swap
    // -------------------------------------------------------------------------

    @Test
    fun d09_configurePlexServerManuallyPreservesUnchangedSmbAndClearsOnHostOrServerSwap() = runBlocking {
        val secretStore = InMemorySecretStore()
        secretStore.setPlexConfig(
            PlexConfig(
                enabled = true,
                accountToken = "plex-secret-token",
                clientIdentifier = "cid-1",
                serverName = "PlexOne",
                serverMachineId = "machine-a",
                serverAccessToken = "srv-tok",
                lanBaseUrls = listOf("http://192.168.1.50:32400"),
                allowSmbDirectPath = false,
                smbHostOverride = "nas.example.com",
                smbUsername = "smbuser",
                smbPassword = "secret",
                smbPathMappings = listOf(PlexSmbPathMapping("/data/movies", "Media", "Movies", "map-1")),
            ),
        )
        val okClient = trackOkClient(
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    val url = req.url.toString()
                    when {
                        url.startsWith("http://192.168.1.50:32400/identity") ->
                            jsonResponse(req, 200, """{"MediaContainer":{"machineIdentifier":"machine-a","friendlyName":"PlexOne"}}""")
                        url.startsWith("https://other.example.com:32400/identity") ->
                            jsonResponse(req, 200, """{"MediaContainer":{"machineIdentifier":"machine-b","friendlyName":"PlexTwo"}}""")
                        url.startsWith("https://other.example.com:32400/library/sections") ->
                            jsonResponse(req, 200, """{"MediaContainer":{"Directory":[]}}""")
                        else -> jsonResponse(req, 404, "{}")
                    }
                }
                .build(),
        )

        withStore(secretStore = secretStore, httpClient = IptvHttpClient(okClient)) { store, _, _ ->
            // 1. Same server, same token, same host with null SMB overrides -> preserves allowSmbDirectPath=false & SMB state
            val okSame = store.configurePlexServerManually(
                baseUrl = "http://192.168.1.50:32400",
                token = "srv-tok",
                serverName = "PlexOne",
                machineId = "machine-a",
            )
            assertTrue(okSame)
            val afterSame = secretStore.getPlexConfig()
            assertFalse(afterSame.allowSmbDirectPath)
            assertEquals("nas.example.com", afterSame.smbHostOverride)
            assertEquals(1, afterSame.smbPathMappings.size)

            // 2. Host/server change -> clears SMB mappings, creds, and host override
            val okSwap = store.configurePlexServerManually(
                baseUrl = "https://other.example.com:32400",
                token = "plex-secret-xyz",
                serverName = "PlexTwo",
                machineId = "machine-b",
            )
            assertTrue(okSwap)
            val afterSwap = secretStore.getPlexConfig()
            assertEquals("machine-b", afterSwap.serverMachineId)
            assertEquals("", afterSwap.smbHostOverride)
            assertEquals("", afterSwap.smbUsername)
            assertEquals("", afterSwap.smbPassword)
            assertTrue(afterSwap.smbPathMappings.isEmpty())
            assertFalse(afterSwap.allowSmbDirectPath)
        }
    }

    // -------------------------------------------------------------------------
    // D10: Plex unbound profile fails closed until hydrated unprotected singleton roster
    // -------------------------------------------------------------------------

    @Test
    fun d10_plexUnboundProfileRequiresHydratedUnprotectedSingletonHomeRosterToUnlock() = runBlocking {
        val secretStore = InMemorySecretStore()
        secretStore.setPlexConfig(
            PlexConfig(
                enabled = true,
                accountToken = "plex-secret-token",
                clientIdentifier = "cid-1",
                serverName = "PlexOne",
                serverMachineId = "m1",
                serverAccessToken = "srv-tok",
                ownerUserUuid = "owner-uuid",
                activeHomeUserUuid = "",
                lanBaseUrls = listOf("http://192.168.1.50:32400"),
                homeSessionLocked = false,
            ),
        )
        val homeUsersJson = AtomicReference(
            """{"users":[{"uuid":"owner-uuid","id":1,"title":"Owner","username":"owner","hasPassword":false,"protected":true,"admin":true,"restricted":false}]}""",
        )
        val okClient = trackOkClient(
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    val url = req.url.toString()
                    when {
                        url.contains("/api/v2/home/users") -> jsonResponse(req, 200, homeUsersJson.get())
                        url.endsWith("/identity") -> jsonResponse(req, 200, """{"MediaContainer":{"machineIdentifier":"m1","friendlyName":"PlexOne"}}""")
                        else -> jsonResponse(req, 200, """{"MediaContainer":{"Directory":[]}}""")
                    }
                }
                .build(),
        )

        withStore(secretStore = secretStore, httpClient = IptvHttpClient(okClient)) { store, _, _ ->
            // Unhydrated unbound switch must fail closed -> locked until homeUsers are hydrated
            val profile = store.uiState.value.activeProfile
            store.plexController.onAppProfileSwitched(profile)
            assertTrue(store.uiState.value.plex.homeSessionLocked)
            assertTrue(secretStore.getPlexConfig().homeSessionLocked)

            // Protected owner returned after hydration -> stays locked
            store.plexController.loadHomeUsers()
            withTimeout(5_000) {
                store.uiState.first { it.plex.homeUsersHydrated && it.plex.homeUsers.isNotEmpty() }
            }
            assertTrue(store.uiState.value.plex.homeSessionLocked)

            // Hydrated unprotected singleton matching owner -> unlocks cleanly
            homeUsersJson.set("""{"users":[{"uuid":"owner-uuid","id":1,"title":"Owner","username":"owner","hasPassword":false,"protected":false,"admin":true,"restricted":false}]}""")
            store.plexController.loadHomeUsers()
            withTimeout(5_000) {
                store.uiState.first { it.plex.homeUsersHydrated && !it.plex.homeSessionLocked }
            }
            assertFalse(secretStore.getPlexConfig().homeSessionLocked)
        }
    }

    @Test
    fun d10_coldDefaultProfileDoesNotUseSavedOwnerBeforeHomeRosterHydration() = runBlocking {
        val protectedOwner = """{"uuid":"owner-uuid","id":1,"title":"Owner","protected":true,"admin":true}"""
        val owner = """{"uuid":"owner-uuid","id":1,"title":"Owner","protected":false,"admin":true}"""
        val anotherUser = """{"uuid":"other-uuid","id":2,"title":"Other","restricted":true}"""
        for ((roster, remainsLocked) in listOf(protectedOwner to true, "$owner,$anotherUser" to true, owner to false)) {
            val secrets = InMemorySecretStore()
            secrets.setPlexConfig(
                PlexConfig(
                    enabled = true,
                    accountToken = "plex-secret-token",
                    clientIdentifier = "cold-home-test",
                    serverMachineId = "m1",
                    serverAccessToken = "srv-tok",
                    ownerUserUuid = "owner-uuid",
                    activeHomeUserUuid = "owner-uuid",
                    lanBaseUrls = listOf("http://192.168.1.50:32400"),
                ),
            )
            val rosterRequested = CompletableDeferred<Unit>()
            val releaseRoster = CountDownLatch(1)
            val serverRequests = AtomicInteger()
            val client = trackOkClient(
                OkHttpClient.Builder().addInterceptor { chain ->
                    val req = chain.request()
                    if (req.url.encodedPath == "/api/v2/home/users") {
                        rosterRequested.complete(Unit)
                        check(releaseRoster.await(5, TimeUnit.SECONDS))
                        jsonResponse(req, 200, """{"users":[$roster]}""")
                    } else {
                        serverRequests.incrementAndGet()
                        jsonResponse(req, 200, """{"MediaContainer":{"machineIdentifier":"m1"}}""")
                    }
                }.build(),
            )
            withStore(secretStore = secrets, httpClient = IptvHttpClient(client), autoStartStartupLoads = true) { store, _, _ ->
                try {
                    withTimeout(5_000) { rosterRequested.await() }
                    val pending = store.uiState.value
                    assertEquals(UserProfileEntity.DEFAULT_ID, pending.activeProfile.id)
                    assertTrue(pending.plex.homeSessionLocked)
                    assertTrue(pending.plex.activeHomeUserUuid.isEmpty())
                    assertTrue(pending.plex.hubs.isEmpty())
                    assertEquals(0, serverRequests.get())
                } finally {
                    releaseRoster.countDown()
                }
                val hydrated = withTimeout(5_000) {
                    store.uiState.first { it.plex.homeUsersHydrated && (remainsLocked || !it.plex.homeSessionLocked) }
                }
                assertEquals(remainsLocked, hydrated.plex.homeSessionLocked)
                assertEquals(remainsLocked, secrets.getPlexConfig().homeSessionLocked)
                if (remainsLocked) {
                    assertEquals(0, serverRequests.get())
                } else {
                    assertEquals("owner-uuid", hydrated.plex.activeHomeUserUuid)
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // D11: Profile switch stops cast/playback, freezes owner IDs, awaits writes before commit
    // -------------------------------------------------------------------------

    @Test
    fun d11_profileSwitchFreezesOutgoingPlaybackAndCastOwnerAndAwaitsDbWrites() = runBlocking {
        val secretStore = InMemorySecretStore()
        val vodSrc = PlaylistSourceEntity(
            id = "src-vod",
            name = "VOD Source",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            enabled = true,
        )
        secretStore.setSecrets("src-vod", SourceSecrets(playlistUrl = "http://example.invalid/vod.m3u"))
        val item = VodCatalogItem(
            id = "series-1",
            sourceId = "src-vod",
            kind = VodKind.SERIES,
            title = "Adult Series",
            categoryId = "cat-adult",
            categoryName = "BlockedShowGroup",
            streamRef = "http://example.invalid/vod/series1.mp4",
        )
        val ep1 = VodEpisodeItem(
            id = "ep-1",
            seasonNumber = 1,
            episodeNumber = 1,
            title = "Ep 1",
            streamRef = "http://example.invalid/vod/ep1.mp4",
        )
        val castTarget = ActivePlaybackTarget.IptvVodItem(item = item, episode = ep1)
        val stopCalls = AtomicInteger(0)
        var castOpsRef: CastStoreOps? = null

        val customBridgeFactory: (CastStoreOps) -> CastBridge = { ops ->
            castOpsRef = ops
            object : CastBridge by CastBridge.NoOp {
                override var activeCastTarget: ActivePlaybackTarget? = castTarget
                override fun persistNonLiveProgress(
                    markCompleted: Boolean,
                    overridePosMs: Long?,
                    overrideDurMs: Long?,
                    includeJellyfin: Boolean,
                    plexStopped: Boolean,
                    plexPaused: Boolean,
                ) {
                    ops.saveWatchProgressInternal(
                        itemType = "vod",
                        itemId = "cast-movie-1",
                        title = "Adult Cast Film",
                        channelId = null,
                        positionMs = 45_000L,
                        durationMs = 120_000L,
                    )
                }
                override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) {
                    if (predicate(activeCastTarget)) {
                        stopCalls.incrementAndGet()
                        activeCastTarget = null
                    }
                }
            }
        }

        var kidsProfileId = ""
        withStore(
            secretStore = secretStore,
            castBridgeFactory = customBridgeFactory,
            seedDb = { db ->
                db.playlistSourceDao().upsert(vodSrc)
                val kids = UserProfileEntity(
                    id = "kids",
                    name = "Kids",
                    isKidsProfile = true,
                    allowedGroupsJson = """["Kids"]""",
                )
                db.userProfileDao().upsert(UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Default"))
                db.userProfileDao().upsert(kids)
                kidsProfileId = kids.id
            },
        ) { store, db, engine ->
            store.onForegroundStart()
            store.profileController.reloadProfiles()
            store.mutableUiState.update {
                it.copy(
                    sources = listOf(vodSrc),
                    iptvVodEnabled = true,
                    parent = ParentRules(enabled = true, unlocked = true, lockReplays = true),
                )
            }
            // Start local VOD playback on default profile AND simulate cast session owned by default
            store.openIptvVodPlayback(item = item, episode = ep1, episodeQueue = listOf(ep1))
            withTimeout(5_000) {
                store.uiState.first { it.singlePlayer.isSinglePlayerOpen }
                while (engine.openedCalls.isEmpty()) delay(10)
            }
            engine.slot0PositionMs = 92_000L
            engine.slot0DurationMs = 500_000L
            assertNotNull(castOpsRef).bindCastProgressOwner(UserProfileEntity.DEFAULT_ID)

            // Switch directly to restricted kids profile
            assertTrue(store.switchProfile(kidsProfileId))
            assertEquals(kidsProfileId, store.uiState.value.activeProfile.id)
            assertFalse(store.uiState.value.singlePlayer.isSinglePlayerOpen)
            assertTrue(stopCalls.get() > 0)

            // All persisted progress must belong strictly to default profile, NEVER kids profile
            val defaultProgress = withContext(Dispatchers.IO) { db.playbackProgressDao().getAll(UserProfileEntity.DEFAULT_ID) }
            val kidsProgress = withContext(Dispatchers.IO) { db.playbackProgressDao().getAll(kidsProfileId) }
            assertTrue(defaultProgress.any { it.itemId == "ep-1" || it.itemId == "series-1" })
            assertTrue(defaultProgress.any { it.itemId == "cast-movie-1" && it.positionMs == 45_000L })
            assertTrue(kidsProgress.isEmpty())
        }
    }

    @Test
    fun d11_allowedCastReplacementKeepsOldProgressWithItsOwnerUntilNewTargetStarts() = runBlocking {
        val oldItem = VodCatalogItem(
            id = "cast-old",
            sourceId = "fixture",
            kind = VodKind.MOVIE,
            title = "Old Cast",
            categoryId = "movies",
            categoryName = "Movies",
        )
        val newItem = oldItem.copy(id = "cast-new", title = "New Cast")
        val secondProfile = UserProfileEntity(id = "second", name = "Second")
        val oldKey = PlaybackProgressEntity.buildKey("iptv_vod", oldItem.id)
        val secondHistory = PlaybackProgressEntity(
            itemKey = oldKey,
            itemType = "iptv_vod",
            itemId = oldItem.id,
            title = "Second profile history",
            positionMs = 11_000,
            durationMs = 120_000,
            updatedAtEpochMs = 123,
            profileId = secondProfile.id,
        )
        var castPort: CastStoreOps? = null
        var requests = 0
        var progressWrites = 0
        val castBridgeFactory: (CastStoreOps) -> CastBridge = { ops ->
            castPort = ops
            object : CastBridge by CastBridge.NoOp {
                override var activeCastTarget: ActivePlaybackTarget? = ActivePlaybackTarget.IptvVodItem(oldItem)

                override fun persistNonLiveProgress(
                    markCompleted: Boolean,
                    overridePosMs: Long?,
                    overrideDurMs: Long?,
                    includeJellyfin: Boolean,
                    plexStopped: Boolean,
                    plexPaused: Boolean,
                ) {
                    val item = (activeCastTarget as? ActivePlaybackTarget.IptvVodItem)?.item ?: return
                    if (markCompleted) {
                        ops.clearWatchProgress(PlaybackProgressEntity.buildKey("iptv_vod", item.id))
                    } else {
                        val position = (++progressWrites * 15_000L).coerceAtMost(75_000L)
                        ops.saveWatchProgressInternal("iptv_vod", item.id, item.title, null, position, 120_000L)
                    }
                }

                override fun requestCastForTarget(target: ActivePlaybackTarget, startPositionMs: Long) {
                    requests++
                    // The old receiver status can arrive while a replacement is being prepared.
                    persistNonLiveProgress()
                    if (requests == 1) return // Transport rejected the first replacement before commit.
                    persistNonLiveProgress(markCompleted = true)
                    activeCastTarget = target
                    ops.bindCastProgressOwner(ops.ui.value.activeProfile.id)
                    persistNonLiveProgress()
                }
            }
        }
        withStore(
            castBridgeFactory = castBridgeFactory,
            seedDb = { db ->
                db.userProfileDao().upsert(UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Default"))
                db.userProfileDao().upsert(secondProfile)
                db.playbackProgressDao().upsert(secondHistory)
            },
        ) { store, db, _ ->
            assertNotNull(castPort).bindCastProgressOwner(UserProfileEntity.DEFAULT_ID)
            store.profileController.reloadProfiles()
            store.mutableUiState.update { it.copy(cast = it.cast.copy(connectionState = CastConnectionState.CONNECTED)) }
            assertTrue(store.switchProfile(secondProfile.id))

            store.openIptvVodPlayback(newItem)
            assertEquals(1, requests)
            withTimeout(5_000) {
                do {
                    val rows = withContext(Dispatchers.IO) { db.playbackProgressDao().getAll(UserProfileEntity.DEFAULT_ID) }
                    if (rows.any { it.itemKey == oldKey && it.positionMs == 30_000L }) break
                    delay(10)
                } while (true)
            }
            assertEquals(secondHistory, db.playbackProgressDao().getAll(secondProfile.id).single())

            store.openIptvVodPlayback(newItem)
            assertEquals(2, requests)
            withTimeout(5_000) {
                do {
                    val rows = withContext(Dispatchers.IO) { db.playbackProgressDao().getAll(secondProfile.id) }
                    if (rows.any { it.itemId == newItem.id }) break
                    delay(10)
                } while (true)
            }
            assertEquals(secondHistory, db.playbackProgressDao().getAll(secondProfile.id).single { it.itemKey == oldKey })
        }
    }

    @Test
    fun localProgressChangesWinOverARowSyncedFromADeviceWithAFasterClock() = runBlocking {
        val future = System.currentTimeMillis() + 600_000L
        fun row(id: String) = PlaybackProgressEntity(
            itemKey = PlaybackProgressEntity.buildKey("iptv_vod", id), itemType = "iptv_vod", itemId = id, title = id,
            positionMs = 30_000L, durationMs = 120_000L, updatedAtEpochMs = future,
        )
        val prefs = fullModulesPrefs()
        withStore(
            prefs = prefs,
            seedDb = { db -> for (id in listOf("cleared", "finished", "resumed", "again")) db.playbackProgressDao().upsert(row(id)) },
        ) { store, db, _ ->
            val sync = UserSyncRepository(db, prefs, InMemorySecretStore())
            val remote = withContext(Dispatchers.IO) { sync.exportLocalPayload("fast-clock") }
            suspend fun settle() = withTimeout(10_000) { store.singlePlayback.awaitPendingWatchProgressWrites() }
            fun save(id: String, positionMs: Long) =
                store.singlePlayback.saveWatchProgressInternal("iptv_vod", id, id, null, positionMs, 120_000L)

            store.clearWatchProgress(row("cleared").itemKey)
            save("finished", 60_000L)
            save("resumed", 60_000L)
            store.clearWatchProgress(row("again").itemKey)
            settle()
            save("finished", 119_000L)
            save("again", 45_000L)
            settle()

            withContext(Dispatchers.IO) {
                val local = sync.exportLocalPayload("local")
                sync.applyMergedPayload(UserSyncRepository.mergeSyncPayloads(local, remote), local, local.exportedAtEpochMs)
                assertEquals(
                    mapOf("resumed" to 60_000L, "again" to 45_000L),
                    db.playbackProgressDao().getAll().associate { it.itemId to it.positionMs },
                )
            }
        }
    }

    // -------------------------------------------------------------------------
    // D12: mergeCountryFilterJson preserves mode & includeUntagged across bare updates
    // -------------------------------------------------------------------------

    @Test
    fun d12_mergeCountryFilterJsonPreservesModeAndIncludeUntagged() {
        val existing = """{"mode":"EXCLUDE_SELECTED","countries":["CA","DE"],"includeUntagged":false}"""
        val mergedArray = ProfileController.mergeCountryFilterJson(
            existingJson = existing,
            incomingJson = """["US","UK"]""",
        )
        assertNotNull(mergedArray)
        assertTrue(mergedArray.contains("EXCLUDE_SELECTED"))
        assertTrue(mergedArray.contains(""""includeUntagged":false"""))
        assertTrue(mergedArray.contains("US") && mergedArray.contains("UK"))

        val mergedCsv = ProfileController.mergeCountryFilterJson(
            existingJson = existing,
            incomingJson = "fr, jp, fr",
        )
        assertNotNull(mergedCsv)
        assertTrue(mergedCsv.contains("EXCLUDE_SELECTED"))
        assertTrue(mergedCsv.contains("FR") && mergedCsv.contains("JP"))

        assertNull(ProfileController.mergeCountryFilterJson(existing, """[]""", clearCountryFilter = true))
        assertNull(ProfileController.mergeCountryFilterJson(existing, "", clearCountryFilter = false))
    }

    // -------------------------------------------------------------------------
    // D19: Directory search FTS returns >300 matches and normalizes multi-tokens
    // -------------------------------------------------------------------------

    @Test
    fun d19_directorySearchReturnsMoreThan300MatchesAndMultiTokenNormBlobHits() = runBlocking {
        val src = PlaylistSourceEntity(
            id = "src-1",
            name = "Big IPTV",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            enabled = true,
        )
        val channels = (1..340).map { i ->
            ChannelEntity(
                channelId = "ch-$i",
                sourceId = "src-1",
                streamRef = "http://example.invalid/live/$i.ts",
                title = "Premier Feed $i",
                rawGroup = "Sports HD",
                bucket = "sports",
                visibility = "visible",
                normBlob = SmartChannelMapper.normalizeSearchBlob("Premier Feed $i Sports HD"),
                sortOrder = i,
            )
        }
        withStore(
            autoStartStartupLoads = true,
            seedDb = { db ->
                db.playlistSourceDao().upsert(src)
                db.channelDao().insertBatch(channels)
            },
        ) { store, db, _ ->
            withTimeout(5_000) {
                store.uiState.first { it.allEnabledChannels.size == 340 }
            }
            val eligible = channels.map { it.channelId }.toSet() - "ch-12"
            val paged = withContext(Dispatchers.IO) {
                db.channelDao().searchAllVisibleFtsIds("prem* AND spor*", eligible, pageSize = 37)
            }
            assertEquals(eligible, paged)
            store.setDirectorySearchQuery("prem| sport")
            val matched = withTimeout(5_000) {
                store.uiState.first { it.directorySearchQuery == "prem| sport" && it.ftsSearchChannelIds != null }
            }.ftsSearchChannelIds!!
            assertEquals(340, matched.size)
        }
    }

    // -------------------------------------------------------------------------
    // D20: EPG search returns visible live match even with 180 hidden/expired/future matches
    // -------------------------------------------------------------------------

    @Test
    fun d20_epgSearchRanksVisibleLiveMatchAheadOf180HiddenExpiredAndFutureMatches() = runBlocking {
        val nowEpoch = System.currentTimeMillis() / 1000L
        val src = PlaylistSourceEntity(
            id = "src-1",
            name = "EPG Source",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            enabled = true,
        )
        val hiddenCh = ChannelEntity(
            channelId = "ch-hid",
            sourceId = "src-1",
            streamRef = "http://example.invalid/live/hid.ts",
            tvgId = "hid.ch",
            tvgIdLower = "hid.ch",
            title = "Hidden Pool Channel",
            visibility = "hidden_pool",
        )
        val visibleCh = ChannelEntity(
            channelId = "ch-vis",
            sourceId = "src-1",
            streamRef = "http://example.invalid/live/vis.ts",
            tvgId = "vis.ch",
            tvgIdLower = "vis.ch",
            title = "Visible Sports Channel",
            visibility = "visible",
        )
        val noisePrograms = (1..180).map { i ->
            val onHidden = i % 2 == 0
            val expired = i % 3 == 0
            EpgProgramEntity(
                sourceId = "src-1",
                tvgIdLower = if (onHidden) "hid.ch" else "vis.ch",
                startEpochSec = if (expired) nowEpoch - 30L * 86400L else nowEpoch + 50_000L + i * 3600L,
                endEpochSec = if (expired) nowEpoch - 30L * 86400L + 3600L else nowEpoch + 53_600L + i * 3600L,
                title = "Derby Match #$i",
                normBlob = SmartChannelMapper.normalizeSearchBlob("Derby Match $i"),
            )
        }
        val liveMatch = EpgProgramEntity(
            sourceId = "src-1",
            tvgIdLower = "vis.ch",
            startEpochSec = nowEpoch - 300L,
            endEpochSec = nowEpoch + 3300L,
            title = "Derby Final Live",
            normBlob = SmartChannelMapper.normalizeSearchBlob("Derby Final Live"),
        )
        withStore(
            autoStartStartupLoads = true,
            seedDb = { db ->
                db.playlistSourceDao().upsert(src)
                db.channelDao().insertBatch(listOf(hiddenCh, visibleCh))
                db.epgProgramDao().insertBatch(noisePrograms + liveMatch)
            },
        ) { store, _, _ ->
            withTimeout(5_000) {
                store.uiState.first { it.allEnabledChannels.any { ch -> ch.channelId == "ch-vis" } }
            }
            val results = store.searchGuidePrograms("derby", includeCatchupDays = 7, limit = 50)
            assertTrue(results.isNotEmpty())
            assertEquals("Derby Final Live", results.first().program.title)
            assertEquals("ch-vis", results.first().channel.channelId)
            assertTrue(results.none { it.channel.channelId == "ch-hid" })

            store.setDirectorySearchQuery("derby")
            val dirEpg = withTimeout(5_000) {
                store.uiState.first { it.epgSearchResults.any { r -> r.program.title == "Derby Final Live" } }
            }.epgSearchResults
            assertEquals("Derby Final Live", dirEpg.first().program.title)
        }
    }

    @Test
    fun savedGuideFiltersBeforePageLimitAndNeverCreatesATimer() = runBlocking {
        val now = System.currentTimeMillis() / 1000L
        val src = PlaylistSourceEntity(
            id = "saved", name = "Saved guide", sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
        )
        val channel = ChannelEntity(
            channelId = "station", sourceId = src.id, title = "Station", tvgId = "station", tvgIdLower = "station",
            streamRef = "https://example.invalid/live",
        )
        val programs = (1..520).map { n ->
            EpgProgramEntity(
                sourceId = src.id, tvgIdLower = "station", title = "Derby $n",
                normBlob = SmartChannelMapper.normalizeSearchBlob("Derby $n"),
                startEpochSec = now + n * 60, endEpochSec = now + n * 60 + 60,
                category = if (n == 520) "Sports" else "News",
            )
        }
        withStore(autoStartStartupLoads = true, seedDb = { db ->
            db.playlistSourceDao().upsertAll(listOf(src))
            db.channelDao().insertBatch(listOf(channel))
            programs.chunked(250).forEach { db.epgProgramDao().insertBatch(it) }
        }) { store, db, _ ->
            val owner = withTimeout(5_000) { store.uiState.first { it.visibleChannels.isNotEmpty() } }.activeProfile.id
            val search = SavedGuideSearch("Weekend game", "derby", category = "sports")
            assertTrue(store.savedGuideSearches.save(owner, search))
            assertEquals("Derby 520", store.runSavedGuideSearch(owner, search, limit = 1).single().program.title)
            assertTrue(store.runSavedGuideSearch("different", search).isEmpty())
            assertTrue(db.recordingDao().getAll().isEmpty())
        }
    }

    @Test
    fun d20_guideLimitFollowsWinningSourceDisplayTimeAndCatchupEligibility() = runBlocking {
        val now = System.currentTimeMillis() / 1000L
        val owner = PlaylistSourceEntity(
            id = "owner",
            name = "Channel owner",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            epgOffsetMinutes = -60,
            priority = 1,
            enabled = true,
        )
        val other = owner.copy(id = "other", name = "Other guide", priority = 0, epgOffsetMinutes = 0)
        val channel = ChannelEntity(
            channelId = "live-match",
            sourceId = owner.id,
            tvgId = "same-tvg",
            tvgIdLower = "same-tvg",
            title = "Owned channel",
            visibility = "visible",
            streamRef = "http://example.invalid/live/current.ts",
            hasCatchup = true,
            catchupDays = 2,
        )
        fun program(source: String, start: Long, end: Long, title: String) = EpgProgramEntity(
            sourceId = source,
            tvgIdLower = channel.tvgIdLower,
            startEpochSec = start,
            endEpochSec = end,
            title = title,
            normBlob = SmartChannelMapper.normalizeSearchBlob(title),
        )
        val otherRows = (1..625).map { index ->
            program(other.id, now - 900 + index, now + 3_000 + index, "Derby wrong source $index")
        }
        val shiftedPastRows = (1..540).map { index ->
            program(owner.id, now - 1_200 + index, now + 1_500 + index, "Derby shifted past $index")
        }
        val matches = listOf(
            program(owner.id, now + 3_400, now + 4_400, "Derby shifted live"),
            program(owner.id, now + 5_100, now + 5_800, "Derby shifted future"),
            program(owner.id, now - 250, now + 1_550, "Derby catchup"),
        )
        withStore(
            autoStartStartupLoads = true,
            seedDb = { db ->
                db.playlistSourceDao().upsertAll(listOf(other, owner))
                db.channelDao().insertBatch(listOf(channel))
                (otherRows + shiftedPastRows + matches).chunked(300).forEach {
                    db.epgProgramDao().insertBatch(it)
                }
            },
        ) { store, _, _ ->
            withTimeout(5_000) { store.uiState.first { it.visibleChannels.any { it.channelId == channel.channelId } } }
            val guide = store.searchGuidePrograms("derby", includeCatchupDays = 1, limit = 3)
            assertEquals(listOf("Derby shifted live", "Derby shifted future", "Derby catchup"), guide.map { it.program.title })

            store.setDirectorySearchQuery("derby")
            val directory = withTimeout(5_000) {
                store.uiState.first { it.directorySearchQuery == "derby" && it.ftsSearchChannelIds != null }
            }.epgSearchResults
            assertEquals(listOf("Derby shifted live", "Derby shifted future"), directory.map { it.program.title })
        }
    }

    // -------------------------------------------------------------------------
    // D25: Restoring backup with changed classification/group filter invalidates EPG cache
    // -------------------------------------------------------------------------

    @Test
    fun d25_restoreWithChangedFilterInvalidatesEpgCacheScopeButPreservesReorderedEquivalent() = runBlocking {
        val exportSecrets = InMemorySecretStore()
        val baseSrc = PlaylistSourceEntity(
            id = "src-1",
            name = "M3U",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            includedGroupsJson = """["News","Sports"]""",
            playlistEtag = "list-tag",
            epgEtag = "\"etag-a\"",
            epgLastModified = "Tue, 02 Jan 2026 00:00:00 GMT",
        )
        exportSecrets.setSecrets(
            "src-1",
            SourceSecrets(
                playlistUrl = "https://primary.example.com/list.m3u",
                epgUrl = "https://primary.example.com/epg.xml",
                epgCacheScope = "scope-keep",
            ),
        )
        // 1. Equivalent reordered/padded groups -> cache scope stays intact
        val equivBackupJson = ConfigBackupCodec.exportJson(
            sources = listOf(baseSrc.copy(includedGroupsJson = """[" Sports ","News"]""")),
            secretProvider = exportSecrets,
            favoriteIds = emptyList(),
            groupPrefs = emptyList(),
            myTeams = emptyList(),
            settings = BackupPlaybackSettings(onboardingCompleted = true),
            includeCredentials = true,
        )
        // 2. Different groups -> EPG cache scope & validators must clear
        val changedBackupJson = ConfigBackupCodec.exportJson(
            sources = listOf(baseSrc.copy(includedGroupsJson = """["Movies"]""")),
            secretProvider = exportSecrets,
            favoriteIds = emptyList(),
            groupPrefs = emptyList(),
            myTeams = emptyList(),
            settings = BackupPlaybackSettings(onboardingCompleted = true),
            includeCredentials = true,
        )

        val targetSecrets = InMemorySecretStore()
        targetSecrets.setSecrets(
            "src-1",
            SourceSecrets(
                playlistUrl = "https://primary.example.com/list.m3u",
                epgUrl = "https://primary.example.com/epg.xml",
                epgCacheScope = "scope-keep",
            ),
        )
        withStore(
            secretStore = targetSecrets,
            seedDb = { db -> db.playlistSourceDao().upsert(baseSrc) },
        ) { store, db, _ ->
            store.importBackupJson(equivBackupJson, allowPlaintextCredentials = true)
            assertEquals("scope-keep", targetSecrets.getSecrets("src-1").epgCacheScope)
            val keptDb = withContext(Dispatchers.IO) { db.playlistSourceDao().getById("src-1") }!!
            assertEquals("\"etag-a\"", keptDb.epgEtag)
            assertEquals("list-tag", keptDb.playlistEtag)

            // The header decides what the provider answers, so a different one needs a fresh playlist.
            targetSecrets.setSecrets("src-1", targetSecrets.getSecrets("src-1").copy(exportHeaderName = "X-Token", exportHeaderValue = "old"))
            store.importBackupJson(equivBackupJson, allowPlaintextCredentials = true)
            assertEquals("", withContext(Dispatchers.IO) { db.playlistSourceDao().getById("src-1") }!!.playlistEtag)
            targetSecrets.setSecrets("src-1", targetSecrets.getSecrets("src-1").copy(epgCacheScope = "scope-keep"))
            withContext(Dispatchers.IO) { db.playlistSourceDao().upsert(baseSrc) }

            store.importBackupJson(changedBackupJson, allowPlaintextCredentials = true)
            assertEquals("", targetSecrets.getSecrets("src-1").epgCacheScope)
            val clearedDb = withContext(Dispatchers.IO) { db.playlistSourceDao().getById("src-1") }!!
            assertEquals("", clearedDb.epgEtag)
            assertEquals("", clearedDb.epgLastModified)
        }
    }

    // -------------------------------------------------------------------------
    // D27: Xtream short EPG failover, ordered candidates, & MV tile DNS cursor + promotion
    // -------------------------------------------------------------------------

    @Test
    fun d27_shortEpgFailoverAndOrderedCandidatesAndMultiViewDnsCursorPromotion() = runBlocking {
        val nowEpoch = System.currentTimeMillis() / 1000L
        val secretStore = InMemorySecretStore()
        val src = PlaylistSourceEntity(
            id = "src-xt",
            name = "Xtream Mirrors",
            sourceType = SourceType.XTREAM.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            maxConnections = 3,
            enabled = true,
        )
        secretStore.setSecrets(
            "src-xt",
            SourceSecrets(
                xtreamBaseUrl = "https://primary.example.com:8443",
                xtreamBackupBaseUrl = "https://backup1.example.com:8443",
                xtreamFallbackBaseUrls = listOf("https://backup2.example.com:8443"),
                xtreamUsername = "demo-user",
                xtreamPassword = "secret",
            ),
        )
        val ch1 = ChannelEntity(
            channelId = "xt-1",
            sourceId = "src-xt",
            streamRef = "xtream:live:9001.ts",
            title = "Sport 1",
            visibility = "visible",
        )
        val ch2 = ChannelEntity(
            channelId = "xt-2",
            sourceId = "src-xt",
            streamRef = "xtream:live:9002.ts",
            title = "Sport 2",
            visibility = "visible",
        )
        val okClient = trackOkClient(
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    val host = req.url.host
                    when {
                        host == "primary.example.com" && req.url.queryParameter("action") == "get_short_epg" ->
                            jsonResponse(req, 200, """{"epg_listings":[]}""")
                        host == "backup1.example.com" && req.url.queryParameter("action") == "get_short_epg" ->
                            jsonResponse(
                                req,
                                200,
                                """{"epg_listings":[{"title":"Mirror EPG Show","description":"Mirror","start_timestamp":"${nowEpoch - 120}","stop_timestamp":"${nowEpoch + 3000}","channel_id":"xtream:9001"}]}""",
                            )
                        else -> jsonResponse(req, 404, "{}")
                    }
                }
                .build(),
        )

        withStore(
            secretStore = secretStore,
            httpClient = IptvHttpClient(okClient),
            autoStartStartupLoads = true,
            seedDb = { db ->
                db.playlistSourceDao().upsert(src)
                db.channelDao().insertBatch(listOf(ch1, ch2))
            },
        ) { store, _, engine ->
            store.onForegroundStart()
            withTimeout(5_000) {
                store.uiState.first { it.allEnabledChannels.size == 2 && it.multiViewBudget.isMultiViewSupported }
            }

            // 1. Ordered playback candidates start at preferredDnsIndex and wrap cleanly
            val orderedDefault = store.liveRequestCandidates(ch1, preferredDnsIndex = 0)
            assertEquals(3, orderedDefault.size)
            assertTrue(orderedDefault[0].url.startsWith("https://primary.example.com:8443"))
            assertTrue(orderedDefault[1].url.startsWith("https://backup1.example.com:8443"))
            assertTrue(orderedDefault[2].url.startsWith("https://backup2.example.com:8443"))

            val orderedFrom1 = store.liveRequestCandidates(ch1, preferredDnsIndex = 1)
            assertTrue(orderedFrom1[0].url.startsWith("https://backup1.example.com:8443"))

            // 2. Single-player open triggers maybeFetchXtreamShortEpg failover to backup1
            store.openChannelInSinglePlayer(ch1)
            withTimeout(5_000) {
                store.uiState.first { st ->
                    st.epgByChannelId["xt-1"].orEmpty().any { it.title == "Mirror EPG Show" }
                }
            }
            val currentCands = store.resolveCurrentPlaybackRequestCandidates(store.activeTarget)
            assertNotNull(currentCands)
            assertTrue(currentCands.first.isNotEmpty())

            // 3. Multi-View per-tile finite DNS cursor + fullscreen promotion preserves mirror index
            store.closeSinglePlayer()
            store.selectSection(NavSection.MULTI_VIEW)
            store.assignMultiViewChannels(listOf(ch1, ch2))
            withTimeout(5_000) {
                store.uiState.first { it.activeSection == NavSection.MULTI_VIEW && it.multiView.tileChannels.size == 2 }
            }
            assertEquals(0, store.multiView.currentTileDnsIndex(0, "xt-1"))
            val flippedPrimary = assertNotNull(com.dialbird.app.data.config.StreamUrlResolver.alternateXtreamLiveUrl(orderedDefault.first().url))
            store.multiView.retryMultiViewTile(
                tileIndex = 0,
                resetRecovery = false,
                forcedFormat = StreamFormat.HLS,
                overrideUrl = flippedPrimary,
            )
            withTimeout(5_000) {
                engine.slots.first { it[0]?.currentStreamUrl == flippedPrimary }
            }
            val firstSlot = assertNotNull(engine.slots.value[0])
            val firstMirror = store.multiView.nextTileDnsIndex(0, "xt-1", "src-xt")
            assertEquals(1, firstMirror)
            store.multiView.scheduleTileRetryAfterError(
                slotIndex = 0,
                delayMs = 0L,
                expectedGen = firstSlot.prepGen,
                expectedChannelId = "xt-1",
                nextFormat = StreamFormat.AUTO,
                useExt = false,
                backupDnsIndex = firstMirror,
            )
            withTimeout(5_000) {
                engine.slots.first { it[0]?.currentStreamUrl?.contains("backup1.example.com") == true }
            }
            assertEquals(1, store.multiView.currentTileDnsIndex(0, "xt-1"))
            assertEquals(2, store.multiView.nextTileDnsIndex(0, "xt-1", "src-xt"))

            engine.openedCalls.clear()
            store.promoteMultiViewTileToFullscreen(0)
            withTimeout(5_000) {
                store.uiState.first { it.singlePlayer.isSinglePlayerOpen }
            }
            assertTrue(awaitCondition(5_000L) { engine.openedCalls.any { !it.config.isMultiView } })
            assertTrue(engine.openedCalls.first { !it.config.isMultiView }.request.url.contains("backup1.example.com"))
            val externalCandidates = assertNotNull(store.resolveCurrentPlaybackRequestCandidates(store.activeTarget))
            assertTrue(externalCandidates.first.first().url.contains("backup1.example.com"))
        }
    }

    // -------------------------------------------------------------------------
    // D28: Episode switcher filters out restricted sibling episodes and blocks switching to them
    // -------------------------------------------------------------------------

    @Test
    fun d28_seriesEpisodeSwitcherExcludesRatingBlockedEpisodesAndBlocksJump() = runBlocking {
        val secretStore = InMemorySecretStore()
        secretStore.setJellyfinConfig(
            JellyfinConfig(
                enabled = true,
                serverUrl = "http://192.168.1.50:8096",
                serverName = "JF",
                serverId = "jf-1",
                userId = "u1",
                username = "u1",
                accessToken = "tok-123",
                deviceId = "dev-1",
            ),
        )
        val okClient = trackOkClient(
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    jsonResponse(
                        req,
                        200,
                        """{"PlaySessionId":"sess-1","MediaSources":[{"Id":"ms1","Container":"mp4","SupportsDirectPlay":true,"MediaStreams":[]}]}""",
                    )
                }
                .build(),
        )
        val epAllowed = JellyfinItem(
            id = "jf-ep-1",
            name = "Friendly Opener",
            type = "Episode",
            officialRating = "TV-G",
            seriesId = "jf-show-1",
            seriesName = "Mixed Show",
            seasonNumber = 1,
            episodeNumber = 1,
            libraryViewName = "TV Shows",
        )
        val epBlocked = JellyfinItem(
            id = "jf-ep-2",
            name = "Mature Finale",
            type = "Episode",
            officialRating = "TV-MA",
            seriesId = "jf-show-1",
            seriesName = "Mixed Show",
            seasonNumber = 1,
            episodeNumber = 2,
            libraryViewName = "TV Shows",
        )
        val epAllowedThird = JellyfinItem(
            id = "jf-ep-3",
            name = "Family Encore",
            type = "Episode",
            officialRating = "TV-PG",
            seriesId = "jf-show-1",
            seriesName = "Mixed Show",
            seasonNumber = 1,
            episodeNumber = 3,
            libraryViewName = "TV Shows",
        )
        withStore(secretStore = secretStore, httpClient = IptvHttpClient(okClient), autoStartStartupLoads = true) { store, _, _ ->
            store.onForegroundStart()
            withTimeout(5_000) {
                store.uiState.first { it.jellyfin.isConfigured }
            }
            store.mutableUiState.update {
                it.copy(parent = ParentRules(enabled = true, unlocked = false, maxRating = "TV-PG", lockReplays = false))
            }
            store.openJellyfinPlayback(
                item = epAllowed,
                nextEpisode = epBlocked,
                episodeQueue = listOf(epAllowed, epBlocked, epAllowedThird),
            )
            withTimeout(5_000) {
                store.uiState.first { it.singlePlayer.isSinglePlayerOpen && it.singlePlayer.adjacentEpisodes.isNotEmpty() }
            }
            val options = store.getAdjacentSeriesEpisodes().map { it.episodeId }
            assertEquals(listOf("jf-ep-1", "jf-ep-3"), options)
            assertFalse(store.switchActiveSeriesEpisode("jf-ep-2"))
            assertTrue(store.switchActiveSeriesEpisode("jf-ep-3"))
        }
    }

    // -------------------------------------------------------------------------
    // D29: Disconnect / Clear SMB preserves connected state if vault delete throws
    // -------------------------------------------------------------------------

    @Test
    fun d29_clearSmbAndDisconnectJellyfinAndPlexKeepConnectedStateWhenVaultThrows() = runBlocking {
        val backing = InMemorySecretStore()
        backing.setSmbDvrConfig(SmbDvrConfig(enabled = true, host = "192.168.1.50", share = "DVR", username = "u", password = "secret"))
        backing.setJellyfinConfig(JellyfinConfig(enabled = true, serverUrl = "http://192.168.1.50:8096", serverName = "JF", serverId = "jf1", userId = "u1", username = "u1", accessToken = "tok-123"))
        backing.setPlexConfig(
            PlexConfig(
                enabled = true,
                accountToken = "plex-secret-token",
                serverName = "PlexNAS",
                serverMachineId = "m1",
                serverAccessToken = "srv-tok",
                lanBaseUrls = listOf("http://192.168.1.50:32400"),
            ),
        )
        val clearJellyfinAttempts = AtomicInteger(0)
        val clearPlexAttempts = AtomicInteger(0)
        val throwingVault = object : SourceSecretProvider by backing,
            SmbDvrSecretStore by backing,
            JellyfinSecretStore by backing,
            PlexSecretStore by backing,
            TmdbSecretStore by backing,
            UserSyncSecretStore by backing {
            override fun getSmbDvrConfig() = backing.getSmbDvrConfig()
            override fun getJellyfinConfig() = backing.getJellyfinConfig()
            override fun getPlexConfig() = backing.getPlexConfig()
            override fun getTmdbConfig() = backing.getTmdbConfig()
            override fun getUserSyncConfig() = backing.getUserSyncConfig()
            override fun clearSmbDvrConfig() { throw IllegalStateException("Keystore SMB delete error") }
            override fun clearJellyfinConfig() {
                clearJellyfinAttempts.incrementAndGet()
                throw IllegalStateException("Keystore JF delete error")
            }
            override fun clearPlexConfig() {
                clearPlexAttempts.incrementAndGet()
                throw IllegalStateException("Keystore Plex delete error")
            }
        }

        withStore(secretStore = throwingVault, autoStartStartupLoads = true) { store, _, _ ->
            withTimeout(5_000) {
                store.uiState.first { it.smbDvr.enabled && it.jellyfin.isConfigured && it.plex.isConfigured }
            }
            val smbCallback = CompletableDeferred<Boolean>()
            store.clearSmbDvrConfig { smbCallback.complete(it) }
            assertFalse(withTimeout(5_000) { smbCallback.await() })
            assertTrue(store.uiState.value.smbDvr.enabled)

            store.dismissToast()
            store.disconnectJellyfin()
            val jfToast = withTimeout(5_000) { store.toastState.first { it != null } }
            assertNotNull(jfToast)
            assertEquals(1, clearJellyfinAttempts.get())
            assertTrue(store.uiState.value.jellyfin.isConfigured)

            store.disconnectPlex()
            withTimeout(5_000) { store.uiState.first { it.plex.errorMessage != null } }
            assertEquals(1, clearPlexAttempts.get())
            assertTrue(store.uiState.value.plex.isConfigured)
        }
    }

    // -------------------------------------------------------------------------
    // D30: Followed programme uses display offset and does not poison key after DVR failure
    // -------------------------------------------------------------------------

    @Test
    fun d30_followedProgrammeUsesDisplayOffsetAndRetriesAfterTransientDvrFailure() = runBlocking {
        val nowSec = System.currentTimeMillis() / 1000L
        val src = PlaylistSourceEntity(
            id = "src-1",
            name = "Live TV",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            enabled = true,
        )
        val ch = ChannelEntity(
            channelId = "ch-1",
            sourceId = "src-1",
            streamRef = "http://example.invalid/live/ch1.ts",
            title = "Sports One",
            visibility = "visible",
        )
        val rawStartSec = nowSec + 7200L
        val rawEndSec = rawStartSec + 3600L
        val shiftedProg = EpgProgramEntity(
            sourceId = "src-1",
            tvgIdLower = "sports1",
            startEpochSec = rawStartSec,
            endEpochSec = rawEndSec,
            title = "Championship Live",
        ).withDisplayOffset(-60)

        val dvrDelegate = JvmDvrPlatform(InMemoryPreferencesStore())
        val attempts = AtomicInteger(0)
        val scheduled = CopyOnWriteArrayList<Recording>()
        val flakyDvrPlatform = object : DvrPlatform by dvrDelegate {
            override suspend fun scheduleRecording(
                item: Recording,
                prePaddingMinutes: Int,
                postPaddingMinutes: Int,
            ): Recording {
                if (attempts.incrementAndGet() == 1) {
                    throw IOException("Transient DVR failure")
                }
                val saved = item.copy(id = "rec-${scheduled.size + 1}", status = Recording.SCHEDULED)
                scheduled.add(saved)
                return saved
            }
        }

        withStore(
            dvrPlatform = flakyDvrPlatform,
            autoStartStartupLoads = false,
            seedDb = { db ->
                db.playlistSourceDao().upsert(src)
                db.channelDao().insertBatch(listOf(ch))
            },
        ) { store, _, _ ->
            store.mutableUiState.update { cur ->
                cur.copy(
                    sources = listOf(src),
                    allEnabledChannels = listOf(ch),
                    epgByChannelId = mapOf("ch-1" to listOf(shiftedProg)),
                )
            }

            // 1. Toggle follow with autoRecord=true -> first attempt throws transient failure
            store.uxPersonalization.toggleFollowProgramme(
                title = "Championship Live",
                channelId = "ch-1",
                autoRecord = true,
            )
            withTimeout(5_000) {
                while (attempts.get() < 1) delay(20)
            }
            delay(100)
            assertEquals(0, scheduled.size)

            // 2. Re-evaluate -> retries cleanly and schedules with display-offset corrected times (-60 min)
            store.uxPersonalization.evaluateFollowedProgrammesAsync()
            withTimeout(5_000) {
                while (scheduled.isEmpty()) delay(20)
            }
            assertEquals(1, scheduled.size)
            assertEquals(shiftedProg.startEpochSec * 1000L, scheduled.single().startMs)
            assertEquals(shiftedProg.endEpochSec * 1000L, scheduled.single().endMs)

            // 3. Re-evaluate again -> deduplicates without scheduling duplicate
            store.uxPersonalization.evaluateFollowedProgrammesAsync()
            delay(100)
            assertEquals(1, scheduled.size)
        }
    }

    // -------------------------------------------------------------------------
    // D31: Custom seed bootstrap failure delays background init and recovers on retry
    // -------------------------------------------------------------------------

    @Test
    fun d31_customSeedBootstrapFailureHoldsBackgroundInitUntilRetrySucceeds() = runBlocking {
        val bootAttempts = AtomicInteger(0)
        val prefs = fullModulesPrefs()
        withStore(
            prefs = prefs,
            autoStartStartupLoads = true,
            initialCustomSeedPresent = true,
            runCustomSeedBootstrap = {
                if (bootAttempts.incrementAndGet() == 1) {
                    CustomSeedBootstrapResult(
                        state = CustomSeedBootstrapState.FAILED,
                        errorMessage = "Seed vault write failed",
                        seedPresent = true,
                        recoveryRequired = true,
                    )
                } else {
                    CustomSeedBootstrapResult(
                        state = CustomSeedBootstrapState.NONE_OR_DONE,
                        seedPresent = true,
                    )
                }
            },
            seedDb = { db ->
                db.playlistSourceDao().upsert(
                    PlaylistSourceEntity(
                        id = "src-after-seed",
                        name = "Seeded",
                        sourceType = SourceType.M3U_PLAYLIST.name,
                        classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
                        enabled = true,
                    ),
                )
            },
        ) { store, _, _ ->
            withTimeout(5_000) {
                store.uiState.first { !it.customSeedImportPending && it.customSeedImportError == "Seed vault write failed" }
            }
            assertTrue(store.uiState.value.sources.isEmpty())
            assertTrue(store.uiState.value.customSeedRecoveryRequired)
            store.continueAfterCustomSeedFailure()
            assertEquals("Seed vault write failed", store.uiState.value.customSeedImportError)
            assertTrue(store.uiState.value.sources.isEmpty())

            store.retryCustomSeedBootstrap()
            withTimeout(5_000) {
                store.uiState.first {
                    !it.customSeedImportPending &&
                        it.customSeedImportError == null &&
                        it.sources.any { s -> s.id == "src-after-seed" }
                }
            }
            assertEquals(2, bootAttempts.get())
        }
    }

    // -------------------------------------------------------------------------
    // D32: CustomSeedImporter.applyPayloadSuspend atomic commit & secretStore rollback
    // -------------------------------------------------------------------------

    @Test
    fun d32_customSeedImporterSuspendCommitsAndRollsBackAtomicallyOnSecretFailure() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-seed-rollback-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(dir.resolve("dialbird.db"))
        try {
            val prefs = InMemoryPreferencesStore()
            val backingSecrets = InMemorySecretStore()
            val seedV1 = """
                {
                  "seedId": "seed-v1",
                  "replaceExisting": true,
                  "sources": [
                    {
                      "id": "src_xt_1",
                      "name": "Seed XC 1",
                      "sourceType": "XTREAM",
                      "classificationMode": "RAW_PROVIDER_SMART_FILTER",
                      "xtreamBaseUrl": "https://primary.example.com:8443/",
                      "xtreamUsername": "demo-user",
                      "xtreamPassword": "secret"
                    }
                  ]
                }
            """.trimIndent()
            assertTrue(
                CustomSeedImporter.applyPayloadSuspend(
                    payload = requireNotNull(CustomSeedImporter.parseSeedJson(seedV1)),
                    prefs = prefs,
                    db = db,
                    secretStore = backingSecrets,
                ),
            )
            assertEquals("seed-v1", prefs.getString(CustomSeedImporter.PREF_SEED_APPLIED_ID, null))
            assertEquals("secret", backingSecrets.getSecrets("src_xt_1").xtreamPassword)
            assertEquals(1, db.playlistSourceDao().getAll().size)

            // Updating to seed-v2 while secretStore fails rolls back BOTH Room rows & secretStore & applied ID
            val failingStore = object : SourceSecretProvider by backingSecrets, CustomSeedRecoveryStore by backingSecrets {
                override fun setSecretsBatch(updates: Map<String, SourceSecrets>) {
                    throw IllegalStateException("Simulated keystore write failure")
                }
            }
            val seedV2 = """
                {
                  "seedId": "seed-v2",
                  "replaceExisting": true,
                  "sources": [
                    {
                      "id": "src_xt_2",
                      "name": "Seed XC 2",
                      "sourceType": "XTREAM",
                      "classificationMode": "RAW_PROVIDER_SMART_FILTER",
                      "xtreamBaseUrl": "https://backup1.example.com:8443/",
                      "xtreamUsername": "demo-user",
                      "xtreamPassword": "updated-password"
                    }
                  ]
                }
            """.trimIndent()
            val payloadV2 = requireNotNull(CustomSeedImporter.parseSeedJson(seedV2))
            val err = kotlin.runCatching {
                CustomSeedImporter.applyPayloadSuspend(
                    payload = payloadV2,
                    prefs = prefs,
                    db = db,
                    secretStore = failingStore,
                )
            }.exceptionOrNull()
            assertNotNull(err)
            assertEquals("seed-v1", prefs.getString(CustomSeedImporter.PREF_SEED_APPLIED_ID, null))
            assertEquals(listOf("src_xt_1"), db.playlistSourceDao().getAll().map { it.id })
            assertEquals("secret", backingSecrets.getSecrets("src_xt_1").xtreamPassword)
            assertEquals("", backingSecrets.getSecrets("src_xt_2").xtreamPassword)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // D49: homeSessionLocked persists and clears/withholds artwork auth token
    // -------------------------------------------------------------------------

    @Test
    fun d49_homeSessionLockedPersistsAcrossProfileSwitchAndWithholdsArtworkAuth() = runBlocking {
        val secretStore = InMemorySecretStore()
        secretStore.setPlexConfig(
            PlexConfig(
                enabled = true,
                accountToken = "plex-secret-token",
                clientIdentifier = "cid-1",
                serverName = "PlexNAS",
                serverMachineId = "m1",
                serverAccessToken = "srv-tok",
                ownerUserUuid = "owner-uuid",
                activeHomeUserUuid = "owner-uuid",
                homeUserTokens = mapOf("owner-uuid" to "srv-tok"),
                lanBaseUrls = listOf("http://192.168.1.50:32400"),
                homeSessionLocked = false,
            ),
        )
        val artworkTokens = CopyOnWriteArrayList<String?>()
        val fakePlexPlatform = object : PlexPlatform {
            override fun clearPlexArtworkAuth() {
                artworkTokens.add(null)
            }
            override fun setPlexArtworkAuth(origin: ParsedHttpUrl, token: String) {
                artworkTokens.add(token)
            }
        }
        val missingMemberProfile = UserProfileEntity(
            id = "guest",
            name = "Guest",
            plexHomeUserUuid = "missing-member-uuid",
        )
        withStore(secretStore = secretStore, plexPlatform = fakePlexPlatform) { store, _, _ ->
            store.plexController.syncPlexArtworkAuth(secretStore.getPlexConfig())
            assertEquals("srv-tok", artworkTokens.lastOrNull())

            store.plexController.onAppProfileSwitched(missingMemberProfile)
            assertTrue(store.uiState.value.plex.homeSessionLocked)
            val persisted = secretStore.getPlexConfig()
            assertTrue(persisted.homeSessionLocked)
            assertEquals("", persisted.effectiveTokenForUser())

            // Calling syncPlexArtworkAuth while locked clears auth instead of leaking owner/admin token
            store.plexController.syncPlexArtworkAuth(persisted)
            assertNull(artworkTokens.last())
        }
    }

    // -------------------------------------------------------------------------
    // D31 & D32: onForegroundStart seed-bootstrap gate & re-entrant init guards
    // -------------------------------------------------------------------------

    @Test
    fun d31_d32_onForegroundStartDefersUntilCustomSeedGateAndGuardsReentrantBootstrap() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-d31-fg-gate-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(dir.resolve("dialbird.db"))
        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        val engine = FakePlaybackEngine()
        val dbOpenCount = AtomicInteger(0)
        val reconcileCount = AtomicInteger(0)
        val bootAttempts = AtomicInteger(0)
        val firstAttemptGate = CompletableDeferred<CustomSeedBootstrapResult>()
        val plexNetworkCalls = AtomicInteger(0)
        val prefs = fullModulesPrefs()
        val secretStore = InMemorySecretStore().apply {
            setPlexConfig(
                PlexConfig(
                    enabled = true,
                    accountToken = "acct-tok",
                    serverName = "PlexNAS",
                    serverMachineId = "m1",
                    serverAccessToken = "srv-tok",
                    ownerUserUuid = "owner-uuid",
                    activeHomeUserUuid = "owner-uuid",
                    homeUserTokens = mapOf("owner-uuid" to "srv-tok"),
                    lanBaseUrls = listOf("http://192.168.1.50:32400"),
                ),
            )
        }
        val platformHost = object : StorePlatformHost by JvmStorePlatformHost() {
            override suspend fun reconcileAlarmsAndRecordings() {
                reconcileCount.incrementAndGet()
            }
        }
        val httpClient = IptvHttpClient(
            trackOkClient(
                OkHttpClient.Builder().addInterceptor { chain ->
                    plexNetworkCalls.incrementAndGet()
                    jsonResponse(chain.request(), 200, """{"MediaContainer":{"size":0}}""")
                }.build(),
            ),
        )
        var store: DialbirdStore? = null
        try {
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "src-seeded-fg",
                    name = "Seeded FG",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
                    enabled = true,
                ),
            )
            val created = DialbirdStore(
                parentScope = scope,
                prefs = prefs,
                parental = ParentalControls(prefs),
                secretStore = secretStore,
                dbProvider = {
                    dbOpenCount.incrementAndGet()
                    db
                },
                playbackEngine = engine,
                storePlatform = platformHost,
                espnFetcher = noOpEspn(),
                httpClient = httpClient,
                ioDispatcher = Dispatchers.IO,
                defaultDispatcher = Dispatchers.Default,
                mainImmediate = testDispatcher,
                autoStartStartupLoads = true,
                initialCustomSeedPresent = true,
                runCustomSeedBootstrap = {
                    val attempt = bootAttempts.incrementAndGet()
                    if (attempt == 1) {
                        firstAttemptGate.await()
                    } else {
                        CustomSeedBootstrapResult(
                            state = CustomSeedBootstrapState.NONE_OR_DONE,
                            seedPresent = true,
                        )
                    }
                },
            ).also { store = it }

            withContext(testDispatcher) {
                // 1. Entering foreground while CustomSeedApplier is in-flight must NOT touch dbProvider, DVR reconcile, or Plex
                created.onForegroundStart()
                assertTrue(created.isHostForeground)
                // Re-entrant calls while customSeedImportPending == true must be ignored
                created.retryCustomSeedBootstrap()
                created.continueAfterCustomSeedFailure()
                delay(50)
                assertEquals(0, dbOpenCount.get())
                assertEquals(0, reconcileCount.get())
                assertEquals(0, plexNetworkCalls.get())
                assertEquals(1, bootAttempts.get())

                // 2. Seed failure halts startup; repeated onForegroundStart while halted still does not open Room or reconcile
                firstAttemptGate.complete(
                    CustomSeedBootstrapResult(
                        state = CustomSeedBootstrapState.FAILED,
                        errorMessage = "Seed parse failed",
                        seedPresent = true,
                        recoveryRequired = false,
                    ),
                )
                withTimeout(5_000) {
                    created.uiState.first { !it.customSeedImportPending && it.customSeedImportError == "Seed parse failed" }
                }
                created.onForegroundStart()
                delay(50)
                assertEquals(0, dbOpenCount.get())
                assertEquals(0, reconcileCount.get())
                assertEquals(0, plexNetworkCalls.get())

                // 3. Continuing past non-recovery failure unblocks the gate, fires deferred foreground hooks, and ignores duplicate calls
                created.continueAfterCustomSeedFailure()
                created.continueAfterCustomSeedFailure()
                created.retryCustomSeedBootstrap()
                withTimeout(5_000) {
                    created.uiState.first {
                        !it.customSeedImportPending &&
                            it.customSeedImportError == null &&
                            it.sources.any { s -> s.id == "src-seeded-fg" }
                    }
                }
                withTimeout(5_000) {
                    while (reconcileCount.get() == 0) delay(15)
                }
                assertTrue(dbOpenCount.get() > 0)
                assertEquals(1, bootAttempts.get())
            }
        } finally {
            closeDatabaseAfterWork(
                scope = scope,
                db = db,
                store = store,
                onBeforeJoin = { withContext(testDispatcher) { store?.onCleared() } },
            )
            dir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // D10: Cold-start Plex foreground, network, and outbox enforce stored Home lock
    // -------------------------------------------------------------------------

    @Test
    fun d10_coldStartPlexForegroundNetworkAndOutboxEnforceStoredHomeLockBeforeInitializeFromStore() = runBlocking {
        val plexHits = CopyOnWriteArrayList<String>()
        val httpClient = IptvHttpClient(
            trackOkClient(
                OkHttpClient.Builder().addInterceptor { chain ->
                    val req = chain.request()
                    plexHits.add(req.url.toString())
                    val body = if ("/identity" in req.url.encodedPath) {
                        """{"MediaContainer":{"machineIdentifier":"m1","version":"1.41.0"}}"""
                    } else {
                        """{"MediaContainer":{"size":0}}"""
                    }
                    jsonResponse(req, 200, body)
                }.build(),
            ),
        )
        val secretStore = InMemorySecretStore().apply {
            setPlexConfig(
                PlexConfig(
                    enabled = true,
                    accountToken = "acct-tok",
                    clientIdentifier = "cid-cold-lock",
                    serverName = "PlexNAS",
                    serverMachineId = "m1",
                    serverAccessToken = "srv-tok",
                    ownerUserUuid = "owner-uuid",
                    activeHomeUserUuid = "owner-uuid",
                    homeUserTokens = mapOf("owner-uuid" to "srv-tok", "kid-uuid" to "kid-tok"),
                    lanBaseUrls = listOf("http://192.168.1.50:32400"),
                    homeSessionLocked = true,
                ),
            )
        }
        withStore(
            secretStore = secretStore,
            httpClient = httpClient,
            autoStartStartupLoads = false,
            seedDb = { db ->
                db.plexOfflineProgressOutboxDao().upsert(
                    PlexOfflineProgressOutboxEntity(
                        profileId = UserProfileEntity.DEFAULT_ID,
                        plexUserUuid = "kid-uuid",
                        serverMachineId = "m1",
                        ratingKey = "901",
                        positionMs = 180_000L,
                        durationMs = 900_000L,
                        markedWatched = false,
                        updatedAtEpochMs = 1_000L,
                    ),
                )
            },
        ) { store, db, _ ->
            // Before initializeFromStore(), uiState.plex.homeSessionLocked is still false on cold start!
            assertFalse(store.uiState.value.plex.homeSessionLocked)

            // 1. Persisted homeSessionLocked = true in secretStore blocks cold-start foreground, network reconnect, and outbox flush
            store.onForegroundStart()
            store.plexController.onNetworkConnectivityChanged()
            assertEquals(0, store.plexController.flushOfflineProgressOutbox())
            delay(80)
            assertTrue(plexHits.isEmpty())
            assertEquals(1, db.plexOfflineProgressOutboxDao().getPending().size)

            // 2. Unbound active profile with unverified multi-user/tracked Home owner also fails closed on cold start
            secretStore.setPlexConfig(secretStore.getPlexConfig().copy(homeSessionLocked = false))
            store.onForegroundStart()
            store.plexController.onNetworkConnectivityChanged()
            assertEquals(0, store.plexController.flushOfflineProgressOutbox())
            delay(80)
            assertTrue(plexHits.isEmpty())
            assertEquals(1, db.plexOfflineProgressOutboxDao().getPending().size)
        }
    }

    // -------------------------------------------------------------------------
    // C04: Kids / bound / restricted profiles cannot switch Plex Home users
    // C06: A locked Kids profile cannot create the parental PIN
    // -------------------------------------------------------------------------

    @Test
    fun c04_boundKidsProfilePlexHomeSwitchIsRejectedAndC06KidsCannotCreateParentPin() = runBlocking {
        val kidsBound = UserProfileEntity(id = "kids-bound", name = "Kid", isKidsProfile = true, plexHomeUserUuid = "u-kid")
        val adultBound = UserProfileEntity(id = "adult-bound", name = "Parent", plexHomeUserUuid = "u-parent")

        // Pure state policy.
        val kidsState = MainUiState(activeProfile = kidsBound, profiles = listOf(kidsBound))
        assertTrue(kidsState.isKidsModeRestricted)
        assertTrue(kidsState.allowsPlexHomeSwitchTo("u-kid"), "Own bound Plex Home user stays reachable")
        assertTrue(kidsState.allowsPlexHomeSwitchTo(" U-KID "))
        assertFalse(kidsState.allowsPlexHomeSwitchTo("u-owner"))
        assertFalse(kidsState.allowsPlexHomeSwitchTo(""))
        val kidsUnbound = kidsState.copy(activeProfile = kidsBound.copy(plexHomeUserUuid = null))
        assertFalse(kidsUnbound.allowsPlexHomeSwitchTo("u-owner"))
        // Parent PIN verified (Kids settings unlocked with the admin PIN) allows the switch.
        assertTrue(kidsState.copy(kidsSettingsUnlocked = true).isParentPinVerified)
        assertTrue(kidsState.copy(kidsSettingsUnlocked = true).allowsPlexHomeSwitchTo("u-owner"))
        // Adult profile bound to a different Plex Home user needs the parent PIN.
        val adultState = MainUiState(activeProfile = adultBound, profiles = listOf(adultBound))
        assertFalse(adultState.allowsPlexHomeSwitchTo("u-owner"))
        assertFalse(adultState.copy(kidsSettingsUnlocked = true).allowsPlexHomeSwitchTo("u-owner"))
        assertTrue(adultState.copy(parent = ParentRules(enabled = true, unlocked = true)).allowsPlexHomeSwitchTo("u-owner"))
        // Parental lock blocks even unbound profiles; unrestricted unbound profiles are unaffected.
        assertFalse(MainUiState(parent = ParentRules(enabled = true, unlocked = false)).allowsPlexHomeSwitchTo("u-owner"))
        assertTrue(MainUiState().allowsPlexHomeSwitchTo("u-owner"))

        // Store entry rejects before any network call and leaves the stored session untouched.
        val requestedUrls = CopyOnWriteArrayList<String>()
        val secretStore = InMemorySecretStore()
        secretStore.setPlexConfig(
            PlexConfig(
                enabled = true,
                accountToken = "acct-token",
                serverName = "PlexNAS",
                serverMachineId = "m1",
                serverAccessToken = "srv-token",
                ownerUserUuid = "u-owner",
                activeHomeUserUuid = "u-kid",
                homeUserTokens = mapOf("u-kid" to "kid-token"),
                lanBaseUrls = listOf("http://192.168.1.50:32400"),
            ),
        )
        withStore(
            secretStore = secretStore,
            httpClient = IptvHttpClient(
                trackOkClient(
                    OkHttpClient.Builder().addInterceptor { chain ->
                        requestedUrls.add(chain.request().url.toString())
                        throw IOException("Offline test")
                    }.build(),
                ),
            ),
        ) { store, _, _ ->
            store.mutableUiState.update { it.copy(activeProfile = kidsBound, profiles = listOf(kidsBound)) }
            assertFalse(store.switchPlexHomeUser("u-owner", null))
            assertFalse(store.uiState.value.allowsPlexHomeSwitchTo("u-owner"))
            val cfg = secretStore.getPlexConfig()
            assertEquals("u-kid", cfg.activeHomeUserUuid)
            assertFalse(cfg.homeUserTokens.containsKey("u-owner"))
            assertTrue(requestedUrls.none { it.contains("/switch") }, "No Plex Home switch request may be sent")

            // C06: a locked Kids profile cannot create the parental PIN.
            val err = store.submitParentPin("1234", create = true)
            assertNotNull(err)
            assertFalse(store.uiState.value.parent.enabled)
        }
    }

    // -------------------------------------------------------------------------
    // P1-3: Episode -> Series Rating Inheritance Across Details, Supervision, Downloads & IPTV VOD CW
    // -------------------------------------------------------------------------

    @Test
    fun p13_episodeInheritsSeriesRatingInDetailsPlaybackSupervisionDownloadsAndIptvVodContinueWatching() = runBlocking {
        val epBytes = "KIDS_EPISODE_MP4_PAYLOAD".encodeToByteArray()
        val plexBase = "http://192.168.1.50:32400"
        val jfBase = "http://192.168.1.60:8096"
        val secretStore = InMemorySecretStore().apply {
            setPlexConfig(
                PlexConfig(
                    enabled = true,
                    accountToken = "acct-tok",
                    clientIdentifier = "cid-p13",
                    serverName = "PlexHome",
                    serverMachineId = "m-p13",
                    serverAccessToken = "srv-tok",
                    ownerUserUuid = "u-kid",
                    activeHomeUserUuid = "u-kid",
                    homeUserTokens = mapOf("u-kid" to "kid-tok"),
                    lanBaseUrls = listOf(plexBase),
                ),
            )
            setJellyfinConfig(
                JellyfinConfig(
                    enabled = true,
                    serverUrl = jfBase,
                    serverName = "JellyfinHome",
                    userId = "jf-user-1",
                    username = "Kid",
                    accessToken = "jf-tok",
                    deviceId = "jf-dev-1",
                ),
            )
        }
        val httpClient = IptvHttpClient(
            trackOkClient(
                IptvHttpClient.createGuardedClient(defaultAllowPrivateLan = true).newBuilder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        val path = req.url.encodedPath
                    when {
                        path == "/identity" ->
                            jsonResponse(req, 200, """{"MediaContainer":{"machineIdentifier":"m-p13","version":"1.41.0"}}""")
                        path == "/library/metadata/100" ->
                            jsonResponse(
                                req,
                                200,
                                """{"MediaContainer":{"Metadata":[{"ratingKey":"100","key":"/library/metadata/100/children","type":"show","title":"Kids Adventure","contentRating":"TV-PG","librarySectionTitle":"Kids TV"}]}}""",
                            )
                        path == "/library/metadata/100/children" ->
                            jsonResponse(
                                req,
                                200,
                                """{"MediaContainer":{"Metadata":[{"ratingKey":"101","key":"/library/metadata/101/children","type":"season","title":"Season 1","parentRatingKey":"100","index":1}]}}""",
                            )
                        path == "/library/metadata/101" ->
                            jsonResponse(
                                req,
                                200,
                                """{"MediaContainer":{"Metadata":[{"ratingKey":"101","key":"/library/metadata/101/children","type":"season","title":"Season 1","parentRatingKey":"100","index":1}]}}""",
                            )
                        path == "/library/metadata/101/children" || path == "/library/metadata/100/allLeaves" ->
                            jsonResponse(
                                req,
                                200,
                                """{"MediaContainer":{"Metadata":[
                                    {"ratingKey":"102","key":"/library/metadata/102","type":"episode","title":"Pilot","parentRatingKey":"101","grandparentRatingKey":"100","grandparentTitle":"Kids Adventure","parentIndex":1,"index":1,"Media":[{"container":"mp4","Part":[{"id":1,"key":"/library/parts/1/file.mp4","container":"mp4","size":${epBytes.size}}]}]},
                                    {"ratingKey":"103","key":"/library/metadata/103","type":"episode","title":"Mature Bonus","contentRating":"TV-MA","parentRatingKey":"101","grandparentRatingKey":"100","grandparentTitle":"Kids Adventure","parentIndex":1,"index":2,"Media":[{"container":"mp4","Part":[{"id":2,"key":"/library/parts/2/file.mp4","container":"mp4","size":${epBytes.size}}]}]}
                                ]}}""",
                            )
                        path == "/library/metadata/200" ->
                            jsonResponse(
                                req,
                                200,
                                """{"MediaContainer":{"Metadata":[{"ratingKey":"200","key":"/library/metadata/200/children","type":"show","title":"Adult Drama","contentRating":"TV-MA","librarySectionTitle":"TV Shows"}]}}""",
                            )
                        path == "/library/metadata/200/allLeaves" ->
                            jsonResponse(
                                req,
                                200,
                                """{"MediaContainer":{"Metadata":[
                                    {"ratingKey":"202","key":"/library/metadata/202","type":"episode","title":"Uncensored Ep","parentRatingKey":"201","grandparentRatingKey":"200","grandparentTitle":"Adult Drama","parentIndex":1,"index":1,"Media":[{"container":"mp4","Part":[{"id":9,"key":"/library/parts/9/file.mp4","container":"mp4","size":${epBytes.size}}]}]}
                                ]}}""",
                            )
                        path.startsWith("/library/parts/") || path.startsWith("/Videos/") ->
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .header("Content-Length", epBytes.size.toString())
                                .body(epBytes.toResponseBody("video/mp4".toMediaType()))
                                .build()
                        path == "/Users/jf-user-1/Items/jf-series-pg" ->
                            jsonResponse(
                                req,
                                200,
                                """{"Id":"jf-series-pg","Name":"JellyKids","Type":"Series","OfficialRating":"TV-PG","Overview":"Safe series"}""",
                            )
                        path == "/Shows/jf-series-pg/Seasons" ->
                            jsonResponse(
                                req,
                                200,
                                """{"Items":[{"Id":"jf-season-1","Name":"Season 1","Type":"Season","SeriesId":"jf-series-pg","IndexNumber":1}]}""",
                            )
                        path == "/Shows/jf-series-pg/Episodes" ->
                            jsonResponse(
                                req,
                                200,
                                """{"Items":[
                                    {"Id":"jf-ep-1","Name":"Blank Rated Ep","Type":"Episode","SeriesId":"jf-series-pg","SeriesName":"JellyKids","SeasonId":"jf-season-1","ParentIndexNumber":1,"IndexNumber":1},
                                    {"Id":"jf-ep-2","Name":"Teen Ep","Type":"Episode","OfficialRating":"TV-14","SeriesId":"jf-series-pg","SeriesName":"JellyKids","SeasonId":"jf-season-1","ParentIndexNumber":1,"IndexNumber":2}
                                ]}""",
                            )
                        else -> jsonResponse(req, 404, "{}")
                    }
                }
                .build(),
            ),
        )

        val kidsProfile = UserProfileEntity(id = "kids-p13", name = "Kids", isKidsProfile = true, plexHomeUserUuid = "u-kid")
        withStore(
            secretStore = secretStore,
            httpClient = httpClient,
            seedDb = { db ->
                db.userProfileDao().upsert(kidsProfile)
            },
        ) { store, db, _ ->
            store.mutableUiState.update { cur ->
                cur.copy(
                    activeProfile = kidsProfile,
                    profiles = listOf(kidsProfile),
                    plex = cur.plex.copy(
                        isConfigured = true,
                        serverMachineId = "m-p13",
                        activeHomeUserUuid = "u-kid",
                    ),
                    jellyfin = cur.jellyfin.copy(
                        enabled = true,
                        isConfigured = true,
                        serverUrl = jfBase,
                        userId = "jf-user-1",
                        views = listOf(JellyfinLibraryView("v-kids", "Kids TV")),
                        selectedViewId = "v-kids",
                    ),
                )
            }

            // 1. Plex openItemDetail: Show (TV-PG) -> Season inherits TV-PG -> Episode inherits TV-PG (TV-MA episode filtered out)
            val plexShow = PlexMediaItem(
                ratingKey = "100",
                key = "/library/metadata/100/children",
                type = "show",
                title = "Kids Adventure",
                contentRating = "TV-PG",
                librarySectionTitle = "Kids TV",
            )
            store.plexController.openItemDetail(plexShow)
            val loadedSeason = withTimeout(5_000) {
                store.uiState.first { !it.plex.isLoadingDetail && it.plex.detailChildren.isNotEmpty() }
            }.plex.detailChildren.single()
            assertEquals("101", loadedSeason.ratingKey)
            assertEquals("TV-PG", loadedSeason.contentRating)
            assertEquals("Kids TV", loadedSeason.librarySectionTitle)

            store.plexController.openItemDetail(loadedSeason)
            val loadedPlexEpisodes = withTimeout(5_000) {
                store.uiState.first {
                    !it.plex.isLoadingDetail &&
                        it.plex.detailItem?.ratingKey == "101" &&
                        it.plex.detailChildren.any { ep -> ep.ratingKey == "102" }
                }
            }.plex.detailChildren
            assertEquals(listOf("102"), loadedPlexEpisodes.map { it.ratingKey })
            assertEquals("TV-PG", loadedPlexEpisodes.single().contentRating)

            // 2. Jellyfin openJellyfinDetail: Series (TV-PG) -> Episode inherits TV-PG (TV-14 episode filtered out)
            val jfSeries = JellyfinItem(
                id = "jf-series-pg",
                name = "JellyKids",
                type = "Series",
                officialRating = "TV-PG",
                libraryViewName = "Kids TV",
            )
            store.openJellyfinDetail(jfSeries)
            val loadedJfEpisodes = withTimeout(5_000) {
                store.uiState.first {
                    !it.jellyfin.isLoadingDetail &&
                        it.jellyfin.selectedDetailItem?.id == "jf-series-pg" &&
                        it.jellyfin.detailEpisodes.isNotEmpty()
                }
            }.jellyfin.detailEpisodes
            assertEquals(listOf("jf-ep-1"), loadedJfEpisodes.map { it.id })
            assertEquals("TV-PG", loadedJfEpisodes.single().officialRating)

            // 3. Playback supervision (isTargetAllowedByRules) inherits resident series/show rating for blank-rated episodes
            val rawBlankJfEp = JellyfinItem(
                id = "jf-ep-raw",
                name = "Raw Blank Ep",
                type = "Episode",
                officialRating = "",
                seriesId = "jf-series-pg",
                libraryViewName = "Kids TV",
            )
            val jfTarget = ActivePlaybackTarget.JellyfinItemTarget(
                item = rawBlankJfEp,
                plan = JellyfinPlaybackPlan(
                    itemId = "jf-ep-raw",
                    mediaSourceId = "ms-1",
                    playSessionId = "ps-1",
                    directPlayUrl = "$jfBase/Videos/jf-ep-raw/stream.mp4",
                ),
                usingTranscode = false,
                nextEpisode = null,
                episodeQueue = emptyList(),
            )
            assertTrue(store.isTargetAllowedByRules(jfTarget, ParentRules(), profile = kidsProfile))

            val rawBlankPlexEp = PlexMediaItem(
                ratingKey = "102",
                key = "/library/metadata/102",
                type = "episode",
                title = "Pilot",
                contentRating = "",
                parentRatingKey = "101",
                grandparentRatingKey = "100",
                librarySectionTitle = "Kids TV",
            )
            val plexTarget = ActivePlaybackTarget.PlexItemTarget(
                item = rawBlankPlexEp,
                plan = PlexPlaybackPlan(
                    ratingKey = "102",
                    sessionIdentifier = "sess-102",
                    playbackMode = PlexPlaybackMode.FORCE_DIRECT_PLAY,
                    routeTier = PlexRouteTier.LAN_HTTP,
                    primaryUrl = "$plexBase/library/parts/1/file.mp4",
                ),
                nextEpisode = null,
                episodeQueue = emptyList(),
            )
            assertTrue(store.isTargetAllowedByRules(plexTarget, ParentRules(), profile = kidsProfile))

            // If resident series is TV-MA (or missing), blank-rated episode fails closed under Kids ceiling
            store.mutableUiState.update { cur ->
                cur.copy(
                    jellyfin = cur.jellyfin.copy(selectedDetailItem = jfSeries.copy(officialRating = "TV-MA")),
                    plex = cur.plex.copy(detailItem = plexShow.copy(ratingKey = "101", contentRating = "TV-MA"), detailChildren = emptyList()),
                )
            }
            assertFalse(store.isTargetAllowedByRules(jfTarget, ParentRules(), profile = kidsProfile))
            assertFalse(store.isTargetAllowedByRules(plexTarget, ParentRules(), profile = kidsProfile))

            // 4. Jellyfin download enqueueing & Plex Smart Downloads inherit parent series rating
            // (P0-05: locked Kids profile blocks download enqueueing until a parent unlocks Kids settings,
            // while Kids profile's TV-PG rating ceiling remains enforced.)
            store.mutableUiState.update { cur ->
                cur.copy(
                    jellyfin = cur.jellyfin.copy(selectedDetailItem = jfSeries),
                    plex = cur.plex.copy(detailItem = plexShow),
                )
            }
            val blockedLockedJfDlId = store.vodDownloadController.enqueueJellyfinDownload(
                item = rawBlankJfEp.copy(
                    libraryViewName = store.resolveJellyfinViewName(rawBlankJfEp, store.uiStateHolder.value),
                    officialRating = store.singlePlayback.mediaPipelines.jellyfinParentalRating(rawBlankJfEp, store.uiStateHolder.value),
                ),
                streamUrl = "$jfBase/Videos/jf-ep-raw/stream.mp4",
                allowPrivateLan = true,
            )
            assertEquals("", blockedLockedJfDlId, "Locked Kids profile must block offline download enqueueing (P0-05)")
            store.mutableUiState.update { it.copy(kidsSettingsUnlocked = true) }
            val jfDlId = store.vodDownloadController.enqueueJellyfinDownload(
                item = rawBlankJfEp.copy(
                    libraryViewName = store.resolveJellyfinViewName(rawBlankJfEp, store.uiStateHolder.value),
                    officialRating = store.singlePlayback.mediaPipelines.jellyfinParentalRating(rawBlankJfEp, store.uiStateHolder.value),
                ),
                streamUrl = "$jfBase/Videos/jf-ep-raw/stream.mp4",
                allowPrivateLan = true,
            )
            assertTrue(jfDlId.isNotBlank(), "Blank-rated Jellyfin episode of TV-PG series must enqueue for unlocked Kids profile")
            val completedJfDl = withTimeout(5_000) {
                var row: VodDownloadEntity? = null
                while (row?.status != VodDownloadEntity.STATUS_COMPLETED) {
                    row = db.vodDownloadDao().getById(jfDlId)
                    if (row?.status != VodDownloadEntity.STATUS_COMPLETED) delay(20)
                }
                row!!
            }
            assertTrue(store.canAccessOfflineDownload(completedJfDl, store.uiState.value))

            db.plexDownloadRuleDao().upsert(
                PlexDownloadRuleEntity(
                    profileId = kidsProfile.id,
                    serverMachineId = "m-p13",
                    seriesRatingKey = "100",
                    seriesTitle = "Kids Adventure",
                    keepNextUnwatchedCount = 2,
                    wifiOnly = false,
                    downloadMode = PlexDownloadMode.ORIGINAL.name,
                    enabled = true,
                ),
            )
            db.plexDownloadRuleDao().upsert(
                PlexDownloadRuleEntity(
                    profileId = kidsProfile.id,
                    serverMachineId = "m-p13",
                    seriesRatingKey = "200",
                    seriesTitle = "Adult Drama",
                    keepNextUnwatchedCount = 2,
                    wifiOnly = false,
                    downloadMode = PlexDownloadMode.ORIGINAL.name,
                    enabled = true,
                ),
            )
            val smartRes = store.vodDownloadController.evaluatePlexSmartRules(
                config = secretStore.getPlexConfig(),
                baseUrl = plexBase,
                routeTier = PlexRouteTier.LAN_HTTP,
            )
            assertEquals(1, smartRes.enqueuedCount, "Only TV-PG show's blank-rated episode 102 may download; TV-MA ep 103 & TV-MA show 200 blocked")
            assertNotNull(db.vodDownloadDao().findAllByItem("plex_episode", "102", kidsProfile.id).firstOrNull())
            assertNull(db.vodDownloadDao().findAllByItem("plex_episode", "103", kidsProfile.id).firstOrNull())
            assertNull(db.vodDownloadDao().findAllByItem("plex_episode", "202", kidsProfile.id).firstOrNull())
            store.mutableUiState.update { it.copy(kidsSettingsUnlocked = false) }

            // 5. IPTV VOD Continue Watching under rating ceiling checks resident VOD item/series rating and fails closed when unrated/absent
            val pgSeries = VodCatalogItem(
                id = "vod-series-pg",
                sourceId = "s1",
                kind = VodKind.SERIES,
                title = "Family Series",
                categoryId = "family",
                categoryName = "Family",
                rating = "TV-PG",
            )
            val pgSeriesEp = VodEpisodeItem(
                id = "vod-ep-pg-1",
                seasonNumber = 1,
                episodeNumber = 1,
                title = "Episode 1",
            )
            val matureMovie = VodCatalogItem(
                id = "vod-movie-r",
                sourceId = "s1",
                kind = VodKind.MOVIE,
                title = "Mature Action",
                categoryId = "movies",
                categoryName = "Movies",
                rating = "R",
            )
            val unratedMovie = matureMovie.copy(id = "vod-movie-unrated", title = "Mystery Unrated", rating = "")

            fun vodProgress(itemId: String, title: String, category: String, updatedMs: Long) = PlaybackProgressEntity(
                itemKey = PlaybackProgressEntity.buildKey("iptv_vod", itemId),
                itemType = "iptv_vod",
                itemId = itemId,
                title = title,
                channelId = category,
                positionMs = 30_000L,
                durationMs = 120_000L,
                updatedAtEpochMs = updatedMs,
                profileId = kidsProfile.id,
            )
            val progAllowedEp = vodProgress("vod-ep-pg-1", "Family Series S1E1", "Family", 4_000L)
            val progMature = vodProgress("vod-movie-r", "Mature Action", "Movies", 3_000L)
            val progUnrated = vodProgress("vod-movie-unrated", "Mystery Unrated", "Movies", 2_000L)
            val progMissing = vodProgress("vod-missing", "Non-Resident Movie", "Movies", 1_000L)

            val kidsCwState = store.uiState.value.copy(
                iptvVodEnabled = true,
                iptvVod = IptvVodUiState(
                    items = listOf(pgSeries, matureMovie, unratedMovie),
                    selectedDetail = VodDetailInfo(
                        item = pgSeries,
                        seasons = mapOf(1 to listOf(pgSeriesEp)),
                    ),
                ),
                continueWatching = listOf(progAllowedEp, progMature, progUnrated, progMissing),
            )
            val unifiedKids = store.computeUnifiedContinueWatching(kidsCwState)
            assertEquals(
                listOf(progAllowedEp.itemKey),
                unifiedKids.filter { it.source == ContinueWatchingSource.IPTV_VOD }.map { it.key },
            )

            // Non-ceiling adult profile preserves non-resident IPTV VOD Continue Watching behavior
            val adultProfile = UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Adult", isKidsProfile = false)
            val adultProgs = listOf(progAllowedEp, progMissing).map { it.copy(profileId = adultProfile.id) }
            val adultCwState = kidsCwState.copy(
                activeProfile = adultProfile,
                parent = ParentRules(),
                iptvVod = IptvVodUiState(),
                continueWatching = adultProgs,
            )
            val unifiedAdult = store.computeUnifiedContinueWatching(adultCwState)
            assertEquals(
                adultProgs.map { it.itemKey },
                unifiedAdult.filter { it.source == ContinueWatchingSource.IPTV_VOD }.map { it.key },
            )
        }
    }

    // -------------------------------------------------------------------------
    // P2-1 / C01: Authoritative Shared KMP Multi-View Tile Cap & addGameToMultiView Guard
    // -------------------------------------------------------------------------

    @Test
    fun p21_c01_multiViewLayoutTileCapUnifiesTwoTileAliasesAndRejectsThirdGameWithoutTruncation() = runBlocking {
        val budget4 = MultiViewBudget(
            sourceConnectionSum = 4,
            deviceDecoderCap = 4,
            maxConcurrentTiles = 4,
            isMultiViewSupported = true,
            allowedLayouts = listOf("2-split", "2x2", "1+3"),
        )
        assertEquals(2, budget4.maxTilesForLayout("TWO_SIDE_BY_SIDE"))
        assertEquals(2, budget4.maxTilesForLayout("PIP"))
        assertEquals(2, budget4.maxTilesForLayout("PICTURE_IN_PICTURE"))
        assertEquals(2, budget4.maxTilesForLayout("1+1"))
        assertEquals(2, budget4.maxTilesForLayout("2-split"))
        assertEquals(4, budget4.maxTilesForLayout("2x2"))
        assertEquals(4, budget4.maxTilesForLayout("1+3"))
        assertEquals(2, MultiViewUiState(layout = "TWO_SIDE_BY_SIDE").effectiveMaxTiles(budget4))
        assertEquals(2, MultiViewUiState(layout = "PIP").effectiveMaxTiles(budget4))

        val src = PlaylistSourceEntity(
            id = "src-mv4",
            name = "Quad Sports",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            maxConnections = 4,
            enabled = true,
        )
        val channels = (1..3).map { idx ->
            ChannelEntity(
                channelId = "mv-ch-$idx",
                sourceId = src.id,
                streamRef = "http://example.invalid/live/$idx.ts",
                title = "Sports $idx",
                visibility = "visible",
            )
        }
        fun liveGame(idx: Int) = GameEventItem(
            gameId = "game-$idx",
            title = "Match $idx",
            isLive = true,
            primaryChannelId = "mv-ch-$idx",
            feeds = listOf(GameFeedOption(channelId = "mv-ch-$idx", sourceId = src.id, title = "Sports $idx")),
        )

        withStore(
            seedDb = { db ->
                db.playlistSourceDao().upsert(src)
                db.channelDao().insertBatch(channels)
            },
        ) { store, _, _ ->
            store.onForegroundStart()
            store.mutableUiState.update { cur ->
                cur.copy(
                    sources = listOf(src),
                    allEnabledChannels = channels,
                    multiViewBudget = budget4,
                    multiView = cur.multiView.copy(layout = "TWO_SIDE_BY_SIDE"),
                )
            }
            assertEquals(2, store.uiState.value.multiView.effectiveMaxTiles(store.uiState.value.multiViewBudget))
            assertEquals(
                listOf(
                    MultiViewLayoutPreset.TWO_SIDE_BY_SIDE,
                    MultiViewLayoutPreset.PIP,
                    MultiViewLayoutPreset.GRID_2X2,
                    MultiViewLayoutPreset.FOCUS_1_PLUS_3,
                ),
                store.availableMultiViewLayoutPresets(budget4),
            )

            store.addGameToMultiView(liveGame(1), feedIndex = 0)
            store.addGameToMultiView(liveGame(2), feedIndex = 0)
            assertEquals(listOf("mv-ch-1", "mv-ch-2"), store.uiState.value.multiView.tileChannels.map { it.channelId })

            // Adding a 3rd game while layout is TWO_SIDE_BY_SIDE must reject with toast instead of silently truncating!
            store.dismissToast()
            store.addGameToMultiView(liveGame(3), feedIndex = 0)
            assertEquals(listOf("mv-ch-1", "mv-ch-2"), store.uiState.value.multiView.tileChannels.map { it.channelId })
            assertNotNull(store.toastState.value?.message)
        }
    }

    @Test
    fun jellyfinSeriesDetailOpensAtTheSeasonBeingWatched() = runBlocking {
        val jfBase = "http://192.168.1.60:8096"
        val secretStore = InMemorySecretStore().apply {
            setJellyfinConfig(
                JellyfinConfig(
                    enabled = true,
                    serverUrl = jfBase,
                    serverName = "JellyfinHome",
                    userId = "jf-user-1",
                    username = "Viewer",
                    accessToken = "jf-tok",
                    deviceId = "jf-dev-1",
                ),
            )
        }
        val rawOkClient = IptvHttpClient.createGuardedClient(defaultAllowPrivateLan = true).newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val seasonId = req.url.queryParameter("SeasonId").orEmpty()
                when (req.url.encodedPath) {
                    "/Users/jf-user-1/Items/show-1" ->
                        jsonResponse(req, 200, """{"Id":"show-1","Name":"Dark Harbor","Type":"Series"}""")
                    "/Shows/show-1/Seasons" -> jsonResponse(
                        req,
                        200,
                        """{"Items":[{"Id":"season-1","Name":"Season 1","Type":"Season"},{"Id":"season-4","Name":"Season 4","Type":"Season"}]}""",
                    )
                    "/Shows/show-1/Episodes" -> jsonResponse(
                        req,
                        200,
                        """{"Items":[{"Id":"ep-of-$seasonId","Name":"Episode","Type":"Episode","SeriesId":"show-1","SeasonId":"$seasonId"}]}""",
                    )
                    else -> jsonResponse(req, 404, "{}")
                }
            }
            .build()
        val httpClient = IptvHttpClient(rawOkClient)
        val series = JellyfinItem(id = "show-1", name = "Dark Harbor", type = "Series", libraryViewName = "Shows")
        val watched = JellyfinItem(
            id = "s4e2", name = "Episode", type = "Episode", seriesId = "show-1", seasonId = "season-4", libraryViewName = "Shows",
        )
        try {
            withStore(secretStore = secretStore, httpClient = httpClient) { store, _, _ ->
                suspend fun openWith(resume: List<JellyfinItem>, nextUp: List<JellyfinItem>): Pair<String?, List<String>> {
                    store.mutableUiState.update { cur ->
                        cur.copy(
                            jellyfin = cur.jellyfin.copy(
                                enabled = true,
                                isConfigured = true,
                                serverUrl = jfBase,
                                userId = "jf-user-1",
                                resumeItems = resume,
                                nextUpItems = nextUp,
                            ),
                        )
                    }
                    store.openJellyfinDetail(series)
                    val loaded = withTimeout(5_000) {
                        store.uiState.first { !it.jellyfin.isLoadingDetail && it.jellyfin.detailEpisodes.isNotEmpty() }
                    }.jellyfin
                    return loaded.selectedSeasonId to loaded.detailEpisodes.map { it.id }
                }

                val earlier = watched.copy(id = "s1e3", seasonId = "season-1", lastPlayedEpochMs = 1_000L)
                assertEquals(
                    "season-4" to listOf("ep-of-season-4"),
                    openWith(resume = listOf(earlier, watched.copy(lastPlayedEpochMs = 2_000L)), nextUp = emptyList()),
                )
                assertEquals("season-4" to listOf("ep-of-season-4"), openWith(resume = emptyList(), nextUp = listOf(watched)))
                assertEquals("season-1" to listOf("ep-of-season-1"), openWith(resume = emptyList(), nextUp = emptyList()))
            }
        } finally {
            rawOkClient.shutdownForTest()
        }
    }
}
