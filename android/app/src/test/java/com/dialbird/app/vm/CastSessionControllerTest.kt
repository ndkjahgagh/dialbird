package com.dialbird.app.vm

import android.view.KeyEvent
import androidx.fragment.app.FragmentActivity
import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.cast.CastConnectionState
import com.dialbird.app.cast.CastErrorReason
import com.dialbird.app.cast.CastLease
import com.dialbird.app.cast.CastMediaPayload
import com.dialbird.app.cast.CastPlaybackProgress
import com.dialbird.app.cast.CastSessionUiState
import com.dialbird.app.cast.CastTargetRef
import com.dialbird.app.cast.UnattendedCastSession
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.sync.PlaybackActivityGate
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinPlaybackPlan
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.StreamCapacity
import com.dialbird.app.vm.core.CastDevice
import com.dialbird.app.vm.core.CastPrefs
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.VmPluralKey
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.core.UiStateAccess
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
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CastSessionControllerTest {
    private val dispatcher = StandardTestDispatcher()
    private val trackedEnvs = mutableListOf<Env>()

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() {
        for (e in trackedEnvs) {
            runCatching { e.cast.onCleared() }
            runCatching { e.parent.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
        }
        trackedEnvs.clear()
        Dispatchers.resetMain()
        PlaybackActivityGate.resetForTests()
        com.dialbird.app.player.ViewerTransport.resetForTests()
    }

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

        var remoteRef: CastTargetRef? = null
        var remoteHash: String? = null
        var idle = false
        var awaitingHydration = false
        var sessionId: String? = "sid-1"
        var deviceId: String? = "cast-dev-1"
        var activeRemoteMedia = false
        val calls = mutableListOf<String>()

        fun connect(devId: String = deviceId.orEmpty(), devName: String = stateFlow.value.deviceName.ifBlank { "Living Room TV" }) {
            deviceId = devId.ifBlank { null }
            stateFlow.value = stateFlow.value.copy(
                connectionState = CastConnectionState.CONNECTED,
                deviceName = devName,
                deviceId = devId,
            )
        }

        override fun currentRemoteTargetRef() = remoteRef
        override fun currentRemoteContentHash() = remoteHash
        override fun isRemoteMediaIdle() = idle
        override fun isAwaitingResumeHydration() = awaitingHydration
        override fun currentSessionId() = sessionId
        override fun currentDeviceId() = deviceId
        override fun initializeIfAllowed(isTvDevice: Boolean) { calls += "init" }
        override fun hasActiveRemoteMedia() = activeRemoteMedia
        override fun load(payload: CastMediaPayload): Boolean { calls += "load"; return true }
        override fun togglePlayPause() { calls += "toggle" }
        override fun seekRelative(deltaMs: Long) { calls += "seekRel:$deltaMs" }
        override fun seekTo(positionMs: Long) { calls += "seekTo:$positionMs" }
        override fun setVolume(volume: Double) { calls += "vol:$volume" }
        override fun adjustVolume(delta: Double) { calls += "adjVol:$delta" }
        override fun toggleMute() { calls += "mute" }
        override fun stopRemoteMedia() { calls += "stopRemote" }
        override fun disconnect(stopCasting: Boolean, notifyDisconnected: Boolean) {
            calls += "disconnect:$stopCasting:$notifyDisconnected"
            stateFlow.value = stateFlow.value.copy(connectionState = CastConnectionState.DISCONNECTED)
        }
        override fun handleVolumeKeyEvent(event: KeyEvent): Boolean = true
        override fun showRoutePicker(activity: FragmentActivity, isDarkPalette: Boolean) { calls += "picker" }
        var unattendedFinished: ((Boolean) -> Unit)? = null
        var unattendedEnds = 0
        var supportsUnattended = false
        override fun watchUnattended(ref: CastTargetRef, onFinished: (sessionEnded: Boolean) -> Unit): UnattendedCastSession? {
            if (!supportsUnattended) return null
            unattendedFinished = onFinished
            return object : UnattendedCastSession {
                override fun end() { unattendedEnds++ }
                override fun close() { calls += "closeUnattended" }
            }
        }
        override fun release() { calls += "release" }
    }

    private class FakePrefs : CastPrefs {
        var sid: String? = null
        var json: String? = null
        val scopedAcks = LinkedHashSet<String>()
        val ack: Boolean get() = scopedAcks.isNotEmpty()
        override fun lastCastSessionId() = sid
        override fun lastCastRefJson() = json
        override fun clearLastCastRef() { sid = null; json = null }
        override fun putLastCastRef(json: String, sessionId: String) { this.json = json; sid = sessionId }
        override fun isCastWarningAcknowledged(scopeKey: String) = scopeKey in scopedAcks
        override fun acknowledgeCastWarning(scopeKey: String) { scopedAcks += scopeKey }
    }

    private class FakeHost : CastHost {
        var foreground = true
        val events = mutableListOf<String>()
        val requested = mutableListOf<Pair<ActivePlaybackTarget, Long>>()
        val executed = mutableListOf<Pair<ActivePlaybackTarget, Long>>()
        val committed = mutableListOf<ActivePlaybackTarget>()
        val progressCalls = mutableListOf<String>()
        val jellyfinStops = mutableListOf<Pair<ActivePlaybackTarget?, Long?>>()
        val sections = mutableListOf<NavSection>()
        var slot0 = false
        var activePlayback = false
        var channels: Map<String, ChannelEntity> = emptyMap()
        var replays: List<SportsReplayEntity> = emptyList()
        var residentVod: Pair<VodCatalogItem, VodEpisodeItem?>? = null
        var blockedChannelIds: Set<String> = emptySet()
        var allowReplay = true
        override fun isTargetAllowedByHost(target: ActivePlaybackTarget, rules: ParentRules): Boolean =
            if (target is ActivePlaybackTarget.LiveChannel) target.channel.channelId !in blockedChannelIds
            else allowReplay && !(rules.restricted && rules.lockReplays)

        override fun isHostForeground() = foreground
        override fun stopGuidePreview() { events += "stopGuidePreview" }
        override fun releaseMultiViewPlayers() { events += "releaseMultiView" }
        override fun requestCastForTarget(target: ActivePlaybackTarget, startPositionMs: Long) { requested += target to startPositionMs }
        override fun executeCastTarget(target: ActivePlaybackTarget, startPositionMs: Long) { executed += target to startPositionMs }
        override fun commitCastSinglePlayerState(target: ActivePlaybackTarget, recordRecents: Boolean) { committed += target }
        override fun persistCastNonLiveProgress(markCompleted: Boolean, overridePosMs: Long?, overrideDurMs: Long?, includeJellyfin: Boolean) {
            progressCalls += "$markCompleted:$overridePosMs:$overrideDurMs:$includeJellyfin"
        }
        override fun stopActiveJellyfinSessionIfNeeded(target: ActivePlaybackTarget?, posMs: Long?, isPaused: Boolean) {
            jellyfinStops += target to posMs
        }
        override fun resumeSinglePlayerIfPaused() { events += "resume" }
        override fun clearSleepTimer() { events += "clearSleep" }
        override fun selectSection(section: NavSection) { sections += section }
        override fun allowsChannelWithPrefs(channel: ChannelEntity, rules: ParentRules, channelPrefs: Map<String, ChannelPrefEntity>) =
            channel.channelId !in blockedChannelIds
        override fun updateScoreAlertPolling() { events += "scorePoll" }
        override fun hasSlot0() = slot0
        override fun hasActivePlayback() = activePlayback
        override fun rawEnabledChannelsById() = channels
        override fun enabledChannelsById() = channels
        override fun rawReplays() = replays
        override fun findResidentIptvVodMatch(st: MainUiState, itemId: String): Pair<VodCatalogItem, VodEpisodeItem?>? = residentVod
    }

    private class FakePlayback(private val ui: FakeUi) : PlaybackHost {
        override var activeTarget: ActivePlaybackTarget? = null
        var closes = 0
        var slot0Pos: Long? = null
        override fun isSinglePlayerOpen() = ui.value.singlePlayer.isSinglePlayerOpen
        override fun closeSinglePlayer() {
            closes++
            ui.update { it.copy(singlePlayer = ActivePlaybackState()) }
        }
        override fun openChannelInSinglePlayer(channel: ChannelEntity, gameId: String?) = Unit
        override fun slot0PositionMs(): Long? = slot0Pos
        override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) = Unit
    }

    private object FakeStrings : Strings {
        override fun str(key: VmStringKey, vararg args: Any) = if (args.isEmpty()) "${key.name}" else "${key.name}:${args.joinToString(",")}"
        override fun quantity(key: VmPluralKey, count: Int, vararg args: Any) = "${key.name}#$count"
    }

    private class Env(
        val ui: FakeUi,
        val host: FakeHost,
        val playback: FakePlayback,
        val device: FakeDevice,
        val prefs: FakePrefs,
        val toasts: ToastController,
        val cast: CastSessionController,
        val parent: CoroutineScope,
    )

    private fun TestScope.env(
        initial: MainUiState = MainUiState(),
        tv: Boolean = false,
        prefs: FakePrefs = FakePrefs(),
        castLease: CastLease = CastLease(StreamCapacity()),
    ): Env {
        val parent = CoroutineScope(SupervisorJob(backgroundScope.coroutineContext[kotlinx.coroutines.Job]) + dispatcher)
        val ui = FakeUi(initial.copy(isTvDevice = tv))
        val host = FakeHost()
        val playback = FakePlayback(ui)
        val device = FakeDevice()
        val toasts = ToastController(parent, mainImmediate = dispatcher)
        val cast = CastSessionController(
            parent = parent,
            ui = ui,
            host = host,
            playback = playback,
            castController = device,
            prefs = prefs,
            toasts = toasts,
            strings = FakeStrings,
            castLease = castLease,
        )
        return Env(ui, host, playback, device, prefs, toasts, cast, parent).also { trackedEnvs.add(it) }
    }

    private fun channel(id: String = "c1", source: String = "s1") =
        ChannelEntity(channelId = id, sourceId = source, streamRef = "ref-$id", title = "Title $id")

    private fun live(ch: ChannelEntity = channel()) = ActivePlaybackTarget.LiveChannel(ch, emptyList(), 0, null, null)

    private fun replay(id: String = "r1") = ActivePlaybackTarget.ReplayVod(
        SportsReplayEntity(replayId = id, sourceId = "s1", categoryName = "Cat", title = "Replay", streamRef = "x"),
        gameId = null,
        originTeamKey = null,
    )

    private fun jellyfin(id: String = "j1") = ActivePlaybackTarget.JellyfinItemTarget(
        item = JellyfinItem(id = id, name = "Movie", type = "Movie"),
        plan = JellyfinPlaybackPlan(itemId = id, mediaSourceId = "", playSessionId = "", directPlayUrl = ""),
    )

    private val restricted = ParentRules(enabled = true, unlocked = false, lockReplays = true)

    @Test
    fun wiringCollectsStateIntoUiAndIsIdempotent() = runTest(dispatcher) {
        val e = env()
        e.cast.wireCastControllerIfNeeded()
        val first = e.device.onSessionConnected
        e.cast.wireCastControllerIfNeeded()
        assertSame(first, e.device.onSessionConnected)
        runCurrent()
        e.device.connect()
        runCurrent()
        assertTrue(e.ui.value.cast.isConnected)
        assertTrue(PlaybackActivityGate.isPlaybackActiveNow())
        e.device.stateFlow.value = CastSessionUiState()
        runCurrent()
        assertFalse(e.ui.value.cast.isConnected)
        e.parent.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
    }

    @Test
    fun sessionConnectedWithPendingTargetRequestsCastAndClearsPending() = runTest(dispatcher) {
        val e = env()
        e.cast.wireCastControllerIfNeeded()
        val pending = live()
        e.cast.pendingCastTarget = pending
        e.cast.pendingCastStartPosMs = 1234L
        e.device.connect()
        e.device.onSessionConnected!!.invoke("TV", false)
        assertEquals(listOf("stopGuidePreview", "releaseMultiView"), e.host.events)
        assertTrue(e.ui.value.cast.isConnected)
        assertEquals(listOf(pending to 1234L), e.host.requested)
        assertNull(e.cast.pendingCastTarget)
        assertEquals(0L, e.cast.pendingCastStartPosMs)
        e.parent.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
    }

    @Test
    fun sessionConnectedHandsOffOpenLocalTargetWithSlotPosition() = runTest(dispatcher) {
        val e = env(MainUiState(singlePlayer = ActivePlaybackState(isSinglePlayerOpen = true)))
        e.cast.wireCastControllerIfNeeded()
        val rep = replay()
        e.playback.activeTarget = rep
        e.playback.slot0Pos = 5_000L
        e.device.onSessionConnected!!.invoke("TV", false)
        assertEquals(listOf<Pair<ActivePlaybackTarget, Long>>(rep to 5_000L), e.host.requested)

        // A live target always starts at 0, and a non-positive slot position falls back to 0.
        e.host.requested.clear()
        val ch = live()
        e.playback.activeTarget = ch
        e.device.onSessionConnected!!.invoke("TV", false)
        assertEquals(listOf<Pair<ActivePlaybackTarget, Long>>(ch to 0L), e.host.requested)
        e.host.requested.clear()
        e.playback.activeTarget = rep
        e.playback.slot0Pos = 0L
        e.device.onSessionConnected!!.invoke("TV", false)
        assertEquals(listOf<Pair<ActivePlaybackTarget, Long>>(rep to 0L), e.host.requested)
        e.parent.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
    }

    @Test
    fun sessionConnectedWithNothingToCastToastsDeviceName() = runTest(dispatcher) {
        val e = env()
        e.cast.wireCastControllerIfNeeded()
        e.device.onSessionConnected!!.invoke("Living Room", false)
        runCurrent()
        assertEquals("${VmStringKey.CAST_CONNECTED_TOAST}:Living Room", e.toasts.state.value?.message)
        e.parent.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
    }

    @Test
    fun sessionConnectedUnderParentalLockCancelsAndClearsResumeRef() = runTest(dispatcher) {
        val e = env(MainUiState(parent = restricted))
        e.cast.wireCastControllerIfNeeded()
        e.prefs.sid = "sid-1"; e.prefs.json = "{}"
        e.cast.pendingCastTarget = live()
        e.device.connect()
        e.device.onSessionConnected!!.invoke("TV", true)
        assertNull(e.prefs.json)
        assertNull(e.cast.pendingCastTarget)
        assertTrue(e.device.calls.contains("disconnect:false:false"))
        assertTrue(e.host.requested.isEmpty())
        runCurrent()
        assertEquals("${VmStringKey.PARENTAL_ACCESS_REQUIRED}", e.toasts.state.value?.message)
        e.parent.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
    }

    @Test
    fun resumeAwaitingHydrationWithPersistedRefWaits() = runTest(dispatcher) {
        val e = env()
        e.cast.wireCastControllerIfNeeded()
        e.cast.persistActiveCastRef(CastTargetRef(type = "live", channelId = "c1", sourceId = "s1"))
        e.device.awaitingHydration = true
        e.cast.pendingCastTarget = live()
        e.device.connect()
        e.device.onSessionConnected!!.invoke("TV", true)
        assertNull(e.cast.pendingCastTarget)
        assertTrue(e.host.requested.isEmpty())
        assertEquals("sid-1", e.prefs.sid)
        e.parent.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
    }

    @Test
    fun idleReceiverDoesNotRecastTheLastMovieWithoutALocalPlayer() = runTest(dispatcher) {
        val e = env(MainUiState(singlePlayer = ActivePlaybackState(isSinglePlayerOpen = true)))
        e.cast.wireCastControllerIfNeeded()
        e.playback.activeTarget = replay()
        e.device.connect()
        e.device.onSessionConnected!!.invoke("TV", true)
        assertTrue(e.host.requested.isEmpty())
        assertEquals(1, e.playback.closes)
        e.parent.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
    }

    @Test
    fun resumeWithIdleRemoteMediaClearsPersistedRef() = runTest(dispatcher) {
        val e = env()
        e.cast.wireCastControllerIfNeeded()
        e.cast.persistActiveCastRef(CastTargetRef(type = "live", channelId = "c1"))
        e.device.activeRemoteMedia = true
        e.device.idle = true
        e.device.connect()
        e.device.onSessionConnected!!.invoke("TV", true)
        assertNull(e.cast.activeCastTarget)
        assertNull(e.prefs.json)
        e.parent.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
    }

    @Test
    fun restartedSenderRestoresPlexPartWithoutCompletingTheTitle() = runTest(dispatcher) {
        val initial = MainUiState()
        val e = env(initial.copy(
            enabledModules = initial.enabledModules.copy(plex = true),
            plex = initial.plex.copy(isConfigured = true, serverMachineId = "server", activeHomeUserUuid = "home"),
        ))
        e.cast.wireCastControllerIfNeeded()
        e.device.connect()
        e.device.remoteHash = "hash"
        val span = com.dialbird.app.plex.PlexPartSpan(1L, 2L, 600_000L, 900_000L, 2_400_000L)
        val saved = CastTargetRef(
            type = "plex", sourceId = "plex", vodItemId = "101", loadNonce = "nonce", contentHash = "hash",
            localOwnerProfileId = initial.activeProfile.id,
            localPlexPosition = com.dialbird.app.cast.CastPlexPosition("server", "home", 2L, span),
        )
        e.cast.persistActiveCastRef(saved)
        val wire = saved.receiverRef()
        assertNull(wire.localPlexPosition)
        assertNull(wire.copy(loadNonce = "other").withVerifiedLocalData(saved).localPlexPosition)
        assertFalse(saved.localPlexPosition!!.isValidFor("other-server", "home"))
        e.device.onRemoteMediaHydrated!!.invoke(wire)
        val resumed = e.cast.activeCastTarget as ActivePlaybackTarget.PlexItemTarget
        assertEquals(900_000L, resumed.plan.partSpan?.titleTime(300_000L))
        e.device.onMediaEnded!!.invoke()
        assertTrue(e.host.progressCalls.isNotEmpty())
        assertTrue(e.host.progressCalls.none { it.startsWith("true:") })
    }

    @Test
    fun restartedCatchupUsesTheProviderWindowAndPrefersAnUpdatedGuide() = runTest(dispatcher) {
        val e = env()
        val ch = channel()
        e.host.channels = mapOf(ch.channelId to ch)
        e.cast.wireCastControllerIfNeeded()
        e.device.connect()
        e.device.remoteHash = "hash"
        val start = 1_700_000_000L
        val saved = CastTargetRef(
            type = "catchup", sourceId = ch.sourceId, channelId = ch.channelId,
            programStartEpochSec = start, loadNonce = "nonce", contentHash = "hash",
            localArchive = com.dialbird.app.cast.CastArchiveWindow(start + 7200L, "archive", "TV-G", 3600L, false),
        )
        e.cast.persistActiveCastRef(saved)
        val wire = saved.receiverRef()
        assertNull(wire.restoreProgram(emptyList(), "", ""))
        assertFalse(wire.toWireMap().containsKey("localArchive"))
        e.device.onRemoteMediaHydrated!!.invoke(wire)
        val resumed = e.cast.activeCastTarget as ActivePlaybackTarget.CatchupProgram
        assertEquals(start + 7200L, resumed.program.providerEndEpochSec())
        assertEquals(start + 3600L, resumed.program.startEpochSec)
        assertEquals("archive", resumed.program.catchupId)
        val guide = resumed.program.copy(startEpochSec = start, endEpochSec = start + 7300L)
        assertSame(guide, saved.restoreProgram(listOf(guide.copy(sourceId = "other"), guide), "", ""))
    }

    @Test
    fun resumeRehydratesLiveTargetAndCommitsWhenPlayerOpen() = runTest(dispatcher) {
        val e = env(MainUiState(singlePlayer = ActivePlaybackState(isSinglePlayerOpen = true)))
        e.cast.wireCastControllerIfNeeded()
        val ch = channel()
        e.host.channels = mapOf(ch.channelId to ch)
        e.device.activeRemoteMedia = true
        e.device.remoteRef = CastTargetRef(type = "live", channelId = ch.channelId, sourceId = ch.sourceId)
        e.device.connect()
        e.device.onSessionConnected!!.invoke("TV", true)
        assertEquals(live(ch), e.cast.activeCastTarget)
        assertEquals(listOf<ActivePlaybackTarget>(live(ch)), e.host.committed)
        assertEquals("sid-1", e.prefs.sid)
        e.cast.onCleared()
        assertTrue(e.device.calls.contains("release"))
        e.parent.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
    }

    @Test
    fun hydrationWithMismatchedHashFallsBackToPersistedRefOrClears() = runTest(dispatcher) {
        val e = env()
        e.cast.wireCastControllerIfNeeded()
        val ch = channel()
        e.host.channels = mapOf(ch.channelId to ch)
        e.device.connect()
        e.device.remoteHash = "hash-b"
        e.cast.persistActiveCastRef(CastTargetRef(type = "live", channelId = "c1", contentHash = "hash-c"))
        assertEquals("sid-1", e.prefs.sid)
        assertTrue(e.prefs.json != null)
        // Neither the stored nor the hydrated identity matches the remote media.
        e.device.onRemoteMediaHydrated!!.invoke(CastTargetRef(type = "live", channelId = "c1", contentHash = "hash-a"))
        assertNull(e.cast.activeCastTarget)
        assertNull(e.prefs.json)
        // A persisted ref for this session with the matching hash is used as the fallback.
        e.cast.persistActiveCastRef(CastTargetRef(type = "live", channelId = "c1", contentHash = "hash-b"))
        e.device.onRemoteMediaHydrated!!.invoke(CastTargetRef(type = "live", channelId = "c1", contentHash = "hash-a"))
        assertEquals(live(ch), e.cast.activeCastTarget)
        e.cast.onCleared()
        e.parent.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
    }

    @Test
    fun unresolvedRefIsDeferredUntilCatalogLoadsThenRehydrated() = runTest(dispatcher) {
        val e = env()
        e.cast.wireCastControllerIfNeeded()
        e.device.connect()
        val ref = CastTargetRef(type = "live", channelId = "c1", sourceId = "s1")
        e.device.onRemoteMediaHydrated!!.invoke(ref)
        assertNull(e.cast.activeCastTarget)
        assertEquals(ref, e.cast.pendingResumedCastRef)
        val ch = channel()
        e.host.channels = mapOf(ch.channelId to ch)
        e.cast.rehydratePendingCastTargetIfNeeded()
        assertNull(e.cast.pendingResumedCastRef)
        assertEquals(live(ch), e.cast.activeCastTarget)
        e.cast.onCleared()

        // Disconnected: the pending ref is just dropped.
        e.cast.pendingResumedCastRef = ref
        e.device.stateFlow.value = CastSessionUiState()
        e.cast.rehydratePendingCastTargetIfNeeded()
        assertNull(e.cast.pendingResumedCastRef)
        e.parent.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
    }

    @Test
    fun restrictedRehydrationOfUnknownOrLockedRefDisconnects() = runTest(dispatcher) {
        val e = env(MainUiState(parent = restricted, hasLoadedCatalog = true))
        e.cast.wireCastControllerIfNeeded()
        e.device.connect()
        e.device.onRemoteMediaHydrated!!.invoke(CastTargetRef(type = "live", channelId = "missing"))
        assertTrue(e.device.calls.contains("disconnect:true:false"))

        e.device.calls.clear()
        e.device.connect()
        e.device.onRemoteMediaHydrated!!.invoke(CastTargetRef(type = "replay", replayId = "r1"))
        assertTrue(e.device.calls.contains("disconnect:true:false"))
        e.parent.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
    }

    @Test
    fun sessionDisconnectedClearsSessionAndClosesIdlePlayer() = runTest(dispatcher) {
        val e = env(MainUiState(singlePlayer = ActivePlaybackState(isSinglePlayerOpen = true), showCastCredentialWarning = true))
        e.cast.wireCastControllerIfNeeded()
        val target = jellyfin()
        e.cast.activeCastTarget = target
        e.cast.pendingCastTarget = live()
        e.cast.pendingCastStartPosMs = 9L
        e.cast.pendingResumedCastRef = CastTargetRef(type = "live")
        e.cast.persistActiveCastRef(CastTargetRef(type = "jellyfin", vodItemId = "j1"))
        e.device.onSessionDisconnected!!.invoke(42_000L, 90_000L)
        assertEquals(listOf("false:42000:90000:false"), e.host.progressCalls)
        assertEquals(listOf<Pair<ActivePlaybackTarget?, Long?>>(target to 42_000L), e.host.jellyfinStops)
        assertNull(e.cast.activeCastTarget)
        assertNull(e.cast.pendingCastTarget)
        assertEquals(0L, e.cast.pendingCastStartPosMs)
        assertNull(e.cast.pendingResumedCastRef)
        assertNull(e.prefs.json)
        assertTrue(e.host.events.contains("clearSleep"))
        assertFalse(e.ui.value.showCastCredentialWarning)
        assertEquals(1, e.playback.closes)
        e.parent.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
    }

    @Test
    fun sessionDisconnectedWithoutCastTargetResumesLocalSlot() = runTest(dispatcher) {
        val e = env(MainUiState(singlePlayer = ActivePlaybackState(isSinglePlayerOpen = true)))
        e.cast.wireCastControllerIfNeeded()
        e.host.slot0 = true
        e.device.onSessionDisconnected!!.invoke(0L, 0L)
        assertTrue(e.host.events.contains("resume"))
        assertEquals(0, e.playback.closes)
        assertEquals(listOf<Pair<ActivePlaybackTarget?, Long?>>(null to null), e.host.jellyfinStops)
        e.parent.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
    }

    @Test
    fun mediaErrorMapsReasonAndDropsTarget() = runTest(dispatcher) {
        val e = env()
        e.cast.wireCastControllerIfNeeded()
        e.cast.activeCastTarget = live()
        e.device.progressFlow.value = CastPlaybackProgress(positionMs = 7L)
        e.device.onMediaError!!.invoke(CastErrorReason.NETWORK_UNREACHABLE)
        assertNull(e.cast.activeCastTarget)
        assertEquals(listOf("false:null:null:false"), e.host.progressCalls)
        runCurrent()
        assertEquals("${VmStringKey.CAST_ERR_NETWORK}", e.toasts.state.value?.message)
        e.device.onMediaError!!.invoke(CastErrorReason.NONE)
        runCurrent()
        assertEquals("${VmStringKey.CAST_ERR_LOAD_FAILED}", e.toasts.state.value?.message)
        assertEquals(1, e.host.progressCalls.size)
        e.parent.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
    }

    @Test
    fun mediaEndedMarksCompletedAndCanceledPersistsOverrides() = runTest(dispatcher) {
        val e = env()
        e.cast.wireCastControllerIfNeeded()
        val target = replay()
        e.cast.activeCastTarget = target
        e.device.progressFlow.value = CastPlaybackProgress(positionMs = 95L, durationMs = 100L)
        e.device.onMediaEnded!!.invoke()
        assertEquals(listOf("true:null:null:false"), e.host.progressCalls)
        assertEquals(listOf<Pair<ActivePlaybackTarget?, Long?>>(target to 100L), e.host.jellyfinStops)
        assertNull(e.cast.activeCastTarget)

        e.host.progressCalls.clear()
        e.device.onMediaCanceled!!.invoke(5L, 50L)
        assertTrue(e.host.progressCalls.isEmpty())
        e.cast.activeCastTarget = target
        e.device.onMediaCanceled!!.invoke(5L, 50L)
        assertEquals(listOf("false:5:50:false"), e.host.progressCalls)
        assertNull(e.cast.activeCastTarget)
        e.parent.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
    }

    @Test
    fun mediaEndedFarFromTheEndKeepsTheRealPosition() = runTest(dispatcher) {
        val e = env()
        e.cast.wireCastControllerIfNeeded()
        val target = replay()
        e.cast.activeCastTarget = target
        e.device.progressFlow.value = CastPlaybackProgress(positionMs = 40L, durationMs = 100L)
        e.device.onMediaEnded!!.invoke()
        assertEquals(listOf("false:40:100:false"), e.host.progressCalls)
        assertEquals(listOf<Pair<ActivePlaybackTarget?, Long?>>(target to 40L), e.host.jellyfinStops)
        assertNull(e.cast.activeCastTarget)

        e.host.progressCalls.clear()
        e.cast.activeCastTarget = target
        e.device.progressFlow.value = CastPlaybackProgress(positionMs = 40L, durationMs = 0L)
        e.device.onMediaEnded!!.invoke()
        assertEquals(listOf("true:null:null:false"), e.host.progressCalls)
        e.parent.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
    }

    @Test
    fun castResumeIgnoresSameItemIdFromAnotherProvider() = runTest(dispatcher) {
        val source = com.dialbird.app.data.db.PlaylistSourceEntity("right", "Right", "m3u", "manual")
        val e = env(MainUiState(iptvVodEnabled = true, sources = listOf(source)))
        val wrong = VodCatalogItem("15", "other", com.dialbird.app.vod.VodKind.MOVIE, "Other title", "", "")
        e.host.residentVod = wrong to null
        e.cast.wireCastControllerIfNeeded()
        e.device.activeRemoteMedia = true
        e.device.connect()
        e.device.onRemoteMediaHydrated!!.invoke(CastTargetRef(type = "vod", sourceId = source.id, vodItemId = "15"))
        val restored = e.cast.activeCastTarget as ActivePlaybackTarget.IptvVodItem
        assertEquals(source.id, restored.item.sourceId)
        assertFalse(restored.item.title == wrong.title)
        e.parent.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
    }

    @Test
    fun persistedRefOnlyLoadsForTheSameSession() = runTest(dispatcher) {
        val e = env()
        val ref = CastTargetRef(type = "replay", sourceId = "s1", replayId = "r1", contentHash = "h")
        e.cast.persistActiveCastRef(ref)
        assertEquals("sid-1", e.prefs.sid)
        assertTrue(e.prefs.json!!.contains("\"replayId\":\"r1\""))
        e.cast.persistActiveCastRef(null)
        assertNull(e.prefs.sid)
        assertNull(e.prefs.json)
        // A null session id is stored as "".
        e.device.sessionId = null
        e.cast.persistActiveCastRef(ref)
        assertEquals("", e.prefs.sid)
    }

    @Test
    fun confirmWarningGuardsThenAcknowledgesAndExecutes() = runTest(dispatcher) {
        val e = env(MainUiState(showCastCredentialWarning = true))
        val target = live()
        e.cast.pendingCastTarget = target
        e.cast.pendingCastStartPosMs = 77L

        e.host.foreground = false
        e.cast.confirmCastCredentialWarning()
        assertSame(target, e.cast.pendingCastTarget)
        e.host.foreground = true

        e.device.connect()
        e.cast.confirmCastCredentialWarning()
        assertTrue(e.cast.hasAcknowledgedCastWarning())
        assertNull(e.cast.pendingCastTarget)
        assertFalse(e.ui.value.showCastCredentialWarning)
        assertEquals(listOf<Pair<ActivePlaybackTarget, Long>>(target to 77L), e.host.executed)
    }

    @Test
    fun confirmWarningUnderParentalLockOrDisallowedTargetCancels() = runTest(dispatcher) {
        val e = env(MainUiState(parent = restricted))
        e.cast.pendingCastTarget = live()
        e.cast.confirmCastCredentialWarning()
        assertNull(e.cast.pendingCastTarget)
        runCurrent()
        assertEquals("${VmStringKey.PARENTAL_ACCESS_REQUIRED}", e.toasts.state.value?.message)
        assertFalse(e.cast.hasAcknowledgedCastWarning())

        val unlockedParent = MainUiState()
        val kids = env(unlockedParent.copy(activeProfile = unlockedParent.activeProfile.copy(isKidsProfile = true)))
        kids.device.connect()
        kids.cast.pendingCastTarget = live()
        kids.cast.confirmCastCredentialWarning()
        assertNull(kids.cast.pendingCastTarget)
        assertFalse(kids.prefs.ack)
        assertTrue(kids.host.executed.isEmpty())

        // Handoff allowed, but the pending target is blocked by the channel rules -> Settings.
        val e2 = env()
        e2.device.connect()
        e2.host.blockedChannelIds = setOf("c1")
        e2.cast.pendingCastTarget = live()
        e2.cast.confirmCastCredentialWarning()
        assertNull(e2.cast.pendingCastTarget)
        assertEquals(listOf(NavSection.SETTINGS), e2.host.sections)
        assertFalse(e2.cast.hasAcknowledgedCastWarning())
        assertTrue(e2.host.executed.isEmpty())
    }

    @Test
    fun warningAckScopedByProfileAndDeviceIdNeverFriendlyNameAndFailsClosedOnBlankDeviceId() = runTest(dispatcher) {
        val e = env(MainUiState(showCastCredentialWarning = true))
        e.device.connect(devId = "chromecast-uuid-1", devName = "Living Room TV")
        assertFalse(e.cast.hasAcknowledgedCastWarning())
        e.cast.acknowledgeCastWarning()
        assertTrue(e.cast.hasAcknowledgedCastWarning())

        // Spoofed receiver advertising the exact same friendlyName with a different deviceId must NOT inherit trust.
        e.device.connect(devId = "rogue-uuid-2", devName = "Living Room TV")
        assertFalse(e.cast.hasAcknowledgedCastWarning())

        // Blank deviceId must fail closed and never persist trust under any fallback key.
        e.device.connect(devId = "", devName = "Living Room TV")
        assertFalse(e.cast.hasAcknowledgedCastWarning())
        val scopesBefore = e.prefs.scopedAcks.toSet()
        e.cast.acknowledgeCastWarning()
        assertEquals(scopesBefore, e.prefs.scopedAcks)
        assertFalse(e.cast.hasAcknowledgedCastWarning())

        // Cross-profile isolation on the exact same deviceId.
        e.device.connect(devId = "chromecast-uuid-1", devName = "Living Room TV")
        assertTrue(e.cast.hasAcknowledgedCastWarning())
        e.ui.update { it.copy(activeProfile = it.activeProfile.copy(id = "profile_other", name = "Other")) }
        assertFalse(e.cast.hasAcknowledgedCastWarning())
    }

    @Test
    fun cancelWarningDisconnectsPendingSessionAndResumesOrClosesLocal() = runTest(dispatcher) {
        val e = env(MainUiState(singlePlayer = ActivePlaybackState(isSinglePlayerOpen = true), showCastCredentialWarning = true))
        e.device.connect()
        e.ui.update { it.copy(cast = e.device.state.value) }
        e.cast.pendingCastTarget = live()
        e.host.slot0 = true
        e.cast.cancelCastCredentialWarning()
        assertNull(e.cast.pendingCastTarget)
        assertFalse(e.ui.value.showCastCredentialWarning)
        assertEquals(listOf("disconnect:false:false"), e.device.calls)
        assertFalse(e.ui.value.cast.isConnected)
        assertTrue(e.host.events.contains("resume"))

        val e2 = env(MainUiState(singlePlayer = ActivePlaybackState(isSinglePlayerOpen = true)))
        e2.device.connect()
        e2.cast.cancelCastCredentialWarning()
        assertEquals(1, e2.playback.closes)

        // With an active cast target the session is left alone.
        val e3 = env()
        e3.device.connect()
        e3.cast.activeCastTarget = live()
        e3.cast.cancelCastCredentialWarning()
        assertTrue(e3.device.calls.isEmpty())
    }

    @Test
    fun transportControlsOnlyActWhileConnected() = runTest(dispatcher) {
        val e = env()
        e.cast.toggleCastPlayPause()
        e.cast.seekCastRelative(10L)
        e.cast.seekCastTo(20L)
        e.cast.adjustCastVolume(0.1)
        e.cast.setCastVolume(0.5)
        e.cast.toggleCastMute()
        assertTrue(e.device.calls.isEmpty())
        e.ui.update { it.copy(cast = CastSessionUiState(connectionState = CastConnectionState.CONNECTED)) }
        e.cast.toggleCastPlayPause()
        e.cast.seekCastRelative(10L)
        e.cast.seekCastTo(20L)
        e.cast.adjustCastVolume(0.1)
        e.cast.setCastVolume(0.5)
        e.cast.toggleCastMute()
        assertEquals(listOf("toggle", "seekRel:10", "seekTo:20", "adjVol:0.1", "vol:0.5", "mute"), e.device.calls)
    }

    @Test
    fun openRemotePlayerCommitsCastTargetOrMirrorsCastMetadata() = runTest(dispatcher) {
        val connected = CastSessionUiState(
            connectionState = CastConnectionState.CONNECTED,
            activeTitle = "Remote",
            activeSubtitle = "Sub",
            isLive = false,
        )
        val e = env(MainUiState(cast = connected))
        val target = replay()
        e.cast.activeCastTarget = target
        e.cast.openCastRemotePlayer()
        assertEquals(listOf<ActivePlaybackTarget>(target), e.host.committed)
        assertEquals(listOf("scorePoll"), e.host.events)

        val e2 = env(MainUiState(cast = connected))
        e2.cast.openCastRemotePlayer()
        val sp = e2.ui.value.singlePlayer
        assertTrue(sp.isSinglePlayerOpen)
        assertEquals("Remote", sp.title)
        assertEquals("Sub", sp.subtitle)
        assertFalse(sp.isLiveStream)

        // TV / not connected / already open: no-op.
        val e3 = env(MainUiState(cast = connected), tv = true)
        e3.cast.openCastRemotePlayer()
        assertTrue(e3.host.events.isEmpty())
    }

    @Test
    fun disconnectCastStopsEverythingAndSyncsState() = runTest(dispatcher) {
        val e = env(MainUiState(singlePlayer = ActivePlaybackState(isSinglePlayerOpen = true), showCastCredentialWarning = true))
        e.device.connect()
        val target = live()
        e.cast.activeCastTarget = target
        e.cast.pendingCastTarget = replay()
        e.cast.persistActiveCastRef(CastTargetRef(type = "live"))
        e.device.progressFlow.value = CastPlaybackProgress(positionMs = 3_000L)
        e.host.activePlayback = true
        e.cast.disconnectCast()
        assertNull(e.cast.activeCastTarget)
        assertNull(e.cast.pendingCastTarget)
        assertNull(e.prefs.json)
        assertEquals(listOf("false:null:null:false"), e.host.progressCalls)
        assertEquals(listOf<Pair<ActivePlaybackTarget?, Long?>>(target to 3_000L), e.host.jellyfinStops)
        assertEquals(listOf("disconnect:true:false"), e.device.calls)
        assertFalse(e.ui.value.cast.isConnected)
        assertFalse(e.ui.value.showCastCredentialWarning)
        assertEquals(listOf("clearSleep"), e.host.events)
        assertEquals(0, e.playback.closes) // local playback still active
    }

    @Test
    fun preemptionStopsRemoteMediaButKeepsSession() = runTest(dispatcher) {
        val e = env()
        e.device.connect()
        e.cast.activeCastTarget = live()
        e.cast.persistActiveCastRef(CastTargetRef(type = "live"))
        e.cast.stopCastingForPreemption()
        assertNull(e.cast.activeCastTarget)
        assertNull(e.prefs.json)
        assertEquals(listOf("stopRemote"), e.device.calls)
        assertTrue(e.device.state.value.isConnected)
        runCurrent()
        assertEquals("${VmStringKey.CAST_PAUSED_FOR_RECORDING}", e.toasts.state.value?.message)
    }

    @Test
    fun targetRulesMatrix() = runTest(dispatcher) {
        val e = env()
        val open = ParentRules()
        assertTrue(e.cast.isTargetAllowedByRules(null, open))
        assertFalse(e.cast.isTargetAllowedByRules(null, restricted))
        assertTrue(e.cast.isTargetAllowedByRules(replay(), open))
        assertFalse(e.cast.isTargetAllowedByRules(replay(), restricted))
        assertFalse(e.cast.isTargetAllowedByRules(jellyfin(), restricted))
        assertTrue(e.cast.isTargetAllowedByRules(live(), restricted))
        e.host.blockedChannelIds = setOf("c1")
        assertFalse(e.cast.isTargetAllowedByRules(live(), restricted))
        assertFalse(e.cast.isTargetAllowedByRules(live(), open))
        assertTrue(e.cast.isTargetAllowedByRules(live(channel("c2")), open))

        val kidsProfile = com.dialbird.app.data.db.UserProfileEntity(id = "kids", name = "Kids", isKidsProfile = true)
        e.ui.update { it.copy(activeProfile = kidsProfile) }
        assertFalse(e.cast.isTargetAllowedByRules(null, open))
        assertTrue(e.cast.isTargetAllowedByRules(replay(), open))
        // Content rules are exercised at the store boundary in V340RemediationCoreVmTest.
        e.host.allowReplay = false
        assertFalse(e.cast.isTargetAllowedByRules(replay(), open))
    }

    @Test
    fun stopIfMatchesCancelsPendingAndDisconnectsActive() = runTest(dispatcher) {
        val e = env(MainUiState(showCastCredentialWarning = true))
        e.cast.pendingCastTarget = jellyfin()
        e.cast.stopCastPlaybackIfMatches { it is ActivePlaybackTarget.JellyfinItemTarget }
        assertNull(e.cast.pendingCastTarget)
        assertFalse(e.ui.value.showCastCredentialWarning)
        assertTrue(e.device.calls.isEmpty())

        e.device.connect()
        e.cast.activeCastTarget = jellyfin()
        e.cast.stopCastPlaybackIfMatches { it is ActivePlaybackTarget.LiveChannel }
        assertTrue(e.cast.activeCastTarget != null)
        e.cast.stopCastPlaybackIfMatches { it is ActivePlaybackTarget.JellyfinItemTarget }
        assertNull(e.cast.activeCastTarget)
        assertEquals(listOf("disconnect:true:false"), e.device.calls)
    }

    @Test
    fun castAccountAndRefBuilding() = runTest(dispatcher) {
        val e = env()
        assertNull(e.cast.castAccountForTarget(null))
        assertEquals("jellyfin", e.cast.castAccountForTarget(jellyfin()))
        val ref = e.cast.buildCastTargetRef(live(channel("c9", "s9")))
        assertEquals("live", ref.type)
        assertEquals("c9", ref.channelId)
        assertEquals("s9", ref.sourceId)
        val jf = e.cast.buildCastTargetRef(jellyfin("abc"))
        assertEquals("jellyfin", jf.type)
        assertEquals("abc", jf.vodItemId)
    }

    // ---- Parental lock / unlock around the cast handoff ----

    @Test
    fun handoffIsRefusedWhileLockedKeepsLocalPlaybackAndIsAllowedAfterUnlock() = runTest(dispatcher) {
        val locked = ParentRules(enabled = true, unlocked = false)
        val e = env(MainUiState(parent = locked, singlePlayer = ActivePlaybackState(isSinglePlayerOpen = true)))
        e.cast.wireCastControllerIfNeeded()
        val rep = replay()
        e.playback.activeTarget = rep
        e.playback.slot0Pos = 8_000L
        e.host.slot0 = true

        e.device.connect()
        e.device.onSessionConnected!!.invoke("TV", false)
        assertTrue("nothing is cast while locked", e.host.requested.isEmpty())
        assertTrue(e.device.calls.contains("disconnect:false:false"))
        assertTrue("local playback resumes instead of closing", e.host.events.contains("resume"))
        assertEquals(0, e.playback.closes)
        runCurrent()
        assertEquals("${VmStringKey.PARENTAL_ACCESS_REQUIRED}", e.toasts.state.value?.message)

        // PIN unlock, then the user connects again: the open local item is handed off at its position.
        e.ui.update { it.copy(parent = locked.copy(unlocked = true)) }
        e.device.connect()
        e.device.onSessionConnected!!.invoke("TV", false)
        assertEquals(listOf<Pair<ActivePlaybackTarget, Long>>(rep to 8_000L), e.host.requested)
        e.parent.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
    }

    @Test
    fun lockedHandoffWithAClosedLocalSlotClosesThePlayer() = runTest(dispatcher) {
        val e = env(MainUiState(parent = ParentRules(enabled = true), singlePlayer = ActivePlaybackState(isSinglePlayerOpen = true)))
        e.cast.wireCastControllerIfNeeded()
        e.playback.activeTarget = live()
        e.host.slot0 = false
        e.device.connect()
        e.device.onSessionConnected!!.invoke("TV", false)
        assertEquals(1, e.playback.closes)
        assertFalse(e.ui.value.singlePlayer.isSinglePlayerOpen)
        e.parent.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
    }

    // ---- Cast -> local round trip ----

    @Test
    fun disconnectAfterCastingKeepsAnAlreadyActiveLocalPlayerOpen() = runTest(dispatcher) {
        val e = env(MainUiState(singlePlayer = ActivePlaybackState(isSinglePlayerOpen = true)))
        e.cast.wireCastControllerIfNeeded()
        val rep = replay()
        e.cast.activeCastTarget = rep
        e.host.activePlayback = true // a cast-to-local handoff already started local playback
        e.device.onSessionDisconnected!!.invoke(30_000L, 60_000L)
        assertEquals(listOf("false:30000:60000:false"), e.host.progressCalls)
        assertNull(e.cast.activeCastTarget)
        assertEquals(0, e.playback.closes)
        assertFalse("only a never-cast slot is resumed", e.host.events.contains("resume"))
        assertTrue(e.ui.value.singlePlayer.isSinglePlayerOpen)
        e.parent.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
    }

    @Test
    fun disconnectWithNoPositionReportsNoJellyfinStopPosition() = runTest(dispatcher) {
        val e = env()
        e.cast.wireCastControllerIfNeeded()
        val target = jellyfin()
        e.cast.activeCastTarget = target
        e.device.onSessionDisconnected!!.invoke(0L, 0L)
        assertEquals(listOf<Pair<ActivePlaybackTarget?, Long?>>(target to null), e.host.jellyfinStops)
        assertEquals(0, e.playback.closes) // no player open, nothing to close
        e.parent.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
    }

    @Test
    fun m57_periodicCastProgressTickerPersistsNonLiveWhileConnectedAndStopsOnTeardown() = runTest(dispatcher) {
        val e = env()
        e.cast.wireCastControllerIfNeeded()
        e.device.connect()
        val rep = replay()
        e.cast.updateActiveCastTarget(rep, null)

        advanceTimeBy(10_500L)
        assertTrue(
            "Periodic cast progress ticker must persist non-live progress every 10 s",
            e.host.progressCalls.contains("false:null:null:true"),
        )
        val countAfterFirstTick = e.host.progressCalls.size

        fun ticks(target: ActivePlaybackTarget, state: (CastSessionUiState) -> CastSessionUiState): Int {
            val playing = e.device.stateFlow.value
            e.device.stateFlow.value = state(playing)
            e.cast.updateActiveCastTarget(target, null)
            val before = e.host.progressCalls.size
            advanceTimeBy(10_500L)
            e.device.stateFlow.value = playing
            return e.host.progressCalls.size - before
        }
        assertEquals(0, ticks(rep) { it.copy(isPaused = true) })
        assertEquals("A paused server session must still be reported", 1, ticks(jellyfin()) { it.copy(isPaused = true) })
        assertEquals(0, ticks(jellyfin()) { it.copy(isPaused = true, isBuffering = true) })
        assertEquals(0, ticks(jellyfin()) { it.copy(isPaused = true, errorReason = CastErrorReason.NETWORK_UNREACHABLE) })

        // Disconnecting tears down remote playback and cancels the ticker
        e.device.onSessionDisconnected!!.invoke(0L, 0L)
        val countAfterTeardown = e.host.progressCalls.size
        advanceTimeBy(30_000L)
        assertEquals("Ticker must stop after teardown", countAfterTeardown, e.host.progressCalls.size)
        assertTrue(countAfterFirstTick >= 1)
        e.parent.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
    }

    @Test
    fun m146_sessionStartFailedClearsPendingTargetAndResumesLocalPlayback() = runTest(dispatcher) {
        val e = env(MainUiState(singlePlayer = ActivePlaybackState(isSinglePlayerOpen = true)))
        e.cast.wireCastControllerIfNeeded()
        val tappedChannel = live()
        e.cast.pendingCastTarget = tappedChannel
        e.cast.pendingCastStartPosMs = 5_000L
        e.host.slot0 = true

        e.device.onMediaError!!.invoke(CastErrorReason.SESSION_START_FAILED)
        assertNull("SESSION_START_FAILED must clear pendingCastTarget", e.cast.pendingCastTarget)
        assertEquals(0L, e.cast.pendingCastStartPosMs)
        assertTrue("Local slot 0 must resume after SESSION_START_FAILED", e.host.events.contains("resume"))
        e.parent.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
    }

    private fun Env.resumeLiveCast(ch: ChannelEntity) {
        cast.wireCastControllerIfNeeded()
        host.channels = mapOf(ch.channelId to ch)
        device.supportsUnattended = true
        device.activeRemoteMedia = true
        device.remoteRef = CastTargetRef(type = "live", channelId = ch.channelId, sourceId = ch.sourceId)
        device.connect()
        device.onSessionConnected!!.invoke("TV", true)
    }

    @Test
    fun runningCastKeepsItsConnectionAfterTheViewModelIsClearedAndRecordingEndsIt() = runTest(dispatcher) {
        val capacity = StreamCapacity()
        val lease = CastLease(capacity)
        val e = env(castLease = lease)
        e.resumeLiveCast(channel())
        runCurrent()
        e.cast.onCleared()

        assertTrue(capacity.owns(lease.owner))
        assertTrue(PlaybackActivityGate.isPlaybackActiveNow())
        assertEquals("sid-1", e.prefs.sid)

        val recorder = Any()
        assertTrue(capacity.record(recorder, ProviderQuota("s1", 1)))
        assertEquals(1, e.device.unattendedEnds)
        assertFalse(capacity.owns(lease.owner))
        assertFalse(PlaybackActivityGate.isPlaybackActiveNow())
        assertNull(e.prefs.json)

        // The SDK reports the end of the same session later.
        e.device.unattendedFinished!!.invoke(true)
        assertTrue(capacity.owns(recorder))
        assertEquals(1, e.device.unattendedEnds)
    }

    @Test
    fun unattendedCastReleasesItsConnectionWhenTheSessionEnds() = runTest(dispatcher) {
        val capacity = StreamCapacity()
        val e = env(castLease = CastLease(capacity))
        e.resumeLiveCast(channel())
        runCurrent()
        e.cast.onCleared()
        e.device.unattendedFinished!!.invoke(true)

        assertEquals(0, capacity.totalUsage())
        assertFalse(PlaybackActivityGate.isPlaybackActiveNow())
        assertNull(e.prefs.json)
        assertEquals(0, e.device.unattendedEnds)
        assertTrue(e.device.calls.contains("closeUnattended"))
    }

    @Test
    fun nextViewModelTakesOverTheUnattendedCastWithoutStoppingIt() = runTest(dispatcher) {
        val capacity = StreamCapacity()
        val lease = CastLease(capacity)
        val prefs = FakePrefs()
        val first = env(prefs = prefs, castLease = lease)
        first.resumeLiveCast(channel())
        first.cast.onCleared()

        val second = env(prefs = prefs, castLease = lease)
        second.resumeLiveCast(channel())
        assertEquals(live(), second.cast.activeCastTarget)
        assertFalse(second.device.calls.contains("stopRemote"))
        assertEquals(0, first.device.unattendedEnds)
        assertEquals(1, capacity.accountUsage("s1"))

        // Recording now pauses the cast through the new controller only.
        assertTrue(capacity.record(Any(), ProviderQuota("s1", 1)))
        assertTrue(second.device.calls.contains("stopRemote"))
        assertEquals(0, first.device.unattendedEnds)
    }

    @Test
    fun lateClearOfAnOldViewModelLeavesTheNewCastLeaseAlone() = runTest(dispatcher) {
        val capacity = StreamCapacity()
        val lease = CastLease(capacity)
        val old = env(castLease = lease)
        old.resumeLiveCast(channel())
        val current = env(castLease = lease)
        current.resumeLiveCast(channel())
        runCurrent()
        old.cast.onCleared()

        assertTrue(capacity.owns(lease.owner))
        assertTrue(PlaybackActivityGate.isPlaybackActiveNow())
        assertNull(old.device.unattendedFinished)
        assertTrue(capacity.record(Any(), ProviderQuota("s1", 1)))
        assertTrue(current.device.calls.contains("stopRemote"))
        assertFalse(old.device.calls.contains("stopRemote"))
    }

    @Test
    fun clearingWithAnIdleConnectedReceiverReleasesTheActivityGate() = runTest(dispatcher) {
        val capacity = StreamCapacity()
        val e = env(castLease = CastLease(capacity))
        e.device.supportsUnattended = true
        e.cast.wireCastControllerIfNeeded()
        e.device.connect()
        runCurrent()
        assertTrue(PlaybackActivityGate.isPlaybackActiveNow())
        e.cast.onCleared()
        assertFalse(PlaybackActivityGate.isPlaybackActiveNow())
        assertEquals(0, capacity.totalUsage())
    }
}
