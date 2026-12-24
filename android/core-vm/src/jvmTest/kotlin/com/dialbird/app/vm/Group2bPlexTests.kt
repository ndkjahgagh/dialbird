package com.dialbird.app.vm

import com.dialbird.app.MainUiState
import com.dialbird.app.PlexUiState
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlexOfflineProgressOutboxEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.plex.PLEX_CONTINUE_WATCHING_HUB_ID
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexHub
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.vm.core.KeyTokenStrings
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.PlexPlatform
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.db.ChannelEntity
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.Executors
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
        block: suspend (PlexController, FakeUi, InMemorySecretStore, DialbirdDatabase) -> Unit,
    ) = runBlocking {
        val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "g2b-plex-main") }
        val main = executor.asCoroutineDispatcher()
        Dispatchers.setMain(main)
        val dir = Files.createTempDirectory("dialbird-g2b-plex-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(dir, "test.db"))
        val scope = CoroutineScope(SupervisorJob() + main)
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
            val controller = PlexController(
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
                clientFactory = { PlexClient(IptvHttpClient(buildClient(handler))) },
                ioDispatcher = Dispatchers.IO,
                mainImmediate = main,
                clock = { nowMs },
                pinPollIntervalMs = 10L,
            )
            withContext(main) { block(controller, ui, secrets, db) }
        } finally {
            scope.coroutineContext[Job]?.cancelAndJoin()
            runCatching { db.close() }
            dir.deleteRecursively()
            Dispatchers.resetMain()
            executor.shutdownNow()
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
        var unscrobbleCalled = false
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
                        unscrobbleCalled = true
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
                    itemKey = "vod_download:dl-1",
                    itemType = "offline_vod",
                    itemId = "dl-1",
                    title = "Watched Movie",
                    positionMs = 90_000L,
                    durationMs = 600_000L,
                    updatedAtEpochMs = nowMs - 5_000L,
                ),
            )

            assertTrue(controller.setItemWatched(movie, watched = false))
            assertTrue(unscrobbleCalled)
            assertTrue(db.plexOfflineProgressOutboxDao().getPending().isEmpty())
            assertNull(db.playbackProgressDao().getByKey("plex:m1", UserProfileEntity.DEFAULT_ID))
            assertNull(db.playbackProgressDao().getByKey("vod_download:dl-1", UserProfileEntity.DEFAULT_ID))
            assertEquals(0, ui.value.plex.detailItem?.viewCount)
            assertFalse(ui.value.plex.detailItem?.isWatched == true)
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
