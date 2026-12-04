package com.dialbird.app.vm

import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.JellyfinUiState
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinLibraryView
import com.dialbird.app.jellyfin.JellyfinPlaybackPlan
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.vm.core.JellyfinPlatform
import com.dialbird.app.vm.core.JellyfinSecretStore
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.VmPluralKey
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.core.UiStateAccess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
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

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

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
        override fun shutdownJellyfinImageLoader() { loaderShutdowns++ }
        override fun clearJellyfinArtworkAuth() { artworkCleared++; artworkAuth = null }
        override fun setJellyfinArtworkAuth(origin: com.dialbird.app.data.net.ParsedHttpUrl, authHeader: String) { artworkAuth = origin to authHeader }
        override fun deviceModel() = model
        override fun elapsedRealtime() = 0L
    }

    private class FakeSecrets(var cfg: JellyfinConfig = JellyfinConfig()) : JellyfinSecretStore {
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

    private fun TestScope.env(initial: MainUiState = MainUiState(), secrets: FakeSecrets = FakeSecrets()): Env {
        val parent = CoroutineScope(SupervisorJob() + dispatcher)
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
            clientFactory = { created++; JellyfinClient(OkHttpClient()) },
            ioDispatcher = dispatcher,
            mainImmediate = dispatcher,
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

    @Test fun cancelQuickConnect_resetsStateAndBumpsAttemptGen() = runTest(dispatcher) {
        val e = env(configuredUi { it.copy(quickConnectCode = "123456", quickConnectSecret = "s", quickConnectPolling = true, authBusy = true, authError = "x") })
        val before = e.c.jellyfinAuthAttemptGen.get()
        e.c.cancelJellyfinQuickConnect()
        val jf = e.ui.value.jellyfin
        assertEquals("", jf.quickConnectCode); assertEquals("", jf.quickConnectSecret)
        assertFalse(jf.quickConnectPolling); assertFalse(jf.authBusy); assertNull(jf.authError)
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
        assertEquals(listOf(OpenCall(t.item, startOver = false, forceTranscode = true, overrideStartPositionMs = 42_000L)), e.host.opened)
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
        runCurrent()
        assertEquals("${VmStringKey.JELLYFIN_DISCONNECTED_TOAST}", e.toasts.state.value?.message)
        advanceUntilIdle()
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
        assertEquals(1, e.playback.closes)
        assertEquals(1, e.host.castDisconnects)
        assertEquals(1, e.host.credentialWarningsCancelled)
        advanceUntilIdle()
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

    @Test fun selectView_nullClearsBrowseWithoutReloadWhenViewsKnown() = runTest(dispatcher) {
        val e = env(configuredUi {
            it.copy(
                views = listOf(JellyfinLibraryView("v1", "Movies")),
                selectedViewId = "v1",
                searchQuery = "abc",
                browseItems = listOf(item()),
                browseTotalCount = 1,
                browseNextStartIndex = 1,
                browseHasMore = true,
            )
        })
        e.c.selectJellyfinView(null)
        val jf = e.ui.value.jellyfin
        assertNull(jf.selectedViewId); assertEquals("", jf.searchQuery)
        assertTrue(jf.browseItems.isEmpty()); assertEquals(0, jf.browseTotalCount)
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
        val parent = CoroutineScope(SupervisorJob() + dispatcher)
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
        val e = env(configuredUi())
        e.playback.activeTarget = target(sessionId = "")
        e.c.startJellyfinProgressHeartbeat(target(sessionId = ""))
        advanceUntilIdle()
        runCurrent()
        assertFalse(e.c.jellyfinHomeStale)
    }
}
