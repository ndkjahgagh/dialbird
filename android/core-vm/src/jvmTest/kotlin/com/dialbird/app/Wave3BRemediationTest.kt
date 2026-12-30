package com.dialbird.app

import com.dialbird.app.data.config.BackupPlaybackSettings
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.ModulePreferenceKeys
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexSecretStore
import com.dialbird.app.data.config.PlexSmbPathMapping
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.net.ParsedHttpUrl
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
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexEndpointRacer
import com.dialbird.app.plex.PlexExternalSubtitle
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.vm.core.PlexPlatform
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.plex.CheckedPlexSecretStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class Wave3BRemediationTest {

    private class NoOpPlaybackEngine : PlaybackEngine {
        override val slots: StateFlow<Map<Int, PlayerSlotState>> = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap()).asStateFlow()
        override fun acquireSlot(slotId: Int): PlayerSlotHandle = error("unused in Wave3BRemediationTest")
        override fun releaseSlot(slotId: Int) = Unit
        override fun setFocusedAudioSlot(slotId: Int) = Unit
        override fun supportsSoftwareVideoDecoder(): Boolean = false
        override fun recommendedMaxMultiViewSlots(): Int = 2
        override fun addListener(listener: PlaybackEngineListener) = Unit
        override fun removeListener(listener: PlaybackEngineListener) = Unit
        override fun releaseAll() = Unit
    }

    private class RecordingPlexPlatform : PlexPlatform {
        val watchNextCalls = CopyOnWriteArrayList<Pair<Int, String>>()
        @Volatile var clearedDeferred: CompletableDeferred<Unit>? = null
        override fun platformName(): String = "JVM"
        override fun clearPlexArtworkAuth() = Unit
        override fun setPlexArtworkAuth(origin: ParsedHttpUrl, token: String) = Unit
        override fun deviceModel(): String = "JVM"
        override fun elapsedRealtime(): Long = System.currentTimeMillis()
        override fun publishWatchNext(items: List<PlexMediaItem>, plexConfig: PlexConfig, activeBaseUrl: String) {
            watchNextCalls += items.size to activeBaseUrl
            if (items.isEmpty()) clearedDeferred?.complete(Unit)
        }
    }

    private fun jsonResponse(req: Request, code: Int, body: String): Response =
        Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Error")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun withTestStore(
        secretStore: InMemorySecretStore = InMemorySecretStore(),
        plexSecrets: PlexSecretStore = secretStore,
        httpClient: IptvHttpClient? = null,
        plexPlatform: PlexPlatform = RecordingPlexPlatform(),
        autoStartStartupLoads: Boolean = false,
        block: suspend (DialbirdStore, DialbirdDatabase) -> Unit,
    ) = runBlocking {
        val tmpDir = Files.createTempDirectory("dialbird-wave3b-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(tmpDir, "test.db"))
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("wave3b-main")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var ownedOkClient: OkHttpClient? = null
        val effectiveHttp = httpClient ?: IptvHttpClient(OkHttpClient().also { ownedOkClient = it })
        val prefs = InMemoryPreferencesStore()
        prefs.edit(commit = true) {
            putBoolean("onboarding_completed", true)
            putBoolean(ModulePreferenceKeys.PREF_MODULE_PLEX, true)
            putBoolean(ModulePreferenceKeys.PREF_MODULE_JELLYFIN, true)
        }
        Dispatchers.setMain(mainDisp)
        val store = DialbirdStore(
            parentScope = scope,
            prefs = prefs,
            secretStore = secretStore,
            plexSecretStore = plexSecrets,
            jellyfinSecretStore = secretStore,
            dbProvider = { db },
            playbackEngine = NoOpPlaybackEngine(),
            plexPlatform = plexPlatform,
            httpClient = effectiveHttp,
            autoStartStartupLoads = autoStartStartupLoads,
            mainImmediate = mainDisp,
            ioDispatcher = Dispatchers.IO,
            defaultDispatcher = Dispatchers.Default,
        )
        try {
            withContext(mainDisp) {
                block(store, db)
            }
        } finally {
            closeDatabaseAfterWork(
                scope = scope,
                db = db,
                store = store,
                onBeforeJoin = { withContext(mainDisp) { store.onCleared() } },
            )
            ownedOkClient?.shutdownForTest()
            Dispatchers.resetMain()
            mainExec.shutdownNow()
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun h09_jellyfinSessionGuardsZeroAndNullBeforeStartPositionReached() = withTestStore { store, _ ->
        store.jellyfin.recordSessionStartPosition("sess-1", 120_000L)
        // Before reaching start position, 0L or null must resolve to sessionStartPosMs (never 0L).
        assertEquals(120_000L, store.jellyfin.resolveSafeReportPositionMs("sess-1", 0L))
        assertEquals(120_000L, store.jellyfin.resolveSafeReportPositionMs("sess-1", null))
        assertEquals(120_000L, store.jellyfin.currentSessionStartPositionMs("sess-1"))

        // Once playback reaches startPos - 2s, real positions (including scrubbing back to 0) are accepted.
        assertEquals(119_000L, store.jellyfin.resolveSafeReportPositionMs("sess-1", 119_000L))
        assertEquals(5_000L, store.jellyfin.resolveSafeReportPositionMs("sess-1", 5_000L))
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun dec17_h09_backupRestoreStopPreservesRequestedStartPositionOverZero() = runBlocking {
        val stopBodies = CopyOnWriteArrayList<String>()
        val okClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                if (req.url.encodedPath.endsWith("/Sessions/Playing/Stopped")) {
                    val buf = Buffer()
                    req.body?.writeTo(buf)
                    stopBodies.add(buf.readUtf8())
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(204)
                    .message("No Content")
                    .body(ByteArray(0).toResponseBody(null))
                    .build()
            }
            .build()
        val secrets = InMemorySecretStore().apply {
            setJellyfinConfig(
                JellyfinConfig(
                    enabled = true,
                    serverUrl = "http://192.168.1.20:8096",
                    serverName = "Old Den",
                    userId = "u1",
                    username = "tester",
                    accessToken = "tok-old",
                    deviceId = "dev-1",
                ),
            )
        }
        val tmpDir = Files.createTempDirectory("dialbird-wave3b-h09-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(tmpDir, "test.db"))
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("wave3b-h09-main")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        val prefs = InMemoryPreferencesStore().apply {
            edit(commit = true) {
                putBoolean("onboarding_completed", true)
                putBoolean(ModulePreferenceKeys.PREF_MODULE_JELLYFIN, true)
            }
        }
        val zeroSlotEngine = object : PlaybackEngine {
            override val slots: StateFlow<Map<Int, PlayerSlotState>> = MutableStateFlow(
                mapOf(0 to PlayerSlotState(slotId = 0, channelId = "jf-1", status = SlotPlaybackStatus.READY)),
            ).asStateFlow()
            override fun acquireSlot(slotId: Int): PlayerSlotHandle = object : PlayerSlotHandle {
                override suspend fun open(request: com.dialbird.app.data.config.ResolvedPlaybackRequest, config: SlotPlaybackConfig) = Unit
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
                override fun currentPositionMs(): Long = 0L
            }
            override fun releaseSlot(slotId: Int) = Unit
            override fun setFocusedAudioSlot(slotId: Int) = Unit
            override fun supportsSoftwareVideoDecoder(): Boolean = false
            override fun recommendedMaxMultiViewSlots(): Int = 2
            override fun addListener(listener: PlaybackEngineListener) = Unit
            override fun removeListener(listener: PlaybackEngineListener) = Unit
            override fun releaseAll() = Unit
        }
        Dispatchers.setMain(mainDisp)
        val store = DialbirdStore(
            parentScope = scope,
            prefs = prefs,
            secretStore = secrets,
            plexSecretStore = secrets,
            jellyfinSecretStore = secrets,
            dbProvider = { db },
            playbackEngine = zeroSlotEngine,
            httpClient = IptvHttpClient(okClient),
            autoStartStartupLoads = false,
            mainImmediate = mainDisp,
            ioDispatcher = Dispatchers.IO,
            defaultDispatcher = Dispatchers.Default,
        )
        try {
            withContext(mainDisp) {
                store.jellyfin.getOrCreateJellyfinClient()
                val plan = JellyfinPlaybackPlan(
                    itemId = "m1",
                    mediaSourceId = "ms1",
                    playSessionId = "sess-h09-restore",
                    directPlayUrl = "http://192.168.1.20:8096/v",
                )
                store.activeTarget = ActivePlaybackTarget.JellyfinItemTarget(
                    item = JellyfinItem(id = "m1", name = "Film", type = "Movie"),
                    plan = plan,
                )
                store.mutableUiState.update { it.copy(singlePlayer = it.singlePlayer.copy(isSinglePlayerOpen = true)) }
                store.jellyfin.recordSessionStartPosition("sess-h09-restore", 120_000L)

                val backupJson = ConfigBackupCodec.encryptExport(ConfigBackupCodec.exportJson(
                    sources = emptyList(),
                    secretProvider = InMemorySecretStore(),
                    favoriteIds = emptyList(),
                    groupPrefs = emptyList(),
                    myTeams = emptyList(),
                    settings = BackupPlaybackSettings(),
                    includeCredentials = true,
                    jellyfinConfig = JellyfinConfig(
                        enabled = true,
                        serverUrl = "http://192.168.1.21:8096",
                        serverName = "New Den",
                        userId = "u2",
                        username = "tester2",
                        accessToken = "tok-new",
                        deviceId = "dev-2",
                    ),
                ), "test-only")
                store.importBackupJson(backupJson, passphrase = "test-only")
                withTimeout(5_000L) {
                    while (stopBodies.isEmpty()) delay(15L)
                }
                val payload = Json.parseToJsonElement(stopBodies.single()).jsonObject
                assertEquals(1_200_000_000L, payload["PositionTicks"]?.jsonPrimitive?.content?.toLong())
            }
        } finally {
            closeDatabaseAfterWork(
                scope = scope,
                db = db,
                store = store,
                onBeforeJoin = { withContext(mainDisp) { store.onCleared() } },
            )
            okClient.shutdownForTest()
            Dispatchers.resetMain()
            mainExec.shutdownNow()
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun h19_offlinePlexFileAndSubtitleUrisPercentEncodeSpaces() = withTestStore { store, _ ->
        val winPath = """C:\Users\Alice B\Downloads\My Movie (2025).mkv"""
        val macPath = "/Users/alice/Library/Application Support/Dialbird/downloads/My Movie.mkv"
        val winUri = store.singlePlayback.mediaPipelines.toLocalOrRemoteUri(winPath)
        val macUri = store.singlePlayback.mediaPipelines.toLocalOrRemoteUri(macPath)

        assertTrue("Expected file URI for Windows path: $winUri", winUri.startsWith("file://"))
        assertTrue("Expected file URI for macOS path: $macUri", macUri.startsWith("file://"))
        assertFalse("Windows URI must not contain raw spaces: $winUri", winUri.contains(" "))
        assertFalse("macOS URI must not contain raw spaces: $macUri", macUri.contains(" "))
        assertNotNull(URI(winUri))
        assertNotNull(URI(macUri))

        val subs = store.singlePlayback.mediaPipelines.toExternalSubtitleConfigs(
            listOf(PlexExternalSubtitle(streamId = 1L, url = "/Users/alice/Library/Application Support/Dialbird/downloads/sub en.srt", codec = "srt", languageCode = "en", displayTitle = "English")),
        )
        assertEquals(1, subs.size)
        assertFalse(subs.first().url.contains(" "))
        assertNotNull(URI(subs.first().url))
    }

    @Test
    fun m01_plexEndpointRacerSendsNoTokenOnIdentityProbes() = runBlocking {
        val observedTokenHeader = AtomicReference<String?>("UNSET")
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                if (req.url.encodedPath == "/identity") {
                    observedTokenHeader.set(req.header("X-Plex-Token"))
                    jsonResponse(req, 200, """{"MediaContainer":{"machineIdentifier":"machine-1","friendlyName":"Plex"}}""")
                } else {
                    jsonResponse(req, 404, "{}")
                }
            }
            .build()
        try {
            val plexClient = PlexClient(IptvHttpClient(client))
            val racer = PlexEndpointRacer(plexClient)
            val cfg = PlexConfig(
                enabled = true,
                accountToken = "secret-account-token",
                serverAccessToken = "secret-server-token",
                serverMachineId = "machine-1",
                lanBaseUrls = listOf("http://192.168.1.50:32400"),
            )
            val winner = racer.raceBestEndpoint(cfg)
            assertNotNull(winner)
            assertTrue(
                "Identity probe must not transmit X-Plex-Token, got=${observedTokenHeader.get()}",
                observedTokenHeader.get().isNullOrEmpty(),
            )
        } finally {
            client.shutdownForTest()
        }
    }

    @Test
    fun h36_offlineColdStartHonorsVerifiedSingleOwnerAndRetriesWhenLocked() {
        // Case A: persisted verifiedSingleUnprotectedOwnerUuid keeps single-owner offline cold start unlocked.
        val secretsVerified = InMemorySecretStore().apply {
            setPlexConfig(
                PlexConfig(
                    enabled = true,
                    accountToken = "acct-tok",
                    clientIdentifier = "cid-h36",
                    serverName = "PlexHome",
                    serverMachineId = "m1",
                    serverAccessToken = "srv-tok",
                    ownerUserUuid = "owner-1",
                    activeHomeUserUuid = "owner-1",
                    verifiedSingleUnprotectedOwnerUuid = "owner-1",
                    lanBaseUrls = listOf("http://192.168.1.50:32400"),
                ),
            )
        }
        val offlineClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                if (req.url.encodedPath == "/api/v2/home/users") {
                    throw java.io.IOException("plex.tv offline")
                }
                jsonResponse(req, 200, """{"MediaContainer":{"machineIdentifier":"m1"}}""")
            }
            .build()
        try {
            withTestStore(secretStore = secretsVerified, httpClient = IptvHttpClient(offlineClient), autoStartStartupLoads = true) { store, _ ->
                withTimeout(5_000) {
                    store.uiState.first { it.plex.isConfigured }
                }
                assertFalse("Verified single-owner offline cold start must remain unlocked", store.uiState.value.plex.homeSessionLocked)
            }
        } finally {
            offlineClient.shutdownForTest()
        }

        // Case B: unverified cold start locks when plex.tv is offline, then retries on network recovery and unlocks.
        val plexTvOnline = AtomicBoolean(false)
        val secretsUnverified = InMemorySecretStore().apply {
            setPlexConfig(
                PlexConfig(
                    enabled = true,
                    accountToken = "acct-tok",
                    clientIdentifier = "cid-h36-b",
                    serverName = "PlexHome",
                    serverMachineId = "m1",
                    serverAccessToken = "srv-tok",
                    ownerUserUuid = "owner-1",
                    activeHomeUserUuid = "owner-1",
                    lanBaseUrls = listOf("http://192.168.1.50:32400"),
                ),
            )
        }
        val flappingClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                if (req.url.encodedPath == "/api/v2/home/users") {
                    if (!plexTvOnline.get()) throw java.io.IOException("plex.tv offline")
                    jsonResponse(req, 200, """{"users":[{"uuid":"owner-1","id":1,"title":"Owner","username":"owner","protected":false,"admin":true,"restricted":false}]}""")
                } else {
                    jsonResponse(req, 200, """{"MediaContainer":{"machineIdentifier":"m1","Directory":[]}}""")
                }
            }
            .build()
        try {
            withTestStore(secretStore = secretsUnverified, httpClient = IptvHttpClient(flappingClient), autoStartStartupLoads = true) { store, _ ->
                withTimeout(5_000) {
                    // Bootstrap publishes a provisional lock before the first request.
                    // Reconnect only once the offline roster request has actually failed.
                    store.uiState.first {
                        it.plex.isConfigured && it.plex.homeSessionLocked && !it.plex.homeUsersHydrated &&
                            it.plex.errorMessage == store.str(VmStringKey.PLEX_ENDPOINT_UNREACHABLE)
                    }
                }
                assertTrue(store.uiState.value.plex.homeSessionLocked)
                plexTvOnline.set(true)
                store.plexController.onNetworkConnectivityChanged()
                withTimeout(5_000) {
                    store.uiState.first { it.plex.homeUsersHydrated && !it.plex.homeSessionLocked }
                }
                assertEquals("owner-1", secretsUnverified.getPlexConfig().verifiedSingleUnprotectedOwnerUuid)
            }
        } finally {
            flappingClient.shutdownForTest()
        }
    }

    @Test
    fun networkChangeDropsResolvedAddressesWithPlexDisabled() = withTestStore { store, _ ->
        store.uiStateAccess.update { it.copy(enabledModules = it.enabledModules.copy(plex = false)) }
        // An IP literal resolves without network traffic, yet still goes through the cache.
        val dns = IptvHttpClient.sharedBaseClient.dns
        val first = dns.lookup("93.184.216.34")
        assertSame(first, dns.lookup("93.184.216.34"))

        store.onNetworkConnectivityChanged()

        assertNotSame(first, dns.lookup("93.184.216.34"))
    }

    @Test
    fun f109_failedCredentialOperationsKeepTheConnectionAndReportAnError() {
        val original = PlexConfig(enabled = true, accountToken = "original", serverName = "Original", smbUsername = "saved")
        val credentials = object : CheckedPlexSecretStore {
            @Volatile var readable = false
            val writeAttempts = AtomicInteger(0)
            val deleteAttempts = AtomicInteger(0)
            override fun getPlexConfig() = readPlexConfigOrNull() ?: PlexConfig(homeSessionLocked = true)
            override fun readPlexConfigOrNull() = original.takeIf { readable }
            override fun setPlexConfig(config: PlexConfig) {
                writeAttempts.incrementAndGet()
                error("Write rejected")
            }
            override fun clearPlexConfig() {
                deleteAttempts.incrementAndGet()
                error("Delete rejected")
            }
        }
        val platform = RecordingPlexPlatform()
        withTestStore(plexSecrets = credentials, plexPlatform = platform) { store, _ ->
            store.uiStateAccess.update { state ->
                state.copy(
                    enabledModules = state.enabledModules.copy(plex = true),
                    plex = state.plex.copy(isConfigured = true, serverName = "Original", smbUsername = "saved"),
                )
            }
            val before = store.uiStateAccess.value.plex
            store.plexController.initializeFromStore()
            assertNotNull(store.uiStateAccess.value.plex.errorMessage)
            assertEquals(before, store.uiStateAccess.value.plex.copy(errorMessage = null))
            assertNull(store.updatePlexSmbCredentialsAndGet(true, smbUsername = "new"))
            assertEquals(0, credentials.writeAttempts.get())

            credentials.readable = true
            store.uiStateAccess.update { it.copy(plex = before) }
            assertNull(store.updatePlexSmbCredentialsAndGet(true, smbUsername = "new"))
            assertEquals(1, credentials.writeAttempts.get())
            assertNotNull(store.uiStateAccess.value.plex.errorMessage)
            assertEquals(before, store.uiStateAccess.value.plex.copy(errorMessage = null))

            store.uiStateAccess.update { it.copy(plex = before) }
            platform.watchNextCalls.clear()
            store.disconnectPlex()
            val after = withTimeout(5_000) { store.uiState.first { it.plex.errorMessage != null } }
            assertEquals(1, credentials.deleteAttempts.get())
            assertEquals(before, after.plex.copy(errorMessage = null))
            assertTrue(platform.watchNextCalls.isEmpty())
        }
    }

    @Test
    fun m19_disconnectPlexAndLockVodProfileClearWatchNext() {
        val platform = RecordingPlexPlatform()
        val secrets = InMemorySecretStore().apply {
            setPlexConfig(
                PlexConfig(
                    enabled = true,
                    accountToken = "acct-tok",
                    clientIdentifier = "cid-m19",
                    serverName = "PlexHome",
                    serverMachineId = "m1",
                    serverAccessToken = "srv-tok",
                    lanBaseUrls = listOf("http://192.168.1.50:32400"),
                ),
            )
        }
        withTestStore(secretStore = secrets, plexPlatform = platform, autoStartStartupLoads = true) { store, _ ->
            store.onForegroundStart()
            withTimeout(5_000) {
                store.uiState.first { it.plex.isConfigured }
            }

            // 1. Locking VOD via parental controls must clear Plex Watch Next with an empty list.
            assertNull(store.submitParentPin("2468", create = true))
            store.uiStateAccess.update { state ->
                state.copy(
                    plex = state.plex.copy(
                        hubs = listOf(
                            com.dialbird.app.plex.PlexHub(
                                hubIdentifier = com.dialbird.app.plex.PLEX_CONTINUE_WATCHING_HUB_ID,
                                title = "Continue Watching",
                                items = listOf(
                                    PlexMediaItem(
                                        ratingKey = "cw-1",
                                        key = "/library/metadata/cw-1",
                                        type = "movie",
                                        title = "Resume Movie",
                                    ),
                                ),
                            ),
                        ),
                    ),
                )
            }
            val priorJobs = store.jobs.activeTrackedSnapshot().toSet()
            store.changeParentRules(store.uiState.value.parent.copy(lockReplays = true))
            assertTrue(store.uiState.value.parent.lockReplays)
            withTimeout(5_000) { (store.jobs.activeTrackedSnapshot() - priorJobs).forEach { it.join() } }
            platform.watchNextCalls.clear()
            val lockedCleared = CompletableDeferred<Unit>()
            platform.clearedDeferred = lockedCleared
            store.lockParentalControls()
            withTimeout(5_000) { lockedCleared.await() }
            assertTrue(
                "Locking VOD profile/parental controls must clear Watch Next with empty list",
                platform.watchNextCalls.any { (count, _) -> count == 0 },
            )

            // 2. Unlock and disconnect Plex -> must also clear Watch Next with an empty list.
            assertNull(store.submitParentPin("2468", create = false))
            platform.watchNextCalls.clear()
            val cleared = CompletableDeferred<Unit>()
            platform.clearedDeferred = cleared
            store.plexController.disconnectPlex()
            withTimeout(5_000) {
                store.uiState.first { !it.plex.isConfigured }
                cleared.await()
            }
            assertTrue(
                "disconnectPlex must clear Watch Next with empty list",
                platform.watchNextCalls.any { (count, _) -> count == 0 },
            )
        }
    }

    @Test
    fun m87_manualPlexSetupPreservesExistingConfigOnBadTokenOrUnreachableHost() {
        val secrets = InMemorySecretStore().apply {
            setPlexConfig(
                PlexConfig(
                    enabled = true,
                    accountToken = "good-token",
                    clientIdentifier = "cid-m87",
                    serverName = "GoodPlex",
                    serverMachineId = "good-machine",
                    serverAccessToken = "good-token",
                    lanBaseUrls = listOf("http://192.168.1.50:32400"),
                    smbHostOverride = "nas.local",
                    smbUsername = "nasuser",
                    smbPassword = "naspassword",
                    smbPathMappings = listOf(PlexSmbPathMapping("/media", "Media", "", "m1")),
                ),
            )
        }
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                when {
                    url.startsWith("http://192.168.1.99:32400/identity") ->
                        jsonResponse(req, 200, """{"MediaContainer":{"machineIdentifier":"bad-machine","friendlyName":"Other"}}""")
                    url.startsWith("http://192.168.1.99:32400/library/sections") ->
                        jsonResponse(req, 401, "{}")
                    else -> throw java.io.IOException("unreachable")
                }
            }
            .build()
        try {
            withTestStore(secretStore = secrets, httpClient = IptvHttpClient(client)) { store, _ ->
                val badTokenOk = store.configurePlexServerManually(
                    baseUrl = "http://192.168.1.99:32400",
                    token = "wrong-token",
                    serverName = "Other",
                )
                assertFalse("Bad token must fail without overwriting existing config", badTokenOk)
                assertEquals("good-token", secrets.getPlexConfig().serverAccessToken)
                assertEquals("good-machine", secrets.getPlexConfig().serverMachineId)
                assertEquals("nasuser", secrets.getPlexConfig().smbUsername)

                val unreachableOk = store.configurePlexServerManually(
                    baseUrl = "http://192.168.1.250:32400",
                    token = "other-token",
                    serverName = "Offline",
                )
                assertFalse("Unreachable host must fail without overwriting existing config", unreachableOk)
                assertEquals("good-token", secrets.getPlexConfig().serverAccessToken)
                assertEquals(1, secrets.getPlexConfig().smbPathMappings.size)
            }
            val fresh = InMemorySecretStore()
            withTestStore(secretStore = fresh, httpClient = IptvHttpClient(client)) { store, _ ->
                assertFalse(store.configurePlexServerManually("http://192.168.1.99:32400", "wrong-token"))
                assertFalse(store.configurePlexServerManually("http://192.168.1.250:32400", "offline"))
                assertFalse(fresh.getPlexConfig().isConfigured)
            }
        } finally {
            client.shutdownForTest()
        }
    }
}
