package com.dialbird.app

import android.view.KeyEvent
import androidx.fragment.app.FragmentActivity
import com.dialbird.app.cast.CastConnectionState
import com.dialbird.app.cast.CastErrorReason
import com.dialbird.app.cast.CastLease
import com.dialbird.app.cast.CastMediaPayload
import com.dialbird.app.cast.CastPlaybackProgress
import com.dialbird.app.cast.CastSessionUiState
import com.dialbird.app.cast.CastTargetRef
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.sync.PlaybackActivityGate
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinPlaybackPlan
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexPartSpan
import com.dialbird.app.plex.PlexPlaybackPlan
import com.dialbird.app.recording.StreamCapacity
import com.dialbird.app.vm.CastHost
import com.dialbird.app.vm.CastSessionController
import com.dialbird.app.vm.core.AndroidCastBridge
import com.dialbird.app.vm.core.CastDevice
import com.dialbird.app.vm.core.CastPrefs
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VmPluralKey
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodEpisodeItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Wave P3-3B2a regression tests covering TV Home / Watch Next (`M144`), Assistant Search (`M119`, `M120`),
 * External Player (`M47`), and Cast session integrity (`M54`, `M55`, `M145`, `M180`).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WaveP33B2aAppServicesTest {
    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() {
        Dispatchers.resetMain()
        PlaybackActivityGate.resetForTests()
        com.dialbird.app.player.ViewerTransport.resetForTests()
    }

    // ---- M144: offline_vod retained in ParentalGate.filterContinueWatching when pruneMissingTargets=true ----

    @Test
    fun m144_filterContinueWatchingRetainsOfflineVodWhenUnrestrictedAndDropsWhenRestricted() {
        val offline = PlaybackProgressEntity(
            itemKey = PlaybackProgressEntity.buildKey("offline_vod", "dl_plex_1"),
            itemType = "offline_vod",
            itemId = "dl_plex_1",
            title = "Offline Plex Movie",
            channelId = null,
            positionMs = 600_000L,
            durationMs = 3_600_000L,
            updatedAtEpochMs = 1_700_000_000_000L,
        )
        val unrestricted = ParentalGate.filterContinueWatching(
            items = listOf(offline),
            rules = ParentRules(enabled = false, unlocked = true),
            recordings = emptyList(),
            allEnabledChannels = emptyList(),
            liveReplayIds = emptySet(),
            pruneMissingTargets = true,
            excludeIptvVod = true,
        )
        assertEquals(1, unrestricted.size)
        assertEquals("dl_plex_1", unrestricted.first().itemId)

        val restricted = ParentalGate.filterContinueWatching(
            items = listOf(offline),
            rules = ParentRules(enabled = true, unlocked = false),
            recordings = emptyList(),
            allEnabledChannels = emptyList(),
            liveReplayIds = emptySet(),
            pruneMissingTargets = true,
            excludeIptvVod = true,
        )
        assertTrue(restricted.isEmpty())
    }

    // ---- M119: Assistant play-from-search only tunes currently airing guide hits ----

    @Test
    fun m119_selectLiveGuideMatchIgnoresUpcomingAiringsAndExclusiveEndBound() {
        val ch = ChannelEntity(
            channelId = "ch_1",
            sourceId = "src_1",
            streamRef = "https://example.invalid/1.ts",
            tvgId = "ch1",
            tvgIdLower = "ch1",
            tvgName = "Movie Net",
            title = "Movie Net",
            rawGroup = "Movies",
            bucket = "MOVIES",
            visibility = "VISIBLE",
            channelNumber = 1,
            logoUrl = "",
            callSign = "",
            network = "",
            canonicalKey = "movienet",
            secondaryNetworkKey = "",
            fpsTier = 0,
            heightPx = 0,
            hasCatchup = false,
            catchupType = "",
            catchupDays = 0,
            catchupSource = "",
            streamUserAgent = "",
            streamReferer = "",
            normBlob = "movie net",
            paddedBlob = " movie net ",
            sortOrder = 0,
        )
        val upcoming = EpgSearchResult(
            channel = ch,
            program = EpgProgramEntity(
                tvgIdLower = "ch1",
                title = "Inception",
                description = "",
                startEpochSec = 2_000L,
                endEpochSec = 5_000L,
                category = "Movie",
                sourceId = "src_1",
            ),
        )
        assertNull(DeepLinkAndSearchRouter.selectLiveGuideMatch(listOf(upcoming), nowSec = 1_500L))
        assertNull(DeepLinkAndSearchRouter.selectLiveGuideMatch(listOf(upcoming), nowSec = 5_000L))
        assertEquals(upcoming, DeepLinkAndSearchRouter.selectLiveGuideMatch(listOf(upcoming), nowSec = 2_000L))
        assertEquals(upcoming, DeepLinkAndSearchRouter.selectLiveGuideMatch(listOf(upcoming), nowSec = 4_999L))
    }

    // ---- M120: Cold-start Assistant readiness waits for DB catalog and hydrated credentials ----

    @Test
    fun m120_voiceSearchReadinessWaitsForFullDbCatalogAndStartupCredentials() {
        val plexEnabledCold = MainUiState(
            modulesConfigured = true,
            enabledModules = EnabledAppModules(iptvLive = true, plex = true),
            hasLoadedCatalog = false,
            catalogFromDatabase = false,
            startupCredentialsHydrated = false,
        )
        // Even though showOnDemandTab is true from prefs alone, cold start is NOT ready yet.
        assertFalse(DeepLinkAndSearchRouter.isCatalogReadyForVoiceSearch(plexEnabledCold, preferVod = false))
        assertFalse(DeepLinkAndSearchRouter.isCatalogReadyForVoiceSearch(plexEnabledCold, preferVod = true))

        // Startup cache sets hasLoadedCatalog = true but NOT catalogFromDatabase.
        val startupCacheOnly = plexEnabledCold.copy(hasLoadedCatalog = true, startupCredentialsHydrated = true)
        assertFalse(DeepLinkAndSearchRouter.isCatalogReadyForVoiceSearch(startupCacheOnly, preferVod = false))
        assertTrue(DeepLinkAndSearchRouter.isCatalogReadyForVoiceSearch(startupCacheOnly, preferVod = true))

        // Once both full Room projection and startup credentials are ready, both live and VOD are ready.
        val fullyReady = startupCacheOnly.copy(catalogFromDatabase = true)
        assertTrue(DeepLinkAndSearchRouter.isCatalogReadyForVoiceSearch(fullyReady, preferVod = false))
        assertTrue(DeepLinkAndSearchRouter.isCatalogReadyForVoiceSearch(fullyReady, preferVod = true))
    }

    // ---- M47: External player return position guard ----

    @Test
    fun retainedExternalReturnMatchesOnlyItsOriginalAccountSessionAndItem() {
        val state = MainUiState()
        val target = ActivePlaybackTarget.JellyfinItemTarget(
            item = com.dialbird.app.jellyfin.JellyfinItem(id = "video", name = "Movie", type = "Movie"),
            plan = com.dialbird.app.jellyfin.JellyfinPlaybackPlan(
                itemId = "video", mediaSourceId = "source", playSessionId = "session",
                directPlayUrl = "https://example.invalid/media", authHeaderValue = "transient-header",
            ),
        )
        val snapshot = requireNotNull(DeepLinkAndSearchRouter.ExternalPlayerTargetSnapshot.capture(target, state))
            .copy(launchPositionMs = 600L, launchedAtElapsedMs = 900L)
        assertTrue(snapshot.matches(target.copy(plan = target.plan.copy(directPlayUrl = "")), state))
        val encoded = snapshot.encode()
        assertEquals(snapshot, DeepLinkAndSearchRouter.ExternalPlayerTargetSnapshot.decode(encoded))
        assertFalse(encoded.contains("transient-header"))
        assertFalse(encoded.contains("example.invalid"))
        assertFalse(snapshot.toString().contains("transient-header"))
        assertFalse(snapshot.toString().contains("example.invalid"))
        assertFalse(snapshot.matches(target.copy(plan = target.plan.copy(playSessionId = "new")), state))
        assertFalse(snapshot.matches(target, state.copy(jellyfin = state.jellyfin.copy(userId = "other"))))
        assertFalse(snapshot.matches(target, state.copy(activeProfile = state.activeProfile.copy(id = "other"))))
    }

    @Test
    fun m47_externalPlayerReturnPositionGuardProtectsDeepResumePointFromShortReset() {
        val fortyMin = 40L * 60_000L
        val twoMin = 2L * 60_000L
        // Short external session returning 2 min after launching at 40 min must be rejected.
        assertFalse(
            DeepLinkAndSearchRouter.shouldAcceptExternalPlayerReturnPosition(
                launchPositionMs = fortyMin,
                returnedPositionMs = twoMin,
                completed = false,
                sessionDurationMs = 90_000L,
            ),
        )
        // Advancing past launch position is accepted.
        assertTrue(
            DeepLinkAndSearchRouter.shouldAcceptExternalPlayerReturnPosition(
                launchPositionMs = fortyMin,
                returnedPositionMs = fortyMin + twoMin,
                completed = false,
                sessionDurationMs = 90_000L,
            ),
        )
        // Explicit completion is always accepted.
        assertTrue(
            DeepLinkAndSearchRouter.shouldAcceptExternalPlayerReturnPosition(
                launchPositionMs = fortyMin,
                returnedPositionMs = twoMin,
                completed = true,
                sessionDurationMs = 90_000L,
            ),
        )
        // Long intentional rewind session (>= 5 min) is accepted.
        assertTrue(
            DeepLinkAndSearchRouter.shouldAcceptExternalPlayerReturnPosition(
                launchPositionMs = fortyMin,
                returnedPositionMs = 15L * 60_000L,
                completed = false,
                sessionDurationMs = 10L * 60_000L,
            ),
        )
    }

    // ---- M55: Multi-part Plex Cast title-time timeline & local-time seek conversion ----

    @Test
    fun m55_multiPartPlexCastTimelineReportsWholeTitleTimeAndNeverScrobblesAfterPart1() {
        val part1 = PlexPartSpan(mediaId = 1L, partId = 10L, startMs = 0L, durationMs = 3_600_000L, totalMs = 7_200_000L)
        val part2 = PlexPartSpan(mediaId = 1L, partId = 20L, startMs = 3_600_000L, durationMs = 3_600_000L, totalMs = 7_200_000L)

        // Finishing Part 1 reports 3_600_000 / 7_200_000 (50%), NOT 100%.
        val (p1Pos, p1Dur) = AndroidCastBridge.computePlexCastTimelineReport(
            span = part1,
            receiverPosMs = 3_600_000L,
            receiverDurMs = 3_600_000L,
            fallbackDurMs = 3_600_000L,
            markCompleted = false,
        )
        assertEquals(3_600_000L, p1Pos)
        assertEquals(7_200_000L, p1Dur)

        // Part 2 at 10 min local reports 70 min / 120 min title time.
        val (p2Pos, p2Dur) = AndroidCastBridge.computePlexCastTimelineReport(
            span = part2,
            receiverPosMs = 600_000L,
            receiverDurMs = 3_600_000L,
            fallbackDurMs = 3_600_000L,
            markCompleted = false,
        )
        assertEquals(4_200_000L, p2Pos)
        assertEquals(7_200_000L, p2Dur)

        // Part 2 localTime conversion for a 70-min title resume point produces 10 min local offset.
        assertEquals(600_000L, part2.localTime(4_200_000L))
    }

    // ---- M54 / M145 / M180: Cast resume preserves rich in-memory target, clears stale pending, clears stale ref ----

    private class FakeUi(initial: MainUiState = MainUiState()) : UiStateAccess {
        val flow = MutableStateFlow(initial)
        override val value: MainUiState get() = flow.value
        override fun update(transform: (MainUiState) -> MainUiState) = flow.update(transform)
    }

    private class FakeDevice : CastDevice {
        val stateFlow = MutableStateFlow(CastSessionUiState(isSupported = true))
        val progressFlow = MutableStateFlow(CastPlaybackProgress())
        override val state: StateFlow<CastSessionUiState> get() = stateFlow
        override val progress: StateFlow<CastPlaybackProgress> get() = progressFlow
        override var onSessionConnected: ((String, Boolean) -> Unit)? = null
        override var onSessionDisconnected: ((Long, Long) -> Unit)? = null
        override var onMediaError: ((CastErrorReason) -> Unit)? = null
        override var onMediaEnded: (() -> Unit)? = null
        override var onMediaCanceled: ((Long, Long) -> Unit)? = null
        override var onRemoteMediaHydrated: ((CastTargetRef?) -> Unit)? = null
        override var onInitializedWithoutConnectedSession: (() -> Unit)? = null

        var remoteRef: CastTargetRef? = null
        var remoteHash: String? = null
        var sessionId: String? = "sid-1"
        var activeRemoteMedia = false
        var initCount = 0

        override fun currentRemoteTargetRef(): CastTargetRef? = remoteRef
        override fun currentRemoteContentHash(): String? = remoteHash
        override fun isRemoteMediaIdle(): Boolean = !activeRemoteMedia
        override fun isAwaitingResumeHydration(): Boolean = false
        override fun currentSessionId(): String? = sessionId
        override fun checkSupportWithoutInit(isTvDevice: Boolean): Boolean = true
        override fun initializeIfAllowed(isTvDevice: Boolean) { initCount++ }
        override fun hasActiveRemoteMedia(): Boolean = activeRemoteMedia
        override fun load(payload: CastMediaPayload): Boolean = true
        override fun togglePlayPause() = Unit
        override fun seekRelative(deltaMs: Long) = Unit
        override fun seekTo(positionMs: Long) = Unit
        override fun setVolume(volume: Double) = Unit
        override fun adjustVolume(delta: Double) = Unit
        override fun toggleMute() = Unit
        override fun stopRemoteMedia() = Unit
        override fun disconnect(stopCasting: Boolean, notifyDisconnected: Boolean) {
            stateFlow.value = stateFlow.value.copy(connectionState = CastConnectionState.DISCONNECTED)
        }
        override fun handleVolumeKeyEvent(event: KeyEvent): Boolean = false
        override fun showRoutePicker(activity: FragmentActivity, isDarkPalette: Boolean) = Unit
        override fun release() = Unit
    }

    private class FakePrefs : CastPrefs {
        var sessionId: String? = null
        var refJson: String? = null
        var clearCount = 0
        override fun lastCastSessionId(): String? = sessionId
        override fun lastCastRefJson(): String? = refJson
        override fun clearLastCastRef() {
            clearCount++
            sessionId = null
            refJson = null
        }
        override fun putLastCastRef(json: String, sessionId: String) {
            this.refJson = json
            this.sessionId = sessionId
        }
        override fun isCastWarningAcknowledged(scopeKey: String): Boolean = true
        override fun acknowledgeCastWarning(scopeKey: String) = Unit
    }

    private class StubCastHost : CastHost {
        override fun isTargetAllowedByHost(target: ActivePlaybackTarget, rules: ParentRules) = true
        var advancedToNextPartMs: Long? = null
        var lastPersistMarkCompleted: Boolean? = null
        override fun isHostForeground(): Boolean = true
        override fun stopGuidePreview() = Unit
        override fun releaseMultiViewPlayers() = Unit
        override fun requestCastForTarget(target: ActivePlaybackTarget, startPositionMs: Long) = Unit
        override fun executeCastTarget(target: ActivePlaybackTarget, startPositionMs: Long) = Unit
        override fun commitCastSinglePlayerState(target: ActivePlaybackTarget, recordRecents: Boolean) = Unit
        override fun persistCastNonLiveProgress(markCompleted: Boolean, overridePosMs: Long?, overrideDurMs: Long?, includeJellyfin: Boolean) {
            lastPersistMarkCompleted = markCompleted
        }
        override fun stopActiveJellyfinSessionIfNeeded(target: ActivePlaybackTarget?, posMs: Long?, isPaused: Boolean) = Unit
        override fun resumeSinglePlayerIfPaused() = Unit
        override fun clearSleepTimer() = Unit
        override fun selectSection(section: NavSection) = Unit
        override fun allowsChannelWithPrefs(channel: ChannelEntity, rules: ParentRules, channelPrefs: Map<String, ChannelPrefEntity>): Boolean = true
        override fun updateScoreAlertPolling() = Unit
        override fun hasSlot0(): Boolean = false
        override fun hasActivePlayback(): Boolean = false
        override fun rawEnabledChannelsById(): Map<String, ChannelEntity> = emptyMap()
        override fun enabledChannelsById(): Map<String, ChannelEntity> = emptyMap()
        override fun rawReplays(): List<SportsReplayEntity> = emptyList()
        override fun findResidentIptvVodMatch(st: MainUiState, itemId: String): Pair<VodCatalogItem, VodEpisodeItem?>? = null
        override fun advanceCastToNextPlexPart(target: ActivePlaybackTarget.PlexItemTarget, nextTitleStartMs: Long): Boolean {
            advancedToNextPartMs = nextTitleStartMs
            return true
        }
    }

    private class StubPlaybackHost : PlaybackHost {
        override val activeTarget: ActivePlaybackTarget? get() = null
        override fun slot0PositionMs(): Long? = null
        override fun isSinglePlayerOpen(): Boolean = false
        override fun closeSinglePlayer() = Unit
        override fun openChannelInSinglePlayer(channel: ChannelEntity, gameId: String?) = Unit
        override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) = Unit
    }

    private object StubStrings : Strings {
        override fun str(key: VmStringKey, vararg args: Any): String = key.name
        override fun quantity(key: VmPluralKey, count: Int, vararg args: Any): String = key.name
    }

    @Test
    fun m54_m55_m180_castResumeKeepsRichTargetPart1AdvancesAndNoSessionClearsStaleRef() = runTest(dispatcher) {
        val parent = CoroutineScope(SupervisorJob() + dispatcher)
        val ui = FakeUi(MainUiState(isTvDevice = false, hasLoadedCatalog = true))
        val device = FakeDevice()
        val prefs = FakePrefs()
        val host = StubCastHost()
        val controller = CastSessionController(
            parent = parent,
            ui = ui,
            host = host,
            playback = StubPlaybackHost(),
            castController = device,
            prefs = prefs,
            toasts = com.dialbird.app.vm.ToastController(parent, dispatcher),
            strings = StubStrings,
            castProgressIntervalMs = 0L,
            castLease = CastLease(StreamCapacity()),
        )
        try {
            controller.wireCastControllerIfNeeded()

            // M180: Stale persisted ref is cleared when CastContext initializes with no connected session.
            prefs.putLastCastRef("""{"type":"live"}""", "old-sid")
            device.onInitializedWithoutConnectedSession?.invoke()
            assertEquals("old-sid", prefs.lastCastSessionId())
            testScheduler.advanceTimeBy(30_001L)
            assertNull(prefs.lastCastSessionId())
            assertNull(prefs.lastCastRefJson())
            assertTrue(prefs.clearCount >= 1)

            // M54: Wi-Fi blip resume keeps rich Jellyfin in-memory target instead of stubbing playSessionId.
            val richJf = ActivePlaybackTarget.JellyfinItemTarget(
                item = JellyfinItem(id = "jf-1", name = "Test Film", type = "Movie"),
                plan = JellyfinPlaybackPlan(
                    itemId = "jf-1",
                    mediaSourceId = "ms-real-123",
                    playSessionId = "ps-real-456",
                    directPlayUrl = "https://jf.lan/Videos/jf-1/stream",
                    allowPrivateLan = true,
                ),
            )
            val ref = CastTargetRef(
                type = "jellyfin",
                vodItemId = "jf-1",
                loadNonce = "nonce-1",
                contentHash = "hash-1",
            )
            device.stateFlow.value = CastSessionUiState(isSupported = true, connectionState = CastConnectionState.CONNECTED)
            device.activeRemoteMedia = true
            device.remoteRef = ref
            device.remoteHash = "hash-1"
            controller.updateActiveCastTarget(richJf, ref)
            runCurrent()

            device.onSessionConnected?.invoke("Living Room TV", true)
            runCurrent()
            assertSame(richJf, controller.activeCastTarget)
            assertEquals("ps-real-456", (controller.activeCastTarget as ActivePlaybackTarget.JellyfinItemTarget).plan.playSessionId)

            // M55: Ending Part 1 of a multi-part Plex movie advances to Part 2 without marking watched.
            val plexMulti = ActivePlaybackTarget.PlexItemTarget(
                item = PlexMediaItem(ratingKey = "99", key = "/library/metadata/99", type = "movie", title = "Epic"),
                plan = PlexPlaybackPlan(
                    ratingKey = "99",
                    sessionIdentifier = "px-sess-1",
                    playbackMode = PlexPlaybackMode.AUTO,
                    routeTier = PlexRouteTier.LAN_HTTP,
                    primaryUrl = "https://plex.lan/part1.mkv",
                    partSpan = PlexPartSpan(mediaId = 1L, partId = 10L, startMs = 0L, durationMs = 3_600_000L, totalMs = 7_200_000L),
                ),
            )
            controller.updateActiveCastTarget(plexMulti, CastTargetRef(type = "plex", vodItemId = "99", loadNonce = "n2", contentHash = "h2"))
            device.onMediaEnded?.invoke()
            assertEquals(false, host.lastPersistMarkCompleted)
            assertEquals(3_600_000L, host.advancedToNextPartMs)
            assertNotNull(controller.activeCastTarget)
        } finally {
            controller.onCleared()
            parent.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }
}
