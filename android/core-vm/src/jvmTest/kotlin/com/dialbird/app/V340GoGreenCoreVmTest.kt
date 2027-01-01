package com.dialbird.app

import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.UserSyncBackend
import com.dialbird.app.data.config.UserSyncConfig
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.jellyfin.JellyfinPlayMethod
import com.dialbird.app.jellyfin.JellyfinPlaybackPlan
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.StreamFormat
import com.dialbird.app.player.TrackType
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotErrorEvent
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexEndpointProbeResult
import com.dialbird.app.plex.PlexHomeUser
import com.dialbird.app.plex.PlexHub
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexMediaVersion
import com.dialbird.app.plex.PlexPlaybackPlanner
import com.dialbird.app.plex.PlexTranscodeDecision
import com.dialbird.app.recording.Recording
import com.dialbird.app.sports.EspnFetchSnapshot
import com.dialbird.app.vm.ExternalProfilePolicy
import com.dialbird.app.vm.OfflineDownloadPolicy
import com.dialbird.app.vm.PlexController
import com.dialbird.app.vm.PlexHost
import com.dialbird.app.vm.ToastController
import com.dialbird.app.vm.VodDownloadController
import com.dialbird.app.vm.core.EspnFetcher
import com.dialbird.app.vm.core.JvmStorePlatformHost
import com.dialbird.app.vm.core.KeyTokenStrings
import com.dialbird.app.vm.core.PlaybackEngineTilePlayback
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.PlexPlatform
import com.dialbird.app.vm.core.UiStateAccess
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import com.dialbird.app.vm.core.VodDownloadPlatformHost
import com.dialbird.app.vod.OfflineDownloadMetadataCodec
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class V340GoGreenCoreVmTest {
    private val mainExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dialbird-gogreen-vm-main").apply { isDaemon = true }
    }
    private val testDispatcher = mainExecutor.asCoroutineDispatcher()
    private val trackedOkClients = CopyOnWriteArrayList<okhttp3.OkHttpClient>()

    private fun trackOkClient(client: okhttp3.OkHttpClient): okhttp3.OkHttpClient =
        client.also { trackedOkClients.add(it) }

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @AfterTest
    fun tearDown() {
        trackedOkClients.forEach { it.shutdownForTest() }
        trackedOkClients.clear()
        Dispatchers.resetMain()
        runCatching { testDispatcher.close() }
        mainExecutor.shutdownNow()
    }

    @Test
    fun diagnosticsRemoveHostnamesProviderPathsAndHomeDirectoriesWhilePreservingCodecNames() {
        val input = listOf(
            "12:34:56 c2.vendor.decoder OMX.vendor.codec",
            "resolve host bedroom-server",
            "login.provider.example /live/privateuser/privatepass/segment.ts",
            "C:\\Users\\localperson\\private-folder",
            "/home/otherperson/private-folder",
        ).joinToString("\n")
        val clean = com.dialbird.app.player.PlaybackDiagnosticsClipboardFormatter.scrubEndpointsAndCredentials(input)
        for (sensitive in listOf("bedroom-server", "provider.example", "privateuser", "privatepass", "localperson", "otherperson")) {
            assertFalse(sensitive in clean)
        }
        for (diagnostic in listOf("12:34:56", "c2.vendor.decoder", "OMX.vendor.codec")) assertTrue(diagnostic in clean)
    }

    @Test
    fun trackedHomePlaybackRequiresTheRequestedUsersCredential() = runBlocking {
        val part = PlexMediaPart(id = 5L, key = "/library/parts/5/file.mp4", container = "mp4")
        val item = PlexMediaItem(ratingKey = "5", key = "/library/metadata/5", title = "Film", type = "movie",
            media = listOf(PlexMediaVersion(parts = listOf(part))))
        val config = PlexConfig(
            serverAccessToken = "owner-token", ownerUserUuid = "owner", activeHomeUserUuid = "child",
            homeUserTokens = mapOf("child" to "child-token"),
        )
        val planner = PlexPlaybackPlanner(PlexClient(IptvHttpClient()))
        val route = PlexEndpointProbeResult(baseUrl = "https://media.example", tier = PlexRouteTier.WAN)
        suspend fun plan(user: String?) = planner.planPlayback(config, item, part, route,
            modeOverride = PlexPlaybackMode.FORCE_DIRECT_PLAY, userUuid = user)
        kotlin.test.assertFailsWith<IllegalStateException> { plan(null) }
        kotlin.test.assertFailsWith<IllegalStateException> { plan("absent") }
        assertEquals("child-token", plan("child").headers["X-Plex-Token"])
    }

    @Test
    fun externalReplayLinkUsesLockedCategoryRulesDuringTemporaryUnlock() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        val store = DialbirdStore(
            parentScope = scope,
            dbProvider = { error("Unexpected database access") },
            playbackEngine = RecordingFakePlaybackEngine(),
            mainImmediate = testDispatcher,
            autoStartStartupLoads = false,
        )
        try {
            val replay = SportsReplayEntity("event", "provider", "Blocked", "Game", "")
            withContext(testDispatcher) {
                store.mutableUiState.update {
                    it.copy(
                        onboardingCompleted = true, showOnboardingOverlay = false,
                        enabledModules = it.enabledModules.copy(iptvLive = false),
                        parent = ParentRules(enabled = true, unlocked = true, groups = setOf("Blocked"), lockReplays = false),
                        sportsReplays = listOf(replay),
                    )
                }
                store.onForegroundStart()
                store.handleDeepLinkReplay(replay.replayId)
                assertEquals(NavSection.SETTINGS, store.uiState.value.activeSection)
                assertEquals(null, store.activeTarget)
            }
        } finally {
            withContext(NonCancellable) {
                withContext(testDispatcher) { store.onCleared() }
                scope.coroutineContext[Job]?.cancelAndJoin()
            }
        }
    }

    private fun noOpEspnFetcher(): EspnFetcher = EspnFetcher { _, _, _, _, _ ->
        EspnFetchSnapshot(
            scoreboardEventsByLeague = emptyMap(),
            teamSchedules = emptyMap(),
            allEvents = emptyList(),
            scoresStale = false,
            lastSuccessEpochSec = 0.0,
        )
    }

    private fun noOpPlaybackHost(): PlaybackHost = object : PlaybackHost {
        override val activeTarget: ActivePlaybackTarget? = null
        override fun isSinglePlayerOpen() = false
        override fun closeSinglePlayer() = Unit
        override fun openChannelInSinglePlayer(channel: ChannelEntity, gameId: String?) = Unit
        override fun slot0PositionMs(): Long? = null
        override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) = Unit
    }

    private class RecordingFakePlaybackEngine : PlaybackEngine {
        val backingSlots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
        override val slots: StateFlow<Map<Int, PlayerSlotState>> get() = backingSlots
        val releasedSlotIds = CopyOnWriteArrayList<Int>()

        override fun acquireSlot(slotId: Int): PlayerSlotHandle = object : PlayerSlotHandle {
            override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) = Unit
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

        override fun releaseSlot(slotId: Int) {
            releasedSlotIds.add(slotId)
            backingSlots.update { cur -> cur - slotId }
        }

        override fun supportsSoftwareVideoDecoder(): Boolean = true
        override fun recommendedMaxMultiViewSlots(): Int = 4
    }

    // -------------------------------------------------------------------------
    // B035 + B036 + B038 + A15: Sanitized backup origin preservation & non-deadlocking commit
    // -------------------------------------------------------------------------
    @Test
    fun sanitizedBackupPreservesSameServerOriginsDetectsMismatchAndCommitsWithoutDeadlock() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-gogreen-backup-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dialbird.db"))
        val parentScope = CoroutineScope(SupervisorJob() + testDispatcher)
        var store: DialbirdStore? = null
        try {
            val prefs = InMemoryPreferencesStore()
            val secretStore = InMemorySecretStore().apply {
                setPlexConfig(
                    PlexConfig(
                        enabled = true,
                        serverMachineId = "srv-home-1",
                        accountToken = "tok-real",
                        clientIdentifier = "cid-real",
                        lanBaseUrls = listOf("https://192-168-0-50.real.plex.direct:32400"),
                        tailscaleBaseUrls = listOf("https://100.64.0.5:32400"),
                        wanBaseUrls = listOf("https://203.0.113.5:32400"),
                        smbHostOverride = "192.168.0.50",
                    ),
                )
            }
            val createdStore = DialbirdStore(
                httpClient = IptvHttpClient(
                    trackOkClient(okhttp3.OkHttpClient.Builder().addInterceptor { throw java.io.IOException("Offline test") }.build()),
                ),
                parentScope = parentScope,
                prefs = prefs,
                parental = ParentalControls(prefs),
                secretStore = secretStore,
                dbProvider = { db },
                playbackEngine = RecordingFakePlaybackEngine(),
                storePlatform = JvmStorePlatformHost(),
                espnFetcher = noOpEspnFetcher(),
                mainImmediate = testDispatcher,
            )
            store = createdStore
            createdStore.mutableUiState.update { cur ->
                cur.copy(parent = cur.parent.copy(enabled = false, unlocked = true))
            }

            // A) B035: Sanitized import targeting the same server with swapped LAN/SMB origins MUST keep trusted origins
            val sameServerTamperedOrigins = """
                {
                  "schemaVersion": 7,
                  "exportedAtEpochSec": 1700000001,
                  "includesCredentials": false,
                  "sources": [],
                  "settings": {},
                  "favoriteChannelIds": [],
                  "plexConfig": {
                    "enabled": true,
                    "serverMachineId": "srv-home-1",
                    "lanBaseUrls": ["https://192.168.99.99:32400"],
                    "smbHostOverride": "192.168.99.99"
                  },
                  "profiles": [
                    {"id": "default", "name": "Default", "isKidsProfile": false},
                    {"id": "prof_guest", "name": "Guest", "isKidsProfile": true}
                  ],
                  "userSyncConfig": {
                    "enabled": true,
                    "backend": "WEBDAV",
                    "webDavBaseUrl": "https://203.0.113.70/dav/"
                  }
                }
            """.trimIndent()

            // B036 + B038: Must complete rapidly without configMutex deadlock even with userProfiles + userSyncConfig
            withTimeout(5_000) {
                createdStore.importBackupJson(sameServerTamperedOrigins, passphrase = null, allowPlaintextCredentials = false)
            }
            val plexAfterSame = secretStore.getPlexConfig()!!
            assertEquals("tok-real", plexAfterSame.accountToken)
            assertEquals(listOf("https://192-168-0-50.real.plex.direct:32400"), plexAfterSame.lanBaseUrls)
            assertEquals("192.168.0.50", plexAfterSame.smbHostOverride)
            withTimeout(5_000) {
                createdStore.uiState.first { st -> st.profiles.any { it.id == "prof_guest" } }
            }
            assertEquals(UserSyncBackend.WEBDAV, secretStore.getUserSyncConfig()?.backend)

            // B) Sanitized import targeting a DIFFERENT server must NOT preserve old tokens or origins
            val diffServerSanitized = """
                {
                  "schemaVersion": 7,
                  "exportedAtEpochSec": 1700000002,
                  "includesCredentials": false,
                  "sources": [],
                  "settings": {},
                  "favoriteChannelIds": [],
                  "plexConfig": {
                    "enabled": true,
                    "serverMachineId": "srv-other-2",
                    "lanBaseUrls": ["https://192.168.1.90:32400"],
                    "smbHostOverride": "192.168.1.90"
                  }
                }
            """.trimIndent()
            withTimeout(5_000) {
                createdStore.importBackupJson(diffServerSanitized, passphrase = null, allowPlaintextCredentials = false)
            }
            val plexAfterDiff = secretStore.getPlexConfig()!!
            assertFalse(plexAfterDiff.enabled)
            assertEquals("", plexAfterDiff.accountToken)
            assertEquals(listOf("https://192.168.1.90:32400"), plexAfterDiff.lanBaseUrls)

            // A15: flushShutdownStopReports completes within timeout without blocking/throwing
            withTimeout(2_000) {
                createdStore.flushShutdownStopReports(timeoutMs = 300L)
            }
        } finally {
            closeDatabaseAfterWork(
                scope = parentScope,
                db = db,
                store = store,
                onBeforeJoin = { withContext(testDispatcher) { store?.onCleared() } },
            )
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // A02 + A01 + B055 + A05: OfflineDownloadPolicy & mutation authorization guard
    // -------------------------------------------------------------------------
    @Test
    fun offlineDownloadPolicyAndMutationGuardsFailClosedAcrossProfileServerUserAndRatings() = runBlocking {
        val encodedPg13 = OfflineDownloadMetadataCodec.encode(
            contentRating = "PG-13",
            ratingKnown = true,
            serverIdentity = "srv-plex-1",
            userIdentity = "u-owner",
        )
        val plexEntry = VodDownloadEntity(
            downloadId = "dl_plex_1",
            profileId = "default",
            sourceId = "plex",
            itemKind = "plex_movie",
            itemId = "m-50",
            title = "Space Movie",
            subtitle = "Movies",
            streamRef = "https://example.com/m50.mp4",
            localPath = "/tmp/m50.mp4",
            markersJson = encodedPg13,
            plexServerMachineId = "srv-plex-1",
            plexUserUuid = "u-owner",
            status = VodDownloadEntity.STATUS_COMPLETED,
        )
        val baseState = MainUiState(
            activeProfile = UserProfileEntity(id = "default", name = "Default", isKidsProfile = false),
            plex = PlexUiState(
                isConfigured = true,
                serverMachineId = "srv-plex-1",
                activeHomeUserUuid = "u-owner",
                homeSessionLocked = false,
            ),
            jellyfin = JellyfinUiState(
                isConfigured = true,
                serverUrl = "https://jf.example.com:8920",
                userId = "jf-u1",
            ),
        )
        assertTrue(OfflineDownloadPolicy.canAccess(plexEntry, baseState))
        assertFalse(OfflineDownloadPolicy.canAccess(plexEntry, baseState.copy(activeProfile = UserProfileEntity(id = "kid", name = "Kid"))))
        assertFalse(OfflineDownloadPolicy.canAccess(plexEntry, baseState.copy(plex = baseState.plex.copy(activeHomeUserUuid = "u-other"))))
        assertFalse(OfflineDownloadPolicy.canAccess(plexEntry, baseState.copy(plex = baseState.plex.copy(serverMachineId = "srv-other"))))
        assertFalse(OfflineDownloadPolicy.canAccess(plexEntry, baseState.copy(plex = baseState.plex.copy(homeSessionLocked = true))))
        assertFalse(
            OfflineDownloadPolicy.canAccess(
                plexEntry,
                baseState.copy(parent = ParentRules(enabled = true, unlocked = false, lockReplays = true)),
            ),
        )
        assertFalse(
            OfflineDownloadPolicy.canAccess(
                plexEntry,
                baseState.copy(parent = ParentRules(enabled = true, unlocked = false, maxRating = "G")),
            ),
        )

        // Legacy row (markersJson = "[]", ratingKnown = false): fail closed under ceiling without catalog match
        val legacyEntry = plexEntry.copy(downloadId = "dl_legacy", markersJson = "[]")
        val restrictedPg = baseState.copy(parent = ParentRules(enabled = true, unlocked = false, maxRating = "PG"))
        assertFalse(OfflineDownloadPolicy.canAccess(legacyEntry, restrictedPg))
        // When resident catalog supplies allowed rating ("PG"), access is allowed
        val withCatalogPg = restrictedPg.copy(
            plex = restrictedPg.plex.copy(
                hubs = listOf(
                    PlexHub(
                        hubIdentifier = "h1",
                        title = "Continue",
                        items = listOf(
                            PlexMediaItem(
                                ratingKey = "m-50",
                                key = "/library/metadata/m-50",
                                type = "movie",
                                title = "Space Movie",
                                contentRating = "PG",
                            ),
                        ),
                    ),
                ),
            ),
        )
        assertTrue(OfflineDownloadPolicy.canAccess(legacyEntry, withCatalogPg))
        val catalogMovie = withCatalogPg.plex.hubs.single().items.single()
        val episode = legacyEntry.copy(itemId = "ep-1", itemKind = "plex_episode", seriesId = "series-1")
        val mixedRatings = restrictedPg.plex.copy(
            detailItem = catalogMovie.copy(ratingKey = "series-1", type = "show"),
            sectionItems = listOf(catalogMovie.copy(ratingKey = "ep-1", type = "episode", contentRating = "R")),
        )
        assertFalse(OfflineDownloadPolicy.canAccess(episode, restrictedPg.copy(plex = mixedRatings)))

        val iptvRow = legacyEntry.copy(sourceId = "iptv-1", itemKind = "iptv_movie", itemId = "movie-1")
        val otherMovie = VodCatalogItem("movie-1", "iptv-2", VodKind.MOVIE, "Other movie", "c", "Movies", rating = "PG")
        val iptvCatalog = IptvVodUiState(items = listOf(otherMovie, otherMovie.copy(sourceId = "iptv-1", kind = VodKind.SERIES)))
        assertFalse(OfflineDownloadPolicy.canAccess(iptvRow, restrictedPg.copy(iptvVod = iptvCatalog)))
        val ownMovie = otherMovie.copy(sourceId = "iptv-1")
        assertTrue(OfflineDownloadPolicy.canAccess(iptvRow, restrictedPg.copy(iptvVod = iptvCatalog.copy(items = listOf(ownMovie)))))

        // Jellyfin canonical serverUrl + userId isolation (B055)
        val jfEncoded = OfflineDownloadMetadataCodec.encode(
            contentRating = "TV-PG",
            ratingKnown = true,
            serverIdentity = "https://JF.EXAMPLE.COM:8920/",
            userIdentity = "jf-u1",
        )
        val jfEntry = VodDownloadEntity(
            downloadId = "dl_jf_1",
            profileId = "default",
            sourceId = "jellyfin",
            itemKind = "jellyfin_movie",
            itemId = "jf-9",
            title = "JF Documentary",
            subtitle = "Documentaries",
            streamRef = "https://jf.example.com:8920/Items/jf-9/Download",
            localPath = "/tmp/jf9.mp4",
            markersJson = jfEncoded,
            status = VodDownloadEntity.STATUS_COMPLETED,
        )
        assertTrue(OfflineDownloadPolicy.canAccess(jfEntry, baseState))
        assertFalse(
            OfflineDownloadPolicy.canAccess(
                jfEntry,
                baseState.copy(jellyfin = baseState.jellyfin.copy(userId = "jf-u2")),
            ),
        )
        assertFalse(
            OfflineDownloadPolicy.canAccess(
                jfEntry,
                baseState.copy(jellyfin = baseState.jellyfin.copy(serverUrl = "https://other.example.com:8920")),
            ),
        )

        // A05: VodDownloadController pause/delete must reject cross-profile/cross-user mutation BEFORE altering DB or file
        val tempDir = Files.createTempDirectory("dialbird-gogreen-a05-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dialbird.db"))
        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        var controller: VodDownloadController? = null
        try {
            val targetFile = tempDir.resolve("owner_movie.mp4").apply { writeText("KEEP_ME") }
            val ownerRow = plexEntry.copy(
                downloadId = "owner_dl_a05",
                profileId = "prof_owner",
                localPath = targetFile.absolutePath,
                status = VodDownloadEntity.STATUS_DOWNLOADING,
            )
            db.vodDownloadDao().upsert(ownerRow)

            val uiFlow = MutableStateFlow(
                baseState.copy(
                    activeProfile = UserProfileEntity(id = "default", name = "Default"),
                    vodDownloads = emptyList(),
                ),
            )
            val uiAccess = object : UiStateAccess {
                override val value: MainUiState get() = uiFlow.value
                override fun update(transform: (MainUiState) -> MainUiState) = uiFlow.update(transform)
            }
            val secretStore = InMemorySecretStore()
            val http = IptvHttpClient()
            val toasts = ToastController(scope, mainImmediate = testDispatcher)
            val parentJob = requireNotNull(scope.coroutineContext[Job])
            val priorChildren = parentJob.children.toSet()
            val createdController = VodDownloadController(
                parent = scope,
                ui = uiAccess,
                dbProvider = { db },
                secretStore = secretStore,
                httpClient = http,
                platform = object : VodDownloadPlatformHost {
                    override fun downloadsDirPath(): String = tempDir.absolutePath
                    override fun isWifiConnected(): Boolean = true
                    override fun maxOfflineStorageBytes(): Long = 100_000_000L
                    override fun deleteLocalFile(path: String): Boolean = File(path).delete()
                },
                toasts = toasts,
                playback = noOpPlaybackHost(),
                openOfflineFile = {},
                ioDispatcher = Dispatchers.IO,
                mainImmediate = testDispatcher,
                plexClientFactory = { PlexClient(http) },
                plexConfigProvider = { PlexConfig() },
                plexRouteProvider = { null },
            )
            controller = createdController
            val downloadJob = parentJob.children.single { it !in priorChildren }
            createdController.pauseVodDownload("owner_dl_a05")
            createdController.resumeVodDownload("owner_dl_a05")
            createdController.deleteVodDownload("owner_dl_a05")
            withTimeout(5_000L) {
                downloadJob.children.toList().forEach { it.join() }
            }
            val preserved = db.vodDownloadDao().getById("owner_dl_a05")
            assertEquals(VodDownloadEntity.STATUS_DOWNLOADING, preserved?.status)
            assertTrue(targetFile.isFile)
        } finally {
            closeDatabaseAfterWork(
                scope = scope,
                db = db,
                onBeforeJoin = { withContext(testDispatcher) { controller?.onCleared() } },
            )
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // B040 + B039: MultiViewPorts flag priority & DIRECT_STREAM URL preservation
    // -------------------------------------------------------------------------
    @Test
    fun multiViewTilePlaybackFlagsOverrideStaleSlotStateAndDirectStreamPreservesUrl() = runBlocking {
        val fakeEngine = RecordingFakePlaybackEngine()
        fakeEngine.backingSlots.value = mapOf(
            2 to PlayerSlotState(slotId = 2, isMultiView = false, status = SlotPlaybackStatus.IDLE),
        )
        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        try {
            val tilePlayback = PlaybackEngineTilePlayback(
                engine = fakeEngine,
                scope = scope,
                mainImmediate = testDispatcher,
            )
            val slot = tilePlayback.getOrCreateSlot(slotIndex = 2, isMultiView = true)
            assertTrue(slot.isMultiViewMode, "B040: multiViewSlotFlags[2] must override stale PlayerSlotState(isMultiView=false)")

            tilePlayback.releaseMultiViewSlots()
            assertTrue(2 in fakeEngine.releasedSlotIds)

            val jfPlan = JellyfinPlaybackPlan(
                itemId = "jf-1",
                mediaSourceId = "ms-1",
                playSessionId = "ps-1",
                directPlayUrl = "https://203.0.113.10/Items/jf-1/Download",
                directStreamUrl = "https://203.0.113.10/Videos/jf-1/stream.mp4?Static=false",
                transcodeHlsUrl = "https://203.0.113.10/Videos/jf-1/master.m3u8",
                playMethod = JellyfinPlayMethod.DIRECT_STREAM,
            )
            assertEquals("https://203.0.113.10/Videos/jf-1/stream.mp4?Static=false", jfPlan.effectiveStreamUrl(forceTranscode = false))
            assertEquals("https://203.0.113.10/Videos/jf-1/master.m3u8", jfPlan.effectiveStreamUrl(forceTranscode = true))

            val plexPlanner = PlexPlaybackPlanner { _, _, _ -> PlexTranscodeDecision(videoDecision = "copy") }
            val plexPart = PlexMediaPart(id = 7L, key = "/library/parts/7/file.mkv", container = "mkv")
            val plexPlan = plexPlanner.planPlayback(
                config = PlexConfig(enabled = true, accountToken = "tok", clientIdentifier = "cid"),
                item = PlexMediaItem(
                    ratingKey = "700",
                    key = "/library/metadata/700",
                    type = "movie",
                    title = "CopyStream",
                    media = listOf(PlexMediaVersion(id = 7L, container = "mkv", parts = listOf(plexPart))),
                ),
                part = plexPart,
                route = PlexEndpointProbeResult(baseUrl = "https://203-0-113-5.plex.direct:32400", tier = PlexRouteTier.WAN),
                modeOverride = PlexPlaybackMode.FORCE_DIRECT_STREAM,
            )
            assertTrue(plexPlan.isDirectStream)
            assertTrue(plexPlan.primaryUrl.contains("/video/:/transcode/universal/start.m3u8"))
            assertFalse(plexPlan.primaryUrl.contains("/library/parts/"))
        } finally {
            withContext(NonCancellable) {
                scope.coroutineContext[Job]?.cancelAndJoin()
            }
        }
    }

    @Test
    fun plexControllerRetainsSingleUserOwnerOnUnboundDefaultAndLocksKidsOrProtectedHomes() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-gogreen-plex-switch").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(dir, "test.db"))
        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        val secrets = InMemorySecretStore()
        val uiFlow = MutableStateFlow(
            MainUiState(
                enabledModules = com.dialbird.app.data.config.EnabledAppModules(iptvLive = false, plex = true),
                modulesConfigured = true,
            ),
        )
        val ui = object : UiStateAccess {
            override val value: MainUiState get() = uiFlow.value
            override fun update(transform: (MainUiState) -> MainUiState) = uiFlow.update(transform)
        }
        val fakePlatform = object : PlexPlatform {
            @Volatile var artworkToken: String? = null
            override fun clearPlexArtworkAuth() { artworkToken = null }
            override fun setPlexArtworkAuth(origin: ParsedHttpUrl, token: String) { artworkToken = token }
            override fun elapsedRealtime(): Long = 1_000L
        }
        val fakeDns = object : okhttp3.Dns {
            override fun lookup(hostname: String) = listOf(java.net.InetAddress.getByName("203.0.113.20"))
        }
        val okClient = trackOkClient(
            IptvHttpClient.createGuardedClient(upstreamDns = fakeDns, defaultAllowPrivateLan = false)
                .newBuilder()
                .addInterceptor { chain ->
                    val url = chain.request().url.toString()
                    val body = when {
                        "/library/sections" in url -> """{"MediaContainer":{"Directory":[{"key":"1","title":"Movies","type":"movie"}]}}"""
                        "/hubs" in url -> """{"MediaContainer":{"Hub":[]}}"""
                        else -> """{"MediaContainer":{}}"""
                    }
                    okhttp3.Response.Builder()
                        .request(chain.request())
                        .protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(body.toResponseBody("application/json".toMediaType()))
                        .build()
                }
                .build(),
        )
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
                    modeOverride: com.dialbird.app.data.config.PlexPlaybackMode?,
                    overrideStartPositionMs: Long,
                ) = Unit
            },
            playback = noOpPlaybackHost(),
            platform = fakePlatform,
            secretStore = secrets,
            dbProvider = { db },
            configMutex = kotlinx.coroutines.sync.Mutex(),
            toasts = ToastController(scope, mainImmediate = testDispatcher),
            strings = KeyTokenStrings,
            clientFactory = { PlexClient(IptvHttpClient(okClient)) },
            ioDispatcher = Dispatchers.IO,
            mainImmediate = testDispatcher,
        )
        try {
            val singleOwnerCfg = PlexConfig(
                enabled = true,
                accountToken = "acct-owner",
                serverAccessToken = "srv-owner",
                ownerUserUuid = "u-owner",
                activeHomeUserUuid = "u-owner",
                homeUserTokens = mapOf("u-owner" to "tok-owner"),
                wanBaseUrls = listOf("https://203.0.113.20:32400"),
                username = "Owner",
            )
            secrets.setPlexConfig(singleOwnerCfg)
            uiFlow.update {
                it.copy(
                    plex = it.plex.copy(
                        isConfigured = true,
                        activeHomeUserUuid = "u-owner",
                        homeUsers = listOf(PlexHomeUser(id = 1L, uuid = "u-owner", title = "Owner", admin = true, protected = false)),
                        homeSessionLocked = false,
                    ),
                )
            }
            val defaultProfile = UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Default", plexHomeUserUuid = null)
            uiFlow.update { it.copy(activeProfile = defaultProfile) }
            controller.onAppProfileSwitched(defaultProfile)
            assertFalse(uiFlow.value.plex.homeSessionLocked, "Single-user unprotected owner must stay unlocked on unbound Default")
            assertEquals("u-owner", uiFlow.value.plex.activeHomeUserUuid)

            // Kids profile MUST fail closed even on single-user account
            val kidsProfile = UserProfileEntity(id = "kids", name = "Kids", isKidsProfile = true, plexHomeUserUuid = null)
            uiFlow.update { it.copy(activeProfile = kidsProfile) }
            controller.onAppProfileSwitched(kidsProfile)
            assertTrue(uiFlow.value.plex.homeSessionLocked, "Kids profile must fail closed on unbound Plex switch")
            assertEquals("", uiFlow.value.plex.activeHomeUserUuid)

            // Multi-user / protected Home must also fail closed for unbound Default
            secrets.setPlexConfig(singleOwnerCfg.copy(homeUserTokens = mapOf("u-owner" to "tok-owner", "u-child" to "tok-child")))
            uiFlow.update {
                it.copy(
                    activeProfile = defaultProfile,
                    plex = it.plex.copy(
                        homeUsers = listOf(
                            PlexHomeUser(id = 1L, uuid = "u-owner", title = "Owner", admin = true, protected = false),
                            PlexHomeUser(id = 2L, uuid = "u-child", title = "Child", admin = false, protected = true),
                        ),
                        homeSessionLocked = false,
                    ),
                )
            }
            controller.onAppProfileSwitched(defaultProfile)
            assertTrue(uiFlow.value.plex.homeSessionLocked, "Multi-user / protected Plex Home must lock unbound Default")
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
    fun externalProfilePolicyAllowsPinAdultRecordingScheduleWhileBlockingAdultsLockReplaysKidsAndMissing() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-gogreen-extpolicy").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(dir, "test.db"))
        try {
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "src-1",
                    name = "IPTV",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                    enabled = true,
                ),
            )
            val familyChannel = ChannelEntity(channelId = "ch-fam", sourceId = "src-1", streamRef = "u1", canonicalKey = "fam_hd", title = "Family News", rawGroup = "News", bucket = "News")
            val blockedGroupChannel = ChannelEntity(channelId = "ch-blk", sourceId = "src-1", streamRef = "u3", canonicalKey = "blk_hd", title = "Late News", rawGroup = "BlockedGroup", bucket = "BlockedGroup")
            val adultChannel = ChannelEntity(channelId = "ch-xxx", sourceId = "src-1", streamRef = "u2", canonicalKey = "xxx_hd", title = "XXX After Hours", rawGroup = "Adults", bucket = "Adults")
            db.channelDao().insertBatch(listOf(familyChannel, blockedGroupChannel, adultChannel))

            val adultProfile = UserProfileEntity(id = "prof-adult", name = "Noah", isKidsProfile = false)
            val kidsProfile = UserProfileEntity(id = "prof-kids", name = "Kids", isKidsProfile = true)
            val kidsScopedProfile = UserProfileEntity(id = "prof-kids-scoped", name = "Kids Scoped", isKidsProfile = true, allowedGroupsJson = """["Kids"]""")
            db.userProfileDao().upsert(adultProfile)
            db.userProfileDao().upsert(kidsProfile)
            db.userProfileDao().upsert(kidsScopedProfile)

            val familyRec = Recording(id = "r-fam", channelId = "ch-fam", sourceId = "src-1", channelTitle = "Family News", groupKey = "News", feedKey = "fam_hd", title = "Evening News", startMs = 1_000L, endMs = 2_000L)
            val blockedGroupRec = Recording(id = "r-blk", channelId = "ch-blk", sourceId = "src-1", channelTitle = "Late News", groupKey = "BlockedGroup", feedKey = "blk_hd", title = "Late Show", startMs = 1_000L, endMs = 2_000L)
            val adultRec = Recording(id = "r-xxx", channelId = "ch-xxx", sourceId = "src-1", channelTitle = "XXX After Hours", groupKey = "Adults", feedKey = "xxx_hd", title = "Adult Late Show", startMs = 1_000L, endMs = 2_000L)

            val parental = ParentalControls(InMemoryPreferencesStore())
            parental.setPin("1234")
            parental.save(ParentRules(enabled = true, blockAdult = true, lockReplays = true, groups = setOf("BlockedGroup")))

            // Adult with PIN + lockReplays=true: allowed non-adult channel recordings/schedule permitted; blocked group & adult content blocked
            val adultPolicy = ExternalProfilePolicy.load(db, adultProfile.id, parental)
            assertTrue(adultPolicy.canScheduleAllowedChannel)
            assertTrue(adultPolicy.allowsChannel(familyChannel))
            assertFalse(adultPolicy.allowsChannel(blockedGroupChannel))
            assertFalse(adultPolicy.allowsChannel(adultChannel))
            assertTrue(adultPolicy.allowsRecording(familyRec))
            assertFalse(adultPolicy.allowsRecording(blockedGroupRec))
            assertFalse(adultPolicy.allowsRecording(adultRec))
            assertFalse(adultPolicy.allowsRecording(familyRec.copy(id = "r-title-adult", title = "Adult XXX Movie")))
            assertFalse(adultPolicy.allowsRecording("ch-fam", "Adult XXX Movie"))

            // Kids profile: cannot schedule, adult content always denied, group-scoped Kids denies News too
            parental.save(ParentRules(enabled = false, blockAdult = false, lockReplays = false))
            val kidsPolicy = ExternalProfilePolicy.load(db, kidsProfile.id, parental)
            assertFalse(kidsPolicy.canScheduleAllowedChannel)
            assertFalse(kidsPolicy.allowsRecording(adultRec))
            assertFalse(kidsPolicy.allowsRecording(familyRec.copy(id = "r-kids-adult-title", title = "XXX After Hours")))
            assertTrue(kidsPolicy.allowsRecording(familyRec))
            val kidsScopedPolicy = ExternalProfilePolicy.load(db, kidsScopedProfile.id, parental)
            assertFalse(kidsScopedPolicy.canScheduleAllowedChannel)
            assertFalse(kidsScopedPolicy.allowsRecording(familyRec))

            // Missing profile: cannot schedule, recordings denied
            val missingPolicy = ExternalProfilePolicy.load(db, "missing-id", parental)
            assertFalse(missingPolicy.canScheduleAllowedChannel)
            assertFalse(missingPolicy.allowsRecording(familyRec))
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun guideChannelSearchRanksChannelsWithoutEpgFocusesGuideAndDirectorySearchPreservesTailChannels(): Unit = runBlocking {
        val dir = Files.createTempDirectory("dialbird-gogreen-guide-search-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(dir, "test.db"))
        val parentScope = CoroutineScope(SupervisorJob() + testDispatcher)
        var store: DialbirdStore? = null
        try {
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "src-espn",
                    name = "Sports IPTV",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                    enabled = true,
                ),
            )
            // Seed 310 filler channels plus ESPN test channels and zero EPG programs.
            val channels = ArrayList<ChannelEntity>(320)
            for (i in 1..310) {
                channels.add(
                    ChannelEntity(
                        channelId = "ch-news-$i",
                        sourceId = "src-espn",
                        streamRef = "https://cdn.example.com/news/$i.ts",
                        canonicalKey = "news_$i",
                        title = "News Channel $i",
                        rawGroup = "News",
                        bucket = "News",
                        visibility = "visible",
                        normBlob = "NEWS CHANNEL $i",
                        paddedBlob = " NEWS CHANNEL $i ",
                        sortOrder = i,
                    ),
                )
            }
            channels.add(
                ChannelEntity(
                    channelId = "ch-espn-alt",
                    sourceId = "src-espn",
                    streamRef = "https://cdn.example.com/live/espn2.ts",
                    canonicalKey = "espn2",
                    title = "ESPN 2 Alternate",
                    rawGroup = "Sports",
                    bucket = "Sports",
                    visibility = "visible",
                    normBlob = "ESPN 2 ALTERNATE",
                    paddedBlob = " ESPN 2 ALTERNATE ",
                    sortOrder = 400,
                ),
            )
            channels.add(
                ChannelEntity(
                    channelId = "ch-espnu",
                    sourceId = "src-espn",
                    streamRef = "https://cdn.example.com/live/espnu.ts",
                    canonicalKey = "espnu",
                    title = "ESPNU",
                    callSign = "ESPNU",
                    rawGroup = "Sports",
                    bucket = "Sports",
                    visibility = "visible",
                    normBlob = "ESPNU",
                    paddedBlob = " ESPNU ",
                    sortOrder = 401,
                ),
            )
            channels.add(
                ChannelEntity(
                    channelId = "ch-espn-exact",
                    sourceId = "src-espn",
                    streamRef = "https://cdn.example.com/live/espn.ts",
                    canonicalKey = "espn",
                    title = "ESPN",
                    callSign = "ESPN",
                    channelNumber = 206,
                    rawGroup = "Sports",
                    bucket = "Sports",
                    visibility = "visible",
                    normBlob = "ESPN",
                    paddedBlob = " ESPN ",
                    sortOrder = 402,
                ),
            )
            channels.add(
                ChannelEntity(
                    channelId = "ch-espn-group",
                    sourceId = "src-espn",
                    streamRef = "https://cdn.example.com/live/fs1.ts",
                    canonicalKey = "fs1",
                    title = "Fox Sports 1",
                    rawGroup = "ESPN Package",
                    bucket = "Sports",
                    visibility = "visible",
                    normBlob = "FOX SPORTS 1",
                    paddedBlob = " FOX SPORTS 1 ",
                    sortOrder = 403,
                ),
            )
            channels.add(
                ChannelEntity(
                    channelId = "ch-espn-adult",
                    sourceId = "src-espn",
                    streamRef = "https://cdn.example.com/live/adult.ts",
                    canonicalKey = "adult_espn",
                    title = "XXX ESPN Late",
                    rawGroup = "Adults",
                    bucket = "Adults",
                    visibility = "visible",
                    normBlob = "XXX ESPN LATE",
                    paddedBlob = " XXX ESPN LATE ",
                    sortOrder = 404,
                ),
            )
            db.channelDao().insertBatch(channels)
            assertEquals(0, db.epgProgramDao().countForSource("src-espn"))

            val prefs = InMemoryPreferencesStore()
            val parental = ParentalControls(prefs).apply {
                setPin("1234")
                save(ParentRules(enabled = true, blockAdult = true))
            }
            val createdStore = DialbirdStore(
                httpClient = IptvHttpClient(
                    trackOkClient(okhttp3.OkHttpClient.Builder().addInterceptor { throw java.io.IOException("Offline test") }.build()),
                ),
                parentScope = parentScope,
                prefs = prefs,
                parental = parental,
                secretStore = InMemorySecretStore(),
                dbProvider = { db },
                playbackEngine = RecordingFakePlaybackEngine(),
                storePlatform = JvmStorePlatformHost(),
                espnFetcher = noOpEspnFetcher(),
                mainImmediate = testDispatcher,
            )
            store = createdStore
            withTimeout(10_000) {
                createdStore.uiState.first { it.hasLoadedCatalog && it.visibleChannels.any { ch -> ch.channelId == "ch-espn-exact" } }
            }

            val hits = createdStore.searchGuideChannels("espn")
            val hitIds = hits.map { it.channelId }
            assertEquals(listOf("ch-espn-exact", "ch-espnu", "ch-espn-alt", "ch-espn-group"), hitIds)
            assertFalse("ch-espn-adult" in hitIds, "Adult channel must be hidden by parental rules")
            assertEquals(hitIds, createdStore.browseGuideChannels("espn").map { it.channelId })
            assertTrue(createdStore.searchGuideChannels("EPSN").isEmpty())
            val correction = createdStore.browseGuideChannels("EPSN")
            assertTrue(correction.any { it.channelId == "ch-espn-exact" })
            assertFalse(correction.any { it.channelId == "ch-espn-adult" })
            val pages = createdStore.browseGuideChannels("News Channel") as GuideResultPages<*>
            assertEquals(310, pages.size)
            val end = pages.window(0, "gs_ch_ch-news-99")
            assertEquals(310, end.total)
            assertEquals("gs_ch_ch-news-99", end.focusId)
            assertTrue(end.rows.size <= GuideResultPages.PAGE)
            assertEquals(80, createdStore.searchGuideChannels("News Channel").size)

            // focusChannelInGuide clears conflicting bucket/favorites/replays filters and triggers focus restore
            createdStore.mutableUiState.update {
                it.copy(
                    selectedBucket = "News",
                    tvGuideFavoritesOnly = true,
                    tvGuideReplaysOnly = true,
                )
            }
            createdStore.focusChannelInGuide("ch-espn-exact")
            val focused = createdStore.uiState.value
            assertEquals(null, focused.selectedBucket)
            assertFalse(focused.tvGuideFavoritesOnly)
            assertFalse(focused.tvGuideReplaysOnly)
            assertEquals("ch-espn-exact", focused.lastReturnedChannelId)
            assertTrue(focused.pendingDirectoryFocusRestore)

            // setDirectorySearchQuery scans visibleChannels even when FTS hits >300 limit
            createdStore.setDirectorySearchQuery("News Channel")
            val searched = withTimeout(5_000) {
                createdStore.uiState.first {
                    it.directorySearchQuery == "News Channel" && (it.ftsSearchChannelIds?.size ?: 0) >= 310
                }
            }
            assertTrue((searched.ftsSearchChannelIds?.size ?: 0) >= 310)
            assertTrue("ch-news-310" in searched.ftsSearchChannelIds!!)
        } finally {
            closeDatabaseAfterWork(
                scope = parentScope,
                db = db,
                store = store,
                onBeforeJoin = { withContext(testDispatcher) { store?.onCleared() } },
            )
            dir.deleteRecursively()
            Unit
        }
    }

    @Test
    fun singlePlayerFailoverRotatesThroughAllXtreamFallbackHostsPastCircuitHopCap() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-gogreen-player-fallback-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(dir, "test.db"))
        val parentScope = CoroutineScope(SupervisorJob() + testDispatcher)
        var store: DialbirdStore? = null
        val openedUrls = CopyOnWriteArrayList<String>()
        val listeners = CopyOnWriteArrayList<PlaybackEngineListener>()
        val engine = object : PlaybackEngine {
            val backingSlots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
            override val slots: StateFlow<Map<Int, PlayerSlotState>> get() = backingSlots
            val prepCounter = AtomicLong(0L)

            override fun addListener(listener: PlaybackEngineListener) {
                listeners.add(listener)
            }

            override fun removeListener(listener: PlaybackEngineListener) {
                listeners.remove(listener)
            }

            override fun acquireSlot(slotId: Int): PlayerSlotHandle = object : PlayerSlotHandle {
                override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {
                    openedUrls.add(request.url)
                    val gen = prepCounter.incrementAndGet()
                    backingSlots.update { cur ->
                        cur + (
                            slotId to PlayerSlotState(
                                slotId = slotId,
                                channelId = config.channelId,
                                isLive = config.isLive,
                                isMultiView = config.isMultiView,
                                format = config.forcedFormat,
                                status = SlotPlaybackStatus.BUFFERING,
                                playWhenReady = config.playWhenReady,
                                isBuffering = true,
                                prepGen = gen,
                                currentStreamUrl = request.url,
                                preferExtensionAudio = config.preferExtensionAudio,
                                hasMediaItem = true,
                                backupDnsAttempted = config.backupDnsAttempted,
                            )
                        )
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

            override fun releaseSlot(slotId: Int) {
                backingSlots.update { cur -> cur - slotId }
            }
            override fun supportsSoftwareVideoDecoder(): Boolean = true
            override fun recommendedMaxMultiViewSlots(): Int = 4
        }

        try {
            val prefs = InMemoryPreferencesStore().apply {
                edit(commit = true) {
                    putBoolean("modules_configured", true)
                    putBoolean("onboarding_completed", true)
                }
            }
            val src = PlaylistSourceEntity(
                id = "src_xt_5hosts",
                name = "FiveHostXC",
                sourceType = SourceType.XTREAM.name,
                classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
                enabled = true,
            )
            val ch = ChannelEntity(
                channelId = "ch-5hosts",
                sourceId = src.id,
                streamRef = "xtream:live:999.ts",
                canonicalKey = "test_ch",
                title = "Test Channel",
                rawGroup = "Sports",
                bucket = "Sports",
                visibility = "visible",
                sortOrder = 1,
            )
            db.playlistSourceDao().upsert(src)
            db.channelDao().insertBatch(listOf(ch))
            val secretStore = InMemorySecretStore().apply {
                setSecrets(
                    src.id,
                    SourceSecrets(
                        xtreamBaseUrl = "https://dns0.example.com",
                        xtreamBackupBaseUrl = "https://dns1.example.com",
                        xtreamFallbackBaseUrls = listOf(
                            "https://dns2.example.com",
                            "https://dns3.example.com",
                            "https://dns4.example.com",
                        ),
                        xtreamUsername = "usr",
                        xtreamPassword = "pwd",
                    ),
                )
            }
            val createdStore = DialbirdStore(
                httpClient = IptvHttpClient(
                    trackOkClient(okhttp3.OkHttpClient.Builder().addInterceptor { throw java.io.IOException("Offline test") }.build()),
                ),
                parentScope = parentScope,
                prefs = prefs,
                parental = ParentalControls(prefs),
                secretStore = secretStore,
                dbProvider = { db },
                playbackEngine = engine,
                storePlatform = JvmStorePlatformHost(),
                espnFetcher = noOpEspnFetcher(),
                mainImmediate = testDispatcher,
            )
            store = createdStore
            withTimeout(10_000) {
                createdStore.uiState.first { it.hasLoadedCatalog && it.visibleChannels.isNotEmpty() }
            }
            withContext(testDispatcher) {
                createdStore.onForegroundStart()
                createdStore.openChannelInSinglePlayer(ch)
            }
            withTimeout(5_000) {
                while (openedUrls.size < 1) kotlinx.coroutines.delay(50)
            }
            // Trigger 4 consecutive transport errors across hops 0..3 (past maxHopsPerWindow=3)
            for (expectedCount in 2..5) {
                withContext(testDispatcher) {
                    listeners.forEach {
                        it.onSlotError(0, SlotErrorEvent(errorCode = PlaybackErrorCode.UNAVAILABLE, httpStatusCode = 502))
                    }
                }
                withTimeout(15_000) {
                    while (openedUrls.size < expectedCount) kotlinx.coroutines.delay(50)
                }
            }
            assertEquals(
                listOf(
                    "https://dns0.example.com/live/usr/pwd/999.ts",
                    "https://dns1.example.com/live/usr/pwd/999.ts",
                    "https://dns2.example.com/live/usr/pwd/999.ts",
                    "https://dns3.example.com/live/usr/pwd/999.ts",
                    "https://dns4.example.com/live/usr/pwd/999.ts",
                ),
                openedUrls.toList(),
            )
        } finally {
            closeDatabaseAfterWork(
                scope = parentScope,
                db = db,
                store = store,
                onBeforeJoin = { withContext(testDispatcher) { store?.onCleared() } },
            )
            dir.deleteRecursively()
            Unit
        }
    }
}
