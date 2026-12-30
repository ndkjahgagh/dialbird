package com.dialbird.app.vm

import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.JellyfinSkipSegmentMode
import com.dialbird.app.JellyfinUiState
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.shutdownForTest
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.jellyfin.JellyfinDiscoveredServer
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinLibraryView
import com.dialbird.app.jellyfin.JellyfinMediaSegment
import com.dialbird.app.jellyfin.JellyfinPlayMethod
import com.dialbird.app.jellyfin.JellyfinPlaybackPlan
import com.dialbird.app.jellyfin.MediaSegmentType
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.plex.PlexOfflineOutboxSyncer
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.vm.core.JellyfinPlatform
import com.dialbird.app.vm.core.JellyfinSecretStore
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.VmPluralKey
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.core.UiStateAccess
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class JellyfinControllerTest {
    private val dispatcher = StandardTestDispatcher()
    private val trackedOkHttpClients = CopyOnWriteArrayList<OkHttpClient>()

    private fun trackOkClient(client: OkHttpClient): OkHttpClient = client.also { trackedOkHttpClients.add(it) }

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() {
        trackedOkHttpClients.forEach { it.shutdownForTest() }
        trackedOkHttpClients.clear()
        Dispatchers.resetMain()
    }

    private class FakeUi(initial: MainUiState = MainUiState()) : UiStateAccess {
        val flow = MutableStateFlow(initial)
        override val value: MainUiState get() = flow.value
        override fun update(transform: (MainUiState) -> MainUiState) = flow.update(transform)
    }

    private data class OpenCall(
        val item: JellyfinItem,
        val startOver: Boolean,
        val forceTranscode: Boolean,
        val overrideStartPositionMs: Long,
    )

    private class FakeHost : JellyfinHost {
        var foreground = true
        override var activeCastTarget: ActivePlaybackTarget? = null
        override var pendingCastTarget: ActivePlaybackTarget? = null
        var castPos = 0L
        var playbackStatus: SlotPlaybackStatus? = null
        var secretsRefreshed = 0
        var credentialWarningsCancelled = 0
        var castDisconnects = 0
        val opened = mutableListOf<OpenCall>()
        override fun isHostForeground() = foreground
        override fun castPositionMs() = castPos
        override fun slot0Status() = playbackStatus
        override fun refreshActiveConfiguredSecrets() { secretsRefreshed++ }
        override fun cancelCastCredentialWarning() { credentialWarningsCancelled++ }
        override fun disconnectCast() { castDisconnects++ }
        override fun openJellyfinPlayback(
            item: JellyfinItem,
            nextEpisode: JellyfinItem?,
            episodeQueue: List<JellyfinItem>,
            startOver: Boolean,
            forceTranscode: Boolean,
            overrideStartPositionMs: Long,
        ) { opened += OpenCall(item, startOver, forceTranscode, overrideStartPositionMs) }
    }

    private class FakePlayback : PlaybackHost {
        override var activeTarget: ActivePlaybackTarget? = null
        var singleOpen = false
        var closes = 0
        var position: Long? = null
        override fun isSinglePlayerOpen() = singleOpen
        override fun closeSinglePlayer() { closes++ }
        override fun openChannelInSinglePlayer(channel: ChannelEntity, gameId: String?) = fail("unexpected")
        override fun slot0PositionMs(): Long? = position
        override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) = fail("unexpected")
    }

    private class FakePlatform : JellyfinPlatform {
        var model: String? = "Shield"
        var loaderShutdowns = 0
        var artworkCleared = 0
        var artworkAuth: Pair<com.dialbird.app.data.net.ParsedHttpUrl, String>? = null
        var localLanNetwork: Boolean? = null
        override fun shutdownJellyfinImageLoader() { loaderShutdowns++ }
        override fun clearJellyfinArtworkAuth() { artworkCleared++; artworkAuth = null }
        override fun setJellyfinArtworkAuth(origin: com.dialbird.app.data.net.ParsedHttpUrl, authHeader: String) { artworkAuth = origin to authHeader }
        override fun deviceModel() = model
        override fun elapsedRealtime() = 0L
        override fun isOnLocalLanNetwork(): Boolean? = localLanNetwork
    }

    private class FakeSecrets(@Volatile var cfg: JellyfinConfig = JellyfinConfig()) : JellyfinSecretStore {
        var cleared = 0
        var writes = 0
        override fun getJellyfinConfig() = cfg
        override fun setJellyfinConfig(config: JellyfinConfig) { writes++; cfg = config }
        override fun clearJellyfinConfig() { cleared++; cfg = JellyfinConfig() }
    }

    private object FakeStrings : Strings {
        override fun str(key: VmStringKey, vararg args: Any) = if (args.isEmpty()) "${key.name}" else "${key.name}:${args.joinToString(",")}"
        override fun quantity(key: VmPluralKey, count: Int, vararg args: Any) = "${key.name}#$count"
    }

    private class Env(
        val c: JellyfinController,
        val ui: FakeUi,
        val host: FakeHost,
        val playback: FakePlayback,
        val platform: FakePlatform,
        val secrets: FakeSecrets,
        val toasts: ToastController,
        val clientsCreated: () -> Int,
    )

    private fun TestScope.env(
        initial: MainUiState = MainUiState(),
        secrets: FakeSecrets = FakeSecrets(),
        prefs: PreferencesStore? = null,
        serverDiscovery: suspend () -> List<JellyfinDiscoveredServer> = { emptyList() },
    ): Env {
        val parent = CoroutineScope(SupervisorJob(backgroundScope.coroutineContext[kotlinx.coroutines.Job]) + dispatcher)
        val ui = FakeUi(initial); val host = FakeHost(); val playback = FakePlayback(); val platform = FakePlatform()
        val toasts = ToastController(parent, mainImmediate = dispatcher)
        var created = 0
        val c = JellyfinController(
            parent = parent,
            ui = ui,
            host = host,
            playback = playback,
            platform = platform,
            secretStore = secrets,
            configMutex = Mutex(),
            toasts = toasts,
            strings = FakeStrings,
            // A client with a plain OkHttp base; none of these tests reach the network.
            clientFactory = { created++; JellyfinClient(trackOkClient(OkHttpClient())) },
            ioDispatcher = dispatcher,
            mainImmediate = dispatcher,
            prefs = prefs,
            serverDiscovery = serverDiscovery,
        )
        return Env(c, ui, host, playback, platform, secrets, toasts) { created }
    }

    private val configured = JellyfinConfig(
        enabled = true,
        serverUrl = "http://192.168.1.20:8096",
        serverName = "Den",
        userId = "u1",
        username = "noah",
        accessToken = "tok",
        deviceId = "dev-1",
        maxStreamingBitrateBps = 4_000_000,
    )

    private fun configuredUi(extra: (JellyfinUiState) -> JellyfinUiState = { it }) = MainUiState(
        jellyfin = extra(JellyfinUiState(enabled = true, isConfigured = true, serverUrl = configured.serverUrl, serverName = "Den")),
    )

    private fun item(id: String = "m1") = JellyfinItem(id = id, name = "Movie $id", type = "Movie")

    private fun target(sessionId: String = "ps-1") = ActivePlaybackTarget.JellyfinItemTarget(
        item = item(),
        plan = JellyfinPlaybackPlan(itemId = "m1", mediaSourceId = "ms", playSessionId = sessionId, directPlayUrl = "http://192.168.1.20:8096/v"),
    )

    private val lockedReplays = ParentRules(enabled = true, unlocked = false, lockReplays = true)

    @Test fun configToUiState_mapsConfigAndKeepsOtherFields() = runTest(dispatcher) {
        val e = env()
        val prev = JellyfinUiState(sessionRevision = 7, searchQuery = "abc")
        val s = e.c.jellyfinConfigToUiState(configured, prev)
        assertTrue(s.enabled); assertTrue(s.isConfigured)
        assertEquals(configured.serverUrl, s.serverUrl)
        assertEquals("Den", s.serverName)
        assertEquals("noah", s.username)
        assertEquals(4_000_000, s.maxStreamingBitrateBps)
        assertEquals(7, s.sessionRevision)
        assertEquals("abc", s.searchQuery)
    }

    @Test fun deviceName_usesModelOrFallback() = runTest(dispatcher) {
        val e = env()
        assertEquals("Dialbird (Shield)", e.c.jellyfinDeviceName())
        e.platform.model = "  "
        assertEquals("Dialbird Android", e.c.jellyfinDeviceName())
        e.platform.model = null
        assertEquals("Dialbird Android", e.c.jellyfinDeviceName())
    }

    @Test fun syncArtworkAuth_clearsWhenUnconfiguredOrInvalid_setsOriginAndHeaderOtherwise() = runTest(dispatcher) {
        val e = env()
        e.c.syncJellyfinArtworkAuth(JellyfinConfig())
        assertEquals(1, e.platform.artworkCleared)
        e.c.syncJellyfinArtworkAuth(configured.copy(serverUrl = "not a url"))
        assertEquals(2, e.platform.artworkCleared)
        e.c.syncJellyfinArtworkAuth(configured)
        val (origin, header) = e.platform.artworkAuth!!
        assertEquals("192.168.1.20", origin.host)
        assertEquals(8096, origin.port)
        assertTrue(header.contains("tok"))
        assertTrue(header.contains("dev-1"))
        assertTrue(header.contains("Dialbird (Shield)"))
    }

    @Test fun serverOrigin_nullUnlessConfiguredWithUrl() = runTest(dispatcher) {
        assertNull(env().c.jellyfinServerOrigin())
        assertNull(env(MainUiState(jellyfin = JellyfinUiState(isConfigured = true, serverUrl = "  "))).c.jellyfinServerOrigin())
        assertEquals("192.168.1.20", env(configuredUi()).c.jellyfinServerOrigin()?.host)
    }

    @Test fun getOrCreateClient_isCachedUntilDetached() = runTest(dispatcher) {
        val e = env()
        assertNull(e.c.client)
        val first = e.c.getOrCreateJellyfinClient()
        assertSame(first, e.c.getOrCreateJellyfinClient())
        assertSame(first, e.c.client)
        assertEquals(1, e.clientsCreated())
        assertSame(first, e.c.swapClientForRestore())
        assertNull(e.c.client)
        e.c.getOrCreateJellyfinClient()
        assertEquals(2, e.clientsCreated())
    }

    private val denServer = JellyfinDiscoveredServer("http://192.168.1.20:8096", "srv", "Den", "192.168.1.20")

    @Test fun discoverServers_listsEachAddressOnceWithoutContactingOrSavingAnything() = runTest(dispatcher) {
        val e = env(serverDiscovery = { listOf(denServer, denServer.copy(name = "Copycat")) })
        val before = e.ui.value
        assertEquals(listOf(denServer), e.c.discoverServers())
        assertEquals(0, e.clientsCreated())
        assertEquals(0, e.secrets.writes)
        assertSame(before, e.ui.value)
    }

    @Test fun discoverServers_failedScanFindsNothingButCancellationPropagates() = runTest(dispatcher) {
        assertTrue(env(serverDiscovery = { error("no network") }).c.discoverServers().isEmpty())
        val cancelled = env(serverDiscovery = { throw kotlinx.coroutines.CancellationException("closed") })
        try {
            cancelled.c.discoverServers()
            fail("expected cancellation")
        } catch (err: kotlinx.coroutines.CancellationException) {
            assertEquals("closed", err.message)
        }
    }

    @Test fun discoverServers_isRefusedWhileRestrictedAndWhenRestrictedMidScan() = runTest(dispatcher) {
        var scans = 0
        val locked = env(MainUiState(parent = lockedReplays), serverDiscovery = { scans++; listOf(denServer) })
        assertTrue(locked.c.discoverServers().isEmpty())
        assertEquals(0, scans)

        lateinit var relocked: Env
        relocked = env(serverDiscovery = {
            relocked.ui.update { it.copy(parent = lockedReplays) }
            listOf(denServer)
        })
        assertTrue(relocked.c.discoverServers().isEmpty())
    }

    @Test fun cancelQuickConnect_resetsStateAndBumpsAttemptGen() = runTest(dispatcher) {
        val e = env(configuredUi { it.copy(quickConnectCode = "123456", authBusy = true, authError = "x") })
        val before = e.c.jellyfinAuthAttemptGen.get()
        e.c.cancelJellyfinQuickConnect()
        val jf = e.ui.value.jellyfin
        assertEquals("", jf.quickConnectCode)
        assertFalse(jf.authBusy); assertNull(jf.authError)
        assertEquals(before + 1, e.c.jellyfinAuthAttemptGen.get())
    }

    @Test fun startQuickConnect_invalidUrl_setsBusyThenReportsError() = runTest(dispatcher) {
        val e = env()
        e.c.startJellyfinQuickConnect("   ")
        assertTrue(e.ui.value.jellyfin.authBusy)
        assertEquals(1L, e.c.jellyfinAuthAttemptGen.get())
        advanceUntilIdle()
        assertFalse(e.ui.value.jellyfin.authBusy)
        assertEquals("Enter a Jellyfin server URL", e.ui.value.jellyfin.authError)
        assertEquals(0, e.clientsCreated())
    }

    @Test fun signInWithPassword_blankUser_reportsUsernameRequired() = runTest(dispatcher) {
        val e = env()
        e.c.signInJellyfinWithPassword("http://192.168.1.20:8096", "  ", "pw")
        assertTrue(e.ui.value.jellyfin.authBusy)
        advanceUntilIdle()
        assertFalse(e.ui.value.jellyfin.authBusy)
        assertEquals("${VmStringKey.JELLYFIN_ERR_USERNAME_REQUIRED}", e.ui.value.jellyfin.authError)
        assertEquals(0, e.secrets.writes)
    }

    @Test fun configureFromLan_bumpsAttemptGenAndValidatesUsername() = runTest(dispatcher) {
        val e = env()
        try {
            e.c.configureJellyfinFromLan("http://192.168.1.20:8096", "", "pw")
            fail("expected IllegalArgumentException")
        } catch (err: IllegalArgumentException) {
            assertEquals("${VmStringKey.JELLYFIN_ERR_USERNAME_REQUIRED}", err.message)
        }
        assertEquals(1L, e.c.jellyfinAuthAttemptGen.get())
        assertEquals(0L, e.c.jellyfinCredentialGen.get())
    }

    @Test fun setMaxBitrate_persistsPresetAndRestartsActiveLocalPlayback() = runTest(dispatcher) {
        val e = env(configuredUi(), FakeSecrets(configured.copy(maxStreamingBitrateBps = 0)))
        val t = target()
        e.playback.activeTarget = t
        e.ui.update { it.copy(singlePlayer = it.singlePlayer.copy(isSinglePlayerOpen = true)) }
        e.playback.position = 42_000L
        e.host.playbackStatus = SlotPlaybackStatus.READY
        e.c.setJellyfinMaxBitrateBps(5_000_000) // -> HD_720P_4M
        advanceUntilIdle()
        assertEquals(4_000_000, e.secrets.cfg.maxStreamingBitrateBps)
        assertEquals(4_000_000, e.ui.value.jellyfin.maxStreamingBitrateBps)
        assertEquals(listOf(OpenCall(t.item, startOver = false, forceTranscode = false, overrideStartPositionMs = 42_000L)), e.host.opened)
    }

    @Test fun setMaxBitrate_readyAtZeroRestartsFromStart_autoDoesNotForceTranscode() = runTest(dispatcher) {
        val e = env(configuredUi(), FakeSecrets(configured))
        val t = target()
        e.playback.activeTarget = t
        e.ui.update { it.copy(singlePlayer = it.singlePlayer.copy(isSinglePlayerOpen = true)) }
        e.playback.position = 0L
        e.host.playbackStatus = SlotPlaybackStatus.READY
        e.c.setJellyfinMaxBitrateBps(0)
        advanceUntilIdle()
        assertEquals(listOf(OpenCall(t.item, startOver = true, forceTranscode = false, overrideStartPositionMs = PlaybackConstants.TIME_UNSET)), e.host.opened)
    }

    @Test fun setMaxBitrate_noRestartWhenPlayerClosed() = runTest(dispatcher) {
        val e = env(configuredUi(), FakeSecrets(configured))
        e.playback.activeTarget = target()
        e.c.setJellyfinMaxBitrateBps(10_000_000)
        advanceUntilIdle()
        assertEquals(10_000_000, e.secrets.cfg.maxStreamingBitrateBps)
        assertTrue(e.host.opened.isEmpty())
    }

    @Test fun disconnect_resetsStateGensAndClearsSecretOnDetachedScope() = runTest(dispatcher) {
        // An unconfigured stored config skips the network logout, so only the local teardown runs.
        val secrets = FakeSecrets(JellyfinConfig(serverUrl = "http://192.168.1.20:8096"))
        val e = env(
            configuredUi { it.copy(sessionRevision = 3) }.copy(activeSection = NavSection.VOD_LIBRARY, selectedOnDemandSourceKey = "jellyfin"),
            secrets,
        )
        e.c.getOrCreateJellyfinClient()
        e.c.jellyfinBackgroundResumePosMs = 5_000L
        e.c.disconnectJellyfin()
        runCurrent()
        assertEquals("${VmStringKey.JELLYFIN_DISCONNECTED_TOAST}", e.toasts.state.value?.message)
        advanceUntilIdle()
        assertNull(e.c.client)
        assertEquals(PlaybackConstants.TIME_UNSET, e.c.jellyfinBackgroundResumePosMs)
        assertEquals(1L, e.c.jellyfinCredentialGen.get())
        assertEquals(1L, e.c.jellyfinSessionGen.get())
        assertEquals(1L, e.c.jellyfinAuthAttemptGen.get())
        assertEquals(1L, e.c.jellyfinPlaybackPlanGen.get())
        assertEquals(1, e.platform.loaderShutdowns)
        assertEquals(JellyfinUiState(sessionRevision = 4), e.ui.value.jellyfin)
        assertEquals(NavSection.TV_GUIDE, e.ui.value.activeSection)
        assertEquals("", e.ui.value.selectedOnDemandSourceKey)
        assertEquals(0, e.playback.closes)
        assertEquals(0, e.host.castDisconnects)
        assertEquals(1, secrets.cleared)
        assertEquals(1, e.host.secretsRefreshed)
    }

    @Test fun disconnect_supersededByNewCredentialsKeepsSecret() = runTest(dispatcher) {
        val secrets = FakeSecrets(JellyfinConfig(serverUrl = "http://192.168.1.20:8096"))
        val e = env(configuredUi(), secrets)
        e.c.disconnectJellyfin()
        e.c.jellyfinCredentialGen.incrementAndGet() // a new sign-in committed before the IO work ran
        advanceUntilIdle()
        assertEquals(0, secrets.cleared)
        assertEquals(0, e.host.secretsRefreshed)
    }

    @Test fun disconnect_closesLocalPlayer_disconnectsCast_cancelsPendingCastWarning() = runTest(dispatcher) {
        val e = env(configuredUi())
        e.playback.activeTarget = target("local")
        e.host.activeCastTarget = target("cast")
        e.host.pendingCastTarget = target("pending")
        e.c.disconnectJellyfin()
        advanceUntilIdle()
        assertEquals(1, e.playback.closes)
        assertEquals(1, e.host.castDisconnects)
        assertEquals(1, e.host.credentialWarningsCancelled)
    }

    @Test fun browseEntryPoints_noOpWhenNotConfiguredOrReplaysLocked() = runTest(dispatcher) {
        val locked = env(configuredUi().copy(parent = lockedReplays))
        locked.c.loadJellyfinHome(forceRefresh = true)
        locked.c.selectJellyfinView("v1")
        locked.c.updateJellyfinSearchQuery("q")
        locked.c.openJellyfinDetail(item())
        locked.c.retryActiveJellyfinView()
        advanceUntilIdle()
        assertEquals(configuredUi().jellyfin, locked.ui.value.jellyfin)
        assertEquals(0, locked.clientsCreated())

        val unconfigured = env()
        unconfigured.c.loadJellyfinHome()
        unconfigured.c.loadMoreJellyfinBrowseItems()
        advanceUntilIdle()
        assertEquals(JellyfinUiState(), unconfigured.ui.value.jellyfin)
        assertEquals(0, unconfigured.clientsCreated())
    }

    @Test fun returnHomeDiscardsInFlightLibrarySuccessAndFailure() = runTest(dispatcher) {
        for (code in listOf(200, 500)) {
            val started = java.util.concurrent.CountDownLatch(1)
            val finish = java.util.concurrent.CountDownLatch(1)
            val done = java.util.concurrent.CountDownLatch(1)
            val e = mockEnv(
                initial = configuredUi { it.copy(views = listOf(JellyfinLibraryView("v1", "Movies"))) },
                ioDispatcher = Dispatchers.IO,
            ) { req, _ ->
                started.countDown()
                try {
                    finish.await(3, java.util.concurrent.TimeUnit.SECONDS)
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).message("fixture").code(code)
                        .body("""{"TotalRecordCount":1,"Items":[{"Id":"old","Name":"Old","Type":"Movie"}]}""".toResponseBody(null))
                        .build()
                } finally { done.countDown() }
            }
            try {
                e.c.selectJellyfinView("v1")
                awaitCondition { started.count == 0L }
                assertEquals(0L, started.count)
                e.c.selectJellyfinView(null)
            } finally { finish.countDown() }
            awaitCondition { done.count == 0L }
            assertEquals(0L, done.count)
            runCurrent()
            val jf = e.ui.value.jellyfin
            assertNull(jf.homeError)
            assertNull(jf.selectedViewId)
            assertFalse(jf.isLoadingItems)
            assertTrue(jf.browseItems.isEmpty())
        }
    }

    @Test fun gatedSearchVisitsNinthLibraryAndRetainsPartialFailure() = runTest(dispatcher) {
        val views = (1..9).map { JellyfinLibraryView("v$it", "Movies") }
        val ui = configuredUi { it.copy(views = views) }
        val seen = CopyOnWriteArrayList<String>()
        val e = mockEnv(
            initial = ui.copy(activeProfile = ui.activeProfile.copy(allowedGroupsJson = """["Movies"]""")),
            ioDispatcher = Dispatchers.IO,
        ) { req, _ ->
            val view = req.url.queryParameter("ParentId")
            val offset = req.url.queryParameter("StartIndex")
            seen.add("$view/$offset")
            val total = if (view == "v1") 2 else 1
            val result = """{"TotalRecordCount":$total,"Items":[{"Id":"$view-$offset","Name":"Film","Type":"Movie"}]}"""
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).message("fixture")
                .code(if (view == "v2") 500 else 200).body(result.toResponseBody(null)).build()
        }
        e.c.updateJellyfinSearchQuery("Film")
        advanceTimeBy(1000)
        awaitCondition { !e.ui.value.jellyfin.isLoadingItems }
        assertTrue(e.ui.value.jellyfin.browseHasMore)
        assertNotNull(e.ui.value.jellyfin.homeError)
        e.c.loadMoreJellyfinBrowseItems()
        awaitCondition { !e.ui.value.jellyfin.isLoadingItems }
        assertTrue("v9/0" in seen)
        assertTrue("v1/1" in seen)
        assertTrue(e.ui.value.jellyfin.browseItems.any { it.id == "v9-0" })
        assertNotNull(e.ui.value.jellyfin.homeError)
        assertFalse(e.ui.value.jellyfin.browseHasMore)
    }

    @Test fun selectView_nullClearsBrowseWithoutReloadWhenViewsKnown() = runTest(dispatcher) {
        val e = env(configuredUi {
            it.copy(
                views = listOf(JellyfinLibraryView("v1", "Movies")),
                selectedViewId = "v1",
                searchQuery = "abc",
                browseItems = listOf(item()),
                browseNextStartIndex = 1,
                browseHasMore = true,
            )
        })
        e.c.selectJellyfinView(null)
        val jf = e.ui.value.jellyfin
        assertNull(jf.selectedViewId); assertEquals("", jf.searchQuery)
        assertTrue(jf.browseItems.isEmpty())
        assertEquals(0, jf.browseNextStartIndex); assertFalse(jf.browseHasMore)
        assertFalse(jf.isLoadingHome)
        assertEquals(0, e.clientsCreated())
    }

    @Test fun searchQuery_blankWithoutViewClears_restrictedWithNoAllowedViewClears() = runTest(dispatcher) {
        val e = env(configuredUi { it.copy(browseItems = listOf(item()), browseHasMore = true, isLoadingItems = true) })
        e.c.updateJellyfinSearchQuery("  ")
        assertEquals("  ", e.ui.value.jellyfin.searchQuery)
        assertTrue(e.ui.value.jellyfin.browseItems.isEmpty())
        assertFalse(e.ui.value.jellyfin.isLoadingItems)

        // ParentRules.groups lists BLOCKED categories, so the only known view is blocked here.
        val groups = ParentRules(enabled = true, unlocked = false, groups = setOf("Adults"))
        val r = env(configuredUi { it.copy(views = listOf(JellyfinLibraryView("v1", "Adults")), browseItems = listOf(item())) }.copy(parent = groups))
        r.c.updateJellyfinSearchQuery("q")
        assertTrue(r.ui.value.jellyfin.browseItems.isEmpty())
        assertFalse(r.ui.value.jellyfin.isLoadingItems)
        assertEquals(0, r.clientsCreated())
    }

    @Test fun dismissDetail_clearsDetailState() = runTest(dispatcher) {
        val e = env(configuredUi {
            it.copy(selectedDetailItem = item(), detailSeasons = listOf(item("s1")), selectedSeasonId = "s1", detailEpisodes = listOf(item("e1")), isLoadingDetail = true)
        })
        e.c.dismissJellyfinDetail()
        val jf = e.ui.value.jellyfin
        assertNull(jf.selectedDetailItem); assertTrue(jf.detailSeasons.isEmpty())
        assertNull(jf.selectedSeasonId); assertTrue(jf.detailEpisodes.isEmpty()); assertFalse(jf.isLoadingDetail)
    }

    @Test fun resolveViewName_fallsBackThroughDetailSelectedAndSingleView() = runTest(dispatcher) {
        val e = env()
        val withName = item().copy(libraryViewName = "Movies")
        assertEquals("Movies", e.c.resolveJellyfinViewName(withName, MainUiState()))
        val single = MainUiState(jellyfin = JellyfinUiState(views = listOf(JellyfinLibraryView("v1", "Shows"))))
        assertEquals("Shows", e.c.resolveJellyfinViewName(item(), single))
        val selected = MainUiState(jellyfin = JellyfinUiState(views = listOf(JellyfinLibraryView("v1", "A"), JellyfinLibraryView("v2", "B")), selectedViewId = "v2"))
        assertEquals("B", e.c.resolveJellyfinViewName(item(), selected))
        val none = MainUiState(jellyfin = JellyfinUiState(views = listOf(JellyfinLibraryView("v1", "A"), JellyfinLibraryView("v2", "B"))))
        assertEquals("", e.c.resolveJellyfinViewName(item(), none))
    }

    @Test fun restrictionHelpers_bumpGensAndMarkHomeStale() = runTest(dispatcher) {
        val e = env()
        e.c.cancelAuthForRestriction()
        assertEquals(1L, e.c.jellyfinAuthAttemptGen.get())
        assertFalse(e.c.jellyfinHomeStale)
        e.c.invalidateBrowseForRestriction()
        assertEquals(1L, e.c.jellyfinSessionGen.get())
        assertTrue(e.c.jellyfinHomeStale)
    }

    @Test fun cancelPendingPlan_bumpsGenAndCancelsJob() = runTest(dispatcher) {
        val e = env()
        val parent = CoroutineScope(SupervisorJob(backgroundScope.coroutineContext[kotlinx.coroutines.Job]) + dispatcher)
        val job = parent.launch { kotlinx.coroutines.awaitCancellation() }
        e.c.jellyfinPlaybackPlanJob = job
        e.c.cancelPendingJellyfinPlaybackPlan()
        assertEquals(1L, e.c.jellyfinPlaybackPlanGen.get())
        assertTrue(job.isCancelled)
        assertNull(e.c.jellyfinPlaybackPlanJob)
    }

    @Test fun stopActiveSession_ignoresNonJellyfinOrBlankSessionAndNeedsAClient() = runTest(dispatcher) {
        val e = env(configuredUi(), FakeSecrets(configured))
        e.c.stopActiveJellyfinSessionIfNeeded(target = null)
        e.c.stopActiveJellyfinSessionIfNeeded(target = target(sessionId = ""))
        // No client yet: the report returns before launching anything.
        e.c.stopActiveJellyfinSessionIfNeeded(target = target(), posMs = 1_000L)
        advanceUntilIdle()
        assertFalse(e.c.jellyfinHomeStale)
        assertEquals(0, e.clientsCreated())
    }

    @Test fun swapClientForRestore_resetsResumeAndPlanGen() = runTest(dispatcher) {
        val e = env()
        val client = e.c.getOrCreateJellyfinClient()
        e.c.jellyfinBackgroundResumePosMs = 9_000L
        assertSame(client, e.c.swapClientForRestore())
        assertNull(e.c.client)
        assertEquals(PlaybackConstants.TIME_UNSET, e.c.jellyfinBackgroundResumePosMs)
        assertEquals(1L, e.c.jellyfinPlaybackPlanGen.get())
        assertNull(e.c.swapClientForRestore())
    }

    @Test fun onCleared_detachesClientAndBumpsGens() = runTest(dispatcher) {
        val e = env()
        e.c.getOrCreateJellyfinClient()
        e.c.jellyfinBackgroundResumePosMs = 3_000L
        e.c.onCleared(isCasting = false, activeTarget = null, slot0PositionMs = null)
        assertNull(e.c.client)
        assertEquals(PlaybackConstants.TIME_UNSET, e.c.jellyfinBackgroundResumePosMs)
        assertEquals(1L, e.c.jellyfinSessionGen.get())
        assertEquals(1L, e.c.jellyfinAuthAttemptGen.get())
        assertEquals(1L, e.c.jellyfinPlaybackPlanGen.get())
        assertEquals(0L, e.c.jellyfinCredentialGen.get())
        assertNotNull(e.ui.value)
    }

    @Test fun heartbeat_blankSessionStartsNothing() = runTest(dispatcher) {
        val requests = CopyOnWriteArrayList<String>()
        val e = mockEnv(
            initial = configuredUi().copy(
                singlePlayer = ActivePlaybackState(isSinglePlayerOpen = true, isJellyfinPlayback = true),
            ),
        ) { req, _ ->
            requests.add(req.url.encodedPath)
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(204)
                .message("No Content").body(ByteArray(0).toResponseBody(null)).build()
        }
        try {
            e.c.getOrCreateJellyfinClient()
            e.playback.position = 12_000L
            e.host.playbackStatus = SlotPlaybackStatus.READY
            for (session in listOf("", "nonblank")) {
                val current = target(session)
                e.playback.activeTarget = current
                e.c.startJellyfinProgressHeartbeat(current)
                advanceTimeBy(15_001L)
                runCurrent()
                if (session.isEmpty()) assertTrue(requests.isEmpty())
            }
            awaitCondition { requests.isNotEmpty() }
            assertEquals(1, requests.count { it.endsWith("/Sessions/Playing/Progress") })
        } finally {
            e.c.cancelProgressHeartbeat()
        }
    }

    private fun TestScope.mockEnv(
        initial: MainUiState = MainUiState(),
        secrets: FakeSecrets = FakeSecrets(configured),
        ioDispatcher: kotlinx.coroutines.CoroutineDispatcher = dispatcher,
        dbProvider: (() -> DialbirdDatabase)? = null,
        handler: (okhttp3.Request, String) -> Response,
    ): Env {
        // Use backgroundScope so active heartbeats never hang runTest teardown if an assertion fails.
        val parent = CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext[kotlinx.coroutines.Job]) + dispatcher)
        val ui = FakeUi(initial)
        val host = FakeHost()
        val playback = FakePlayback()
        val platform = FakePlatform()
        val toasts = ToastController(parent, mainImmediate = dispatcher)
        var created = 0
        val okClient = trackOkClient(
            IptvHttpClient.createGuardedClient(defaultAllowPrivateLan = true)
                .newBuilder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    val buf = Buffer()
                    req.body?.writeTo(buf)
                    handler(req, buf.readUtf8())
                }
                .build(),
        )
        val c = JellyfinController(
            parent = parent,
            ui = ui,
            host = host,
            playback = playback,
            platform = platform,
            secretStore = secrets,
            configMutex = Mutex(),
            toasts = toasts,
            strings = FakeStrings,
            clientFactory = { created++; JellyfinClient(IptvHttpClient(okClient)) },
            ioDispatcher = ioDispatcher,
            mainImmediate = dispatcher,
            dbProvider = dbProvider,
        )
        return Env(c, ui, host, playback, platform, secrets, toasts) { created }
    }

    private suspend fun TestScope.awaitCondition(timeoutMs: Long = 3_000L, predicate: suspend () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (!predicate()) {
            runCurrent()
            if (predicate()) return
            if (System.nanoTime() >= deadline) {
                throw AssertionError("Condition not met within ${timeoutMs}ms")
            }
            // Wait in wall-clock time without suspending onto another dispatcher, which would let
            // runTest's TestCoroutineScheduler auto-advance virtual time (firing 15s heartbeats/poll timeouts).
            Thread.sleep(15L)
        }
        runCurrent()
    }

    @Test fun activeSkipSegment_exposesCommercialRecapAndPreviewAlongsideIntroAndOutro() = runTest(dispatcher) {
        val e = env(
            configuredUi().copy(
                singlePlayer = ActivePlaybackState(
                    isSinglePlayerOpen = true,
                    isJellyfinPlayback = true,
                    activeMediaSegments = listOf(
                        JellyfinMediaSegment("recap", MediaSegmentType.RECAP, 0L, 10_000L),
                        JellyfinMediaSegment("intro", MediaSegmentType.INTRO, 10_000L, 40_000L),
                        JellyfinMediaSegment("comm", MediaSegmentType.COMMERCIAL, 100_000L, 130_000L),
                        JellyfinMediaSegment("outro", MediaSegmentType.OUTRO, 500_000L, 530_000L),
                        JellyfinMediaSegment("prev", MediaSegmentType.PREVIEW, 530_000L, 560_000L),
                        JellyfinMediaSegment("unk", MediaSegmentType.UNKNOWN, 600_000L, 620_000L),
                    ),
                ),
            ),
        )
        assertEquals(MediaSegmentType.RECAP, e.c.activeSkipSegment(5_000L)?.type)
        assertEquals(MediaSegmentType.INTRO, e.c.activeSkipSegment(20_000L)?.type)
        assertEquals(MediaSegmentType.COMMERCIAL, e.c.activeSkipSegment(115_000L)?.type)
        assertEquals(MediaSegmentType.OUTRO, e.c.activeSkipSegment(510_000L)?.type)
        assertEquals(MediaSegmentType.PREVIEW, e.c.activeSkipSegment(545_000L)?.type)
        assertNull(e.c.activeSkipSegment(610_000L))
    }

    @Test fun pauseResume_sendsImmediateProgressWithIsPaused_andStateEndedSendsStoppedAndFreezesUpNext() = runTest(dispatcher) {
        val jsonCodec = Json { ignoreUnknownKeys = true }
        val requests = CopyOnWriteArrayList<Pair<String, String>>()
        val e = mockEnv(
            initial = configuredUi().copy(
                singlePlayer = ActivePlaybackState(
                    isSinglePlayerOpen = true,
                    isJellyfinPlayback = true,
                    isPaused = false,
                ),
            ),
        ) { req, body ->
            requests.add(req.url.encodedPath to body)
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(204)
                .message("No Content")
                .body(ByteArray(0).toResponseBody(null))
                .build()
        }
        try {
            e.c.getOrCreateJellyfinClient()
            val t = target("ps-live-1").copy(
                item = item().copy(runTimeTicks = 1_200_000_000L), // 120_000 ms
            )
            e.playback.activeTarget = t
            e.playback.position = 25_000L
            e.host.playbackStatus = SlotPlaybackStatus.READY

            e.c.startJellyfinProgressHeartbeat(t)
            runCurrent()

            // Pause transition triggers immediate /Sessions/Playing/Progress via event callback without waiting 15s!
            e.ui.update { it.copy(singlePlayer = it.singlePlayer.copy(isPaused = true)) }
            e.c.onPlaybackPauseChanged(isPaused = true, positionMs = 25_000L)
            awaitCondition { requests.any { it.first.endsWith("/Sessions/Playing/Progress") } }
            assertEquals(1, requests.count { it.first.endsWith("/Sessions/Playing/Progress") })
            val pauseObj = jsonCodec.parseToJsonElement(requests.last().second).jsonObject
            assertEquals(true, pauseObj["IsPaused"]?.jsonPrimitive?.booleanOrNull)
            assertEquals("DirectPlay", pauseObj["PlayMethod"]?.jsonPrimitive?.contentOrNull)

            // Direct hook for resume also sends immediate /Sessions/Playing/Progress with IsPaused=false
            e.ui.update { it.copy(singlePlayer = it.singlePlayer.copy(isPaused = false)) }
            e.playback.position = 30_000L
            e.c.onPlaybackPauseChanged(isPaused = false, positionMs = 30_000L)
            awaitCondition { requests.count { it.first.endsWith("/Sessions/Playing/Progress") } >= 2 }
            val resumeObj = jsonCodec.parseToJsonElement(requests.last().second).jsonObject
            assertEquals(false, resumeObj["IsPaused"]?.jsonPrimitive?.booleanOrNull)

            // STATE_ENDED triggers /Sessions/Playing/Stopped on the 15s heartbeat with accurate final position
            e.playback.position = 120_000L
            e.host.playbackStatus = SlotPlaybackStatus.ENDED
            advanceTimeBy(15_000L)
            awaitCondition { requests.any { it.first.endsWith("/Sessions/Playing/Stopped") } && e.c.jellyfinHomeStale }
            val stopEntry = requests.firstOrNull { it.first.endsWith("/Sessions/Playing/Stopped") }
            assertNotNull(stopEntry)
            val stopObj = jsonCodec.parseToJsonElement(stopEntry!!.second).jsonObject
            assertEquals(1_200_000_000L, stopObj["PositionTicks"]?.jsonPrimitive?.content?.toLong())
            assertTrue(e.c.jellyfinHomeStale)
        } finally {
            e.c.cancelProgressHeartbeat()
        }
    }

    @Test fun m86_pausedHeartbeat_sendsPeriodicProgressWithIsPausedTrue() = runTest(dispatcher) {
        val jsonCodec = Json { ignoreUnknownKeys = true }
        val requests = CopyOnWriteArrayList<Pair<String, String>>()
        val e = mockEnv(
            initial = configuredUi().copy(
                singlePlayer = ActivePlaybackState(
                    isSinglePlayerOpen = true,
                    isJellyfinPlayback = true,
                    isPaused = true,
                ),
            ),
        ) { req, body ->
            requests.add(req.url.encodedPath to body)
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(204)
                .message("No Content")
                .body(ByteArray(0).toResponseBody(null))
                .build()
        }
        try {
            e.c.getOrCreateJellyfinClient()
            val t = target("ps-paused-hb")
            e.playback.activeTarget = t
            e.playback.position = 42_000L
            e.host.playbackStatus = SlotPlaybackStatus.READY

            e.c.startJellyfinProgressHeartbeat(t)
            advanceTimeBy(15_000L)
            awaitCondition { requests.any { it.first.endsWith("/Sessions/Playing/Progress") } }
            val progressEntry = requests.firstOrNull { it.first.endsWith("/Sessions/Playing/Progress") }
            assertNotNull(progressEntry)
            val obj = jsonCodec.parseToJsonElement(progressEntry!!.second).jsonObject
            assertEquals(true, obj["IsPaused"]?.jsonPrimitive?.booleanOrNull)
        } finally {
            e.c.cancelProgressHeartbeat()
        }
    }

    @Test fun upNextCountdown_freezesProgressTicksBehindOverlay() = runTest(dispatcher) {
        val requests = CopyOnWriteArrayList<Pair<String, String>>()
        val e = mockEnv(
            initial = configuredUi().copy(
                singlePlayer = ActivePlaybackState(
                    isSinglePlayerOpen = true,
                    isJellyfinPlayback = true,
                    upNextCountdownSec = 5,
                ),
            ),
        ) { req, body ->
            requests.add(req.url.encodedPath to body)
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(204)
                .message("No Content")
                .body(ByteArray(0).toResponseBody(null))
                .build()
        }
        try {
            e.c.getOrCreateJellyfinClient()
            val t = target("ps-upnext")
            e.playback.activeTarget = t
            e.playback.position = 50_000L
            e.host.playbackStatus = SlotPlaybackStatus.READY

            e.c.startJellyfinProgressHeartbeat(t)
            advanceTimeBy(20_000L)
            runCurrent()
            assertTrue("Expected zero progress ticks while Up-Next countdown overlay is visible", requests.isEmpty())
            e.ui.update { it.copy(singlePlayer = it.singlePlayer.copy(upNextCountdownSec = 0)) }
            advanceTimeBy(15_000L)
            awaitCondition { requests.any { it.first.endsWith("/Sessions/Playing/Progress") } }
            assertEquals(1, requests.count { it.first.endsWith("/Sessions/Playing/Progress") })
        } finally {
            e.c.cancelProgressHeartbeat()
        }
    }

    @Test fun skipSegmentMode_persistsToPreferencesStoreAndHydratesOnInit() = runTest(dispatcher) {
        val prefs = InMemoryPreferencesStore()
        val first = env(prefs = prefs)
        first.c.setSkipSegmentMode(JellyfinSkipSegmentMode.AUTO_SKIP)
        assertEquals(JellyfinSkipSegmentMode.AUTO_SKIP, first.ui.value.jellyfinSkipMode)
        assertEquals("AUTO_SKIP", prefs.getString("jellyfin_skip_mode", null))

        val second = env(prefs = prefs)
        assertEquals(JellyfinSkipSegmentMode.AUTO_SKIP, second.ui.value.jellyfinSkipMode)
    }

    @Test fun shutdownBeforeResumeSeekPreservesRequestedPosition() = runTest(dispatcher) {
        val bodies = CopyOnWriteArrayList<String>()
        val e = mockEnv(initial = configuredUi(), ioDispatcher = Dispatchers.IO) { req, body ->
            if (req.url.encodedPath.endsWith("/Sessions/Playing/Stopped")) bodies.add(body)
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(204)
                .message("No Content").body(ByteArray(0).toResponseBody(null)).build()
        }
        e.c.getOrCreateJellyfinClient()
        e.c.recordSessionStartPosition("resume", 120_000L)
        e.c.flushActiveSessionStops(isCasting = false, activeTarget = target("resume"), slot0PositionMs = 0L)
        val payload = Json.parseToJsonElement(bodies.single()).jsonObject
        assertEquals(1_200_000_000L, payload["PositionTicks"]?.jsonPrimitive?.content?.toLong())
    }

    @Test fun dec17_h09_disconnectBeforeResumeSeekPreservesRequestedPosition() = runTest(dispatcher) {
        val bodies = CopyOnWriteArrayList<String>()
        val e = mockEnv(initial = configuredUi(), ioDispatcher = Dispatchers.IO) { req, body ->
            if (req.url.encodedPath.endsWith("/Sessions/Playing/Stopped")) bodies.add(body)
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(204)
                .message("No Content").body(ByteArray(0).toResponseBody(null)).build()
        }
        e.c.getOrCreateJellyfinClient()
        e.playback.activeTarget = target("resume-disconnect")
        e.playback.position = 0L
        e.c.recordSessionStartPosition("resume-disconnect", 120_000L)
        e.c.disconnectJellyfin()
        awaitCondition { bodies.isNotEmpty() }
        advanceUntilIdle()
        val payload = Json.parseToJsonElement(bodies.single()).jsonObject
        assertEquals(1_200_000_000L, payload["PositionTicks"]?.jsonPrimitive?.content?.toLong())
    }

    @Test fun flushActiveSessionStops_deliversStoppedReportAndClearsClient() = runTest(dispatcher) {
        val requests = CopyOnWriteArrayList<Pair<String, String>>()
        // The stop report goes through OkHttp's own enqueue thread; on the virtual-time test dispatcher the
        // 2.5 s shutdown withTimeoutOrNull would fire instantly and race that thread. Use a real dispatcher
        // so the timeout is wall-clock, as in production.
        val e = mockEnv(initial = configuredUi(), ioDispatcher = Dispatchers.IO) { req, body ->
            requests.add(req.url.encodedPath to body)
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(204)
                .message("No Content")
                .body(ByteArray(0).toResponseBody(null))
                .build()
        }
        e.c.getOrCreateJellyfinClient()
        val active = target("ps-flush-1")
        e.c.flushActiveSessionStops(
            isCasting = false,
            activeTarget = active,
            slot0PositionMs = 42_000L,
        )
        assertNull(e.c.client)
        assertTrue(requests.any { it.first.endsWith("/Sessions/Playing/Stopped") })
    }

    @Test fun jellyfinReportsReachTheServerInTheOrderTheyWereMade() = runTest(dispatcher) {
        val requests = CopyOnWriteArrayList<String>()
        val e = mockEnv(initial = configuredUi()) { req, _ ->
            requests += req.url.encodedPath.substringAfterLast('/')
            // The first report is the slowest to arrive.
            if (requests.size == 1) Thread.sleep(150L)
            json(req, "", 204)
        }
        e.c.getOrCreateJellyfinClient()
        val active = target()
        e.playback.activeTarget = active
        e.playback.position = 9_000L
        e.c.reportPlaybackStart(active, 0L)
        e.c.onPlaybackPauseChanged(isPaused = true, positionMs = 8_000L)
        e.c.stopActiveJellyfinSessionIfNeeded(active)
        e.playback.activeTarget = null
        awaitCondition { "Stopped" in requests }
        // The player closed before the start could be sent, so only the reports for a closed player remain.
        assertEquals(listOf("Progress", "Stopped"), requests.toList())

        requests.clear()
        e.playback.activeTarget = active
        e.c.reportPlaybackStart(active, 9_000L)
        runCurrent()
        e.c.onPlaybackPauseChanged(isPaused = false, positionMs = 9_500L)
        e.c.stopActiveJellyfinSessionIfNeeded(active)
        awaitCondition { "Stopped" in requests }
        assertEquals(listOf("Playing", "Progress", "Stopped"), requests.toList())
    }

    @Test fun unopenedConversionIsReleasedButADirectPlanIsNot() = runTest(dispatcher) {
        val requests = CopyOnWriteArrayList<String>()
        val e = mockEnv(initial = configuredUi()) { req, _ ->
            requests += "${req.method} ${req.url.queryParameter("playSessionId")}"
            json(req, "", 204)
        }
        e.c.getOrCreateJellyfinClient()
        e.c.discardPlaybackPlan(target("direct").plan)
        e.c.discardPlaybackPlan(target("converted").plan.copy(playMethod = JellyfinPlayMethod.TRANSCODE))
        awaitCondition { requests.isNotEmpty() }
        advanceUntilIdle()
        assertEquals(listOf("DELETE converted"), requests.toList())
    }

    /** Closing the native database under a running statement would crash the test process. */
    private suspend fun TestScope.closeAfterWork(db: DialbirdDatabase, controller: JellyfinController? = null) {
        val children = backgroundScope.coroutineContext[kotlinx.coroutines.Job]!!.children.toList()
        children.forEach { it.cancel() }
        children.forEach { it.join() }
        controller?.awaitShutdownStop()
        db.close()
    }

    @Test fun explicitUnwatchRetiresOnlyTheMatchingOfflineOwner() = runTest(dispatcher) {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        var controller: JellyfinController? = null
        try {
            val e = mockEnv(
                initial = configuredUi { it.copy(userId = "u1") }.let { it.copy(enabledModules = it.enabledModules.copy(jellyfin = true)) },
                dbProvider = { db },
            ) { req, _ -> json(req, "{}", 200) }.also { controller = it.c }
            val profile = e.ui.value.activeProfile.id
            for (user in listOf("u1", "u2")) {
                e.c.queueOfflineProgress(profile, configured.serverUrl, user, "m1", 60_000L, 60_000L, true)
            }
            assertTrue(e.c.setItemWatched(item(), false))
            assertEquals(listOf("u2"), db.plexOfflineProgressOutboxDao().getPending().map { it.plexUserUuid })
        } finally {
            closeAfterWork(db, controller)
        }
    }

    @Test fun stopThatCannotBeDeliveredIsQueuedAndSentLater() = runTest(dispatcher) {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        var controller: JellyfinController? = null
        try {
            val stops = CopyOnWriteArrayList<String>()
            val online = java.util.concurrent.atomic.AtomicBoolean(false)
            val e = mockEnv(
                initial = configuredUi { it.copy(userId = "u1") }.let { it.copy(enabledModules = it.enabledModules.copy(jellyfin = true)) },
                dbProvider = { db },
            ) { req, body ->
                if (!online.get()) throw java.io.IOException("unreachable")
                if (req.method == "POST") stops += body
                json(req, """{"Id":"m1","Name":"Film","Type":"Movie","UserData":{}}""")
            }.also { controller = it.c }
            e.c.getOrCreateJellyfinClient()
            val dao = db.plexOfflineProgressOutboxDao()
            val server = PlexOfflineOutboxSyncer.jellyfinServerId(configured.serverUrl)
            suspend fun pending() = dao.getPendingOwnerBatch(server, "u1", 10)
            e.c.stopActiveJellyfinSessionIfNeeded(target(), posMs = 61_000L)
            awaitCondition(timeoutMs = 5_000L) { pending().isNotEmpty() }
            val queued = pending()
            assertEquals(listOf("m1" to 61_000L), queued.map { it.ratingKey to it.positionMs })
            assertFalse(queued.single().markedWatched)

            online.set(true)
            e.c.flushOfflineProgress()
            awaitCondition { stops.isNotEmpty() }
            assertTrue(stops.single().contains("610000000"))
        } finally {
            closeAfterWork(db, controller)
        }
    }

    @Test fun stopThatFailsDuringShutdownIsQueued() = runTest(dispatcher) {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        var controller: JellyfinController? = null
        try {
            val e = mockEnv(initial = configuredUi(), ioDispatcher = Dispatchers.IO, dbProvider = { db }) { _, _ ->
                throw java.io.IOException("unreachable")
            }.also { controller = it.c }
            e.c.getOrCreateJellyfinClient()
            e.c.flushActiveSessionStops(isCasting = false, activeTarget = target(), slot0PositionMs = 42_000L)
            assertEquals(listOf("m1" to 42_000L), db.plexOfflineProgressOutboxDao().getPending().map { it.ratingKey to it.positionMs })
        } finally {
            closeAfterWork(db, controller)
        }
    }

    @Test fun aDeliveredRewatchStopRetiresTheOlderCompletion() = runTest(dispatcher) {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        var controller: JellyfinController? = null
        try {
            val stops = CopyOnWriteArrayList<String>()
            val e = mockEnv(initial = configuredUi { it.copy(userId = "u1") }, dbProvider = { db }) { req, body ->
                if (req.url.encodedPath.endsWith("/Stopped")) stops += body
                json(req, "", 204)
            }.also { controller = it.c }
            e.c.getOrCreateJellyfinClient()
            val dao = db.plexOfflineProgressOutboxDao()
            suspend fun queue(profile: String, watched: Boolean = false) = e.c.queueOfflineProgress(
                profile, configured.serverUrl, "u1", "m1", 3_600_000L, durationMs = 0L, markedWatched = watched,
            )
            suspend fun awaitPending(vararg profiles: String) {
                awaitCondition(timeoutMs = 5_000L) { dao.getPending().map { it.profileId } == profiles.toList() }
                assertEquals(profiles.toList(), dao.getPending().map { it.profileId })
            }
            val own = e.ui.value.activeProfile.id
            queue(own)
            queue("another-profile")
            e.c.stopActiveJellyfinSessionIfNeeded(target("first"), posMs = 5_400_000L)
            awaitPending()
            assertTrue(stops.single().contains("54000000000"))

            queue(own, watched = true)
            e.c.stopActiveJellyfinSessionIfNeeded(target("second"), posMs = 60_000L)
            awaitCondition { stops.size == 2 }
            awaitPending()
            assertTrue(stops.last().contains("600000000"))
            val saved = dao.getByKey(own, "u1",
                com.dialbird.app.plex.PlexOfflineOutboxSyncer.jellyfinServerId(configured.serverUrl), "m1")
            assertEquals(60_000L, saved?.positionMs)
            assertEquals(false, saved?.markedWatched)
        } finally {
            closeAfterWork(db, controller)
        }
    }

    @Test fun aStopStillBeingSentWhenTheAppClosesIsKept() = runTest(dispatcher) {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val sending = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        var controller: JellyfinController? = null
        try {
            val e = mockEnv(
                initial = configuredUi { it.copy(userId = "u1") }, ioDispatcher = Dispatchers.IO, dbProvider = { db },
            ) { _, _ ->
                sending.countDown()
                release.await(10, java.util.concurrent.TimeUnit.SECONDS)
                throw java.io.IOException("unreachable")
            }.also { controller = it.c }
            e.c.getOrCreateJellyfinClient()
            e.playback.activeTarget = target("waiting")
            e.c.onPlaybackPauseChanged(isPaused = true, positionMs = 60_000L)
            assertTrue(sending.await(5, java.util.concurrent.TimeUnit.SECONDS))
            // The stop waits behind the report above, and a repeated stop does not replace its position.
            e.c.stopActiveJellyfinSessionIfNeeded(target("waiting"), posMs = 61_000L)
            e.c.stopActiveJellyfinSessionIfNeeded(target("waiting"), posMs = 9_000L)
            e.c.onCleared(isCasting = false, activeTarget = null, slot0PositionMs = null)
            val dao = db.plexOfflineProgressOutboxDao()
            awaitCondition(timeoutMs = 5_000L) { dao.getPending().isNotEmpty() }
            assertEquals(listOf("m1" to 61_000L), dao.getPending().map { it.ratingKey to it.positionMs })
        } finally {
            release.countDown()
            closeAfterWork(db, controller)
        }
    }

    @Test fun aStopDeliveredDuringShutdownReplacesTheQueuedPosition() = runTest(dispatcher) {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        var controller: JellyfinController? = null
        try {
            val e = mockEnv(initial = configuredUi(), ioDispatcher = Dispatchers.IO, dbProvider = { db }) { req, _ -> json(req, "", 204) }
                .also { controller = it.c }
            e.c.getOrCreateJellyfinClient()
            e.c.queueOfflineProgress("p", configured.serverUrl, "u1", "m1", 3_600_000L, durationMs = 0L, markedWatched = false)
            e.c.flushActiveSessionStops(isCasting = false, activeTarget = target(), slot0PositionMs = 5_400_000L)
            assertTrue(db.plexOfflineProgressOutboxDao().getPending().isEmpty())
        } finally {
            closeAfterWork(db, controller)
        }
    }

    // ---- home feed and search run side by side ----

    private fun json(req: okhttp3.Request, body: String, code: Int = 200): Response =
        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).message("fixture")
            .code(code).body(body.toResponseBody(null)).build()

    private fun libraryResponse(req: okhttp3.Request): Response = json(
        req,
        when {
            req.url.encodedPath.endsWith("/Views") -> """{"Items":[{"Id":"v1","Name":"Movies","CollectionType":"movies"}]}"""
            req.url.encodedPath.endsWith("/Items") -> """{"TotalRecordCount":1,"Items":[{"Id":"hit","Name":"Film","Type":"Movie"}]}"""
            else -> """{"TotalRecordCount":0,"Items":[]}"""
        },
    )

    @Test fun malformedRefreshKeepsKnownHomeRowsAndRetriesOnReturn() = runTest(dispatcher) {
        val response = java.util.concurrent.atomic.AtomicReference(
            """{"Items":[{"Id":"m1","Name":"Saved film","Type":"Movie"}]}""",
        )
        val e = mockEnv(initial = configuredUi()) { req, _ ->
            if (req.url.encodedPath.endsWith("/Resume")) json(req, response.get()) else libraryResponse(req)
        }
        e.c.loadJellyfinHome()
        awaitCondition { e.ui.value.jellyfin.resumeItems.isNotEmpty() && !e.ui.value.jellyfin.isLoadingHome }
        response.set("""{"Items":[{"Id":"m1"}]}""")
        e.c.loadJellyfinHome(forceRefresh = true)
        awaitCondition { e.ui.value.jellyfin.homeError != null && !e.ui.value.jellyfin.isLoadingHome }
        assertEquals(listOf("m1"), e.ui.value.jellyfin.resumeItems.map { it.id })
        assertTrue(e.c.jellyfinHomeStale)

        response.set("""{"Items":[]}""")
        e.c.selectJellyfinView(null)
        awaitCondition { !e.ui.value.jellyfin.isLoadingHome && !e.c.jellyfinHomeStale }
        assertTrue(e.ui.value.jellyfin.resumeItems.isEmpty())
        assertNull(e.ui.value.jellyfin.homeError)
    }

    @Test fun homeRefreshDuringSearchDebounceKeepsBothResults() = runTest(dispatcher) {
        val e = mockEnv(initial = configuredUi()) { req, _ -> libraryResponse(req) }
        e.c.loadJellyfinHome()
        runCurrent()
        e.c.updateJellyfinSearchQuery("Film")
        e.c.loadJellyfinHome(forceRefresh = true)
        advanceTimeBy(300)
        awaitCondition { e.ui.value.jellyfin.let { it.views.isNotEmpty() && it.browseItems.isNotEmpty() && !it.isLoadingHome } }
        val jf = e.ui.value.jellyfin
        assertEquals(listOf("v1"), jf.views.map { it.id })
        assertEquals(listOf("hit"), jf.browseItems.map { it.id })
        assertFalse(jf.isLoadingHome)
        assertFalse(jf.isLoadingItems)
    }

    @Test fun clearingSearchTypedDuringHomeLoadStillFillsHome() = runTest(dispatcher) {
        val e = mockEnv(initial = configuredUi()) { req, _ -> libraryResponse(req) }
        e.c.loadJellyfinHome()
        runCurrent()
        e.c.updateJellyfinSearchQuery("F")
        e.c.updateJellyfinSearchQuery("")
        awaitCondition { e.ui.value.jellyfin.views.isNotEmpty() && !e.ui.value.jellyfin.isLoadingHome }
        assertEquals(listOf("v1"), e.ui.value.jellyfin.views.map { it.id })
        assertFalse(e.ui.value.jellyfin.isLoadingHome)
    }

    @Test fun gatedSearchTypedBeforeLibrariesLoadRunsOnceTheyAreKnown() = runTest(dispatcher) {
        val releaseViews = java.util.concurrent.CountDownLatch(1)
        val ui = configuredUi()
        val e = mockEnv(
            initial = ui.copy(activeProfile = ui.activeProfile.copy(allowedGroupsJson = """["Movies"]""")),
        ) { req, _ ->
            if (req.url.encodedPath.endsWith("/Views")) releaseViews.await(5, java.util.concurrent.TimeUnit.SECONDS)
            libraryResponse(req)
        }
        try {
            e.c.loadJellyfinHome()
            runCurrent()
            e.c.updateJellyfinSearchQuery("Film")
            advanceTimeBy(300)
            awaitCondition { !e.ui.value.jellyfin.isLoadingItems }
            assertTrue(e.ui.value.jellyfin.browseItems.isEmpty())
            releaseViews.countDown()
            awaitCondition { e.ui.value.jellyfin.views.isNotEmpty() }
            advanceTimeBy(300)
            awaitCondition { e.ui.value.jellyfin.browseItems.isNotEmpty() }
            assertEquals(listOf("hit"), e.ui.value.jellyfin.browseItems.map { it.id })
        } finally {
            releaseViews.countDown()
        }
    }

    // ---- Quick Connect to another server ----

    @Test fun quickConnectKeepsTheCurrentServerUntilSignInSucceeds() = runTest(dispatcher) {
        val otherServer = "http://192.168.1.30:8096"
        var approved = false
        var authCode = 200
        val e = mockEnv(initial = configuredUi()) { req, _ ->
            when (req.url.encodedPath) {
                "/System/Info/Public" -> json(req, """{"ServerName":"Loft","Id":"srv-b","Version":"10.10.0"}""")
                "/QuickConnect/Enabled" -> json(req, "true")
                "/QuickConnect/Initiate" -> json(req, """{"Secret":"s-1","Code":"123456","Authenticated":false}""")
                "/QuickConnect/Connect" -> json(req, """{"Secret":"s-1","Code":"123456","Authenticated":$approved}""")
                "/Users/AuthenticateWithQuickConnect" -> json(
                    req,
                    """{"User":{"Id":"u2","Name":"sam"},"AccessToken":"tok-b","ServerId":"srv-b"}""",
                    authCode,
                )
                else -> json(req, "{}")
            }
        }
        val download = com.dialbird.app.data.db.VodDownloadEntity(
            downloadId = "dl-1",
            sourceId = "jellyfin",
            itemKind = "jellyfin_movie",
            itemId = "m1",
            title = "Movie",
            streamRef = "",
            localPath = "movie.mp4",
            status = com.dialbird.app.data.db.VodDownloadEntity.STATUS_COMPLETED,
            markersJson = com.dialbird.app.vod.OfflineDownloadMetadataCodec.encode(serverIdentity = configured.serverUrl),
        )
        fun assertStillOnCurrentServer(step: String) {
            assertEquals(step, configured.serverUrl, e.ui.value.jellyfin.serverUrl)
            assertEquals(step, "Den", e.ui.value.jellyfin.serverName)
            assertTrue(step, OfflineDownloadPolicy.canAccess(download, e.ui.value))
        }

        e.c.startJellyfinQuickConnect(otherServer)
        awaitCondition { e.ui.value.jellyfin.quickConnectCode == "123456" }
        assertEquals("123456", e.ui.value.jellyfin.quickConnectCode)
        assertStillOnCurrentServer("code shown")
        e.c.cancelJellyfinQuickConnect()
        assertStillOnCurrentServer("cancelled")

        approved = true
        authCode = 401
        e.c.startJellyfinQuickConnect(otherServer)
        awaitCondition { e.ui.value.jellyfin.quickConnectCode == "123456" }
        advanceTimeBy(3_001)
        awaitCondition { e.ui.value.jellyfin.authError != null }
        assertNotNull(e.ui.value.jellyfin.authError)
        assertEquals("", e.ui.value.jellyfin.quickConnectCode)
        assertStillOnCurrentServer("sign-in rejected")

        authCode = 200
        e.c.startJellyfinQuickConnect(otherServer)
        awaitCondition { e.ui.value.jellyfin.quickConnectCode == "123456" }
        advanceTimeBy(3_001)
        awaitCondition { e.ui.value.jellyfin.serverUrl == otherServer }
        assertEquals(otherServer, e.ui.value.jellyfin.serverUrl)
        assertEquals("Loft", e.ui.value.jellyfin.serverName)
        assertEquals(otherServer, e.secrets.cfg.serverUrl)
        assertFalse(OfflineDownloadPolicy.canAccess(download, e.ui.value))
    }

    @Test fun failedRapidSeasonChangesRetainLastLoadedEpisodes() = runTest(dispatcher) {
        val initial = configuredUi { it.copy(
            selectedDetailItem = item(), detailSeasons = listOf(item("s1"), item("s2"), item("s3")),
            selectedSeasonId = "s1", detailEpisodes = listOf(item("e1")),
        ) }
        val e = mockEnv(initial = initial) { req, _ -> throw java.io.IOException("unavailable: ${req.url.encodedPath}") }
        e.c.selectJellyfinSeason("s2")
        e.c.selectJellyfinSeason("s3")
        assertEquals("s1", e.ui.value.jellyfin.selectedSeasonId)
        awaitCondition { !e.ui.value.jellyfin.isLoadingDetail }
        assertEquals("s1", e.ui.value.jellyfin.selectedSeasonId)
        assertEquals(listOf("e1"), e.ui.value.jellyfin.detailEpisodes.map { it.id })
    }

    // ---- abandoned sign-ins and account changes ----

    private fun quickConnectResponse(req: okhttp3.Request, userId: String, serverId: String): Response = when (req.url.encodedPath) {
        "/System/Info/Public" -> json(req, """{"ServerName":"Loft","Id":"$serverId","Version":"10.10.0"}""")
        "/QuickConnect/Enabled" -> json(req, "true")
        "/QuickConnect/Initiate" -> json(req, """{"Secret":"s-1","Code":"123456","Authenticated":false}""")
        "/QuickConnect/Connect" -> json(req, """{"Secret":"s-1","Code":"123456","Authenticated":true}""")
        "/Users/AuthenticateWithQuickConnect" ->
            json(req, """{"User":{"Id":"$userId","Name":"sam"},"AccessToken":"next-token","ServerId":"$serverId"}""")
        else -> json(req, "{}")
    }

    @Test fun restrictionDuringPasswordSignInLeavesNoBusyState() = runTest(dispatcher) {
        val e = mockEnv(initial = configuredUi()) { req, _ -> json(req, "{}") }
        e.c.signInJellyfinWithPassword("http://192.168.1.30:8096", "sam", "pw")
        assertTrue(e.ui.value.jellyfin.authBusy)
        e.c.cancelAuthForRestriction()
        runCurrent()
        val jf = e.ui.value.jellyfin
        assertFalse(jf.authBusy)
        assertEquals("", jf.quickConnectCode)
        assertNull(jf.authError)
    }

    @Test fun restrictionDuringQuickConnectClearsTheCode() = runTest(dispatcher) {
        val e = mockEnv(initial = configuredUi()) { req, _ -> quickConnectResponse(req, "u2", "srv-b") }
        e.c.startJellyfinQuickConnect("http://192.168.1.30:8096")
        awaitCondition { e.ui.value.jellyfin.quickConnectCode == "123456" }
        assertEquals("123456", e.ui.value.jellyfin.quickConnectCode)
        e.c.cancelAuthForRestriction()
        assertEquals("", e.ui.value.jellyfin.quickConnectCode)
    }

    @Test fun failedPhoneSignInDuringQuickConnectClearsTheAbandonedCode() = runTest(dispatcher) {
        val e = mockEnv(initial = configuredUi()) { req, _ -> quickConnectResponse(req, "u2", "srv-b") }
        e.c.startJellyfinQuickConnect("http://192.168.1.30:8096")
        awaitCondition { e.ui.value.jellyfin.quickConnectCode == "123456" }
        assertEquals("123456", e.ui.value.jellyfin.quickConnectCode)
        try {
            e.c.configureJellyfinFromLan("http://192.168.1.30:8096", "", "pw")
            fail("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
        }
        assertEquals("", e.ui.value.jellyfin.quickConnectCode)
    }

    @Test fun signingInAsAnotherUserStopsTheOldSessionAsItsOwnUser() = runTest(dispatcher) {
        val reports = CopyOnWriteArrayList<Pair<String, String>>()
        val e = mockEnv(initial = configuredUi()) { req, _ ->
            if (req.url.encodedPath.startsWith("/Sessions/Playing")) {
                reports.add(req.url.encodedPath to req.headers.names().joinToString { "$it=${req.header(it)}" })
            }
            quickConnectResponse(req, "u2", "srv-b")
        }
        e.c.getOrCreateJellyfinClient()
        val playing = target("ps-old")
        e.playback.activeTarget = playing
        e.playback.position = 42_000L
        e.c.startJellyfinQuickConnect(configured.serverUrl)
        awaitCondition { e.ui.value.jellyfin.quickConnectCode == "123456" }
        advanceTimeBy(3_001)
        awaitCondition { e.secrets.cfg.userId == "u2" && reports.isNotEmpty() }
        assertEquals("u2", e.secrets.cfg.userId)
        assertEquals(1, e.playback.closes)

        // A report that arrives after the change must not reach the server as the new user.
        e.c.stopActiveJellyfinSessionIfNeeded(target = playing, posMs = 43_000L)
        advanceUntilIdle()
        assertEquals(listOf("/Sessions/Playing/Stopped"), reports.map { it.first })
        assertTrue(reports.single().second.contains("\"tok\""))
        assertFalse(reports.single().second.contains("next-token"))
    }

    @Test fun signingInAgainAsTheSameUserKeepsPlaying() = runTest(dispatcher) {
        val reports = CopyOnWriteArrayList<String>()
        val e = mockEnv(initial = configuredUi()) { req, _ ->
            if (req.url.encodedPath.startsWith("/Sessions/Playing")) reports.add(req.url.encodedPath)
            quickConnectResponse(req, "u1", "srv-a")
        }
        e.playback.activeTarget = target("ps-kept")
        e.playback.position = 42_000L
        e.c.startJellyfinQuickConnect(configured.serverUrl)
        awaitCondition { e.ui.value.jellyfin.quickConnectCode == "123456" }
        advanceTimeBy(3_001)
        awaitCondition { e.secrets.cfg.accessToken == "next-token" }
        assertEquals("next-token", e.secrets.cfg.accessToken)
        assertEquals(0, e.playback.closes)
        assertTrue(reports.isEmpty())
    }
}
