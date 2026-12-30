package com.dialbird.app

import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlexOfflineProgressOutboxEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexMediaStream
import com.dialbird.app.plex.PlexMediaVersion
import com.dialbird.app.vm.PlexController
import com.dialbird.app.vm.PlexHost
import com.dialbird.app.vm.ToastController
import com.dialbird.app.vm.core.KeyTokenStrings
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.PlexPlatform
import com.dialbird.app.vm.core.UiStateAccess
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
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
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class Wave4BPlexControllerTest {

    private val mainExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dialbird-wave4b-vm-main").apply { isDaemon = true }
    }
    private val testDispatcher = mainExecutor.asCoroutineDispatcher()
    private val trackedOkClients = CopyOnWriteArrayList<okhttp3.OkHttpClient>()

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
        val dir = Files.createTempDirectory("dialbird-wave4b-vm-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(dir, "test.db"))
        return db to dir
    }

    private fun buildControllerHarness(
        db: DialbirdDatabase,
        scope: CoroutineScope,
        secrets: InMemorySecretStore,
        platformNameProvider: () -> String,
        identityMachineIdProvider: () -> String = { "srv-machine-1" },
        clockProvider: () -> Long = { 1_000_000L },
    ): Triple<PlexController, MutableStateFlow<MainUiState>, CopyOnWriteArrayList<Triple<String, String, Map<String, String>>>> {
        val recorded = CopyOnWriteArrayList<Triple<String, String, Map<String, String>>>()
        val fakeDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("192.168.0.50"))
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
                        """{"MediaContainer":{"machineIdentifier":"${identityMachineIdProvider()}","version":"1.41.0"}}"""
                    "/video/:/transcode/universal/decision" in urlStr ->
                        """{"MediaContainer":{"generalDecisionCode":1001,"Metadata":[{"Media":[{"container":"mpegts","bitrate":25000,"Part":[{"Stream":[{"streamType":1,"codec":"hevc","decision":"copy"},{"streamType":2,"codec":"aac","decision":"copy"}]}]}]}]}}"""
                    "/library/metadata/888" in urlStr ->
                        """{"MediaContainer":{"Metadata":[{"ratingKey":"888","key":"/library/metadata/888","type":"movie","title":"MultiVersion","duration":2700000}]}}"""
                    "/library/metadata/333" in urlStr ->
                        """{"MediaContainer":{"Metadata":[{"ratingKey":"333","key":"/library/metadata/333","type":"movie","title":"Outbox Movie","duration":1000000,"viewOffset":100000,"lastViewedAt":5000}]}}"""
                    else -> """{"MediaContainer":{"size":0}}"""
                }
                Response.Builder()
                    .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(body.toResponseBody("application/json".toMediaType())).build()
            }
            .build()
            .also { trackedOkClients.add(it) }

        val uiFlow = MutableStateFlow(
            MainUiState(
                enabledModules = EnabledAppModules(iptvLive = false, plex = true),
                modulesConfigured = true,
                activeProfile = UserProfileEntity(
                    id = UserProfileEntity.DEFAULT_ID,
                    name = "Default",
                    plexHomeUserUuid = secrets.getPlexConfig().activeHomeUserUuid,
                ),
            ),
        )
        val ui = object : UiStateAccess {
            override val value: MainUiState get() = uiFlow.value
            override fun update(transform: (MainUiState) -> MainUiState) = uiFlow.update(transform)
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
                override val activeTarget: ActivePlaybackTarget? = null
                override fun isSinglePlayerOpen() = false
                override fun closeSinglePlayer() = Unit
                override fun openChannelInSinglePlayer(channel: ChannelEntity, gameId: String?) = Unit
                override fun slot0PositionMs(): Long? = null
                override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) = Unit
            },
            platform = object : PlexPlatform {
                override fun deviceModel(): String? = "DialbirdNode"
                override fun platformName(): String = platformNameProvider()
                override fun platformVersion(): String = "1.0"
            },
            secretStore = secrets,
            dbProvider = { db },
            configMutex = Mutex(),
            toasts = ToastController(scope, mainImmediate = testDispatcher),
            strings = KeyTokenStrings,
            clientFactory = { PlexClient(IptvHttpClient(okClient)) },
            ioDispatcher = Dispatchers.IO,
            mainImmediate = testDispatcher,
            clock = clockProvider,
        )
        return Triple(controller, uiFlow, recorded)
    }

    @Test
    fun multiVersionPartAndStreamPersistenceAcrossAndroidAndDesktopRetries() = runBlocking {
        val (db, dir) = createTempDb()
        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        val platformLabel = AtomicReference("Android")
        val secrets = InMemorySecretStore()
        secrets.setPlexConfig(
            PlexConfig(
                enabled = true,
                accountToken = "acct-tok",
                serverName = "HomeNAS",
                serverMachineId = "srv-machine-1",
                lanBaseUrls = listOf("http://192.168.0.50:32400"),
                serverAccessToken = "srv-tok-1",
                ownerUserUuid = "u-admin",
                activeHomeUserUuid = "u-admin",
                clientIdentifier = "dialbird-mv-test",
                preferredPlaybackMode = PlexPlaybackMode.FORCE_DIRECT_STREAM,
            ),
        )
        val (controller, _, recorded) = buildControllerHarness(
            db = db,
            scope = scope,
            secrets = secrets,
            platformNameProvider = { platformLabel.get() },
        )

        val part101 = PlexMediaPart(
            id = 101L,
            key = "/library/parts/101/file.mp4",
            container = "mp4",
            streams = listOf(
                PlexMediaStream(id = 11L, streamType = 2, codec = "aac", languageCode = "eng"),
                PlexMediaStream(id = 12L, streamType = 3, codec = "srt", languageCode = "eng"),
            ),
        )
        val part202 = PlexMediaPart(
            id = 202L,
            key = "/library/parts/202/file.mkv",
            container = "mkv",
            streams = listOf(
                PlexMediaStream(id = 21L, streamType = 2, codec = "truehd", languageCode = "eng"),
                PlexMediaStream(id = 22L, streamType = 2, codec = "ac3", languageCode = "jpn"),
                PlexMediaStream(id = 23L, streamType = 3, codec = "ass", languageCode = "eng"),
            ),
        )
        val multiItem = PlexMediaItem(
            ratingKey = "888",
            key = "/library/metadata/888",
            type = "movie",
            title = "MultiVersion",
            media = listOf(
                PlexMediaVersion(id = 1L, bitrateKbps = 10_000, container = "mp4", selected = true, parts = listOf(part101)),
                PlexMediaVersion(id = 2L, bitrateKbps = 60_000, container = "mkv", selected = false, parts = listOf(part202)),
            ),
        )

        try {
            controller.initializeFromStore()

            // 1. Android: select non-primary multi-version Part 202 + audio 22 + sub 23
            platformLabel.set("Android")
            assertTrue(controller.selectPlaybackPart(multiItem, 202L))
            assertTrue(
                controller.persistSelectedPartStreams(
                    partId = 202L,
                    audioStreamId = 22L,
                    subtitleStreamId = 23L,
                ),
            )
            val androidPut = recorded.last { it.first == "PUT" }
            assertTrue("/library/parts/202?" in androidPut.second)
            assertTrue("audioStreamID=22" in androidPut.second)
            assertTrue("subtitleStreamID=23" in androidPut.second)
            // P05: Default allParts=false avoids clobbering sibling parts/editions unless explicitly requested.
            assertFalse("allParts=1" in androidPut.second)
            assertEquals("Android", androidPut.third["X-Plex-Platform"])
            assertEquals(202L, controller.selectedPartIdFor("888"))

            // Plan with default item.primaryPart (which was 101!) -> explicit selected part 202 and streams are honored!
            val (plannedItem, plan1) = controller.planPlayback(multiItem, part = multiItem.primaryPart)
            assertTrue("mediaIndex=1" in plan1.primaryUrl)
            assertEquals(22L, plan1.selectedAudioStreamId)
            assertEquals(23L, plan1.selectedSubtitleStreamId)
            assertEquals(202L, plannedItem.primaryPart?.id)
            assertEquals(202L, plan1.activePartId)

            // 2. Desktop ("Windows"): subtitles are updated on the tracked multi-version part 202
            platformLabel.set("Windows")
            recorded.clear()
            val trackedPart = checkNotNull(controller.selectedPartIdFor("888"))
            assertTrue(controller.persistSelectedPartStreams(partId = trackedPart, subtitleStreamId = 0L))
            val desktopPut = recorded.last { it.first == "PUT" }
            assertTrue("/library/parts/202?" in desktopPut.second)
            assertTrue("subtitleStreamID=0" in desktopPut.second)
            // P05: Default allParts=false; verify explicit allParts=true still sends allParts=1.
            assertFalse("allParts=1" in desktopPut.second)
            assertEquals("Windows", desktopPut.third["X-Plex-Platform"])
            assertTrue(controller.persistSelectedPartStreams(partId = trackedPart, subtitleStreamId = 0L, allParts = true))
            val explicitAllPartsPut = recorded.last { it.first == "PUT" }
            assertTrue("allParts=1" in explicitAllPartsPut.second)

            // 3. Retry / re-open (part = null, audio/sub = null) preserves selected partId=202, audio=22, sub=0!
            val (_, retryPlan) = controller.planPlayback(multiItem, part = null)
            assertTrue("mediaIndex=1" in retryPlan.primaryUrl)
            assertEquals(22L, retryPlan.selectedAudioStreamId)
            assertEquals(0L, retryPlan.selectedSubtitleStreamId)

            // Local choices supersede the old explicit streams on retry without a PMS write.
            recorded.clear()
            controller.rememberLocalTrackChoice(202L, subtitles = false, streamId = 21L)
            controller.rememberLocalTrackChoice(202L, subtitles = true, streamId = 23L)
            val (_, localPlan) = controller.planPlayback(multiItem, part = null)
            assertEquals(21L, localPlan.selectedAudioStreamId)
            assertEquals(23L, localPlan.selectedSubtitleStreamId)
            controller.rememberLocalTrackChoice(202L, subtitles = true, streamId = 0L)
            val (_, offPlan) = controller.planPlayback(multiItem, part = null)
            assertTrue(offPlan.clientSubtitlesDisabled)
            assertEquals(21L, offPlan.selectedAudioStreamId)
            controller.rememberLocalTrackChoice(202L, subtitles = false, streamId = null)
            val (_, clearedPlan) = controller.planPlayback(multiItem, part = null)
            assertEquals(null, clearedPlan.selectedAudioStreamId)
            assertEquals(0L, clearedPlan.selectedSubtitleStreamId)

            // The other version keeps its own tracks, and a part that starts no version is refused.
            assertTrue(controller.selectPlaybackPart(multiItem, 101L))
            val (firstItem, firstPlan) = controller.planPlayback(multiItem, part = multiItem.primaryPart)
            assertEquals(101L, firstPlan.activePartId)
            assertEquals(101L, firstItem.primaryPart?.id)
            assertEquals(null, firstPlan.selectedSubtitleStreamId)
            assertFalse(controller.selectPlaybackPart(multiItem, 999L))
            assertFalse(controller.selectPlaybackPart(multiItem.copy(media = multiItem.media.take(1)), 101L))
            assertEquals(101L, controller.selectedPartIdFor("888"))
            assertFalse(recorded.any { it.first == "PUT" })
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
    fun controllerOutboxMonotonicRevisionsAndStrictServerMachineIdFilter() = runBlocking {
        val (db, dir) = createTempDb()
        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        val clockNow = AtomicLong(5_000_000L)
        val secrets = InMemorySecretStore()
        secrets.setPlexConfig(
            PlexConfig(
                enabled = true,
                accountToken = "acct-tok",
                serverName = "Server B",
                serverMachineId = "srv-B",
                lanBaseUrls = listOf("http://192.168.0.50:32400"),
                serverAccessToken = "srv-tok-b",
                activeHomeUserUuid = "u-admin",
                homeUserTokens = mapOf("u-admin" to "u-admin-tok"),
                clientIdentifier = "dialbird-outbox-test",
            ),
        )
        val (controller, _, recorded) = buildControllerHarness(
            db = db,
            scope = scope,
            secrets = secrets,
            platformNameProvider = { "Linux" },
            identityMachineIdProvider = { "srv-B" },
            clockProvider = { clockNow.get() },
        )

        try {
            controller.initializeFromStore()

            // Two rapid offline mutations in the same millisecond -> monotonic revision preserves newer (450s)
            clockNow.set(6_000_000L)
            controller.queueOfflineProgress("333", positionMs = 100_000L, durationMs = 1_000_000L, markedWatched = false)
            controller.queueOfflineProgress("333", positionMs = 450_000L, durationMs = 1_000_000L, markedWatched = false)
            val dao = db.plexOfflineProgressOutboxDao()
            val afterRapid = dao.getByKey("default", "u-admin", "srv-B", "333")
            assertEquals(450_000L, afterRapid?.positionMs)

            // A later seek after a wall-clock rollback still gets a newer revision.
            clockNow.set(5_500_000L)
            controller.queueOfflineProgress("333", positionMs = 20_000L, durationMs = 1_000_000L, markedWatched = false)
            val rewound = checkNotNull(dao.getByKey("default", "u-admin", "srv-B", "333"))
            assertEquals(20_000L, rewound.positionMs)
            assertTrue(rewound.updatedAtEpochMs > checkNotNull(afterRapid).updatedAtEpochMs)

            // Seed a pending entry belonging to Server A ("srv-A") with same ratingKey "333"
            dao.upsert(
                PlexOfflineProgressOutboxEntity(
                    profileId = "default",
                    plexUserUuid = "u-admin",
                    serverMachineId = "srv-A",
                    ratingKey = "999",
                    positionMs = 800_000L,
                    durationMs = 1_000_000L,
                    markedWatched = true,
                    updatedAtEpochMs = 6_000_100L,
                ),
            )

            clockNow.set(7_000_000L)
            recorded.clear()
            val flushed = controller.flushOfflineProgressOutbox()
            assertEquals(1, flushed)
            assertTrue(recorded.any { "/:/timeline" in it.second && "ratingKey=333" in it.second && "time=20000" in it.second })
            assertTrue(recorded.none { "ratingKey=999" in it.second })
            assertEquals(1, dao.getPending().filter { it.serverMachineId == "srv-A" }.size)
            assertTrue(dao.getPending().filter { it.serverMachineId == "srv-B" }.isEmpty())

            // Mismatched config.serverMachineId vs active endpoint machineIdentifier blocks flush safely
            secrets.setPlexConfig(secrets.getPlexConfig().copy(serverMachineId = "srv-A"))
            dao.upsert(
                PlexOfflineProgressOutboxEntity(
                    profileId = "default",
                    plexUserUuid = "u-admin",
                    serverMachineId = "srv-A",
                    ratingKey = "999",
                    positionMs = 800_000L,
                    durationMs = 1_000_000L,
                    markedWatched = true,
                    updatedAtEpochMs = 6_000_100L,
                ),
            )
            recorded.clear()
            assertEquals(0, controller.flushOfflineProgressOutbox())
            assertTrue(recorded.none { "/:/timeline" in it.second })
            assertFalse(dao.getPending().filter { it.serverMachineId == "srv-A" }.isEmpty())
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
    fun progressStaysWithTheHomeUserWhoStartedPlayback() = runBlocking {
        val (db, dir) = createTempDb()
        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        val secrets = InMemorySecretStore()
        secrets.setPlexConfig(
            PlexConfig(
                enabled = true,
                accountToken = "acct-tok",
                serverName = "HomeNAS",
                serverMachineId = "srv-machine-1",
                lanBaseUrls = listOf("http://192.168.0.50:32400"),
                serverAccessToken = "srv-tok",
                ownerUserUuid = "u-owner",
                activeHomeUserUuid = "u-a",
                homeUserTokens = mapOf("u-a" to "tok-a", "u-b" to "tok-b"),
                clientIdentifier = "dialbird-owner-test",
                preferredPlaybackMode = PlexPlaybackMode.FORCE_DIRECT_STREAM,
            ),
        )
        val (controller, _, recorded) = buildControllerHarness(
            db = db,
            scope = scope,
            secrets = secrets,
            platformNameProvider = { "Android" },
        )
        val movie = PlexMediaItem(
            ratingKey = "888",
            key = "/library/metadata/888",
            type = "movie",
            title = "Shared Film",
            media = listOf(
                PlexMediaVersion(
                    id = 1L,
                    bitrateKbps = 10_000,
                    container = "mp4",
                    selected = true,
                    parts = listOf(PlexMediaPart(id = 101L, key = "/library/parts/101/file.mp4", container = "mp4")),
                ),
            ),
        )
        fun reports() = recorded.filter { "/:/timeline" in it.second || "/:/scrobble" in it.second }
        suspend fun await(what: String, condition: suspend () -> Boolean) = assertTrue(what, awaitCondition(5_000L) { condition() })
        try {
            controller.initializeFromStore()
            val (item, plan) = controller.planPlayback(movie, part = movie.primaryPart)

            // Someone picks another Home user while the first user's film keeps playing.
            secrets.setPlexConfig(secrets.getPlexConfig().copy(activeHomeUserUuid = "u-b"))
            recorded.clear()
            fun report(state: String, positionMs: Long, target: PlexMediaItem = item, session: String = plan.sessionIdentifier, offline: Boolean = false) =
                controller.reportTimelineTransition(
                    item = target,
                    sessionIdentifier = session,
                    state = state,
                    positionMs = positionMs,
                    durationMs = 1_000_000L,
                    forceOffline = offline,
                    owner = plan.owner,
                )
            report("playing", 100_000L)
            await("playing report") { reports().any { "state=playing" in it.second } }
            report("playing", 990_000L)
            await("watched report") { reports().any { "/:/scrobble" in it.second } }
            report("stopped", 995_000L)
            await("stopped report") { reports().any { "state=stopped" in it.second } }
            assertEquals(setOf("tok-a"), reports().map { it.third["X-Plex-Token"] }.toSet())

            val dao = db.plexOfflineProgressOutboxDao()
            report("stopped", 200_000L, target = item.copy(ratingKey = "901"), session = "offline-session", offline = true)
            await("offline row") { dao.getPending().any { it.ratingKey == "901" } }
            assertEquals("u-a", dao.getPending().single { it.ratingKey == "901" }.plexUserUuid)

            // Without a token for the first user the report waits; it is never sent as the active user.
            secrets.setPlexConfig(secrets.getPlexConfig().copy(homeUserTokens = mapOf("u-b" to "tok-b")))
            recorded.clear()
            report("stopped", 300_000L, target = item.copy(ratingKey = "902"), session = "no-token-session")
            await("queued row") { dao.getPending().any { it.ratingKey == "902" } }
            assertEquals("u-a", dao.getPending().single { it.ratingKey == "902" }.plexUserUuid)
            assertTrue(reports().isEmpty())
        } finally {
            withContext(NonCancellable) {
                controller.shutdownForModuleDisabled()
                scope.coroutineContext[Job]?.cancelAndJoin()
            }
            db.close()
            dir.deleteRecursively()
        }
    }
}
