package com.dialbird.app

import com.dialbird.app.data.config.BackupPlaybackSettings
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.ModuleGatingPolicy
import com.dialbird.app.data.config.ModulePreferenceKeys
import com.dialbird.app.data.config.ModuleUpgradeSignals
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SmbDvrSecretStore
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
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
import com.dialbird.app.plex.PlexPlaybackPlan
import com.dialbird.app.recording.AutoDvrRuleTypes
import com.dialbird.app.recording.Recording
import com.dialbird.app.sports.EspnFetchSnapshot
import com.dialbird.app.vm.core.EspnFetcher
import com.dialbird.app.vm.core.JvmSourceSyncPlatform
import com.dialbird.app.vm.core.JvmStorePlatformHost
import com.dialbird.app.vm.core.PlexPlatform
import com.dialbird.app.vm.core.SourceSyncPlatform
import com.dialbird.app.vm.core.StorePlatformHost
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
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
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class Wave4AModuleGatingAndRestoreTest {

    private val trackedOkClients = CopyOnWriteArrayList<okhttp3.OkHttpClient>()

    private fun trackOkClient(client: okhttp3.OkHttpClient): okhttp3.OkHttpClient =
        client.also { trackedOkClients.add(it) }

    @After
    fun tearDown() {
        trackedOkClients.forEach { it.shutdownForTest() }
        trackedOkClients.clear()
    }

    private class LocalFakePlaybackEngine : PlaybackEngine {
        private val listeners = CopyOnWriteArrayList<PlaybackEngineListener>()
        private val handles = ConcurrentHashMap<Int, FakeSlotHandle>()
        private val _slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
        override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots.asStateFlow()

        override fun acquireSlot(slotId: Int): PlayerSlotHandle =
            handles.getOrPut(slotId) { FakeSlotHandle(slotId) }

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
            override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {
                _slots.update { cur ->
                    cur + (slotId to PlayerSlotState(
                        slotId = slotId,
                        channelId = config.channelId,
                        isLive = config.isLive,
                        status = SlotPlaybackStatus.READY,
                        playWhenReady = config.playWhenReady,
                        isPlaying = config.playWhenReady,
                        currentStreamUrl = request.url,
                        hasMediaItem = true,
                    ))
                }
            }
            override fun play() = Unit
            override fun pause() = Unit
            override fun seekTo(positionMs: Long) = Unit
            override fun stop() = Unit
            override fun setVolume(volume: Float) = Unit
            override fun setPlaybackSpeed(speed: Float) = Unit
            override fun setAudioDelayMs(delayMs: Long) = Unit
            override fun setLoudnessMode(mode: BroadcastLoudnessMode) = Unit
            override fun selectTrack(type: TrackType, trackId: String?) = Unit
            override fun setVideoDecoderOverride(mode: VideoDecoderMode?) = Unit
            override fun snapshotDiagnostics(): StreamDiagnosticsSnapshot = StreamDiagnosticsSnapshot.EMPTY
        }
    }

    private fun createTempDb(): Pair<DialbirdDatabase, java.io.File> {
        val dir = Files.createTempDirectory("dialbird-wave4a-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(dir.resolve("dialbird.db"))
        return db to dir
    }

    private fun noOpEspnCounter(counter: AtomicInteger): EspnFetcher = EspnFetcher { _, _, _, _, _ ->
        counter.incrementAndGet()
        EspnFetchSnapshot(
            scoreboardEventsByLeague = emptyMap(),
            teamSchedules = emptyMap(),
            allEvents = emptyList(),
            scoresStale = false,
            lastSuccessEpochSec = 0.0,
        )
    }

    @Test
    fun v330UpgradeInfersEnabledModulesFromSavedSourcesPlexJellyfinAndDvrWithoutOnboardingFlag() = runBlocking {
        val (db, dir) = createTempDb()
        val (mainExecutor, mainDisp) = newDaemonSingleThreadDispatcher("wave4a-upgrade-main")
        Dispatchers.setMain(mainDisp)
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var store: DialbirdStore? = null
        try {
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "src-1",
                    name = "Saved IPTV",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                    enabled = true,
                    lastSyncEpochSec = System.currentTimeMillis() / 1000L,
                ),
            )
            db.recordingDao().upsert(
                Recording(
                    id = "rec-legacy",
                    channelId = "ch-1",
                    sourceId = "src-1",
                    channelTitle = "News",
                    groupKey = "News",
                    feedKey = "news",
                    title = "Legacy Recording",
                    startMs = 1_000L,
                    endMs = 2_000L,
                    status = Recording.COMPLETE,
                ),
            )
            val prefs = InMemoryPreferencesStore()
            // Intentionally NO onboarding_completed, NO modules_configured, NO enabled_app_modules_json.
            prefs.edit { putBoolean(ModulePreferenceKeys.KEY_IPTV_VOD_ENABLED, true) }

            val secrets = InMemorySecretStore()
            secrets.setPlexConfig(
                PlexConfig(
                    enabled = true,
                    accountToken = "plex-acct",
                    serverName = "Home Plex",
                    serverMachineId = "plex-m1",
                    lanBaseUrls = listOf("http://192.168.1.50:32400"),
                    serverAccessToken = "plex-srv",
                ),
            )
            secrets.setJellyfinConfig(
                JellyfinConfig(
                    enabled = true,
                    serverUrl = "https://jf.example.com",
                    accessToken = "jf-tok",
                    userId = "u-1",
                    username = "Noah",
                ),
            )

            val created = DialbirdStore(
                parentScope = scope,
                prefs = prefs,
                secretStore = secrets,
                jellyfinSecretStore = secrets,
                plexSecretStore = secrets,
                httpClient = IptvHttpClient(trackOkClient(okhttp3.OkHttpClient.Builder().addInterceptor { throw java.io.IOException("Offline test") }.build())),
                dbProvider = { db },
                playbackEngine = LocalFakePlaybackEngine(),
                espnFetcher = noOpEspnCounter(AtomicInteger(0)),
                ioDispatcher = Dispatchers.IO,
                defaultDispatcher = Dispatchers.Default,
                mainImmediate = mainDisp,
                autoStartStartupLoads = true,
            )
            store = created
            val st = withTimeout(5_000L) {
                created.uiState.first { it.modulesConfigured && it.plex.isConfigured && it.jellyfin.isConfigured }
            }
            assertEquals(
                EnabledAppModules(
                    iptvLive = true,
                    sportsHub = true,
                    dvrRecordings = true,
                    iptvVod = true,
                    plex = true,
                    jellyfin = true,
                ),
                st.enabledModules,
            )
            assertTrue(prefs.getBoolean(ModulePreferenceKeys.PREF_MODULE_IPTV_LIVE, false))
            assertTrue(prefs.getBoolean(ModulePreferenceKeys.PREF_MODULE_DVR, false))
            assertTrue(prefs.getBoolean(ModulePreferenceKeys.PREF_MODULE_PLEX, false))
            assertTrue(prefs.getBoolean(ModulePreferenceKeys.PREF_MODULE_JELLYFIN, false))
            assertTrue(prefs.getBoolean(ModulePreferenceKeys.DESKTOP_MODULE_PLEX, false))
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
    fun explicitFalseChoicesArePreservedAcrossHydrationEvenWhenCredentialsAndSourcesExist() = runBlocking {
        val (db, dir) = createTempDb()
        val (mainExecutor, mainDisp) = newDaemonSingleThreadDispatcher("wave4a-explicit-main")
        Dispatchers.setMain(mainDisp)
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var store: DialbirdStore? = null
        try {
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "src-1",
                    name = "Dormant IPTV",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                    enabled = true,
                ),
            )
            val prefs = InMemoryPreferencesStore()
            val explicit = EnabledAppModules(
                iptvLive = false,
                sportsHub = false,
                dvrRecordings = false,
                iptvVod = false,
                jellyfin = false,
                plex = true,
            )
            ModuleGatingPolicy.persistModules(prefs, explicit, configured = true)

            val secrets = InMemorySecretStore()
            secrets.setJellyfinConfig(
                JellyfinConfig(
                    enabled = true,
                    serverUrl = "https://jf.example.com",
                    accessToken = "jf-tok",
                    userId = "u-1",
                ),
            )
            val httpCalls = CopyOnWriteArrayList<String>()
            val blockingClient = trackOkClient(
                IptvHttpClient.createGuardedClient(defaultAllowPrivateLan = false)
                    .newBuilder()
                    .addInterceptor { chain ->
                        val url = chain.request().url.toString()
                        httpCalls.add(url)
                        throw IOException("Zero network allowed for disabled modules: $url")
                    }
                    .build(),
            )
            val espnCalls = AtomicInteger(0)
            val reconcileCalls = AtomicInteger(0)
            val periodicScheduleCalls = CopyOnWriteArrayList<Boolean>()
            val delegatePlatform = JvmStorePlatformHost()
            val storePlatform = object : StorePlatformHost by delegatePlatform {
                override suspend fun reconcileAlarmsAndRecordings() {
                    reconcileCalls.incrementAndGet()
                }
            }
            val delegateSyncPlatform = JvmSourceSyncPlatform()
            val syncPlatform = object : SourceSyncPlatform by delegateSyncPlatform {
                override fun schedulePeriodicSync(
                    intervalHours: Int,
                    enabled: Boolean,
                    allowMetered: Boolean?,
                    forceUpdate: Boolean,
                ) {
                    periodicScheduleCalls.add(enabled)
                }
            }

            val created = DialbirdStore(
                parentScope = scope,
                prefs = prefs,
                secretStore = secrets,
                jellyfinSecretStore = secrets,
                plexSecretStore = secrets,
                dbProvider = { db },
                playbackEngine = LocalFakePlaybackEngine(),
                storePlatform = storePlatform,
                sourceSyncPlatform = syncPlatform,
                httpClient = IptvHttpClient(blockingClient),
                espnFetcher = noOpEspnCounter(espnCalls),
                ioDispatcher = Dispatchers.IO,
                defaultDispatcher = Dispatchers.Default,
                mainImmediate = mainDisp,
                autoStartStartupLoads = true,
            )
            store = created
            delay(150L)
            created.onForegroundStart()
            created.syncSharedNasDvrLibrary(silent = true)
            created.evaluateAutoDvrRules()
            created.refreshSportsData(force = true)
            created.loadJellyfinHome(forceRefresh = true)
            delay(100L)

            val st = created.uiState.value
            assertEquals(explicit, st.enabledModules)
            assertFalse(st.jellyfin.isConfigured)
            assertEquals(0, reconcileCalls.get())
            assertEquals(0, espnCalls.get())
            assertEquals(0, httpCalls.size)

            // Disabling Plex and enabling IPTV cancels Plex and flips periodic sync cleanly.
            created.setEnabledAppModules(
                EnabledAppModules(iptvLive = true, sportsHub = false, dvrRecordings = false, plex = false),
            )
            assertFalse(created.uiState.value.enabledModules.plex)
            assertFalse(created.uiState.value.enabledModules.effectiveDvr)
            assertFalse(created.uiState.value.enabledModules.effectiveSports)
            created.loadPlexHomeHubs(forceRefresh = true)
            created.evaluateAutoDvrRules()
            created.refreshSportsData(force = true)
            delay(100L)
            assertEquals(0, espnCalls.get())
            assertTrue(periodicScheduleCalls.lastOrNull() == true)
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
    fun preToggleBackupRestoreInfersIptvDvrAndJellyfinWithoutSilentDisableWhilePreservingUnrelatedExplicitFalse() = runBlocking {
        val (db, dir) = createTempDb()
        val (mainExecutor, mainDisp) = newDaemonSingleThreadDispatcher("wave4a-backup-main")
        Dispatchers.setMain(mainDisp)
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var store: DialbirdStore? = null
        try {
            val exportSecrets = InMemorySecretStore()
            val src = PlaylistSourceEntity(
                id = "src-restored",
                name = "Restored IPTV",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                enabled = true,
            )
            exportSecrets.setSecrets("src-restored", SourceSecrets(playlistUrl = "https://example.invalid/list.m3u"))
            val autoRule = AutoDvrRuleEntity(
                id = "rule-1",
                label = "News",
                ruleType = AutoDvrRuleTypes.KEYWORD,
                matchQuery = "Evening News",
                enabled = true,
            )
            val jfCfg = JellyfinConfig(
                enabled = true,
                serverUrl = "https://jf.example.com",
                accessToken = "jf-tok-restored",
                userId = "u-1",
                username = "Alex",
                serverName = "Backup JF",
            )
            val restoredSmb = SmbDvrConfig(enabled = true, host = "192.168.1.20", share = "dvr")
            val preToggleBackupJson = ConfigBackupCodec.exportJson(
                sources = listOf(src),
                secretProvider = exportSecrets,
                favoriteIds = emptyList(),
                groupPrefs = emptyList(),
                myTeams = emptyList(),
                settings = BackupPlaybackSettings(
                    onboardingCompleted = true,
                    iptvVodEnabled = true,
                    enabledModules = null, // pre-v3.4.0 backup without explicit module toggles
                ),
                includeCredentials = true,
                autoDvrRules = listOf(autoRule),
                smbDvrConfig = restoredSmb,
                jellyfinConfig = jfCfg,
            )

            // Start on a Plex-only configured install (iptvLive=false, jellyfin=false, dvr=false, plex=true).
            val prefs = InMemoryPreferencesStore()
            ModuleGatingPolicy.persistModules(
                prefs,
                EnabledAppModules(
                    iptvLive = false,
                    sportsHub = false,
                    dvrRecordings = false,
                    iptvVod = false,
                    jellyfin = false,
                    plex = true,
                ),
                configured = true,
            )
            val targetSecrets = InMemorySecretStore()
            targetSecrets.setPlexConfig(
                PlexConfig(
                    enabled = true,
                    accountToken = "acct-tok",
                    serverName = "PlexNAS",
                    serverMachineId = "m1",
                    lanBaseUrls = listOf("http://192.168.1.50:32400"),
                    serverAccessToken = "srv-tok",
                ),
            )

            // Record the restore write, but never expose a configured NAS to the background
            // library sync that starts when DVR becomes enabled. SMB bypasses the HTTP fake.
            val smbWrites = InMemorySecretStore()
            val offlineSmb = object : SmbDvrSecretStore by smbWrites {
                override fun getSmbDvrConfig() = SmbDvrConfig()
            }
            val created = DialbirdStore(
                parentScope = scope,
                prefs = prefs,
                secretStore = targetSecrets,
                smbSecretStore = offlineSmb,
                jellyfinSecretStore = targetSecrets,
                plexSecretStore = targetSecrets,
                httpClient = IptvHttpClient(trackOkClient(okhttp3.OkHttpClient.Builder().addInterceptor { throw java.io.IOException("Offline test") }.build())),
                dbProvider = { db },
                playbackEngine = LocalFakePlaybackEngine(),
                espnFetcher = noOpEspnCounter(AtomicInteger(0)),
                ioDispatcher = Dispatchers.IO,
                defaultDispatcher = Dispatchers.Default,
                mainImmediate = mainDisp,
                autoStartStartupLoads = false,
            )
            store = created
            created.importBackupJson(preToggleBackupJson, allowPlaintextCredentials = true)
            val st = created.uiState.value
            assertEquals(restoredSmb, smbWrites.getSmbDvrConfig())
            assertTrue(st.modulesConfigured)
            assertTrue(st.enabledModules.iptvLive)
            assertTrue(st.enabledModules.effectiveDvr)
            assertTrue(st.enabledModules.iptvVod)
            assertTrue(st.enabledModules.jellyfin)
            assertTrue(st.enabledModules.plex)
            assertTrue(st.jellyfin.isConfigured)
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
    fun restoreRemovesEmptyEnabledLeaguesAndKeepsMarketsWhileNoBundleIsLoaded() = runBlocking {
        // D-02 / D-32: a backup with no league list (older or bundle-less desktop backups) must not persist an
        // empty enabled_leagues; markets are kept verbatim while this install has no metros to validate against.
        val (db, dir) = createTempDb()
        val (mainExecutor, mainDisp) = newDaemonSingleThreadDispatcher("v343-sports-restore-main")
        Dispatchers.setMain(mainDisp)
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var store: DialbirdStore? = null
        try {
            val backupJson = ConfigBackupCodec.exportJson(
                sources = emptyList(),
                secretProvider = InMemorySecretStore(),
                favoriteIds = emptyList(),
                groupPrefs = emptyList(),
                myTeams = emptyList(),
                settings = BackupPlaybackSettings(
                    onboardingCompleted = true,
                    selectedRegions = listOf("Northeast"),
                    selectedMetros = listOf("BOSTON"),
                    enabledLeagues = emptyList(),
                ),
                includeCredentials = false,
            )
            val prefs = InMemoryPreferencesStore().apply {
                edit(commit = true) { putStringSet("enabled_leagues", setOf("nfl")) }
            }
            val secrets = InMemorySecretStore()
            val created = DialbirdStore(
                parentScope = scope,
                prefs = prefs,
                secretStore = secrets,
                smbSecretStore = secrets,
                jellyfinSecretStore = secrets,
                plexSecretStore = secrets,
                httpClient = IptvHttpClient(trackOkClient(okhttp3.OkHttpClient.Builder().addInterceptor { throw java.io.IOException("Offline test") }.build())),
                dbProvider = { db },
                playbackEngine = LocalFakePlaybackEngine(),
                espnFetcher = noOpEspnCounter(AtomicInteger(0)),
                ioDispatcher = Dispatchers.IO,
                defaultDispatcher = Dispatchers.Default,
                mainImmediate = mainDisp,
                autoStartStartupLoads = false,
            )
            store = created
            created.importBackupJson(backupJson, allowPlaintextCredentials = false)
            assertFalse("empty league list must remove enabled_leagues", prefs.contains("enabled_leagues"))
            assertEquals(setOf("BOSTON"), prefs.getStringSet("selected_metros", emptySet()))
            assertEquals(setOf("Northeast"), prefs.getStringSet("selected_regions", emptySet()))
            assertEquals(setOf("BOSTON"), created.uiState.value.selectedMetros)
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
    fun plexSmbPlaybackHookReturnsStructuredMetadataProbesOffMainAndFailsOverToHttp() = runBlocking {
        val (db, dir) = createTempDb()
        val (mainExecutor, mainDisp) = newDaemonSingleThreadDispatcher("wave4a-smb-main")
        Dispatchers.setMain(mainDisp)
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var store: DialbirdStore? = null
        try {
            val prefs = InMemoryPreferencesStore()
            ModuleGatingPolicy.persistModules(
                prefs,
                EnabledAppModules(iptvLive = false, plex = true),
                configured = true,
            )
            val secrets = InMemorySecretStore()
            val plexCfg = PlexConfig(
                enabled = true,
                accountToken = "acct",
                serverName = "NAS",
                serverMachineId = "m-1",
                lanBaseUrls = listOf("http://192.168.1.50:32400"),
                serverAccessToken = "srv-tok",
                allowSmbDirectPath = true,
                smbPathMappings = listOf(com.dialbird.app.data.config.PlexSmbPathMapping("/volume/media", "media")),
                smbHostOverride = "192.168.1.50",
                smbUsername = "mediauser",
                smbPassword = "secret",
                smbDomain = "WORKGROUP",
            )
            secrets.setPlexConfig(plexCfg)

            val probedThreads = CopyOnWriteArrayList<String>()
            val probeResult = AtomicBoolean(true)
            val fakePlexPlatform = object : PlexPlatform {
                override suspend fun probeSmbShare(
                    config: PlexConfig,
                    host: String,
                    shareName: String,
                    relativePath: String,
                ): Boolean {
                    probedThreads.add(Thread.currentThread().name)
                    return probeResult.get()
                }
            }

            val created = DialbirdStore(
                parentScope = scope,
                prefs = prefs,
                secretStore = secrets,
                plexSecretStore = secrets,
                httpClient = IptvHttpClient(trackOkClient(okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
                    check(chain.request().url.encodedPath == "/identity")
                    okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(200).message("OK")
                        .body("""{"MediaContainer":{"machineIdentifier":"m-1"}}""".toResponseBody(null)).build()
                }.build())),
                dbProvider = { db },
                playbackEngine = LocalFakePlaybackEngine(),
                plexPlatform = fakePlexPlatform,
                ioDispatcher = Dispatchers.IO,
                defaultDispatcher = Dispatchers.Default,
                mainImmediate = mainDisp,
                autoStartStartupLoads = false,
            )
            store = created
            created.mutableUiState.update { it.copy(
                enabledModules = it.enabledModules.copy(plex = true),
                plex = it.plex.copy(isConfigured = true, homeSessionLocked = false),
            ) }
            suspend fun resolveRoute() = withContext(mainDisp) {
                created.plexController.raceEndpoints(
                    forceRefresh = true, sampleServerFilePath = "/volume/media/Movies/AgeOfUltron.mkv",
                )
            }
            assertEquals(PlexRouteTier.LAN_SMB, resolveRoute()?.tier)
            assertTrue(probedThreads.isNotEmpty())
            assertFalse(probedThreads.contains("wave4a-smb-main"))
            probedThreads.clear()
            probeResult.set(false)
            assertEquals(PlexRouteTier.LAN_HTTP, resolveRoute()?.tier)
            assertTrue(probedThreads.isNotEmpty())
            assertFalse(probedThreads.contains("wave4a-smb-main"))

            val httpFallback = "http://192.168.1.50:32400/library/parts/200/file.mkv?X-Plex-Token=srv-tok"
            val smbPlan = PlexPlaybackPlan(
                ratingKey = "555",
                sessionIdentifier = "sess-1",
                playbackMode = PlexPlaybackMode.FORCE_DIRECT_PLAY,
                routeTier = PlexRouteTier.LAN_SMB,
                primaryUrl = "plexsmb://media/Movies/AgeOfUltron.mkv",
                fallbackUrl = httpFallback,
                apiBaseUrl = "http://192.168.1.50:32400",
                token = "srv-tok",
                isDirectPlay = true,
                smbPath = "plexsmb://media/Movies/AgeOfUltron.mkv",
                allowPrivateLan = true,
                headers = mapOf("X-Plex-Token" to "srv-tok"),
            )

            // 1. Synchronous buildPlexPlaybackRequest attaches HTTP fallback header for player engines.
            val syncReq = created.buildPlexPlaybackRequest(smbPlan, "555")
            assertEquals("plexsmb://media/Movies/AgeOfUltron.mkv", syncReq.url)
            assertEquals(httpFallback, syncReq.headers[DialbirdStoreKeys.PLEX_SMB_FALLBACK_URL_HEADER])

            // 2. HTTP-only Plex plan does not attach the SMB fallback header.
            val httpOnlyPlan = smbPlan.copy(
                routeTier = PlexRouteTier.LAN_HTTP,
                primaryUrl = httpFallback,
                fallbackUrl = null,
                smbPath = null,
            )
            val httpOnlyReq = created.buildPlexPlaybackRequest(httpOnlyPlan, "555")
            assertEquals(httpFallback, httpOnlyReq.url)
            assertFalse(DialbirdStoreKeys.PLEX_SMB_FALLBACK_URL_HEADER in httpOnlyReq.headers)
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
    fun moduleGatingPolicyPreservesPartialExplicitFalseOnUpgradeInference() {
        val prefs = InMemoryPreferencesStore()
        // Simulate a user who disabled plex and dvr explicitly without setting modules_configured yet.
        prefs.edit {
            putBoolean(ModulePreferenceKeys.PREF_MODULE_PLEX, false)
            putBoolean(ModulePreferenceKeys.PREF_MODULE_DVR, false)
        }
        val (resolved, configured) = ModuleGatingPolicy.resolveModulesForUpgradeOrRestore(
            prefs = prefs,
            currentModules = EnabledAppModules(),
            modulesAlreadyConfigured = false,
            signals = ModuleUpgradeSignals(
                onboardingCompleted = true,
                hasIptvSources = true,
                hasDvrData = true,
                plexConfigured = true,
                jellyfinConfigured = true,
            ),
        )
        assertTrue(configured)
        assertTrue(resolved.iptvLive)
        assertFalse(resolved.dvrRecordings)
        assertFalse(resolved.effectiveDvr)
        assertFalse(resolved.plex)
        assertTrue(resolved.jellyfin)
    }
}
