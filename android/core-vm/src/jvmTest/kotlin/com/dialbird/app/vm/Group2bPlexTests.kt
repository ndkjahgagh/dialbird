package com.dialbird.app.vm

import com.dialbird.app.MainUiState
import com.dialbird.app.PlexUiState
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlexOfflineProgressOutboxEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.plex.PLEX_CONTINUE_WATCHING_HUB_ID
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexHub
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.runIsolatedStoreTest
import com.dialbird.app.store.HostLifecycleCoordinator
import com.dialbird.app.vm.core.KeyTokenStrings
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.PlexPlatform
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.closeDatabaseAfterWork
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.newDaemonSingleThreadDispatcher
import com.dialbird.app.shutdownForTest
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class Group2bPlexTests {
    private class FakeUi(initial: MainUiState) : UiStateAccess {
        val flow = MutableStateFlow(initial)
        override val value: MainUiState get() = flow.value
        override fun update(transform: (MainUiState) -> MainUiState) = flow.update(transform)
    }

    private class NoopPlayback : PlaybackHost {
        override val activeTarget: ActivePlaybackTarget? = null
        override fun isSinglePlayerOpen(): Boolean = false
        override fun closeSinglePlayer() = Unit
        override fun openChannelInSinglePlayer(channel: ChannelEntity, gameId: String?) = Unit
        override fun slot0PositionMs(): Long? = null
        override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) = Unit
    }

    private class NoopHost : PlexHost {
        override val activeCastTarget: ActivePlaybackTarget? = null
        override val pendingCastTarget: ActivePlaybackTarget? = null
        override fun isHostForeground(): Boolean = true
        override fun castPositionMs(): Long = 0L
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
    }

    private class NoopPlatform : PlexPlatform {
        override fun platformName(): String = "JVM"
        override fun clearPlexArtworkAuth() = Unit
        override fun setPlexArtworkAuth(origin: ParsedHttpUrl, token: String) = Unit
        override fun deviceModel(): String = "JVM"
        override fun elapsedRealtime(): Long = System.currentTimeMillis()
        override fun publishWatchNext(items: List<PlexMediaItem>, plexConfig: PlexConfig, activeBaseUrl: String) = Unit
    }

    private fun jsonResponse(req: Request, body: String, code: Int = 200): Response =
        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code).message("fixture")
            .body(body.toResponseBody("application/json".toMediaType())).build()

    private fun buildClient(handler: (Request) -> Response): OkHttpClient {
        val dns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = listOf(
                InetAddress.getByName(if (hostname == "plex.tv") "203.0.113.10" else "192.168.0.50"),
            )
        }
        return IptvHttpClient.createGuardedClient(upstreamDns = dns, defaultAllowPrivateLan = true)
            .newBuilder()
            .addInterceptor { chain -> handler(chain.request()) }
            .build()
    }

    private fun withController(
        config: PlexConfig,
        plexUi: PlexUiState = PlexUiState(),
        handler: (Request) -> Response,
        nowMs: Long = 1_700_000_050_000L,
        onSmartDownloadSyncRequested: ((PlexConfig, String, PlexRouteTier) -> Unit)? = null,
        block: suspend (PlexController, FakeUi, InMemorySecretStore, DialbirdDatabase) -> Unit,
    ) = runBlocking {
        val (executor, main) = newDaemonSingleThreadDispatcher("g2b-plex-main")
        Dispatchers.setMain(main)
        val dir = Files.createTempDirectory("dialbird-g2b-plex-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(dir, "test.db"))
        val scope = CoroutineScope(SupervisorJob() + main)
        val okClients = CopyOnWriteArrayList<OkHttpClient>()
        var controller: PlexController? = null
        try {
            val secrets = InMemorySecretStore().apply { setPlexConfig(config) }
            val ui = FakeUi(
                MainUiState(
                    enabledModules = EnabledAppModules(iptvLive = false, plex = true),
                    modulesConfigured = true,
                    activeProfile = UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Default"),
                    plex = plexUi.copy(
                        isConfigured = true,
                        serverMachineId = config.serverMachineId,
                        activeHomeUserUuid = config.activeHomeUserUuid,
                    ),
                ),
            )
            val created = PlexController(
                parent = scope,
                ui = ui,
                host = NoopHost(),
                playback = NoopPlayback(),
                platform = NoopPlatform(),
                secretStore = secrets,
                dbProvider = { db },
                configMutex = Mutex(),
                toasts = ToastController(scope, mainImmediate = main),
                strings = KeyTokenStrings,
                clientFactory = { PlexClient(IptvHttpClient(buildClient(handler).also { okClients.add(it) })) },
                ioDispatcher = Dispatchers.IO,
                mainImmediate = main,
                clock = { nowMs },
                pinPollIntervalMs = 10L,
                onSmartDownloadSyncRequested = onSmartDownloadSyncRequested,
            )
            controller = created
            withContext(main) { block(created, ui, secrets, db) }
        } finally {
            try {
                closeDatabaseAfterWork(
                    scope = scope,
                    db = db,
                    onBeforeJoin = { withContext(main) { controller?.onCleared() } },
                )
            } finally {
                okClients.forEach { it.shutdownForTest() }
                dir.deleteRecursively()
                Dispatchers.resetMain()
                main.close()
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun b5_markUnwatchedRetiresPendingOfflineWatchedOutboxAndClearsLocalProgress() {
        val baseUrl = "http://192.168.0.50:32400"
        val nowMs = 1_700_000_050_000L
        val movie = PlexMediaItem(
            ratingKey = "m1",
            key = "/library/metadata/m1",
            type = "movie",
            title = "Watched Movie",
            durationMs = 600_000L,
            viewCount = 1,
            viewOffsetMs = 0L,
            librarySectionTitle = "Movies",
        )
        val cfg = PlexConfig(
            enabled = true,
            accountToken = "tok-owner",
            serverAccessToken = "tok-owner",
            serverName = "Den",
            serverMachineId = "srv-1",
            ownerUserUuid = "u-owner",
            activeHomeUserUuid = "u-owner",
            homeUserTokens = mapOf("u-owner" to "tok-owner"),
            verifiedSingleUnprotectedOwnerUuid = "u-owner",
            lanBaseUrls = listOf(baseUrl),
            clientIdentifier = "client-1",
        )
        val unscrobbleCalled = AtomicBoolean(false)
        val plexUi = PlexUiState(
            detailItem = movie,
            hubs = listOf(PlexHub(PLEX_CONTINUE_WATCHING_HUB_ID, "Continue", items = listOf(movie))),
        )
        withController(
            config = cfg,
            plexUi = plexUi,
            nowMs = nowMs,
            handler = { req ->
                val url = req.url.toString()
                when {
                    "/identity" in url -> jsonResponse(req, """{"MediaContainer":{"machineIdentifier":"srv-1","version":"1.41.0"}}""")
                    "/:/timeline" in url -> jsonResponse(req, "{}", code = 500)
                    "/:/unscrobble" in url -> {
                        unscrobbleCalled.set(true)
                        jsonResponse(req, "{}")
                    }
                    else -> jsonResponse(req, """{"MediaContainer":{"size":0}}""")
                }
            },
        ) { controller, ui, _, db ->
            db.userProfileDao().upsert(UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Default"))
            db.plexOfflineProgressOutboxDao().upsert(
                PlexOfflineProgressOutboxEntity(
                    profileId = UserProfileEntity.DEFAULT_ID,
                    plexUserUuid = "u-owner",
                    serverMachineId = "srv-1",
                    ratingKey = "m1",
                    positionMs = 600_000L,
                    durationMs = 600_000L,
                    markedWatched = true,
                    updatedAtEpochMs = nowMs - 5_000L,
                ),
            )
            db.playbackProgressDao().upsert(
                PlaybackProgressEntity(
                    profileId = UserProfileEntity.DEFAULT_ID,
                    itemKey = "plex:m1",
                    itemType = "plex",
                    itemId = "m1",
                    title = "Watched Movie",
                    positionMs = 120_000L,
                    durationMs = 600_000L,
                    updatedAtEpochMs = nowMs - 5_000L,
                ),
            )
            db.vodDownloadDao().upsert(
                VodDownloadEntity(
                    downloadId = "dl-1",
                    profileId = UserProfileEntity.DEFAULT_ID,
                    sourceId = "plex",
                    itemKind = "movie",
                    itemId = "m1",
                    title = "Watched Movie",
                    subtitle = "Movies",
                    streamRef = "plex://m1",
                    localPath = "/tmp/dl-1.mkv",
                    status = VodDownloadEntity.STATUS_COMPLETED,
                    updatedAtEpochMs = nowMs - 5_000L,
                ),
            )
            db.playbackProgressDao().upsert(
                PlaybackProgressEntity(
                    profileId = UserProfileEntity.DEFAULT_ID,
                    itemKey = PlaybackProgressEntity.buildKey("offline_vod", "dl-1"),
                    itemType = "offline_vod",
                    itemId = "dl-1",
                    title = "Watched Movie",
                    positionMs = 90_000L,
                    durationMs = 600_000L,
                    updatedAtEpochMs = nowMs - 5_000L,
                ),
            )

            assertTrue(controller.setItemWatched(movie, watched = false))
            assertTrue(unscrobbleCalled.get())
            assertTrue(db.plexOfflineProgressOutboxDao().getPending().isEmpty())
            assertNull(db.playbackProgressDao().getByKey("plex:m1", UserProfileEntity.DEFAULT_ID))
            assertNull(db.playbackProgressDao().getByKey(PlaybackProgressEntity.buildKey("offline_vod", "dl-1"), UserProfileEntity.DEFAULT_ID))
            assertEquals(0, ui.value.plex.detailItem?.viewCount)
            assertFalse(ui.value.plex.detailItem?.isWatched == true)
        }
    }

    @Test
    fun pu2_setItemWatchedCancelsBeforeScrobbleWhenProfileChangesDuringFlush() {
        val baseUrl = "http://192.168.0.50:32400"
        val nowMs = 1_700_000_050_000L
        val movie = PlexMediaItem(
            ratingKey = "m2",
            key = "/library/metadata/m2",
            type = "movie",
            title = "Switch Movie",
            durationMs = 600_000L,
            viewCount = 0,
            librarySectionTitle = "Movies",
        )
        val cfg = PlexConfig(
            enabled = true,
            accountToken = "tok-owner",
            serverAccessToken = "tok-owner",
            serverName = "Den",
            serverMachineId = "srv-1",
            ownerUserUuid = "u-owner",
            activeHomeUserUuid = "u-owner",
            homeUserTokens = mapOf("u-owner" to "tok-owner"),
            verifiedSingleUnprotectedOwnerUuid = "u-owner",
            lanBaseUrls = listOf(baseUrl),
            clientIdentifier = "client-1",
        )
        val scrobbleCalled = AtomicBoolean(false)
        var uiRef: FakeUi? = null
        withController(
            config = cfg,
            plexUi = PlexUiState(detailItem = movie),
            nowMs = nowMs,
            handler = { req ->
                val url = req.url.toString()
                when {
                    "/identity" in url -> jsonResponse(req, """{"MediaContainer":{"machineIdentifier":"srv-1","version":"1.41.0"}}""")
                    "/library/metadata/m2" in url -> jsonResponse(
                        req,
                        """{"MediaContainer":{"size":1,"Metadata":[{"ratingKey":"m2","key":"/library/metadata/m2","type":"movie","title":"Switch Movie","duration":600000,"viewCount":0,"viewOffset":0}]}}""",
                    )
                    "/:/timeline" in url -> {
                        uiRef?.update { it.copy(activeProfile = UserProfileEntity(id = "kid", name = "Kid")) }
                        jsonResponse(req, "{}", code = 500)
                    }
                    "/:/scrobble" in url -> {
                        scrobbleCalled.set(true)
                        jsonResponse(req, "{}")
                    }
                    else -> jsonResponse(req, """{"MediaContainer":{"size":0}}""")
                }
            },
        ) { controller, ui, _, db ->
            uiRef = ui
            db.userProfileDao().upsert(UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Default"))
            db.userProfileDao().upsert(UserProfileEntity(id = "kid", name = "Kid"))
            db.plexOfflineProgressOutboxDao().upsert(
                PlexOfflineProgressOutboxEntity(
                    profileId = UserProfileEntity.DEFAULT_ID,
                    plexUserUuid = "u-owner",
                    serverMachineId = "srv-1",
                    ratingKey = "m2",
                    positionMs = 120_000L,
                    durationMs = 600_000L,
                    markedWatched = false,
                    updatedAtEpochMs = nowMs - 5_000L,
                ),
            )
            db.playbackProgressDao().upsert(
                PlaybackProgressEntity(
                    profileId = "kid",
                    itemKey = "plex:m2",
                    itemType = "plex",
                    itemId = "m2",
                    title = "Switch Movie",
                    positionMs = 30_000L,
                    durationMs = 600_000L,
                    updatedAtEpochMs = nowMs - 1_000L,
                ),
            )
            assertFalse(controller.setItemWatched(movie, watched = true))
            assertFalse(scrobbleCalled.get())
            assertEquals(30_000L, db.playbackProgressDao().getByKey("plex:m2", "kid")?.positionMs)
        }
    }

    @Test
    fun pu3_setItemWatchedOnShowCleansChildOutboxDownloadsAndContinueWatching() {
        val baseUrl = "http://192.168.0.50:32400"
        val nowMs = 1_700_000_050_000L
        val show = PlexMediaItem(
            ratingKey = "show-1",
            key = "/library/metadata/show-1",
            type = "show",
            title = "Example Show",
            leafCount = 2,
            viewedLeafCount = 0,
            librarySectionTitle = "TV Shows",
        )
        val ep1 = PlexMediaItem(
            ratingKey = "ep-1",
            key = "/library/metadata/ep-1",
            type = "episode",
            title = "Pilot",
            parentRatingKey = "season-1",
            grandparentRatingKey = "show-1",
            parentIndex = 1,
            index = 1,
            durationMs = 1_800_000L,
            viewOffsetMs = 300_000L,
            librarySectionTitle = "TV Shows",
        )
        val cfg = PlexConfig(
            enabled = true,
            accountToken = "tok-owner",
            serverAccessToken = "tok-owner",
            serverName = "Den",
            serverMachineId = "srv-1",
            ownerUserUuid = "u-owner",
            activeHomeUserUuid = "u-owner",
            homeUserTokens = mapOf("u-owner" to "tok-owner"),
            verifiedSingleUnprotectedOwnerUuid = "u-owner",
            lanBaseUrls = listOf(baseUrl),
            clientIdentifier = "client-1",
        )
        var smartSyncTriggered = false
        val plexUi = PlexUiState(
            detailItem = show,
            detailChildren = listOf(ep1),
            hubs = listOf(PlexHub(PLEX_CONTINUE_WATCHING_HUB_ID, "Continue", items = listOf(ep1))),
        )
        withController(
            config = cfg,
            plexUi = plexUi,
            nowMs = nowMs,
            onSmartDownloadSyncRequested = { _, _, _ -> smartSyncTriggered = true },
            handler = { req ->
                val url = req.url.toString()
                when {
                    "/identity" in url -> jsonResponse(req, """{"MediaContainer":{"machineIdentifier":"srv-1","version":"1.41.0"}}""")
                    "/:/scrobble" in url -> jsonResponse(req, "{}")
                    else -> jsonResponse(req, """{"MediaContainer":{"size":0}}""")
                }
            },
        ) { controller, ui, _, db ->
            db.userProfileDao().upsert(UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Default"))
            db.plexOfflineProgressOutboxDao().upsert(
                PlexOfflineProgressOutboxEntity(
                    profileId = UserProfileEntity.DEFAULT_ID,
                    plexUserUuid = "u-owner",
                    serverMachineId = "srv-1",
                    ratingKey = "ep-1",
                    positionMs = 300_000L,
                    durationMs = 1_800_000L,
                    markedWatched = false,
                    updatedAtEpochMs = nowMs - 5_000L,
                ),
            )
            db.playbackProgressDao().upsert(
                PlaybackProgressEntity(
                    profileId = UserProfileEntity.DEFAULT_ID,
                    itemKey = "plex:ep-1",
                    itemType = "plex",
                    itemId = "ep-1",
                    title = "Pilot",
                    positionMs = 300_000L,
                    durationMs = 1_800_000L,
                    updatedAtEpochMs = nowMs - 5_000L,
                ),
            )
            db.vodDownloadDao().upsert(
                VodDownloadEntity(
                    downloadId = "dl-ep-1",
                    profileId = UserProfileEntity.DEFAULT_ID,
                    sourceId = "plex",
                    itemKind = "plex_episode",
                    itemId = "ep-1",
                    seriesId = "show-1",
                    seasonNumber = 1,
                    episodeNumber = 1,
                    plexServerMachineId = "srv-1",
                    plexUserUuid = "u-owner",
                    title = "Pilot",
                    subtitle = "TV Shows",
                    streamRef = "plex://ep-1",
                    localPath = "/tmp/dl-ep-1.mkv",
                    status = VodDownloadEntity.STATUS_COMPLETED,
                    updatedAtEpochMs = nowMs - 5_000L,
                ),
            )
            val offlineKey = PlaybackProgressEntity.buildKey("offline_vod", "dl-ep-1")
            db.playbackProgressDao().upsert(
                PlaybackProgressEntity(
                    profileId = UserProfileEntity.DEFAULT_ID,
                    itemKey = offlineKey,
                    itemType = "offline_vod",
                    itemId = "dl-ep-1",
                    title = "Pilot",
                    positionMs = 150_000L,
                    durationMs = 1_800_000L,
                    updatedAtEpochMs = nowMs - 5_000L,
                ),
            )

            assertTrue(controller.setItemWatched(show, watched = true))
            assertTrue(ui.value.plex.hubs.first().items.isEmpty())
            assertTrue(db.plexOfflineProgressOutboxDao().getPending().isEmpty())
            assertNull(db.playbackProgressDao().getByKey("plex:ep-1", UserProfileEntity.DEFAULT_ID))
            assertNull(db.playbackProgressDao().getByKey(offlineKey, UserProfileEntity.DEFAULT_ID))
            assertTrue(smartSyncTriggered)
        }
    }

    @Test
    fun rd8_suspendSlot0PreservesPendingOpenOnExistingStoppedSlot() = runIsolatedStoreTest { store, _, engine, _, _, _ ->
        store.uiStateHolder.update { cur ->
            cur.copy(
                singlePlayer = ActivePlaybackState(
                    isSinglePlayerOpen = true,
                    isLiveStream = true,
                    isPaused = false,
                ),
            )
        }
        engine.seedSlotState(
            PlayerSlotState(
                slotId = 0,
                channelId = "prev-ch",
                isLive = true,
                status = SlotPlaybackStatus.ENDED,
                playWhenReady = false,
                isPlaying = false,
                hasMediaItem = true,
            ),
        )
        val pendingOpen = store.jobs.launchKeyed(store.parentScope, HostLifecycleCoordinator.JOB_OPEN_SLOT0) {
            kotlinx.coroutines.awaitCancellation()
        }
        try {
            assertTrue(store.jobs.isActive(HostLifecycleCoordinator.JOB_OPEN_SLOT0))
            store.onBackgroundStop()
            assertTrue(store.hostLifecycle.pausedByBackgroundStop)
        } finally {
            pendingOpen.cancel()
        }
    }

    @Test
    fun p12_01_rejectedOnlineHomeSwitchDoesNotFallBackToCachedToken() {
        val baseUrl = "http://192.168.0.50:32400"
        val cfg = PlexConfig(
            enabled = true,
            accountToken = "tok-owner",
            serverAccessToken = "tok-owner",
            serverName = "Den",
            serverMachineId = "srv-1",
            ownerUserUuid = "u-owner",
            activeHomeUserUuid = "u-owner",
            homeUserTokens = mapOf("u-owner" to "tok-owner", "u-target" to "cached-target-tok"),
            lanBaseUrls = listOf(baseUrl),
            clientIdentifier = "client-1",
        )
        withController(
            config = cfg,
            handler = { req ->
                val url = req.url.toString()
                when {
                    "/home/users/u-target/switch" in url -> jsonResponse(req, """{"error":"Unauthorized"}""", code = 401)
                    "/identity" in url -> jsonResponse(req, """{"MediaContainer":{"machineIdentifier":"srv-1","version":"1.41.0"}}""")
                    else -> jsonResponse(req, """{"MediaContainer":{"size":0}}""")
                }
            },
        ) { controller, _, secrets, _ ->
            controller.onAppProfileSwitched(UserProfileEntity(id = "kid", name = "Kid", plexHomeUserUuid = "u-target"))
            val after = secrets.getPlexConfig()
            assertNotEquals("u-target", after.activeHomeUserUuid)
            assertTrue(after.homeSessionLocked)
        }
    }

    @Test
    fun p12_01_transportFailureHomeSwitchUsesCachedToken() {
        val baseUrl = "http://192.168.0.50:32400"
        val cfg = PlexConfig(
            enabled = true,
            accountToken = "tok-owner",
            serverAccessToken = "tok-owner",
            serverName = "Den",
            serverMachineId = "srv-1",
            ownerUserUuid = "u-owner",
            activeHomeUserUuid = "u-owner",
            homeUserTokens = mapOf("u-owner" to "tok-owner", "u-target" to "cached-target-tok"),
            lanBaseUrls = listOf(baseUrl),
            clientIdentifier = "client-1",
        )
        withController(
            config = cfg,
            handler = { req ->
                val url = req.url.toString()
                when {
                    "/home/users/u-target/switch" in url -> throw IOException("network unreachable")
                    "/identity" in url -> jsonResponse(req, """{"MediaContainer":{"machineIdentifier":"srv-1","version":"1.41.0"}}""")
                    else -> jsonResponse(req, """{"MediaContainer":{"size":0}}""")
                }
            },
        ) { controller, _, secrets, _ ->
            controller.onAppProfileSwitched(UserProfileEntity(id = "kid", name = "Kid", plexHomeUserUuid = "u-target"))
            val after = secrets.getPlexConfig()
            assertEquals("u-target", after.activeHomeUserUuid)
            assertFalse(after.homeSessionLocked)
        }
    }
}
