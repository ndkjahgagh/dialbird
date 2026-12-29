package com.dialbird.app.vm

import com.dialbird.app.closeDatabaseAfterVirtualWork

import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.IptvVodUiState
import com.dialbird.app.JellyfinSkipSegmentMode
import com.dialbird.app.JellyfinUiState
import com.dialbird.app.MainUiState
import com.dialbird.app.PlexUiState
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexSmbPathMapping
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinLibraryView
import com.dialbird.app.jellyfin.JellyfinPlaybackPlan
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexHomeUser
import com.dialbird.app.plex.PlexLibrarySection
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexMediaVersion
import com.dialbird.app.vm.core.JellyfinPlatform
import com.dialbird.app.vm.core.JellyfinSecretStore
import com.dialbird.app.vm.core.KeyTokenStrings
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.PlexPlatform
import com.dialbird.app.vm.core.PlexSecretStore
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vod.IptvVodRepository
import com.dialbird.app.vod.VodCategory
import com.dialbird.app.vod.VodKind
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineExceptionHandler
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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import com.dialbird.app.shutdownForTest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Remediation verification tests covering P1-21, P1-22, P2-13, P1-30, P2-17, and P2-08
 * across [PlexController], [JellyfinController], and [IptvVodController].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlexJellyfinVodRemediationTest {

    @After
    fun tearDown() {
        StreamUrlResolver.resetConfiguredSecretsForTest()
        Dispatchers.resetMain()
    }

    private class FakeUi(initial: MainUiState = MainUiState()) : UiStateAccess {
        val flow = MutableStateFlow(initial)
        override val value: MainUiState get() = flow.value
        override fun update(transform: (MainUiState) -> MainUiState) = flow.update(transform)
    }

    private class NoOpPlaybackHost : PlaybackHost {
        override var activeTarget: ActivePlaybackTarget? = null
        override fun isSinglePlayerOpen(): Boolean = false
        override fun closeSinglePlayer() = Unit
        override fun openChannelInSinglePlayer(channel: ChannelEntity, gameId: String?) = Unit
        override fun slot0PositionMs(): Long? = null
        override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) = Unit
    }

    private class NoOpPlexHost : PlexHost {
        override fun isHostForeground(): Boolean = true
        override val activeCastTarget: ActivePlaybackTarget? = null
        override val pendingCastTarget: ActivePlaybackTarget? = null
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

    private class NoOpJellyfinHost : JellyfinHost {
        override fun isHostForeground(): Boolean = true
        override val activeCastTarget: ActivePlaybackTarget? = null
        override val pendingCastTarget: ActivePlaybackTarget? = null
        override fun castPositionMs(): Long = 0L
        override fun slot0Status(): SlotPlaybackStatus? = SlotPlaybackStatus.READY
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

    private class CountingJellyfinPlatform : JellyfinPlatform {
        var clearArtworkCalls = 0
        var shutdownLoaderCalls = 0
        override fun shutdownJellyfinImageLoader() { shutdownLoaderCalls++ }
        override fun clearJellyfinArtworkAuth() { clearArtworkCalls++ }
        override fun setJellyfinArtworkAuth(origin: com.dialbird.app.data.net.ParsedHttpUrl, authHeader: String) = Unit
        override fun deviceModel(): String? = "TestDevice"
        override fun elapsedRealtime(): Long = 0L
    }

    private fun createTempDb(prefix: String): Pair<DialbirdDatabase, File> {
        val dir = Files.createTempDirectory(prefix).toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(dir, "test.db"))
        return db to dir
    }

    private fun jsonResponse(req: Request, code: Int, body: String, contentType: String = "application/json"): Response =
        Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "ERR")
            .body(body.toResponseBody(contentType.toMediaType()))
            .build()

    private fun buildPlexOkClient(handler: (Request) -> Response): OkHttpClient {
        val fakeDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = when {
                hostname.equals("plex.tv", ignoreCase = true) || hostname.endsWith(".example.invalid", ignoreCase = true) ->
                    listOf(InetAddress.getByName("203.0.113.10"))
                else -> listOf(InetAddress.getByName("192.168.0.50"))
            }
        }
        return IptvHttpClient.createGuardedClient(upstreamDns = fakeDns, defaultAllowPrivateLan = true)
            .newBuilder()
            .addInterceptor { chain -> handler(chain.request()) }
            .build()
    }

    private suspend fun awaitRealCondition(timeoutMs: Long = 5_000L, predicate: suspend () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (!predicate()) {
            if (System.nanoTime() >= deadline) fail("Timed out waiting for condition after ${timeoutMs}ms")
            withContext(Dispatchers.Default) { delay(10L) }
        }
    }

    private fun TestScope.awaitVirtualCondition(timeoutMs: Long = 5_000L, predicate: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (!predicate()) {
            runCurrent()
            if (predicate()) return
            if (System.nanoTime() >= deadline) fail("Timed out waiting for virtual condition after ${timeoutMs}ms")
            // Sleep on the test thread without suspending TestScope so runTest's workRunner does not
            // auto-advance virtual time (e.g., PlexEndpointRacer's 800ms withTimeoutOrNull) while OkHttp finishes.
            Thread.sleep(10L)
        }
        runCurrent()
    }

    // -------------------------------------------------------------------------
    // P1-21: PlexController.startTimelineHeartbeat MUST NEVER run Keystore / Room / network on Main
    // -------------------------------------------------------------------------

    @Test
    fun p1_21_plexTimelineHeartbeatReadsCallbacksOnMainAndRunsKeystoreNetworkRoomStrictlyOffMain(): Unit = runBlocking {
        val mainThreadName = "remed-plex-main"
        val ioThreadName = "remed-plex-io"
        val mainExec = Executors.newSingleThreadExecutor { r -> Thread(r, mainThreadName).apply { isDaemon = true } }
        val ioExec = Executors.newSingleThreadExecutor { r -> Thread(r, ioThreadName).apply { isDaemon = true } }
        val mainDisp = mainExec.asCoroutineDispatcher()
        val ioDisp = ioExec.asCoroutineDispatcher()
        Dispatchers.setMain(mainDisp)

        val (db, dir) = createTempDb("dialbird-p1-21-")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        val callbackThreads = CopyOnWriteArrayList<String>()
        val secretReadThreads = CopyOnWriteArrayList<String>()
        val failNextTimeline = AtomicBoolean(false)
        val onlineTimelineLatch = CountDownLatch(1)
        val offlineFallbackLatch = CountDownLatch(1)

        val baseSecrets = InMemorySecretStore().apply {
            setPlexConfig(
                PlexConfig(
                    enabled = true,
                    accountToken = "acct-tok",
                    serverName = "HomePlex",
                    serverMachineId = "srv-1",
                    lanBaseUrls = listOf("http://192.168.0.50:32400"),
                    serverAccessToken = "srv-tok",
                    ownerUserUuid = "u-admin",
                    activeHomeUserUuid = "u-admin",
                    homeUserTokens = mapOf("u-admin" to "u-admin-tok"),
                    clientIdentifier = "cid-hb-test",
                ),
            )
        }
        val threadAssertingSecrets = object : PlexSecretStore {
            override fun getPlexConfig(): PlexConfig {
                secretReadThreads.add(Thread.currentThread().name)
                return baseSecrets.getPlexConfig()
            }
            override fun setPlexConfig(config: PlexConfig) = baseSecrets.setPlexConfig(config)
            override fun clearPlexConfig() = baseSecrets.clearPlexConfig()
        }

        val okClient = buildPlexOkClient { req ->
            val url = req.url.toString()
            when {
                "/identity" in url ->
                    jsonResponse(req, 200, """{"MediaContainer":{"machineIdentifier":"srv-1","version":"1.41.0"}}""")
                "/:/timeline" in url -> {
                    if (failNextTimeline.get()) {
                        offlineFallbackLatch.countDown()
                        jsonResponse(req, 500, """{"error":"boom"}""")
                    } else {
                        onlineTimelineLatch.countDown()
                        jsonResponse(req, 200, """{"MediaContainer":{}}""")
                    }
                }
                else -> jsonResponse(req, 200, """{"MediaContainer":{"size":0}}""")
            }
        }
        val ui = FakeUi(
            MainUiState(
                enabledModules = EnabledAppModules(iptvLive = false, plex = true),
                modulesConfigured = true,
                activeProfile = UserProfileEntity(
                    id = UserProfileEntity.DEFAULT_ID,
                    name = "Default",
                    plexHomeUserUuid = "u-admin",
                ),
            ),
        )
        val controller = PlexController(
            parent = scope,
            ui = ui,
            host = NoOpPlexHost(),
            playback = NoOpPlaybackHost(),
            platform = object : PlexPlatform {
                override fun deviceModel(): String? = "Pixel"
                override fun platformName(): String = "Android"
            },
            secretStore = threadAssertingSecrets,
            dbProvider = { db },
            configMutex = Mutex(),
            toasts = ToastController(scope, mainImmediate = mainDisp),
            strings = KeyTokenStrings,
            clientFactory = { PlexClient(IptvHttpClient(okClient)) },
            ioDispatcher = ioDisp,
            mainImmediate = mainDisp,
            clock = { 10_000_000L },
            timelineHeartbeatIntervalMs = 25L,
        )

        try {
            controller.initializeFromStore()
            secretReadThreads.clear()
            callbackThreads.clear()

            val item = PlexMediaItem(ratingKey = "777", key = "/library/metadata/777", type = "movie", title = "HB", durationMs = 600_000L)
            controller.startTimelineHeartbeat(
                item = item,
                positionMsProvider = {
                    callbackThreads.add(Thread.currentThread().name)
                    120_000L
                },
                durationMsProvider = {
                    callbackThreads.add(Thread.currentThread().name)
                    600_000L
                },
                pausedProvider = {
                    callbackThreads.add(Thread.currentThread().name)
                    false
                },
                sessionIdentifier = "sess-hb-1",
            )

            assertTrue("Expected online heartbeat within timeout", onlineTimelineLatch.await(5, TimeUnit.SECONDS))

            // Trigger offline fallback -> exercises Room outbox upsert inside reportTimelineOrQueueInternal
            failNextTimeline.set(true)
            assertTrue("Expected offline fallback heartbeat within timeout", offlineFallbackLatch.await(5, TimeUnit.SECONDS))
            awaitRealCondition {
                db.plexOfflineProgressOutboxDao().getByKey(UserProfileEntity.DEFAULT_ID, "u-admin", "srv-1", "777") != null
            }
            controller.stopTimelineHeartbeat()

            assertTrue("Expected player callbacks to be polled", callbackThreads.isNotEmpty())
            assertTrue(
                "Player callbacks must run on Main thread ($mainThreadName), got: $callbackThreads",
                callbackThreads.all { it.startsWith(mainThreadName) },
            )
            assertTrue("Expected secretStore.getPlexConfig() calls during heartbeats", secretReadThreads.isNotEmpty())
            assertTrue(
                "secretStore.getPlexConfig() MUST NEVER run on Main thread ($mainThreadName), got: $secretReadThreads",
                secretReadThreads.none { it.startsWith(mainThreadName) },
            )
            assertTrue(
                "secretStore.getPlexConfig() must execute on IO dispatcher ($ioThreadName), got: $secretReadThreads",
                secretReadThreads.all { it.startsWith(ioThreadName) },
            )
        } finally {
            withContext(NonCancellable) {
                controller.shutdownForModuleDisabled()
                scope.coroutineContext[Job]?.cancelAndJoin()
            }
            okClient.shutdownForTest()
            db.close()
            dir.deleteRecursively()
            mainExec.shutdownNow()
            ioExec.shutdownNow()
        }
    }

    // -------------------------------------------------------------------------
    // P1-22: loadHomeHubs vs browseJob isolation & clean cancellation
    // -------------------------------------------------------------------------

    @Test
    fun p1_22_plexLoadHomeHubsAndBrowseJobAreIsolatedAndCancelledCleanly(): Unit = runBlocking {
        val mainExec = Executors.newSingleThreadExecutor { r -> Thread(r, "remed-iso-main").apply { isDaemon = true } }
        val mainDisp = mainExec.asCoroutineDispatcher()
        Dispatchers.setMain(mainDisp)
        val (db, dir) = createTempDb("dialbird-p1-22-iso-")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)

        val homeStarted1 = CountDownLatch(1)
        val releaseHome1 = CountDownLatch(1)
        val sectionStarted1 = CountDownLatch(1)
        val releaseSection1 = CountDownLatch(1)
        val homeStarted2 = CountDownLatch(1)
        val releaseHome2 = CountDownLatch(1)
        val sectionStarted2 = CountDownLatch(1)
        val releaseSection2 = CountDownLatch(1)
        val homeFetchCount = AtomicInteger(0)
        val sectionFetchCount = AtomicInteger(0)

        val secrets = InMemorySecretStore().apply {
            setPlexConfig(
                PlexConfig(
                    enabled = true,
                    accountToken = "acct-tok",
                    serverName = "HomePlex",
                    serverMachineId = "srv-1",
                    lanBaseUrls = listOf("http://192.168.0.50:32400"),
                    serverAccessToken = "srv-tok",
                    ownerUserUuid = "u-admin",
                    activeHomeUserUuid = "u-admin",
                    homeUserTokens = mapOf("u-admin" to "u-admin-tok"),
                    clientIdentifier = "cid-iso",
                ),
            )
        }
        val okClient = buildPlexOkClient { req ->
            val url = req.url.toString()
            when {
                "/identity" in url ->
                    jsonResponse(req, 200, """{"MediaContainer":{"machineIdentifier":"srv-1","version":"1.41.0"}}""")
                "/library/sections/1/all" in url && "lastViewedAt" in url ->
                    jsonResponse(req, 200, """{"MediaContainer":{"Metadata":[]}}""")
                "/library/sections/1/all" in url -> {
                    val n = sectionFetchCount.incrementAndGet()
                    if (n == 1) {
                        sectionStarted1.countDown()
                        releaseSection1.await(5, TimeUnit.SECONDS)
                    } else {
                        sectionStarted2.countDown()
                        releaseSection2.await(5, TimeUnit.SECONDS)
                    }
                    jsonResponse(
                        req,
                        200,
                        """{"MediaContainer":{"Metadata":[{"ratingKey":"50$n","key":"/library/metadata/50$n","type":"movie","title":"SectionMovie$n","librarySectionTitle":"Movies"}]}}""",
                    )
                }
                "/library/sections" in url ->
                    jsonResponse(req, 200, """{"MediaContainer":{"Directory":[{"key":"1","title":"Movies","type":"movie"}]}}""")
                "/hubs" in url -> {
                    val n = homeFetchCount.incrementAndGet()
                    if (n == 1) {
                        homeStarted1.countDown()
                        releaseHome1.await(5, TimeUnit.SECONDS)
                    } else {
                        homeStarted2.countDown()
                        releaseHome2.await(5, TimeUnit.SECONDS)
                    }
                    jsonResponse(
                        req,
                        200,
                        """{"MediaContainer":{"Hub":[{"hubIdentifier":"home.recent","title":"Recently Added","Metadata":[{"ratingKey":"60$n","key":"/library/metadata/60$n","type":"movie","title":"HomeMovie$n","librarySectionTitle":"Movies"}]}]}}""",
                    )
                }
                else -> jsonResponse(req, 200, """{"MediaContainer":{"size":0}}""")
            }
        }
        val ui = FakeUi(
            MainUiState(
                enabledModules = EnabledAppModules(iptvLive = false, plex = true),
                modulesConfigured = true,
                activeProfile = UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Default", plexHomeUserUuid = "u-admin"),
                plex = PlexUiState(
                    isConfigured = true,
                    serverMachineId = "srv-1",
                    activeHomeUserUuid = "u-admin",
                    sections = listOf(PlexLibrarySection(key = "1", title = "Movies", type = "movie")),
                ),
            ),
        )
        val controller = PlexController(
            parent = scope,
            ui = ui,
            host = NoOpPlexHost(),
            playback = NoOpPlaybackHost(),
            platform = PlexPlatform.NoOp,
            secretStore = secrets,
            dbProvider = { db },
            configMutex = Mutex(),
            toasts = ToastController(scope, mainImmediate = mainDisp),
            strings = KeyTokenStrings,
            clientFactory = { PlexClient(IptvHttpClient(okClient)) },
            ioDispatcher = Dispatchers.IO,
            mainImmediate = mainDisp,
        )

        try {
            assertNotNull(controller.raceEndpoints(forceRefresh = true))

            // Start home refresh AND section browse concurrently: neither must cancel or orphan the other!
            controller.loadHomeHubs(forceRefresh = true)
            assertTrue(homeStarted1.await(5, TimeUnit.SECONDS))

            controller.loadSectionItems("1")
            assertTrue(sectionStarted1.await(5, TimeUnit.SECONDS))

            // Both jobs must still be active and loading concurrently
            assertTrue(ui.value.plex.isLoadingHome)
            assertTrue(ui.value.plex.isLoadingItems)

            releaseHome1.countDown()
            releaseSection1.countDown()

            awaitRealCondition { !ui.value.plex.isLoadingHome && !ui.value.plex.isLoadingItems }
            assertEquals(listOf("601"), ui.value.plex.hubs.flatMap { it.items }.map { it.ratingKey })
            assertEquals(listOf("501"), ui.value.plex.sectionItems.map { it.ratingKey })

            // Reverse order + shutdown cancellation: start browse first, then home refresh, then disable module
            controller.loadSectionItems("1")
            assertTrue(sectionStarted2.await(5, TimeUnit.SECONDS))
            controller.loadHomeHubs(forceRefresh = true)
            assertTrue(homeStarted2.await(5, TimeUnit.SECONDS))
            assertTrue(ui.value.plex.isLoadingHome)
            assertTrue(ui.value.plex.isLoadingItems)

            controller.shutdownForModuleDisabled()
            releaseHome2.countDown()
            releaseSection2.countDown()
            delay(50L)
            assertFalse(ui.value.plex.isLoadingHome)
            assertFalse(ui.value.plex.isLoadingItems)
            assertTrue(ui.value.plex.hubs.isEmpty())
            assertTrue(ui.value.plex.sectionItems.isEmpty())
        } finally {
            releaseHome1.countDown()
            releaseSection1.countDown()
            releaseHome2.countDown()
            releaseSection2.countDown()
            withContext(NonCancellable) {
                controller.shutdownForModuleDisabled()
                scope.coroutineContext[Job]?.cancelAndJoin()
            }
            okClient.shutdownForTest()
            db.close()
            dir.deleteRecursively()
            mainExec.shutdownNow()
        }
    }

    // -------------------------------------------------------------------------
    // P1-22: configurePlexServerManually preserves interactiveHomeSession on same server & clears on swap
    // -------------------------------------------------------------------------

    @Test
    fun p1_22_configurePlexServerManuallyPreservesInteractiveHomeSessionOnSameServerAndClearsOnSwap(): Unit = runBlocking {
        val mainExec = Executors.newSingleThreadExecutor { r -> Thread(r, "remed-manual-main").apply { isDaemon = true } }
        val mainDisp = mainExec.asCoroutineDispatcher()
        Dispatchers.setMain(mainDisp)
        val (db, dir) = createTempDb("dialbird-p1-22-manual-")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)

        val secrets = InMemorySecretStore().apply {
            setPlexConfig(
                PlexConfig(
                    enabled = true,
                    accountToken = "acct-tok",
                    serverName = "MultiHomePlex",
                    serverMachineId = "srv-1",
                    lanBaseUrls = listOf("http://192.168.0.50:32400"),
                    serverAccessToken = "srv-tok",
                    ownerUserUuid = "u-admin",
                    activeHomeUserUuid = "u-admin",
                    homeUserTokens = mapOf("u-admin" to "u-admin-tok", "u-kid" to "u-kid-tok"),
                    clientIdentifier = "cid-manual",
                ),
            )
        }
        val hubFetchCount = AtomicInteger(0)
        val okClient = buildPlexOkClient { req ->
            val url = req.url.toString()
            when {
                "/api/v2/home/users/u-admin/switch" in url ->
                    jsonResponse(req, 200, """{"uuid":"u-admin","id":1,"title":"Admin","username":"admin","admin":true,"authToken":"u-admin-tok-fresh"}""")
                "192.168.0.50:32400/identity" in url ->
                    jsonResponse(req, 200, """{"MediaContainer":{"machineIdentifier":"srv-1","version":"1.41.0"}}""")
                "other.example.invalid:32400/identity" in url ->
                    jsonResponse(req, 200, """{"MediaContainer":{"machineIdentifier":"srv-2","version":"1.41.0"}}""")
                "/library/sections" in url ->
                    jsonResponse(req, 200, """{"MediaContainer":{"Directory":[{"key":"1","title":"Movies","type":"movie"}]}}""")
                "/hubs" in url -> {
                    hubFetchCount.incrementAndGet()
                    jsonResponse(req, 200, """{"MediaContainer":{"Hub":[{"hubIdentifier":"home.recent","title":"Recent","Metadata":[{"ratingKey":"901","key":"/library/metadata/901","type":"movie","title":"KeptUnlocked","librarySectionTitle":"Movies"}]}]}}""")
                }
                else -> jsonResponse(req, 200, """{"MediaContainer":{"size":0}}""")
            }
        }
        // Unbound adult profile on a multi-user Plex Home: requires an active interactiveHomeSession!
        val ui = FakeUi(
            MainUiState(
                enabledModules = EnabledAppModules(iptvLive = false, plex = true),
                modulesConfigured = true,
                activeProfile = UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Default", plexHomeUserUuid = null),
                plex = PlexUiState(
                    isConfigured = true,
                    serverMachineId = "srv-1",
                    activeHomeUserUuid = "u-admin",
                    homeUsersHydrated = true,
                    homeUsers = listOf(
                        PlexHomeUser(uuid = "u-admin", title = "Admin", admin = true),
                        PlexHomeUser(uuid = "u-kid", title = "Kid", restricted = true),
                    ),
                ),
            ),
        )
        val controller = PlexController(
            parent = scope,
            ui = ui,
            host = NoOpPlexHost(),
            playback = NoOpPlaybackHost(),
            platform = PlexPlatform.NoOp,
            secretStore = secrets,
            dbProvider = { db },
            configMutex = Mutex(),
            toasts = ToastController(scope, mainImmediate = mainDisp),
            strings = KeyTokenStrings,
            clientFactory = { PlexClient(IptvHttpClient(okClient)) },
            ioDispatcher = Dispatchers.IO,
            mainImmediate = mainDisp,
        )

        try {
            // Establish interactiveHomeSession via explicit Home user switch
            assertTrue(controller.switchHomeUser("u-admin"))
            awaitRealCondition { !ui.value.plex.isLoadingHome && ui.value.plex.hubs.isNotEmpty() }
            assertFalse(ui.value.plex.homeSessionLocked)

            // Same-server manual update (SMB toggle, resetIdentityAndRoutes = false) MUST preserve interactiveHomeSession!
            val savedSame = controller.configurePlexServerManually(
                serverUrl = "http://192.168.0.50:32400",
                token = "srv-tok",
                serverName = "MultiHomePlex",
                serverMachineId = "srv-1",
                allowSmbDirectPath = true,
                smbHostOverride = "192.168.0.50",
            )
            assertTrue(savedSame)
            awaitRealCondition { hubFetchCount.get() >= 2 && !ui.value.plex.isLoadingHome }
            assertFalse(
                "Editing manual SMB settings on same server must NOT lock an unlocked multi-user Plex Home",
                ui.value.plex.homeSessionLocked,
            )
            assertTrue(ui.value.plex.hubs.isNotEmpty())
            assertTrue(secrets.getPlexConfig().allowSmbDirectPath)

            // Swapping to a different server/token (resetIdentityAndRoutes = true) clears identity & interactiveHomeSession
            val savedSwap = controller.configurePlexServerManually(
                serverUrl = "https://other.example.invalid:32400",
                token = "different-token",
                serverName = "OtherPlex",
                serverMachineId = "srv-2",
            )
            assertTrue(savedSwap)
            assertEquals("srv-2", secrets.getPlexConfig().serverMachineId)
            assertEquals("", secrets.getPlexConfig().activeHomeUserUuid)
            assertTrue(secrets.getPlexConfig().homeUserTokens.isEmpty())
        } finally {
            withContext(NonCancellable) {
                controller.shutdownForModuleDisabled()
                scope.coroutineContext[Job]?.cancelAndJoin()
            }
            okClient.shutdownForTest()
            db.close()
            dir.deleteRecursively()
            mainExec.shutdownNow()
        }
    }

    // -------------------------------------------------------------------------
    // P1-22: mutatePlexConfig mutation guard & serialized UI update order
    // -------------------------------------------------------------------------

    @Test
    fun p1_22_mutatePlexConfigEnforcesMutationGuardAndSerializesUiUpdatesWithSecretStore(): Unit = runBlocking {
        val mainExec = Executors.newSingleThreadExecutor { r -> Thread(r, "remed-mut-main").apply { isDaemon = true } }
        val ioExec = Executors.newSingleThreadExecutor { r -> Thread(r, "remed-mut-io").apply { isDaemon = true } }
        val mainDisp = mainExec.asCoroutineDispatcher()
        val ioDisp = ioExec.asCoroutineDispatcher()
        Dispatchers.setMain(mainDisp)
        val (db, dir) = createTempDb("dialbird-p1-22-mut-")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)

        val backing = InMemorySecretStore().apply {
            setPlexConfig(
                PlexConfig(
                    enabled = true,
                    accountToken = "acct-tok",
                    serverMachineId = "srv-1",
                    remoteMaxBitrateKbps = 2_000,
                    transcodeMaxBitrateKbps = 2_000,
                    preferredPlaybackMode = PlexPlaybackMode.AUTO,
                ),
            )
        }
        val firstWriteEntered = CountDownLatch(1)
        val releaseFirstWrite = CountDownLatch(1)
        val writesCount = AtomicInteger(0)
        val gatedSecrets = object : PlexSecretStore {
            override fun getPlexConfig(): PlexConfig = backing.getPlexConfig()
            override fun setPlexConfig(config: PlexConfig) {
                val n = writesCount.incrementAndGet()
                if (n == 1) {
                    firstWriteEntered.countDown()
                    releaseFirstWrite.await(5, TimeUnit.SECONDS)
                }
                backing.setPlexConfig(config)
            }
            override fun clearPlexConfig() = backing.clearPlexConfig()
        }

        val ui = FakeUi(
            MainUiState(
                enabledModules = EnabledAppModules(iptvLive = false, plex = true),
                modulesConfigured = true,
                parent = ParentRules(enabled = true, unlocked = false),
                plex = PlexUiState(
                    isConfigured = true,
                    remoteMaxBitrateKbps = 2_000,
                    transcodeMaxBitrateKbps = 2_000,
                    preferredPlaybackMode = PlexPlaybackMode.AUTO,
                ),
            ),
        )
        val controller = PlexController(
            parent = scope,
            ui = ui,
            host = NoOpPlexHost(),
            playback = NoOpPlaybackHost(),
            platform = PlexPlatform.NoOp,
            secretStore = gatedSecrets,
            dbProvider = { db },
            configMutex = Mutex(),
            toasts = ToastController(scope, mainImmediate = mainDisp),
            strings = KeyTokenStrings,
            ioDispatcher = ioDisp,
            mainImmediate = mainDisp,
        )

        try {
            // 1. Restricted parental rules -> all config mutators are blocked upfront
            controller.setPreferredPlaybackMode(PlexPlaybackMode.CONTROLLED_TRANSCODE)
            controller.setRemoteMaxBitrateKbps(10_000)
            controller.setTranscodeMaxBitrateKbps(10_000)
            controller.upsertSmbMapping(PlexSmbPathMapping("/media", "Movies"))
            delay(50L)
            assertEquals(0, writesCount.get())
            assertEquals(2_000, ui.value.plex.remoteMaxBitrateKbps)
            assertEquals(PlexPlaybackMode.AUTO, ui.value.plex.preferredPlaybackMode)

            // 2. Profile selection required (D-17 locked placeholder) -> also blocked
            ui.update {
                it.copy(
                    parent = ParentRules(),
                    activeProfile = ProfileController.lockedPlaceholderProfile(),
                )
            }
            controller.setRemoteMaxBitrateKbps(12_000)
            delay(50L)
            assertEquals(0, writesCount.get())

            // 3. Unrestricted: concurrent mutations serialize BOTH persistence and UI updates
            ui.update {
                it.copy(
                    parent = ParentRules(),
                    activeProfile = UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Default"),
                )
            }
            controller.setRemoteMaxBitrateKbps(4_000)
            assertTrue(firstWriteEntered.await(5, TimeUnit.SECONDS))
            // Queue a second mutation while the first holds configMutex
            controller.setRemoteMaxBitrateKbps(8_000)
            delay(30L)
            releaseFirstWrite.countDown()

            awaitRealCondition { writesCount.get() >= 2 && ui.value.plex.remoteMaxBitrateKbps == 8_000 }
            assertEquals(8_000, backing.getPlexConfig().remoteMaxBitrateKbps)
            assertEquals(8_000, ui.value.plex.remoteMaxBitrateKbps)
        } finally {
            releaseFirstWrite.countDown()
            withContext(NonCancellable) {
                controller.shutdownForModuleDisabled()
                scope.coroutineContext[Job]?.cancelAndJoin()
            }
            db.close()
            dir.deleteRecursively()
            mainExec.shutdownNow()
            ioExec.shutdownNow()
        }
    }

    // -------------------------------------------------------------------------
    // P2-13: observeVisibleHome resets SSE backoff after a healthy (>30s) connection
    // -------------------------------------------------------------------------

    @Test
    fun p2_13_observeVisibleHomeResetsSseBackoffAfterHealthyConnectionOver30s() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val (db, dir) = createTempDb("dialbird-p2-13-sse-")
        val parent = CoroutineScope(SupervisorJob(backgroundScope.coroutineContext[Job]) + dispatcher)

        val bonusClockMs = AtomicLong(0L)
        val clockReads = AtomicInteger(0)
        val attemptVirtualTimes = CopyOnWriteArrayList<Long>()
        val attemptCounter = AtomicInteger(0)

        val secrets = InMemorySecretStore().apply {
            setPlexConfig(
                PlexConfig(
                    enabled = true,
                    accountToken = "acct-tok",
                    serverName = "HomePlex",
                    serverMachineId = "srv-1",
                    lanBaseUrls = listOf("http://192.168.0.50:32400"),
                    serverAccessToken = "srv-tok",
                    ownerUserUuid = "u-admin",
                    activeHomeUserUuid = "u-admin",
                    homeUserTokens = mapOf("u-admin" to "u-admin-tok"),
                    clientIdentifier = "cid-sse",
                ),
            )
        }
        val okClient = buildPlexOkClient { req ->
            val url = req.url.toString()
            when {
                "/identity" in url ->
                    jsonResponse(req, 200, """{"MediaContainer":{"machineIdentifier":"srv-1","version":"1.41.0"}}""")
                "/:/eventsource/notifications" in url -> {
                    val n = attemptCounter.incrementAndGet()
                    attemptVirtualTimes.add(testScheduler.currentTime)
                    if (n == 3) {
                        // Simulate connection staying healthy/open for 35s (>30s) before closing cleanly
                        bonusClockMs.addAndGet(35_000L)
                        jsonResponse(req, 200, "", contentType = "text/event-stream")
                    } else {
                        jsonResponse(req, 500, """{"error":"dropped"}""")
                    }
                }
                else -> jsonResponse(req, 200, """{"MediaContainer":{"size":0}}""")
            }
        }
        val ui = FakeUi(
            MainUiState(
                isHostForeground = true,
                enabledModules = EnabledAppModules(iptvLive = false, plex = true),
                modulesConfigured = true,
                activeProfile = UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Default", plexHomeUserUuid = "u-admin"),
                plex = PlexUiState(
                    isConfigured = true,
                    serverMachineId = "srv-1",
                    activeHomeUserUuid = "u-admin",
                ),
            ),
        )
        val controller = PlexController(
            parent = parent,
            ui = ui,
            host = NoOpPlexHost(),
            playback = NoOpPlaybackHost(),
            platform = object : PlexPlatform {
                override fun elapsedRealtime(): Long = 0L
            },
            secretStore = secrets,
            dbProvider = { db },
            configMutex = Mutex(),
            toasts = ToastController(parent, mainImmediate = dispatcher),
            strings = KeyTokenStrings,
            clientFactory = { PlexClient(IptvHttpClient(okClient)) },
            ioDispatcher = dispatcher,
            mainImmediate = dispatcher,
            clock = {
                clockReads.incrementAndGet()
                testScheduler.currentTime + bonusClockMs.get()
            },
        )

        var observerJob: Job? = null
        try {
            val raceJob = launch { controller.raceEndpoints(forceRefresh = true) }
            awaitVirtualCondition { raceJob.isCompleted }
            assertNotNull(controller.currentEndpoint)
            clockReads.set(0)

            observerJob = parent.launch { controller.observeVisibleHome() }

            // Attempt 1 fires at t=0, drops immediately, and parks in delay(5_000L) after 2nd clock() read
            awaitVirtualCondition { attemptVirtualTimes.size >= 1 && clockReads.get() >= 2 }
            // Attempt 2 fires after 5_000ms, drops immediately, and parks in delay(10_000L) after 4th clock() read
            advanceTimeBy(5_000L)
            awaitVirtualCondition { attemptVirtualTimes.size >= 2 && clockReads.get() >= 4 }
            assertEquals(5_000L, attemptVirtualTimes[1] - attemptVirtualTimes[0])

            // Attempt 3 fires after 10_000ms, stays healthy 35s (>30s), resets retry to 5_000ms, parks in delay(5_000L)
            advanceTimeBy(10_000L)
            awaitVirtualCondition { attemptVirtualTimes.size >= 3 && clockReads.get() >= 6 }
            assertEquals(10_000L, attemptVirtualTimes[2] - attemptVirtualTimes[1])

            // Advance by ONLY 5_000ms: if backoff reset worked, Attempt 4 fires right at +5_000ms (NOT 20_000ms)!
            advanceTimeBy(5_000L)
            awaitVirtualCondition { attemptVirtualTimes.size >= 4 }
            assertEquals(
                "Expected SSE retry backoff to reset to 5_000ms after >30s healthy connection",
                5_000L,
                attemptVirtualTimes[3] - attemptVirtualTimes[2],
            )
        } finally {
            observerJob?.cancel()
            controller.shutdownForModuleDisabled()
            closeDatabaseAfterVirtualWork(
                scope = parent,
                scheduler = testScheduler,
                db = db,
                onBeforeCancel = { okClient.shutdownForTest() },
            )
            dir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // P2-13: addSubtitle PUT failure aborts cleanly without polling/claim poisoning + outbox deviceName
    // -------------------------------------------------------------------------

    @Test
    fun p2_13_addSubtitlePutFailureAbortsWithoutPollingOrPoisoningClaimsAndOutboxUsesDeviceName(): Unit = runBlocking {
        val mainExec = Executors.newSingleThreadExecutor { r -> Thread(r, "remed-sub-main").apply { isDaemon = true } }
        val mainDisp = mainExec.asCoroutineDispatcher()
        Dispatchers.setMain(mainDisp)
        val (db, dir) = createTempDb("dialbird-p2-13-sub-")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)

        val failPut = AtomicBoolean(true)
        val putCalls = AtomicInteger(0)
        val metadataFetches = AtomicInteger(0)
        val subtitleAddedOnServer = AtomicBoolean(false)
        val timelineIdentityHeaders = CopyOnWriteArrayList<List<String>>()

        val secrets = InMemorySecretStore().apply {
            setPlexConfig(
                PlexConfig(
                    enabled = true,
                    accountToken = "acct-tok",
                    serverName = "HomePlex",
                    serverMachineId = "srv-1",
                    lanBaseUrls = listOf("http://192.168.0.50:32400"),
                    serverAccessToken = "srv-tok",
                    ownerUserUuid = "u-admin",
                    activeHomeUserUuid = "u-admin",
                    homeUserTokens = mapOf("u-admin" to "u-admin-tok"),
                    clientIdentifier = "cid-sub",
                ),
            )
        }
        val okClient = buildPlexOkClient { req ->
            val url = req.url.toString()
            when {
                "/identity" in url ->
                    jsonResponse(req, 200, """{"MediaContainer":{"machineIdentifier":"srv-1","version":"1.41.0"}}""")
                "/library/metadata/42/subtitles" in url && req.method == "GET" ->
                    jsonResponse(
                        req,
                        200,
                        """{"MediaContainer":{"Stream":[{"key":"/providers/subtitles/1","providerTitle":"OpenSubtitles","codec":"srt","languageCode":"eng","forced":false,"hearingImpaired":false,"title":"English"}]}}""",
                    )
                "/library/metadata/42/subtitles" in url && req.method == "PUT" -> {
                    putCalls.incrementAndGet()
                    if (failPut.get()) {
                        jsonResponse(req, 500, """{"error":"provider timeout"}""")
                    } else {
                        subtitleAddedOnServer.set(true)
                        jsonResponse(req, 200, """{"MediaContainer":{}}""")
                    }
                }
                "/library/metadata/42" in url -> {
                    metadataFetches.incrementAndGet()
                    val subStreamJson = if (subtitleAddedOnServer.get()) {
                        """,{"id":99,"streamType":3,"codec":"srt","languageCode":"eng","key":"/library/streams/99","forced":false,"hearingImpaired":false}"""
                    } else {
                        ""
                    }
                    jsonResponse(
                        req,
                        200,
                        """{"MediaContainer":{"Metadata":[{"ratingKey":"42","key":"/library/metadata/42","type":"movie","title":"SubMovie","librarySectionTitle":"Movies","Media":[{"id":1,"Part":[{"id":101,"key":"/library/parts/101/file.mkv","Stream":[{"id":11,"streamType":2,"codec":"aac"}$subStreamJson]}]}]}]}}""",
                    )
                }
                "/:/timeline" in url -> {
                    timelineIdentityHeaders.add(
                        listOfNotNull(
                            req.header("X-Plex-Device-Name"),
                            req.header("X-Plex-Platform"),
                        ),
                    )
                    jsonResponse(req, 200, """{"MediaContainer":{}}""")
                }
                else -> jsonResponse(req, 200, """{"MediaContainer":{"size":0}}""")
            }
        }

        val initialCfg = secrets.getPlexConfig()
        val ui = FakeUi(
            MainUiState(
                enabledModules = EnabledAppModules(iptvLive = false, plex = true),
                modulesConfigured = true,
                activeProfile = UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Default", plexHomeUserUuid = "u-admin"),
                plex = PlexUiState(
                    accountScope = com.dialbird.app.PlexOwnership.account(initialCfg),
                    isConfigured = true,
                    serverMachineId = "srv-1",
                    activeHomeUserUuid = "u-admin",
                    activeBaseUrl = "http://192.168.0.50:32400",
                    homeUsersHydrated = true,
                    homeUsers = listOf(PlexHomeUser(uuid = "u-admin", title = "Admin", admin = true, restricted = false)),
                ),
            ),
        )
        val controller = PlexController(
            parent = scope,
            ui = ui,
            host = NoOpPlexHost(),
            playback = NoOpPlaybackHost(),
            platform = object : PlexPlatform {
                override fun deviceModel(): String? = "TestModel"
                override fun platformName(): String = "Linux"
            },
            secretStore = secrets,
            dbProvider = { db },
            configMutex = Mutex(),
            toasts = ToastController(scope, mainImmediate = mainDisp),
            strings = KeyTokenStrings,
            clientFactory = { PlexClient(IptvHttpClient(okClient)) },
            ioDispatcher = Dispatchers.IO,
            mainImmediate = mainDisp,
            clock = { 10_000_000L },
        )

        try {
            assertNotNull(controller.raceEndpoints(forceRefresh = true))
            val movie = PlexMediaItem(
                ratingKey = "42",
                key = "/library/metadata/42",
                type = "movie",
                title = "SubMovie",
                librarySectionTitle = "Movies",
                media = listOf(PlexMediaVersion(id = 1L, parts = listOf(PlexMediaPart(id = 101L, key = "/library/parts/101/file.mkv")))),
            )
            val offers = controller.findSubtitles(movie, language = "eng", forced = false, sdh = false)
            assertEquals(1, offers.size)

            // 1. Failing PUT must throw immediately without polling 12x or poisoning subtitleClaims!
            metadataFetches.set(0)
            var threwOnPutFailure = false
            try {
                controller.addSubtitle(movie, partId = 101L, offer = offers.single())
            } catch (_: Exception) {
                threwOnPutFailure = true
            }
            assertTrue("Expected addSubtitle to throw when PUT fails", threwOnPutFailure)
            assertEquals(1, putCalls.get())
            assertEquals("Failed PUT must NOT poll metadata 12 times", 1, metadataFetches.get())

            // 2. Immediate retry with the SAME offer must succeed (proving subtitleClaims was NOT poisoned)
            failPut.set(false)
            val (updatedItem, addedStreamId) = controller.addSubtitle(movie, partId = 101L, offer = offers.single())
            assertEquals(99L, addedStreamId)
            assertEquals("42", updatedItem.ratingKey)
            assertEquals(2, putCalls.get())

            // 3. Outbox flush passes plexDeviceName() ("Dialbird (TestModel)"), NOT plexPlatformName() ("Linux")
            controller.queueOfflineProgress("42", positionMs = 90_000L, durationMs = 600_000L, markedWatched = false)
            assertEquals(1, controller.flushOfflineProgressOutbox())
            assertEquals(1, timelineIdentityHeaders.size)
            assertTrue(
                "Expected outbox flush to send plexDeviceName() 'Dialbird (TestModel)', got headers: ${timelineIdentityHeaders.single()}",
                "Dialbird (TestModel)" in timelineIdentityHeaders.single(),
            )
            assertFalse(
                "Outbox flush must NOT send plexPlatformName() 'Linux' as deviceName",
                "Linux" in timelineIdentityHeaders.single(),
            )
        } finally {
            withContext(NonCancellable) {
                controller.shutdownForModuleDisabled()
                scope.coroutineContext[Job]?.cancelAndJoin()
            }
            okClient.shutdownForTest()
            db.close()
            dir.deleteRecursively()
            mainExec.shutdownNow()
        }
    }

    // -------------------------------------------------------------------------
    // P1-30: Jellyfin upfront mutation guards, stale attemptGen suppression & progress error safety
    // -------------------------------------------------------------------------

    @Test
    fun p1_30_jellyfinUpfrontMutationGuardBlocksQuickConnectPasswordAndSkipSegmentMode() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val parent = CoroutineScope(SupervisorJob(backgroundScope.coroutineContext[Job]) + dispatcher)
        val prefs = InMemoryPreferencesStore()
        var clientsCreated = 0

        val ui = FakeUi(
            MainUiState(
                parent = ParentRules(enabled = true, unlocked = false),
                jellyfinSkipMode = JellyfinSkipSegmentMode.PROMPT,
            ),
        )
        val jf = JellyfinController(
            parent = parent,
            ui = ui,
            host = NoOpJellyfinHost(),
            playback = NoOpPlaybackHost(),
            platform = CountingJellyfinPlatform(),
            secretStore = InMemorySecretStore(),
            configMutex = Mutex(),
            toasts = ToastController(parent, mainImmediate = dispatcher),
            strings = KeyTokenStrings,
            clientFactory = { clientsCreated++; JellyfinClient(OkHttpClient()) },
            ioDispatcher = dispatcher,
            mainImmediate = dispatcher,
            prefs = prefs,
        )

        jf.startJellyfinQuickConnect("http://192.168.1.20:8096")
        jf.signInJellyfinWithPassword("http://192.168.1.20:8096", "alice", "secret")
        jf.setSkipSegmentMode(JellyfinSkipSegmentMode.AUTO_SKIP)
        advanceUntilIdle()

        assertFalse(ui.value.jellyfin.authBusy)
        assertNull(ui.value.jellyfin.authError)
        assertEquals(0L, jf.jellyfinAuthAttemptGen.get())
        assertEquals(0, clientsCreated)
        assertEquals(JellyfinSkipSegmentMode.PROMPT, ui.value.jellyfinSkipMode)
        assertNull(prefs.getString("jellyfin_skip_mode", null))

        // Also verify locked cold-start profile placeholder (isProfileSelectionRequired = true)
        ui.update { it.copy(parent = ParentRules(), activeProfile = ProfileController.lockedPlaceholderProfile()) }
        jf.startJellyfinQuickConnect("http://192.168.1.20:8096")
        jf.signInJellyfinWithPassword("http://192.168.1.20:8096", "alice", "secret")
        jf.setSkipSegmentMode(JellyfinSkipSegmentMode.OFF)
        advanceUntilIdle()
        assertEquals(0L, jf.jellyfinAuthAttemptGen.get())
        assertEquals(0, clientsCreated)
        assertEquals(JellyfinSkipSegmentMode.PROMPT, ui.value.jellyfinSkipMode)
        parent.cancel()
    }

    @Test
    fun p1_30_jellyfinStaleAttemptGenSuppressesErrorOverwriteAndProgressReportingSwallowsErrors(): Unit = runBlocking {
        val mainExec = Executors.newSingleThreadExecutor { r -> Thread(r, "remed-jf-auth-main").apply { isDaemon = true } }
        val mainDisp = mainExec.asCoroutineDispatcher()
        Dispatchers.setMain(mainDisp)
        val uncaughtErrors = CopyOnWriteArrayList<Throwable>()
        val handler = CoroutineExceptionHandler { _, t -> uncaughtErrors.add(t) }
        val scope = CoroutineScope(SupervisorJob() + mainDisp + handler)

        val qcProbeStarted = CountDownLatch(1)
        val releaseQcProbe = CountDownLatch(1)
        val pwProbeStarted = CountDownLatch(1)
        val releasePwProbe = CountDownLatch(1)
        val probeCount = AtomicInteger(0)

        val okClient = IptvHttpClient.createGuardedClient(defaultAllowPrivateLan = true)
            .newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                if (path.endsWith("/System/Info/Public")) {
                    when (probeCount.incrementAndGet()) {
                        1 -> {
                            qcProbeStarted.countDown()
                            releaseQcProbe.await(5, TimeUnit.SECONDS)
                        }
                        2 -> {
                            pwProbeStarted.countDown()
                            releasePwProbe.await(5, TimeUnit.SECONDS)
                        }
                    }
                    jsonResponse(req, 500, """{"error":"server exploded"}""")
                } else {
                    jsonResponse(req, 500, """{"error":"progress fail"}""")
                }
            }
            .build()

        val throwOnReadSecrets = AtomicBoolean(false)
        val secretStore = object : JellyfinSecretStore {
            var cfg = JellyfinConfig(
                enabled = true,
                serverUrl = "http://192.168.1.20:8096",
                serverName = "Den",
                userId = "u1",
                username = "noah",
                accessToken = "tok",
                deviceId = "dev-1",
            )
            override fun getJellyfinConfig(): JellyfinConfig {
                if (throwOnReadSecrets.get()) throw IllegalStateException("Keystore locked")
                return cfg
            }
            override fun setJellyfinConfig(config: JellyfinConfig) { cfg = config }
            override fun clearJellyfinConfig() { cfg = JellyfinConfig() }
        }
        val ui = FakeUi(
            MainUiState(
                jellyfin = JellyfinUiState(enabled = true, isConfigured = true, serverUrl = "http://192.168.1.20:8096"),
            ),
        )
        val jf = JellyfinController(
            parent = scope,
            ui = ui,
            host = NoOpJellyfinHost(),
            playback = NoOpPlaybackHost(),
            platform = CountingJellyfinPlatform(),
            secretStore = secretStore,
            configMutex = Mutex(),
            toasts = ToastController(scope, mainImmediate = mainDisp),
            strings = KeyTokenStrings,
            clientFactory = { JellyfinClient(IptvHttpClient(okClient)) },
            ioDispatcher = Dispatchers.IO,
            mainImmediate = mainDisp,
        )

        try {
            // 1. Stale QuickConnect error must NOT clobber UI after attemptGen bumped by cancel
            jf.startJellyfinQuickConnect("http://192.168.1.20:8096")
            assertTrue(qcProbeStarted.await(5, TimeUnit.SECONDS))
            // Bump attemptGen without cancelling HTTP thread first so error path executes with stale attemptGen
            jf.jellyfinAuthAttemptGen.incrementAndGet()
            ui.update { it.copy(jellyfin = it.jellyfin.copy(authBusy = false, authError = null)) }
            releaseQcProbe.countDown()
            delay(80L)
            assertNull("Stale QuickConnect error must not overwrite UI authError", ui.value.jellyfin.authError)

            // 2. Stale password sign-in error must NOT clobber UI after attemptGen bumped
            jf.signInJellyfinWithPassword("http://192.168.1.20:8096", "noah", "wrong")
            assertTrue(pwProbeStarted.await(5, TimeUnit.SECONDS))
            jf.jellyfinAuthAttemptGen.incrementAndGet()
            ui.update { it.copy(jellyfin = it.jellyfin.copy(authBusy = false, authError = null)) }
            releasePwProbe.countDown()
            delay(80L)
            assertNull("Stale password sign-in error must not overwrite UI authError", ui.value.jellyfin.authError)

            // 3. reportJellyfinProgressAsync swallows both Keystore and HTTP exceptions safely
            jf.getOrCreateJellyfinClient()
            val plan = JellyfinPlaybackPlan(
                itemId = "m1",
                mediaSourceId = "ms1",
                playSessionId = "ps-err-1",
                directPlayUrl = "http://192.168.1.20:8096/v",
            )
            throwOnReadSecrets.set(true)
            jf.reportJellyfinProgressAsync(plan, positionMs = 10_000L, isPaused = false, isTranscoding = false, stopped = false)
            delay(80L)

            throwOnReadSecrets.set(false)
            jf.reportJellyfinProgressAsync(plan, positionMs = 20_000L, isPaused = false, isTranscoding = false, stopped = true)
            awaitRealCondition { jf.jellyfinHomeStale }

            assertTrue("Expected zero uncaught exceptions in reportJellyfinProgressAsync, got: $uncaughtErrors", uncaughtErrors.isEmpty())
        } finally {
            releaseQcProbe.countDown()
            releasePwProbe.countDown()
            jf.shutdownForModuleDisabled()
            scope.coroutineContext[Job]?.cancelAndJoin()
            okClient.shutdownForTest()
            mainExec.shutdownNow()
        }
    }

    // -------------------------------------------------------------------------
    // P2-17: Duplicate clearJellyfinArtworkAuth removed & blank libraryViewName fails closed when restricted
    // -------------------------------------------------------------------------

    @Test
    fun p2_17_jellyfinShutdownClearsArtworkOnceAndOpenDetailFailsClosedOnBlankViewWhenRestricted() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val parent = CoroutineScope(SupervisorJob(backgroundScope.coroutineContext[Job]) + dispatcher)
        val platform = CountingJellyfinPlatform()
        var clientsCreated = 0

        val views = listOf(
            JellyfinLibraryView(id = "v1", name = "Kids"),
            JellyfinLibraryView(id = "v2", name = "Movies"),
        )
        // Restricted parental rules with empty blocked groups & null maxRating, multi-view server
        val ui = FakeUi(
            MainUiState(
                parent = ParentRules(enabled = true, unlocked = false, groups = emptySet(), maxRating = null, lockReplays = false),
                jellyfin = JellyfinUiState(
                    enabled = true,
                    isConfigured = true,
                    serverUrl = "http://192.168.1.20:8096",
                    views = views,
                ),
            ),
        )
        val createdClients = CopyOnWriteArrayList<OkHttpClient>()
        val jf = JellyfinController(
            parent = parent,
            ui = ui,
            host = NoOpJellyfinHost(),
            playback = NoOpPlaybackHost(),
            platform = platform,
            secretStore = InMemorySecretStore(),
            configMutex = Mutex(),
            toasts = ToastController(parent, mainImmediate = dispatcher),
            strings = KeyTokenStrings,
            clientFactory = {
                clientsCreated++
                JellyfinClient(OkHttpClient().also { createdClients.add(it) })
            },
            ioDispatcher = dispatcher,
            mainImmediate = dispatcher,
        )

        try {
            // 1. Blank libraryViewName on multi-view server under restricted session MUST fail closed BEFORE isLoadingDetail = true
            val unknownViewItem = JellyfinItem(id = "unk-1", name = "Mystery Film", type = "Movie", libraryViewName = "")
            jf.openJellyfinDetail(unknownViewItem)
            assertNull(ui.value.jellyfin.selectedDetailItem)
            assertFalse(ui.value.jellyfin.isLoadingDetail)
            assertEquals(0, clientsCreated)

            // 2. Unrestricted session allows opening an item with blank libraryViewName
            ui.update { it.copy(parent = ParentRules(enabled = false)) }
            jf.openJellyfinDetail(unknownViewItem)
            assertEquals("unk-1", ui.value.jellyfin.selectedDetailItem?.id)
            assertTrue(ui.value.jellyfin.isLoadingDetail)
            jf.dismissJellyfinDetail()

            // 3. shutdownForModuleDisabled calls clearJellyfinArtworkAuth exactly ONCE (not twice!)
            platform.clearArtworkCalls = 0
            jf.shutdownForModuleDisabled()
            assertEquals(1, platform.clearArtworkCalls)
            assertEquals(1, platform.shutdownLoaderCalls)
        } finally {
            createdClients.forEach { it.shutdownForTest() }
            parent.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // P2-08: 250ms search debounce across IptvVodController, JellyfinController, and PlexController
    // -------------------------------------------------------------------------

    @Test
    fun p2_08_iptvVodSearchDebouncesRapidKeystrokesAndSetsLoadingItems() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val parent = CoroutineScope(SupervisorJob(backgroundScope.coroutineContext[Job]) + dispatcher)
        val searchQueriesSent = CopyOnWriteArrayList<String>()

        val mockOkHttp = IptvHttpClient.createGuardedClient(
            upstreamDns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("203.0.113.40"))
            },
        ).newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val action = req.url.queryParameter("action").orEmpty()
                val body = when (action) {
                    "handshake" -> """{"js":{"token":"tok-1"}}"""
                    "get_profile" -> """{"js":{"id":"1","blocked":"0"}}"""
                    "get_categories" -> """{"js":[{"id":"c1","title":"Movies","censored":"0"}]}"""
                    "get_ordered_list" -> {
                        searchQueriesSent.add(req.url.queryParameter("search").orEmpty())
                        """{"js":{"data":[{"id":"m1","category_id":"c1","name":"Matrix","cmd":"ffmpeg https://vod.example.invalid/m1.mp4"}],"total_items":"1","max_page_items":"10"}}"""
                    }
                    else -> """{"js":{}}"""
                }
                jsonResponse(req, 200, body)
            }
            .build()

        val stalkerSrc = PlaylistSourceEntity(
            id = "s1",
            name = "Stalker",
            sourceType = SourceType.STALKER.name,
            classificationMode = "RAW_PROVIDER_SMART_FILTER",
        )
        val secrets = InMemorySecretStore().apply {
            setSecrets("s1", SourceSecrets(portalUrl = "https://vod.example.invalid/portal.php", portalMac = "00:1A:79:12:34:56"))
        }
        val ui = FakeUi(
            MainUiState(
                iptvVodEnabled = true,
                sources = listOf(stalkerSrc),
                iptvVod = IptvVodUiState(
                    selectedSourceId = "s1",
                    categories = listOf(VodCategory("c1", "Movies", VodKind.MOVIE)),
                    selectedCategoryId = "c1",
                ),
            ),
        )
        val vod = IptvVodController(
            parent = parent,
            ui = ui,
            playback = NoOpPlaybackHost(),
            secretStore = secrets,
            strings = KeyTokenStrings,
            repoFactory = { IptvVodRepository(IptvHttpClient(mockOkHttp)) },
            ioDispatcher = dispatcher,
        )

        try {
            vod.updateIptvVodSearchQuery("m")
            assertTrue("isLoadingItems must be set true on non-blank search", ui.value.iptvVod.isLoadingItems)
            advanceTimeBy(100L)
            runCurrent()
            vod.updateIptvVodSearchQuery("ma")
            assertTrue(ui.value.iptvVod.isLoadingItems)
            advanceTimeBy(100L)
            runCurrent()
            vod.updateIptvVodSearchQuery("matrix")
            assertTrue(ui.value.iptvVod.isLoadingItems)

            // 200ms after last keystroke (< 250ms debounce): ZERO network calls fired
            advanceTimeBy(200L)
            runCurrent()
            assertTrue("Expected zero IPTV VOD searches before 250ms debounce, got: $searchQueriesSent", searchQueriesSent.isEmpty())

            // Advance remaining 50ms -> exactly ONE search fires with "matrix"
            advanceTimeBy(50L)
            awaitVirtualCondition { !ui.value.iptvVod.isLoadingItems }
            assertEquals(listOf("matrix"), searchQueriesSent.toList())
            assertEquals(1, ui.value.iptvVod.items.size)
        } finally {
            vod.onCleared()
            parent.cancel()
            mockOkHttp.shutdownForTest()
        }
    }

    @Test
    fun p2_08_jellyfinSearchDebouncesRapidKeystrokesAndClearsImmediatelyWhenBlank() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val parent = CoroutineScope(SupervisorJob(backgroundScope.coroutineContext[Job]) + dispatcher)
        val searchTermsSent = CopyOnWriteArrayList<String>()

        val okClient = IptvHttpClient.createGuardedClient(defaultAllowPrivateLan = true)
            .newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                if (req.url.encodedPath.endsWith("/Items")) {
                    searchTermsSent.add(req.url.queryParameter("SearchTerm").orEmpty())
                    jsonResponse(
                        req,
                        200,
                        """{"Items":[{"Id":"jf-1","Name":"Matrix","Type":"Movie"}],"TotalRecordCount":1}""",
                    )
                } else {
                    jsonResponse(req, 200, """{}""")
                }
            }
            .build()

        val secrets = InMemorySecretStore().apply {
            setJellyfinConfig(
                JellyfinConfig(
                    enabled = true,
                    serverUrl = "http://192.168.1.20:8096",
                    serverName = "Den",
                    userId = "u1",
                    username = "noah",
                    accessToken = "tok",
                    deviceId = "dev-1",
                ),
            )
        }
        val ui = FakeUi(
            MainUiState(
                jellyfin = JellyfinUiState(
                    enabled = true,
                    isConfigured = true,
                    serverUrl = "http://192.168.1.20:8096",
                    views = listOf(JellyfinLibraryView("v1", "Movies")),
                ),
            ),
        )
        val jf = JellyfinController(
            parent = parent,
            ui = ui,
            host = NoOpJellyfinHost(),
            playback = NoOpPlaybackHost(),
            platform = CountingJellyfinPlatform(),
            secretStore = secrets,
            configMutex = Mutex(),
            toasts = ToastController(parent, mainImmediate = dispatcher),
            strings = KeyTokenStrings,
            clientFactory = { JellyfinClient(IptvHttpClient(okClient)) },
            ioDispatcher = dispatcher,
            mainImmediate = dispatcher,
        )

        try {
            jf.updateJellyfinSearchQuery("m")
            advanceTimeBy(100L)
            runCurrent()
            jf.updateJellyfinSearchQuery("ma")
            advanceTimeBy(100L)
            runCurrent()
            jf.updateJellyfinSearchQuery("matrix")
            assertTrue(ui.value.jellyfin.isLoadingItems)

            advanceTimeBy(200L)
            runCurrent()
            assertTrue("Expected zero Jellyfin searches before 250ms debounce, got: $searchTermsSent", searchTermsSent.isEmpty())

            advanceTimeBy(50L)
            awaitVirtualCondition { !ui.value.jellyfin.isLoadingItems }
            assertEquals(listOf("matrix"), searchTermsSent.toList())
            assertEquals(1, ui.value.jellyfin.browseItems.size)

            // Blank query on Home clears immediately without debounce or network request
            jf.updateJellyfinSearchQuery("")
            assertTrue(ui.value.jellyfin.browseItems.isEmpty())
            assertFalse(ui.value.jellyfin.isLoadingItems)
            assertEquals(1, searchTermsSent.size)
        } finally {
            jf.shutdownForModuleDisabled()
            parent.cancel()
            okClient.shutdownForTest()
        }
    }

    @Test
    fun p2_08_plexSearchDebouncesRapidKeystrokesAndClearsImmediatelyWhenBlank() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val (db, dir) = createTempDb("dialbird-p2-08-plex-")
        val parent = CoroutineScope(SupervisorJob(backgroundScope.coroutineContext[Job]) + dispatcher)
        val searchQueriesSent = CopyOnWriteArrayList<String>()

        val okClient = buildPlexOkClient { req ->
            val url = req.url.toString()
            when {
                "/identity" in url ->
                    jsonResponse(req, 200, """{"MediaContainer":{"machineIdentifier":"srv-1","version":"1.41.0"}}""")
                "/hubs/search" in url -> {
                    searchQueriesSent.add(req.url.queryParameter("query").orEmpty())
                    jsonResponse(
                        req,
                        200,
                        """{"MediaContainer":{"Hub":[{"hubIdentifier":"movie","title":"Movies","Metadata":[{"ratingKey":"701","key":"/library/metadata/701","type":"movie","title":"Inception","librarySectionTitle":"Movies"}]}]}}""",
                    )
                }
                else -> jsonResponse(req, 200, """{"MediaContainer":{"size":0}}""")
            }
        }
        val secrets = InMemorySecretStore().apply {
            setPlexConfig(
                PlexConfig(
                    enabled = true,
                    accountToken = "acct-tok",
                    serverName = "HomePlex",
                    serverMachineId = "srv-1",
                    lanBaseUrls = listOf("http://192.168.0.50:32400"),
                    serverAccessToken = "srv-tok",
                    ownerUserUuid = "u-admin",
                    activeHomeUserUuid = "u-admin",
                    homeUserTokens = mapOf("u-admin" to "u-admin-tok"),
                    clientIdentifier = "cid-search",
                ),
            )
        }
        val ui = FakeUi(
            MainUiState(
                enabledModules = EnabledAppModules(iptvLive = false, plex = true),
                modulesConfigured = true,
                activeProfile = UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Default", plexHomeUserUuid = "u-admin"),
                plex = PlexUiState(
                    isConfigured = true,
                    serverMachineId = "srv-1",
                    activeHomeUserUuid = "u-admin",
                ),
            ),
        )
        val controller = PlexController(
            parent = parent,
            ui = ui,
            host = NoOpPlexHost(),
            playback = NoOpPlaybackHost(),
            platform = PlexPlatform.NoOp,
            secretStore = secrets,
            dbProvider = { db },
            configMutex = Mutex(),
            toasts = ToastController(parent, mainImmediate = dispatcher),
            strings = KeyTokenStrings,
            clientFactory = { PlexClient(IptvHttpClient(okClient)) },
            ioDispatcher = dispatcher,
            mainImmediate = dispatcher,
        )

        try {
            val raceJob = launch { controller.raceEndpoints(forceRefresh = true) }
            awaitVirtualCondition { raceJob.isCompleted }
            assertNotNull(controller.currentEndpoint)

            controller.search("i")
            advanceTimeBy(100L)
            runCurrent()
            controller.search("in")
            advanceTimeBy(100L)
            runCurrent()
            controller.search("inception")
            assertTrue(ui.value.plex.isLoadingItems)

            advanceTimeBy(200L)
            runCurrent()
            assertTrue("Expected zero Plex searches before 250ms debounce, got: $searchQueriesSent", searchQueriesSent.isEmpty())

            advanceTimeBy(50L)
            awaitVirtualCondition { !ui.value.plex.isLoadingItems }
            assertEquals(listOf("inception"), searchQueriesSent.toList())
            assertEquals(listOf("701"), ui.value.plex.searchResults.map { it.ratingKey })

            // Blank query skips debounce and clears immediately
            controller.search("")
            assertTrue(ui.value.plex.searchResults.isEmpty())
            assertFalse(ui.value.plex.isLoadingItems)
            assertEquals(1, searchQueriesSent.size)
        } finally {
            controller.shutdownForModuleDisabled()
            closeDatabaseAfterVirtualWork(
                scope = parent,
                scheduler = testScheduler,
                db = db,
                onBeforeCancel = { okClient.shutdownForTest() },
            )
            dir.deleteRecursively()
        }
    }
}
