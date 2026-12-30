package com.dialbird.app.vm

import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.MainUiState
import com.dialbird.app.PlexUiState
import com.dialbird.app.closeDatabaseAfterWork
import com.dialbird.app.newDaemonSingleThreadDispatcher
import com.dialbird.app.shutdownForTest
import com.dialbird.app.data.config.BackupPlaybackSettings
import com.dialbird.app.data.config.DialbirdBackupPayload
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ModulePreferenceKeys
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.plex.PLEX_CONTINUE_WATCHING_HUB_ID
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexHomeUser
import com.dialbird.app.plex.PlexHub
import com.dialbird.app.plex.PlexLibrarySection
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexPlaybackPlan
import com.dialbird.app.plex.PlexSessionOwner
import com.dialbird.app.runIsolatedStoreTest
import com.dialbird.app.vm.core.KeyTokenStrings
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.PlexPlatform
import com.dialbird.app.vm.core.UiStateAccess
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Replacing the Plex account or the profile must not carry sessions, library rows or launcher cards across. */
@OptIn(ExperimentalCoroutinesApi::class)
class PlexAccountChangeTest {

    private class FakeUi(initial: MainUiState) : UiStateAccess {
        val flow = MutableStateFlow(initial)
        override val value: MainUiState get() = flow.value
        override fun update(transform: (MainUiState) -> MainUiState) = flow.update(transform)
    }

    private class FakePlayback : PlaybackHost {
        override var activeTarget: ActivePlaybackTarget? = null
        var position: Long? = null
        var closes = 0
        var onClose: () -> Unit = {}
        override fun isSinglePlayerOpen(): Boolean = activeTarget != null
        override fun closeSinglePlayer() {
            closes++
            onClose()
            activeTarget = null
        }
        override fun openChannelInSinglePlayer(channel: ChannelEntity, gameId: String?) = Unit
        override fun slot0PositionMs(): Long? = position
        override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) = Unit
    }

    private class FakeHost : PlexHost {
        override var activeCastTarget: ActivePlaybackTarget? = null
        override var pendingCastTarget: ActivePlaybackTarget? = null
        var castPosition = 0L
        var castDisconnects = 0
        var onDisconnect: () -> Unit = {}
        override fun isHostForeground(): Boolean = true
        override fun castPositionMs(): Long = castPosition
        override fun slot0Status(): SlotPlaybackStatus? = SlotPlaybackStatus.READY
        override fun refreshActiveConfiguredSecrets() = Unit
        override fun cancelCastCredentialWarning() {
            pendingCastTarget = null
        }
        override fun disconnectCast() {
            castDisconnects++
            onDisconnect()
            activeCastTarget = null
        }
        override fun openPlexPlayback(
            item: PlexMediaItem,
            nextEpisode: PlexMediaItem?,
            episodeQueue: List<PlexMediaItem>,
            startOver: Boolean,
            modeOverride: PlexPlaybackMode?,
            overrideStartPositionMs: Long,
        ) = Unit
    }

    private class RecordingPlatform : PlexPlatform {
        val watchNext = CopyOnWriteArrayList<List<String>>()
        override fun platformName(): String = "JVM"
        override fun clearPlexArtworkAuth() = Unit
        override fun setPlexArtworkAuth(origin: ParsedHttpUrl, token: String) = Unit
        override fun deviceModel(): String = "JVM"
        override fun elapsedRealtime(): Long = System.currentTimeMillis()
        override fun publishWatchNext(items: List<PlexMediaItem>, plexConfig: PlexConfig, activeBaseUrl: String) {
            watchNext += items.map { it.ratingKey }
        }
    }

    private class Timeline(val state: String?, val token: String?)

    private class Fixture(
        val controller: PlexController,
        val ui: FakeUi,
        val host: FakeHost,
        val playback: FakePlayback,
        val platform: RecordingPlatform,
        val secrets: InMemorySecretStore,
        val db: DialbirdDatabase,
        val timelines: List<Timeline>,
    )

    private val untracked = PlexConfig(
        enabled = true,
        accountToken = "token-first",
        serverAccessToken = "token-first",
        serverName = "Den",
        serverMachineId = "srv-1",
        lanBaseUrls = listOf(BASE_URL),
        clientIdentifier = "client-1",
    )

    private val tracked = untracked.copy(
        ownerUserUuid = "u-first",
        activeHomeUserUuid = "u-first",
        homeUserTokens = mapOf("u-first" to "token-first"),
        verifiedSingleUnprotectedOwnerUuid = "u-first",
    )

    private val movie = PlexMediaItem(
        ratingKey = "m1",
        key = "/library/metadata/m1",
        type = "movie",
        title = "Film",
        durationMs = 600_000L,
        librarySectionTitle = "Movies",
    )

    private fun target(homeUser: String, token: String = "token-first", base: String = BASE_URL) =
        ActivePlaybackTarget.PlexItemTarget(
            item = movie,
            plan = PlexPlaybackPlan(
                ratingKey = "m1",
                sessionIdentifier = "session-first",
                playbackMode = PlexPlaybackMode.entries.first(),
                routeTier = PlexRouteTier.LAN_HTTP,
                primaryUrl = "$BASE_URL/file.mkv",
                apiBaseUrl = base,
                token = token,
                isDirectPlay = true,
                owner = PlexSessionOwner(UserProfileEntity.DEFAULT_ID, homeUser, "srv-1"),
            ),
        )

    private fun response(req: Request, body: String, code: Int = 200): Response =
        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code).message("fixture")
            .body(body.toResponseBody("application/json".toMediaType())).build()

    private fun plexReply(req: Request, accountUser: String): String {
        val url = req.url.toString()
        return when {
            "/api/v2/pins?" in url -> """{"id":7,"code":"ABCD","authToken":null,"expiresAt":"2036-12-05T00:00:00Z"}"""
            "/api/v2/pins/7" in url -> """{"id":7,"code":"ABCD","authToken":"token-next","expiresAt":"2036-12-05T00:00:00Z"}"""
            "/api/v2/user" in url -> """{"id":1,"uuid":"$accountUser","username":"next","title":"next"}"""
            "/api/v2/resources" in url ->
                """[{"name":"Den","clientIdentifier":"srv-1","provides":"server","accessToken":"token-next","owned":true,
                    "connections":[{"uri":"https://192-168-0-50.abc.plex.direct:32400","local":true,"relay":false}]}]"""
            "/home/users" in url ->
                """{"users":[{"id":1,"uuid":"$accountUser","title":"next","username":"next","admin":true,"protected":false,"thumb":""}]}"""
            "/identity" in url -> """{"MediaContainer":{"machineIdentifier":"srv-1","version":"1.41.0"}}"""
            "/library/sections" in url && "/all" !in url ->
                """{"MediaContainer":{"Directory":[{"key":"1","title":"Movies","type":"movie"}]}}"""
            else -> """{"MediaContainer":{"size":0}}"""
        }
    }

    private fun httpClient(
        timelines: CopyOnWriteArrayList<Timeline>,
        accountUser: String = "u-next",
        timelineCode: Int = 200,
        delayTimeline: Boolean = false,
        reply: (Request) -> String = { plexReply(it, accountUser) },
    ): OkHttpClient {
        val dns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = listOf(
                InetAddress.getByName(if (hostname == "plex.tv") "203.0.113.10" else "192.168.0.50"),
            )
        }
        return IptvHttpClient.createGuardedClient(upstreamDns = dns, defaultAllowPrivateLan = true)
            .newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                if ("/:/timeline" in req.url.toString()) {
                    timelines += Timeline(req.url.queryParameter("state"), req.header("X-Plex-Token"))
                    if (delayTimeline) {
                        // Wait for the real shutdown deadline to cancel the HTTP request.
                        val latest = System.nanoTime() + 5_000_000_000L
                        while (!chain.call().isCanceled() && System.nanoTime() < latest) Thread.sleep(10L)
                    }
                    response(req, "{}", timelineCode)
                } else {
                    response(req, reply(req))
                }
            }
            .build()
    }

    private suspend fun awaitUntil(what: String, predicate: suspend () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!predicate()) {
            if (System.nanoTime() >= deadline) fail("Timed out waiting for $what")
            delay(10L)
        }
    }

    private fun withPlex(
        config: PlexConfig,
        plexUi: PlexUiState = PlexUiState(),
        parent: ParentRules = ParentRules(),
        accountUser: String = "u-next",
        timelineCode: Int = 200,
        delayTimeline: Boolean = false,
        block: suspend Fixture.() -> Unit,
    ) = runBlocking {
        val (executor, main) = newDaemonSingleThreadDispatcher("plex-account-main")
        Dispatchers.setMain(main)
        val dir = Files.createTempDirectory("dialbird-plex-account-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(dir, "test.db"))
        val scope = CoroutineScope(SupervisorJob() + main)
        var okClient: OkHttpClient? = null
        var controller: PlexController? = null
        try {
            val timelines = CopyOnWriteArrayList<Timeline>()
            val client = httpClient(timelines, accountUser, timelineCode, delayTimeline).also { okClient = it }
            val secrets = InMemorySecretStore().apply { setPlexConfig(config) }
            val ui = FakeUi(
                MainUiState(
                    enabledModules = EnabledAppModules(iptvLive = false, plex = true),
                    modulesConfigured = true,
                    parent = parent,
                    activeProfile = UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Default"),
                    plex = plexUi.copy(
                        isConfigured = true,
                        serverMachineId = config.serverMachineId,
                        activeHomeUserUuid = config.activeHomeUserUuid,
                    ),
                ),
            )
            val host = FakeHost()
            val playback = FakePlayback()
            val platform = RecordingPlatform()
            val created = PlexController(
                parent = scope,
                ui = ui,
                host = host,
                playback = playback,
                platform = platform,
                secretStore = secrets,
                dbProvider = { db },
                configMutex = Mutex(),
                toasts = ToastController(scope, mainImmediate = main),
                strings = KeyTokenStrings,
                clientFactory = { PlexClient(IptvHttpClient(client)) },
                ioDispatcher = Dispatchers.IO,
                mainImmediate = main,
                pinPollIntervalMs = 10L,
            )
            controller = created
            withContext(main) {
                Fixture(created, ui, host, playback, platform, secrets, db, timelines).block()
            }
        } finally {
            try {
                closeDatabaseAfterWork(
                    scope = scope,
                    db = db,
                    onBeforeJoin = { withContext(main) { controller?.onCleared() } },
                )
            } finally {
                okClient?.shutdownForTest()
                dir.deleteRecursively()
                Dispatchers.resetMain()
                main.close()
                executor.shutdownNow()
            }
        }
    }

    @Test fun shutdownWhileWaitingForHeartbeatPersistsTheFinalPosition() = withPlex(tracked) {
        controller.getOrCreateClient()
        controller.plexReportMutex.lock()
        try {
            controller.flushActiveSessionStops(false, target("u-first"), 414_000L)
            assertTrue(timelines.isEmpty())
            val pending = db.plexOfflineProgressOutboxDao().getPending().single()
            assertEquals(414_000L, pending.positionMs)
            assertEquals("u-first", pending.plexUserUuid)
        } finally {
            controller.plexReportMutex.unlock()
        }
    }

    @Test fun shutdownTimeoutCannotPublishProgressToAReplacementAccount() = withPlex(untracked, delayTimeline = true) {
        controller.getOrCreateClient()
        coroutineScope {
            launch {
                awaitUntil("the stop report") { timelines.isNotEmpty() }
                secrets.setPlexConfig(untracked.copy(accountToken = "token-next", serverAccessToken = "token-next"))
            }
            controller.flushActiveSessionStops(false, target(""), 414_000L)
        }
        assertTrue(db.plexOfflineProgressOutboxDao().getPending().isEmpty())
    }

    @Test fun slowShutdownPreservesFinalPositionInOutbox() = withPlex(tracked, delayTimeline = true) {
        controller.getOrCreateClient()
        controller.flushActiveSessionStops(false, target("u-first"), 414_000L)
        assertEquals(listOf("stopped"), timelines.map { it.state })
        val final = db.plexOfflineProgressOutboxDao().getByKey(UserProfileEntity.DEFAULT_ID, "u-first", "srv-1", "m1")
        assertEquals(414_000L, final?.positionMs)
        assertEquals(600_000L, final?.durationMs)
    }

    /** What the store does when playback closes, and what a late callback can still do afterwards. */
    private fun Fixture.report(target: ActivePlaybackTarget.PlexItemTarget, state: String) =
        controller.reportTimelineTransition(
            item = target.item,
            sessionIdentifier = target.plan.sessionIdentifier,
            state = state,
            positionMs = 61_000L,
            durationMs = 600_000L,
            owner = target.plan.owner,
        )

    private suspend fun Fixture.assertStoppedOnlyAsFirstAccount(target: ActivePlaybackTarget.PlexItemTarget) {
        awaitUntil("the stop report") { timelines.any { it.state == "stopped" } }
        report(target, "paused")
        delay(300L)
        assertEquals(listOf("stopped"), timelines.map { it.state })
        assertEquals(listOf("token-first"), timelines.map { it.token })
        assertTrue(db.plexOfflineProgressOutboxDao().getPending().isEmpty())
    }

    @Test
    fun manualRelinkStopsTheOldSessionWithItsOwnToken() = withPlex(untracked) {
        val playing = target(homeUser = "")
        playback.activeTarget = playing
        playback.position = 60_000L
        playback.onClose = { report(playing, "stopped") }
        assertTrue(controller.configurePlexServerManually(BASE_URL, "token-next"))
        assertEquals("token-next", secrets.getPlexConfig().serverAccessToken)
        assertEquals(1, playback.closes)
        assertTrue("launcher cards of the old account must go", platform.watchNext.any { it.isEmpty() })
        assertStoppedOnlyAsFirstAccount(playing)
    }

    @Test
    fun failedStopOfAReplacedUntrackedAccountIsNotQueuedForTheNextOne() = withPlex(untracked, timelineCode = 500) {
        val playing = target(homeUser = "")
        playback.activeTarget = playing
        playback.position = 60_000L
        assertTrue(controller.configurePlexServerManually(BASE_URL, "token-next"))
        awaitUntil("the stop report") { timelines.isNotEmpty() }
        delay(300L)
        assertTrue(timelines.all { it.token == "token-first" })
        assertTrue(db.plexOfflineProgressOutboxDao().getPending().isEmpty())
    }

    @Test
    fun linkingAnotherAccountStopsTheCastSessionWithItsOwnToken() = withPlex(tracked) {
        val casting = target(homeUser = "u-first")
        host.activeCastTarget = casting
        host.castPosition = 60_000L
        host.onDisconnect = { report(casting, "stopped") }
        controller.startPinAuth()
        awaitUntil("the new account") { ui.value.plex.activeHomeUserUuid == "u-next" }
        assertEquals(1, host.castDisconnects)
        assertTrue(platform.watchNext.any { it.isEmpty() })
        assertStoppedOnlyAsFirstAccount(casting)
    }

    @Test
    fun linkingTheSameAccountAgainKeepsPlaying() = withPlex(tracked, accountUser = "u-first") {
        val playing = target(homeUser = "u-first")
        playback.activeTarget = playing
        playback.position = 60_000L
        controller.startPinAuth()
        awaitUntil("the renewed link") { secrets.getPlexConfig().accountToken == "token-next" && !ui.value.plex.isSigningIn }
        assertEquals(0, playback.closes)
        assertTrue(timelines.none { it.state == "stopped" })
    }

    private fun continueWatching(vararg items: PlexMediaItem) = PlexUiState(
        homeUsers = listOf(PlexHomeUser(uuid = "u-first", title = "Owner", admin = true)),
        homeUsersHydrated = true,
        sections = listOf(PlexLibrarySection(key = "1", title = "Movies", type = "movie")),
        hubs = listOf(PlexHub(hubIdentifier = PLEX_CONTINUE_WATCHING_HUB_ID, title = "Continue", items = items.toList())),
    )

    private val otherLibraryItem = movie.copy(ratingKey = "m2", title = "Other", librarySectionTitle = "Concerts")

    @Test
    fun ownerProfileSwitchRepublishesOnlyAllowedLauncherCards() =
        withPlex(tracked, continueWatching(movie, otherLibraryItem)) {
            controller.onAppProfileSwitched(
                UserProfileEntity(id = "second", name = "Second", allowedGroupsJson = "[\"Movies\"]"),
            )
            assertFalse(ui.value.plex.homeSessionLocked)
            assertEquals(listOf("m1"), platform.watchNext.firstOrNull())
        }

    @Test
    fun ownerProfileSwitchClearsLauncherCardsWhenVodIsLocked() =
        withPlex(tracked, continueWatching(movie), ParentRules(enabled = true, unlocked = false, lockReplays = true)) {
            controller.onAppProfileSwitched(UserProfileEntity(id = "second", name = "Second"))
            assertEquals(emptyList<String>(), platform.watchNext.firstOrNull())
        }

    @Test
    fun boundProfileSwitchClearsLauncherCardsBeforeAnyReload() =
        withPlex(tracked, continueWatching(otherLibraryItem)) {
            controller.onAppProfileSwitched(
                UserProfileEntity(
                    id = "second",
                    name = "Second",
                    plexHomeUserUuid = "u-first",
                    allowedGroupsJson = "[\"Movies\"]",
                ),
            )
            assertEquals(emptyList<String>(), platform.watchNext.firstOrNull())
        }

    @Test
    fun restoringAnotherAccountDropsTheOldLibraryAndStopsItsSession() {
        val timelines = CopyOnWriteArrayList<Timeline>()
        val okClient = httpClient(timelines) { """{"MediaContainer":{"size":0}}""" }
        runIsolatedStoreTest(
            prefs = InMemoryPreferencesStore().apply {
                edit(commit = true) {
                    putBoolean("onboarding_completed", true)
                    putBoolean(ModulePreferenceKeys.PREF_MODULE_PLEX, true)
                }
            },
            secrets = InMemorySecretStore().apply { setPlexConfig(untracked) },
            httpClient = IptvHttpClient(okClient),
        ) { store, db, engine, _, secrets, _ ->
            store.mutableUiState.update {
                it.copy(
                    enabledModules = EnabledAppModules(iptvLive = true, plex = true),
                    modulesConfigured = true,
                    plex = continueWatching(movie).copy(isConfigured = true, serverMachineId = "srv-1"),
                    singlePlayer = it.singlePlayer.copy(isSinglePlayerOpen = true),
                )
            }
            engine.seedSlotState(PlayerSlotState(slotId = 0, channelId = "plex-m1", status = SlotPlaybackStatus.READY))
            engine.slotPositions[0] = 60_000L
            store.activeTarget = target(homeUser = "")
            store.singlePlayback.activePlexSessionId = "session-first"
            val sessionGen = store.plexController.plexSessionGen.get()
            val credentialGen = store.plexController.plexCredentialGen.get()

            val payload = DialbirdBackupPayload(
                includesCredentials = true,
                settings = BackupPlaybackSettings(enabledModules = EnabledAppModules(iptvLive = true, plex = true)),
                plexConfig = untracked.copy(
                    accountToken = "token-next",
                    serverAccessToken = "token-next",
                    serverName = "Loft",
                    serverMachineId = "srv-2",
                    lanBaseUrls = listOf("http://192.168.0.60:32400"),
                ),
            )
            store.importBackupJson(
                Json.encodeToString(DialbirdBackupPayload.serializer(), payload),
                allowPlaintextCredentials = true,
            )

            assertEquals("srv-2", secrets.getPlexConfig().serverMachineId)
            assertTrue(store.plexController.plexSessionGen.get() > sessionGen)
            assertTrue(store.plexController.plexCredentialGen.get() > credentialGen)
            val plex = store.uiState.value.plex
            assertEquals("srv-2", plex.serverMachineId)
            assertTrue(plex.hubs.isEmpty())
            assertTrue(plex.sections.isEmpty())
            assertTrue(plex.homeUsers.isEmpty())
            awaitUntil("the stop report") { timelines.isNotEmpty() }
            delay(300L)
            assertEquals(listOf("stopped"), timelines.map { it.state })
            assertEquals(listOf("token-first"), timelines.map { it.token })
            assertTrue(db.plexOfflineProgressOutboxDao().getPending().isEmpty())
        }
    }

    private companion object {
        const val BASE_URL = "http://192.168.0.50:32400"
    }
}
