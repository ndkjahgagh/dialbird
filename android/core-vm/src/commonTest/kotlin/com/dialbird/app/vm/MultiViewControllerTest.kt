package com.dialbird.app.vm

import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.MainUiState
import com.dialbird.app.MultiViewUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.MultiViewPresetEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.player.FailoverCircuitBreaker
import com.dialbird.app.player.DeviceMemoryTier
import com.dialbird.app.player.MultiViewBudget
import com.dialbird.app.player.MultiViewBudgetPolicy
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.StreamFormat
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.StreamCapacity
import com.dialbird.app.vm.core.MultiViewPlatform
import com.dialbird.app.vm.core.MultiViewStore
import com.dialbird.app.vm.core.PlaybackEngineTilePlayback
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.VmPluralKey
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.core.TilePlayback
import com.dialbird.app.vm.core.TileSlot
import com.dialbird.app.vm.core.UiStateAccess
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class MultiViewControllerTest {
    private val dispatcher = StandardTestDispatcher()

    @BeforeTest fun setUp() { Dispatchers.setMain(dispatcher) }
    @AfterTest fun tearDown() { Dispatchers.resetMain() }

    private class FakeUi(initial: MainUiState) : UiStateAccess {
        val flow = MutableStateFlow(initial)
        override val value: MainUiState get() = flow.value
        override fun update(transform: (MainUiState) -> MainUiState) = flow.update(transform)
    }

    private class FakeHost : MultiViewHost {
        var foreground = true
        var allows = true
        var secretsRefreshed = 0
        var onSelectSection: ((NavSection) -> Unit)? = null
        val sections = mutableListOf<NavSection>()
        val promoted = mutableListOf<ChannelEntity>()
        val liveRequests = mutableListOf<String>()
        var playable = emptySet<String>()
        var mirrorCount = 1
        override fun xtreamDnsCandidateCount(sourceId: String) = mirrorCount
        override fun liveRequestAtDnsIndex(channel: ChannelEntity, backupDnsIndex: Int): ResolvedPlaybackRequest? =
            if (backupDnsIndex == 0) liveRequest(channel)
            else ResolvedPlaybackRequest("https://mirror.invalid/$backupDnsIndex.ts", "test")
        var blockedChannelId: String? = null
        override fun isHostForeground() = foreground
        override fun allowsChannelWithPrefs(
            channel: ChannelEntity,
            rules: ParentRules,
            channelPrefs: Map<String, ChannelPrefEntity>,
        ) = allows && channel.channelId != blockedChannelId
        val overLimit = mutableSetOf<String>()
        override suspend fun allowsCurrentBroadcast(channel: ChannelEntity) = channel.channelId !in overLimit
        override fun resolveAuthoritativeChannel(channel: ChannelEntity) = channel
        override fun liveRequest(channel: ChannelEntity): ResolvedPlaybackRequest? {
            liveRequests += channel.channelId
            return if (channel.channelId in playable) ResolvedPlaybackRequest(channel.streamRef, "test") else null
        }
        var channelOffsets = emptyMap<String, Int>()
        override fun currentEngineConfig(channelId: String?) = PlayerEngineConfig(audioSyncOffsetMs = channelOffsets[channelId] ?: 42)
        override fun selectSection(section: NavSection) {
            sections += section
            onSelectSection?.invoke(section)
        }
        override fun openPromotedTile(channel: ChannelEntity) { promoted += channel }
        override fun refreshActiveConfiguredSecrets() { secretsRefreshed++ }
    }

    private class FakePlayback(private val ui: FakeUi) : PlaybackHost {
        var closed = 0
        val opened = mutableListOf<Pair<ChannelEntity, String?>>()
        override val activeTarget: ActivePlaybackTarget? get() = null
        override fun isSinglePlayerOpen() = ui.value.singlePlayer.isSinglePlayerOpen
        override fun closeSinglePlayer() { closed++ }
        override fun openChannelInSinglePlayer(channel: ChannelEntity, gameId: String?) { opened += channel to gameId }
        override fun slot0PositionMs(): Long? = null
        override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) = Unit
    }

    private class FakeSlot(override val slotIndex: Int, override var currentChannelId: String) : TileSlot {
        override val isMultiViewMode = true
        override var prepGen = 1L
        override val currentStreamUrl get() = "https://x/$currentChannelId.ts"
        override val currentFormat = StreamFormat.PROGRESSIVE_TS
        override val preferExtensionAudio = false
        override val formatFlipAttempted = false
        override var status = SlotPlaybackStatus.READY
        override val isConnecting = false
        override var hasError = false
        override val capacityOwner: Any = this
    }

    private class FakeTiles : TilePlayback {
        val slots = mutableMapOf<Int, FakeSlot>()
        val calls = mutableListOf<String>()
        val audioSlots = mutableListOf<Int>()
        val syncOffsets = mutableListOf<Int>()
        val allocatedOffsets = mutableListOf<Int>()
        val released = mutableListOf<Int>()
        var multiViewReleases = 0
        val caps = mutableListOf<String>()
        override fun getSlot(slotIndex: Int): TileSlot? = slots[slotIndex]
        override fun releaseUnusedBeforeAllocate(keepSlots: Set<Int>) { calls += "keep$keepSlots" }
        override fun stopStream(slot: TileSlot, clearItems: Boolean) {
            slots.getValue(slot.slotIndex).prepGen++
            calls += "stop${slot.slotIndex}"
        }
        override fun releaseSlot(slotIndex: Int) { released += slotIndex }
        override fun releaseMultiViewSlots() { multiViewReleases++ }
        override fun setFocusedAudioSlot(focusedSlotIndex: Int) { audioSlots += focusedSlotIndex }
        override fun updateAudioSyncOffsetMs(offsetMs: Int) { syncOffsets += offsetMs }
        override fun getOrCreateSlot(
            slotIndex: Int,
            isMultiView: Boolean,
            preferExtensionAudio: Boolean,
            config: PlayerEngineConfig,
            isLiveContent: Boolean,
        ): TileSlot = slots.getValue(slotIndex).also { allocatedOffsets += config.audioSyncOffsetMs }
        override fun playStream(
            slot: TileSlot,
            channelId: String,
            request: ResolvedPlaybackRequest,
            isLive: Boolean,
            forcedFormat: StreamFormat,
        ) {
            slots.getValue(slot.slotIndex).currentChannelId = channelId
            calls += "play${slot.slotIndex}:$channelId:${request.url}"
        }
        override fun resetSlotRetryFlags(slotIndex: Int) { calls += "reset$slotIndex" }
        override fun updateMultiViewTileVideoCaps(
            layout: String,
            focusedSlotIndex: Int,
            tileCount: Int,
            smartScalingEnabled: Boolean,
        ) { caps += "$layout/$focusedSlotIndex/$tileCount/$smartScalingEnabled" }
    }

    private class FakePlatform(var savedIds: List<String>? = null) : MultiViewPlatform {
        var probed = 3
        var hasCapPref = false
        var putCap: Int? = null
        var smartScaling: Boolean? = null
        var savedTiles: List<String>? = null
        var cleared = 0
        override fun probeRecommendedDecoderCap() = probed
        override fun hasDecoderCapPref() = hasCapPref
        override fun putDecoderCap(cap: Int) { putCap = cap }
        override fun putSmartScaling(enabled: Boolean) { smartScaling = enabled }
        override fun readSavedTileIds() = savedIds
        override fun saveTileIds(ids: ArrayList<String>) { savedTiles = ids.toList() }
        override fun clearSavedTileIds() { cleared++ }
    }

    private class FakeStore : MultiViewStore {
        val hydrated = mutableMapOf<String, ChannelEntity>()
        var saveResult = true
        val saved = mutableListOf<MultiViewPresetEntity>()
        val deleted = mutableListOf<String>()
        var lookupDelayMs = 0L
        override suspend fun channelById(channelId: String): ChannelEntity? {
            kotlinx.coroutines.delay(lookupDelayMs)
            return hydrated[channelId]
        }
        override suspend fun savePresetIfRoom(entity: MultiViewPresetEntity, maxPresets: Int): Boolean {
            saved += entity
            return saveResult
        }
        override suspend fun deletePreset(id: String) { deleted += id }
    }

    private class FakeSecrets : SourceSecretProvider {
        var fail = false
        override fun getSecrets(sourceId: String): SourceSecrets {
            if (fail) throw IllegalStateException("keystore")
            return SourceSecrets()
        }
        override fun setSecrets(sourceId: String, secrets: SourceSecrets) = Unit
        override fun deleteSecrets(sourceId: String) = Unit
        override fun allSecrets(): Map<String, SourceSecrets> = emptyMap()
    }

    private object FakeStrings : Strings {
        override fun str(key: VmStringKey, vararg args: Any) = if (args.isEmpty()) "${key.name}" else "${key.name}:${args.joinToString(",")}"
        override fun quantity(key: VmPluralKey, count: Int, vararg args: Any) = "${key.name}#$count"
    }

    private class Env(
        val c: MultiViewController,
        val ui: FakeUi,
        val host: FakeHost,
        val playback: FakePlayback,
        val tiles: FakeTiles,
        val platform: FakePlatform,
        val store: FakeStore,
        val secrets: FakeSecrets,
        val toasts: ToastController,
        val parent: CoroutineScope,
    )

    private class QueuedDispatcher : CoroutineDispatcher() {
        val queue = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.addLast(block)
        }
        fun drain() {
            while (queue.isNotEmpty()) {
                queue.removeFirst().run()
            }
        }
    }

    private fun TestScope.env(
        initial: MainUiState = mvState(),
        platform: FakePlatform = FakePlatform(),
        ioDispatcher: CoroutineDispatcher = dispatcher,
        defaultDispatcher: CoroutineDispatcher = dispatcher,
        mainImmediate: CoroutineDispatcher = dispatcher,
    ): Env {
        val parent = CoroutineScope(SupervisorJob(backgroundScope.coroutineContext[Job]) + dispatcher)
        val ui = FakeUi(initial)
        val host = FakeHost()
        val playback = FakePlayback(ui)
        val tiles = FakeTiles()
        val store = FakeStore()
        val secrets = FakeSecrets()
        val toasts = ToastController(parent, mainImmediate = dispatcher)
        val c = MultiViewController(
            parent = parent,
            ui = ui,
            host = host,
            playback = playback,
            playerPool = tiles,
            platform = platform,
            store = store,
            secretStore = secrets,
            circuitBreaker = FailoverCircuitBreaker(),
            configMutex = Mutex(),
            toasts = toasts,
            strings = FakeStrings,
            initialDecoderCap = initial.multiViewDecoderCap,
            ioDispatcher = ioDispatcher,
            defaultDispatcher = defaultDispatcher,
            mainImmediate = mainImmediate,
            nowMs = { NOW_MS },
        )
        return Env(c, ui, host, playback, tiles, platform, store, secrets, toasts, parent)
    }

    private fun channel(id: String, source: String = "src", streamRef: String = "https://x/$id.ts") =
        ChannelEntity(channelId = id, sourceId = source, title = "Title $id", tvgIdLower = id, streamRef = streamRef)

    private fun source(id: String = "src", max: Int = 4) =
        PlaylistSourceEntity(id = id, name = id, sourceType = "M3U", classificationMode = "AUTO", maxConnections = max)

    private val budget4 = MultiViewBudget(4, 4, 4, true, listOf("2-split", "2x2", "1+3"))
    private val chans = listOf(channel("a"), channel("b"), channel("c"), channel("d"))

    private fun mvState(
        tiles: List<ChannelEntity> = emptyList(),
        section: NavSection = NavSection.MULTI_VIEW,
        budget: MultiViewBudget = budget4,
        layout: String = "2x2",
    ) = MainUiState(
        activeSection = section,
        sources = listOf(source()),
        allEnabledChannels = chans,
        visibleChannels = chans,
        multiViewBudget = budget,
        multiViewDecoderCap = 4,
        multiView = MultiViewUiState(layout = layout, tileChannels = tiles),
    )

    private fun Env.lastToast() = toasts.state.value?.message

    private fun TestScope.recoveryEnv(): Env {
        val primary = channel("a").copy(canonicalKey = "lin:news", secondaryNetworkKey = "news")
        val standby = channel("b", "backup").copy(
            canonicalKey = primary.canonicalKey, secondaryNetworkKey = "news", visibility = "standby",
        )
        val broad = channel("c", "third").copy(
            canonicalKey = "lin:other", secondaryNetworkKey = "news", visibility = "standby",
        )
        val tiles = listOf(channel("healthy"), primary)
        val sources = listOf(source(), source("backup", max = 1), source("third"))
        val budget = budget4.copy(accountBySource = sources.associate { it.id to it.id })
        return env(mvState(tiles, budget = budget).copy(
            sources = sources, allEnabledChannels = tiles + broad + standby, visibleChannels = tiles,
        )).also { e ->
            e.host.playable = setOf("a", "b", "c")
            tiles.forEachIndexed { index, ch -> e.tiles.slots[index] = FakeSlot(index, ch.channelId) }
        }
    }

    private fun Env.failSecondTile(http: Int = 503, generation: Long = tiles.slots.getValue(1).prepGen) {
        val slot = tiles.slots.getValue(1)
        c.handleTerminalTileError(slot, generation, slot.currentChannelId, http, "offline", PlaybackErrorCode.UNAVAILABLE)
    }

    @Test
    fun oneMirrorThenExactlyOneStandbyRegardlessOfExtraDnsCandidates() = runTest(dispatcher) {
        val e = recoveryEnv()
        e.host.mirrorCount = 4
        e.failSecondTile()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("stop1", "play1:a:https://mirror.invalid/1.ts"), e.tiles.calls)
        e.failSecondTile()
        assertEquals("b", e.ui.value.multiView.tileChannels[1].channelId)
        e.failSecondTile()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("stop1", "play1:a:https://mirror.invalid/1.ts", "stop1", "play1:b:https://x/b.ts", "stop1"), e.tiles.calls)
        assertTrue(e.tiles.audioSlots.isEmpty())
        assertEquals(1L, e.tiles.slots.getValue(0).prepGen)
    }

    @Test
    fun retrySpanningEightSecondBoundaryCannotRestoreItsOwnBudget() = runTest(dispatcher) {
        val e = recoveryEnv()
        e.host.mirrorCount = 3
        e.c.onTileFirstFrame(1)
        advanceTimeBy(7_800)
        e.failSecondTile()
        // The old first-frame timer would fire 150 ms before the delayed mirror starts.
        advanceTimeBy(350)
        runCurrent()
        assertEquals("play1:a:https://mirror.invalid/1.ts", e.tiles.calls.last())
        e.failSecondTile()
        assertEquals("b", e.ui.value.multiView.tileChannels[1].channelId)
        assertEquals(1L, e.tiles.slots.getValue(0).prepGen)
    }

    @Test
    fun healthyMirrorRestoresRetryBudgetAfterEightSeconds() = runTest(dispatcher) {
        val e = recoveryEnv()
        e.host.mirrorCount = 3
        e.failSecondTile()
        advanceTimeBy(350)
        runCurrent()
        e.c.onTileFirstFrame(1)
        advanceTimeBy(8_000)
        runCurrent()
        e.failSecondTile()
        advanceTimeBy(350)
        runCurrent()
        assertEquals("play1:a:https://mirror.invalid/2.ts", e.tiles.calls.last())
        assertEquals("a", e.ui.value.multiView.tileChannels[1].channelId)
    }

    @Test
    fun rebufferAcrossDeadlineRestoresRetryOnlyAfterNewHealthyInterval() = runTest(dispatcher) {
        for (healthyMs in listOf(7_999L, 8_000L)) {
            val e = recoveryEnv()
            e.host.mirrorCount = 3
            e.failSecondTile()
            advanceTimeBy(350)
            runCurrent()
            val slot = e.tiles.slots.getValue(1)
            e.c.onTileFirstFrame(1)
            advanceTimeBy(7_900)
            slot.status = SlotPlaybackStatus.BUFFERING
            e.c.onTilePlaybackStatusChanged(1, slot.status)
            advanceTimeBy(200)
            slot.status = SlotPlaybackStatus.READY
            e.c.onTilePlaybackStatusChanged(1, slot.status)
            advanceTimeBy(healthyMs)
            runCurrent()
            e.failSecondTile()
            advanceTimeBy(350)
            runCurrent()
            if (healthyMs == 8_000L) {
                assertEquals("play1:a:https://mirror.invalid/2.ts", e.tiles.calls.last())
            } else {
                assertEquals("b", e.ui.value.multiView.tileChannels[1].channelId)
            }
            assertEquals(1L, e.tiles.slots.getValue(0).prepGen)
            e.c.onCleared()
        }
    }

    @Test
    fun layoutChangeKeepsPendingMirrorDeadlineAndNeverRestartsTheFailedOriginal() = runTest(dispatcher) {
        val e = recoveryEnv()
        e.host.mirrorCount = 3
        e.tiles.slots.getValue(1).hasError = true
        e.failSecondTile()
        advanceTimeBy(200)
        e.c.setMultiViewLayout("PIP")
        advanceTimeBy(149)
        assertTrue(e.tiles.calls.none { it.startsWith("stop") || it.startsWith("play") })
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf("stop1", "play1:a:https://mirror.invalid/1.ts"), e.tiles.calls.takeLast(2))
        e.failSecondTile()
        assertEquals("b", e.ui.value.multiView.tileChannels[1].channelId)
        assertEquals(1L, e.tiles.slots.getValue(0).prepGen)
    }

    @Test
    fun endedTileKeepsItsDelayedReloadOnLayoutChange() = runTest(dispatcher) {
        val e = recoveryEnv()
        val slot = e.tiles.slots.getValue(1)
        slot.status = SlotPlaybackStatus.ENDED
        e.c.scheduleTileReloadAfterEnd(1, 500L, slot.prepGen, slot.currentChannelId)
        e.c.setMultiViewLayout("2-split")
        advanceTimeBy(499)
        assertTrue(e.tiles.calls.none { it.startsWith("stop") || it.startsWith("play") })
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("play1:a:https://x/a.ts"), e.tiles.calls.filter { it.startsWith("play") })
    }

    @Test
    fun layoutChangeDoesNotLetPendingRecoveryCrossProfileOrChannelChanges() = runTest(dispatcher) {
        val e = recoveryEnv()
        e.host.mirrorCount = 2
        e.failSecondTile()
        e.c.setMultiViewLayout("PIP")
        e.ui.update { it.copy(activeProfile = it.activeProfile.copy(id = "other")) }
        testScheduler.advanceUntilIdle()
        assertTrue(e.tiles.calls.none { it.startsWith("stop") || it.startsWith("play") })
        val other = recoveryEnv()
        other.host.mirrorCount = 2
        other.failSecondTile()
        other.c.assignMultiViewChannels(listOf(channel("healthy"), channel("c")))
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("play1:c:https://x/c.ts"), other.tiles.calls.filter { it.startsWith("play") })
    }

    @Test
    fun staleMirrorCallbackCannotStopANewPreparation() = runTest(dispatcher) {
        val e = recoveryEnv()
        e.host.mirrorCount = 2
        e.failSecondTile()
        e.tiles.slots.getValue(1).prepGen++
        testScheduler.advanceUntilIdle()
        assertTrue(e.tiles.calls.isEmpty())
    }

    @Test
    fun tileTransportRequiresAffirmativeEvidenceAndRefusesPolicyOrDecoderErrors() {
        val empty = com.dialbird.app.player.api.SlotErrorEvent(isUnrecognizedFormat = true, emptyHttpResponse = true)
        assertTrue(empty.recoverableTileTransport(false, 0L))
        assertFalse(empty.recoverableTileTransport(false, 256L))
        assertFalse(empty.recoverableTileTransport(false, null))
        assertFalse(empty.recoverableTileTransport(true, 0L))
        assertFalse(empty.copy(isDecoderFailure = true).recoverableTileTransport(false, 0L))
        assertFalse(empty.copy(isBlockedByNetworkPolicy = true).recoverableTileTransport(false, 0L))
        assertFalse(empty.copy(isDrmUnsupported = true).recoverableTileTransport(false, 0L))
        for (code in listOf(401, 403, 429, 451, 456, 458, 509)) {
            assertFalse(empty.copy(httpStatusCode = code).recoverableTileTransport(false, 0L))
        }
    }

    @Test
    fun serverErrorChangesOnlyFailedTileOnceAndKeepsFocusAudioAndSavedSelection() = runTest(dispatcher) {
        val e = recoveryEnv()
        e.failSecondTile()
        val mv = e.ui.value.multiView
        assertEquals(listOf("healthy", "b"), mv.tileChannels.map { it.channelId })
        assertEquals(listOf("stop1", "play1:b:https://x/b.ts"), e.tiles.calls)
        assertTrue(mv.tileErrors.isEmpty())
        assertEquals(0, mv.focusedTileIndex)
        assertEquals(0, mv.audioPlayingTileIndex)
        assertTrue(e.tiles.audioSlots.isEmpty())
        assertNull(e.platform.savedTiles)
        // Refresh promotes the standby to visible and offers a third exact peer. No second hop.
        e.ui.update { state -> state.copy(allEnabledChannels = state.allEnabledChannels.map {
            when (it.channelId) {
                "b" -> it.copy(visibility = "visible")
                "c" -> it.copy(canonicalKey = "lin:news")
                else -> it
            }
        }) }
        e.c.enforceMultiViewBudgetOnActiveSlots(e.ui.value.multiViewBudget)
        assertEquals("visible", e.ui.value.multiView.tileChannels[1].visibility)
        e.failSecondTile()
        assertEquals(listOf("b"), e.host.liveRequests)
        assertEquals(listOf("stop1", "play1:b:https://x/b.ts", "stop1"), e.tiles.calls)
        assertEquals(mapOf(1 to "offline"), e.ui.value.multiView.tileErrors)
    }

    @Test
    fun otherTileSwapAndLayoutSaveRestoreOriginalSelectionAfterRecovery() = runTest(dispatcher) {
        val e = recoveryEnv()
        val replacement = channel("replacement")
        e.host.playable += replacement.channelId
        e.failSecondTile()
        e.c.swapMultiViewTile(0, replacement)
        assertEquals(listOf("replacement", "b"), e.ui.value.multiView.tileChannels.map { it.channelId })
        assertEquals(listOf("replacement", "a"), e.platform.savedTiles)
        e.c.releaseMultiViewSlotsOnly()
        e.c.setMultiViewLayout("2-split")
        assertEquals(listOf("replacement", "a"), e.platform.savedTiles)
        val restored = env(mvState(), FakePlatform(savedIds = e.platform.savedTiles))
        restored.c.maybeRestorePendingTiles(e.ui.value.allEnabledChannels + replacement)
        assertEquals(listOf("replacement", "a"), restored.ui.value.multiView.tileChannels.map { it.channelId })
    }

    @Test
    fun unusableFirstStandbyFallsThroughBeforeAnyPlayerStart() = runTest(dispatcher) {
        for (missingCredentials in listOf(true, false)) {
            val e = recoveryEnv()
            if (missingCredentials) e.host.playable -= "b"
            e.ui.update { state -> state.copy(
                sources = state.sources.map { if (it.id == "third") it.copy(priority = 2) else it },
                allEnabledChannels = state.allEnabledChannels.map {
                    when (it.channelId) {
                        "b" -> it.copy(streamRef = "https://x/a.ts")
                        "c" -> it.copy(canonicalKey = "lin:news")
                        else -> it
                    }
                },
            ) }
            e.failSecondTile()
            assertEquals(listOf("b", "c"), e.host.liveRequests)
            assertEquals(listOf("stop1", "play1:c:https://x/c.ts"), e.tiles.calls)
            assertEquals("c", e.ui.value.multiView.tileChannels[1].channelId)
        }
    }

    @Test
    fun busyStandbyAccountDoesNotDisplaceRecordingOrSubstituteNetworkMatch() = runTest(dispatcher) {
        val e = recoveryEnv()
        val owner = Any()
        try {
            assertTrue(StreamCapacity.device.record(owner, ProviderQuota("backup", 1)))
            e.failSecondTile()
            assertTrue(StreamCapacity.device.owns(owner))
            assertTrue(e.host.liveRequests.isEmpty())
            assertEquals(listOf("stop1"), e.tiles.calls)
            assertEquals("a", e.ui.value.multiView.tileChannels[1].channelId)
            assertEquals("offline", e.ui.value.multiView.tileErrors[1])
        } finally {
            StreamCapacity.device.release(owner)
        }
    }

    @Test
    fun recoveryRejectsSharedAccountsDisabledSourcesProfileDenialAndAuthErrors() = runTest(dispatcher) {
        val shared = recoveryEnv()
        shared.ui.update { it.copy(multiViewBudget = budget4.copy(accountBySource = mapOf("src" to "src", "backup" to "src"))) }
        val disabled = recoveryEnv()
        disabled.ui.update { state -> state.copy(sources = state.sources.map { it.copy(enabled = it.id != "backup") }) }
        val blocked = recoveryEnv().also { it.host.blockedChannelId = "b" }
        val auth = recoveryEnv()
        for (e in listOf(shared, disabled, blocked, auth)) {
            e.failSecondTile(if (e === auth) 403 else 503)
            assertTrue(e.host.liveRequests.isEmpty())
            assertEquals(listOf("stop1"), e.tiles.calls)
            assertEquals("offline", e.ui.value.multiView.tileErrors[1])
        }
    }

    @Test
    fun failedPinnedStandbysAdvanceThroughOriginalChainThenOneAutomaticPeer() = runTest(dispatcher) {
        val e = recoveryEnv()
        e.host.playable += setOf("d", "auto")
        val third = channel("d", "fourth").copy(canonicalKey = "lin:news", secondaryNetworkKey = "news", visibility = "standby")
        val automatic = channel("auto", "last").copy(canonicalKey = "lin:news", secondaryNetworkKey = "news", visibility = "standby")
        e.ui.update { state ->
            val sources = state.sources + source("fourth") + source("last")
            state.copy(
                sources = sources,
                multiViewBudget = state.multiViewBudget.copy(accountBySource = sources.associate { it.id to it.id }),
                channelPrefs = mapOf(
                    "a" to ChannelPrefEntity("a").withBackupChain(listOf("b", "c", "d")),
                    "b" to ChannelPrefEntity("b", backupChannelId = "a"),
                ),
                allEnabledChannels = state.allEnabledChannels.map {
                    if (it.channelId == "c") it.copy(canonicalKey = "lin:news") else it
                } + automatic + third,
            )
        }
        for (expected in listOf("b", "c", "d", "auto")) {
            e.failSecondTile()
            assertEquals(expected, e.ui.value.multiView.tileChannels[1].channelId)
            assertEquals(0, e.ui.value.multiView.audioPlayingTileIndex)
        }
        e.failSecondTile()
        assertEquals(listOf("b", "c", "d", "auto"), e.host.liveRequests)
        assertEquals("offline", e.ui.value.multiView.tileErrors[1])
        assertEquals(1L, e.tiles.slots.getValue(0).prepGen)
    }

    @Test
    fun standbyUsesFirstEligibleSavedChoiceBeforeSourcePriority() = runTest(dispatcher) {
        for (hiddenFirst in listOf(false, true)) {
            val e = recoveryEnv()
            e.ui.update { state -> state.copy(
                channelPrefs = mapOf(
                    "a" to ChannelPrefEntity("a").withBackupChain(listOf("missing", "c", "b")),
                    "c" to ChannelPrefEntity("c", hidden = hiddenFirst),
                ),
                sources = state.sources.map { if (it.id == "third") it.copy(priority = 99) else it },
                allEnabledChannels = state.allEnabledChannels.map {
                    if (it.channelId == "c") it.copy(canonicalKey = "lin:news") else it
                },
            ) }
            e.failSecondTile()
            val expected = if (hiddenFirst) "b" else "c"
            assertEquals(listOf(expected), e.host.liveRequests)
            assertEquals(expected, e.ui.value.multiView.tileChannels[1].channelId)
            e.c.onCleared()
        }
    }

    @Test
    fun recoveryHonorsPinnedBackupAndRejectsConflictingGuideCountries() = runTest(dispatcher) {
        val pinnedElsewhere = recoveryEnv()
        pinnedElsewhere.ui.update { it.copy(channelPrefs = mapOf("a" to ChannelPrefEntity("a", backupChannelId = "c"))) }
        val conflict = recoveryEnv()
        conflict.ui.update { state -> state.copy(
            multiView = state.multiView.copy(tileChannels = state.multiView.tileChannels.map {
                if (it.channelId == "a") it.copy(tvgId = "network.us") else it
            }),
            allEnabledChannels = state.allEnabledChannels.map {
                if (it.channelId == "b") it.copy(tvgId = "network.ca") else it
            },
        ) }
        for (e in listOf(pinnedElsewhere, conflict)) {
            e.failSecondTile()
            assertTrue(e.host.liveRequests.isEmpty())
            assertEquals(listOf("stop1"), e.tiles.calls)
            assertEquals("offline", e.ui.value.multiView.tileErrors[1])
        }
        val pinned = recoveryEnv()
        pinned.ui.update { it.copy(channelPrefs = mapOf("a" to ChannelPrefEntity("a", backupChannelId = "b"))) }
        pinned.failSecondTile()
        assertEquals("b", pinned.ui.value.multiView.tileChannels[1].channelId)
    }

    @Test
    fun staleErrorAndRecordingHandoffNeverRestartOrStopTile() = runTest(dispatcher) {
        val e = recoveryEnv()
        e.failSecondTile(generation = 0L)
        assertTrue(e.ui.value.multiView.tileErrors.isEmpty())
        e.ui.update { it.copy(multiView = it.multiView.copy(
            tileErrors = mapOf(1 to "paused"), tileErrorCodes = mapOf(1 to PlaybackErrorCode.RECORDING_HANDOFF),
        )) }
        e.failSecondTile()
        assertTrue(e.tiles.calls.isEmpty())
        assertTrue(e.host.liveRequests.isEmpty())
        assertEquals("paused", e.ui.value.multiView.tileErrors[1])
    }

    @Test
    fun assignStartsFirstTileNowAndStaggersTheRestBy50ms() = runTest(dispatcher) {
        val e = env()
        e.c.assignMultiViewChannels(chans.take(3))
        val mv = e.ui.value.multiView
        assertEquals(listOf("a", "b", "c"), mv.tileChannels.map { it.channelId })
        assertEquals(listOf("a", "b", "c"), e.platform.savedTiles)
        assertEquals(listOf("a"), e.host.liveRequests)
        // The first tile has no credentials, so it errors and audio moves off it.
        assertEquals("${VmStringKey.ERR_SOURCE_CREDS_UNAVAILABLE}", mv.tileErrors[0])
        assertEquals(PlaybackErrorCode.UNAVAILABLE, mv.tileErrorCodes[0])
        assertEquals(listOf(0), e.tiles.released)
        advanceTimeBy(51)
        assertEquals(listOf("a", "b"), e.host.liveRequests)
        advanceUntilIdle()
        assertEquals(listOf("a", "b", "c"), e.host.liveRequests)
        assertEquals(setOf(0, 1, 2), e.ui.value.multiView.tileErrors.keys)
        assertEquals(-1, e.ui.value.multiView.audioPlayingTileIndex)
        assertTrue(e.tiles.caps.isNotEmpty())
    }

    @Test
    fun rejectedSwapKeepsStaggeredStart() = runTest(dispatcher) {
        val e = env()
        repeat(3) { e.tiles.slots[it] = FakeSlot(it, "") }
        e.host.playable = setOf("a", "b", "c")
        e.c.assignMultiViewChannels(chans.take(3))
        e.c.swapMultiViewTile(2, channel("a"))
        advanceUntilIdle()
        assertEquals(0, e.ui.value.multiView.focusedTileIndex)
        assertEquals(listOf("a", "b", "c"), e.host.liveRequests)
    }

    @Test
    fun pendingSwapSkipsOriginalWhenHydrationCommits() = runTest(dispatcher) {
        val e = env()
        repeat(3) { e.tiles.slots[it] = FakeSlot(it, "") }
        e.host.playable = setOf("a", "b", "c", "d")
        e.store.lookupDelayMs = 150L
        e.store.hydrated["d"] = channel("d")
        e.c.assignMultiViewChannels(chans.take(3))
        e.c.swapMultiViewTile(2, channel("d", streamRef = ""))
        advanceTimeBy(101)
        assertEquals(listOf("a", "b"), e.host.liveRequests)
        advanceUntilIdle()
        assertEquals(listOf("a", "b", "d"), e.host.liveRequests)
        assertEquals("d", e.ui.value.multiView.tileChannels[2].channelId)
    }

    @Test
    fun missingSwapRestoresOriginalOnceWithoutDelayingOtherTiles() = runTest(dispatcher) {
        val e = env()
        repeat(3) { e.tiles.slots[it] = FakeSlot(it, "") }
        e.host.playable = setOf("a", "b", "c")
        e.store.lookupDelayMs = 150L
        e.c.assignMultiViewChannels(chans.take(3))
        e.c.swapMultiViewTile(1, channel("d", streamRef = ""))
        advanceTimeBy(101)
        assertEquals(listOf("a", "c"), e.host.liveRequests)
        advanceUntilIdle()
        assertEquals(listOf("a", "c", "b"), e.host.liveRequests)
        assertEquals("b", e.ui.value.multiView.tileChannels[1].channelId)
    }

    @Test
    fun missingSwapRechecksOriginalPermissionAfterLookup() = runTest(dispatcher) {
        val e = env()
        e.store.lookupDelayMs = 150L
        e.c.assignMultiViewChannels(chans.take(3))
        e.c.swapMultiViewTile(1, channel("d", streamRef = ""))
        advanceTimeBy(101)
        e.host.blockedChannelId = "b"
        advanceUntilIdle()
        assertEquals(listOf("a", "c"), e.host.liveRequests)
    }

    @Test
    fun staggerStopsWhenTheHostLeavesMultiView() = runTest(dispatcher) {
        val e = env()
        e.c.assignMultiViewChannels(chans.take(3))
        e.ui.update { it.copy(activeSection = NavSection.TV_GUIDE) }
        advanceUntilIdle()
        assertEquals(listOf("a"), e.host.liveRequests)
    }

    @Test
    fun assignIsIgnoredOutsideMultiViewInBackgroundOrWithPlayerOpen() = runTest(dispatcher) {
        val e = env(mvState(section = NavSection.TV_GUIDE))
        e.c.assignMultiViewChannels(chans)
        assertTrue(e.ui.value.multiView.tileChannels.isEmpty())
        e.ui.update { it.copy(activeSection = NavSection.MULTI_VIEW) }
        e.host.foreground = false
        e.c.assignMultiViewChannels(chans)
        assertTrue(e.ui.value.multiView.tileChannels.isEmpty())
        e.host.foreground = true
        e.ui.update { it.copy(singlePlayer = it.singlePlayer.copy(isSinglePlayerOpen = true)) }
        e.c.assignMultiViewChannels(chans)
        assertTrue(e.ui.value.multiView.tileChannels.isEmpty())
        assertNull(e.platform.savedTiles)
    }

    @Test
    fun assignWithUnsupportedBudgetToasts() = runTest(dispatcher) {
        val e = env(mvState(budget = MultiViewBudget(1, 1, 1, false, emptyList())))
        e.c.assignMultiViewChannels(chans)
        runCurrent()
        assertEquals("${VmStringKey.ERR_MULTIVIEW_DISABLED_SINGLE}", e.lastToast())
    }

    @Test
    fun assignWithNothingAllowedClearsTilesAndSavedIds() = runTest(dispatcher) {
        val e = env(mvState(tiles = chans.take(2)))
        e.host.allows = false
        e.c.assignMultiViewChannels(chans)
        runCurrent()
        assertEquals(1, e.platform.cleared)
        assertEquals(1, e.tiles.multiViewReleases)
        assertTrue(e.ui.value.multiView.tileChannels.isEmpty())
        assertEquals("${VmStringKey.ERR_MULTIVIEW_BUDGET_ALLOC}", e.lastToast())
    }

    @Test
    fun assignHydratesChannelsWithoutStreamRefFirst() = runTest(dispatcher) {
        val bare = channel("a", streamRef = "")
        val e = env(mvState().copy(allEnabledChannels = listOf(bare, channel("b"))))
        e.store.hydrated["a"] = channel("a")
        e.c.assignMultiViewChannels(listOf(bare, channel("b")))
        assertTrue(e.ui.value.multiView.tileChannels.isEmpty())
        runCurrent()
        assertEquals(listOf("a", "b"), e.ui.value.multiView.tileChannels.map { it.channelId })
        assertEquals("https://x/a.ts", e.ui.value.multiView.tileChannels[0].streamRef)
    }

    @Test
    fun assignReportsLimitedTilesNotice() = runTest(dispatcher) {
        val e = env(mvState(layout = "2-split"))
        e.c.assignMultiViewChannels(chans)
        assertEquals("${VmPluralKey.MULTIVIEW_LAYOUT_SUPPORTS_TILES}#2", e.ui.value.multiView.statusNotice)
    }

    @Test
    fun setLayoutWhileNotAssignableFitsTilesAndFiltersErrors() = runTest(dispatcher) {
        val start = mvState(tiles = chans, section = NavSection.TV_GUIDE).let {
            it.copy(multiView = it.multiView.copy(focusedTileIndex = 3, audioPlayingTileIndex = 0, tileErrors = mapOf(3 to "x")))
        }
        val e = env(start)
        e.c.setMultiViewLayout("2-split")
        val mv = e.ui.value.multiView
        assertEquals("2-split", mv.layout)
        assertEquals(2, mv.tileChannels.size)
        assertEquals(1, mv.focusedTileIndex)
        assertTrue(mv.tileErrors.isEmpty())
        assertTrue(e.host.liveRequests.isEmpty())
    }

    @Test
    fun setLayoutFallsBackToFirstAllowedLayout() = runTest(dispatcher) {
        val e = env(mvState(budget = MultiViewBudget(2, 2, 2, true, listOf("2-split"))))
        e.c.setMultiViewLayout("2x2")
        assertEquals("2-split", e.ui.value.multiView.layout)
    }

    @Test
    fun focusTileMovesAudioAndAppliesCapsAndSyncOffset() = runTest(dispatcher) {
        val e = env(mvState(tiles = chans.take(2)))
        e.c.focusMultiViewTile(1)
        assertEquals(1, e.ui.value.multiView.focusedTileIndex)
        assertEquals(1, e.ui.value.multiView.audioPlayingTileIndex)
        assertEquals(listOf(1), e.tiles.audioSlots)
        assertEquals(listOf(42), e.tiles.syncOffsets)
        assertEquals(listOf("2x2/1/2/true"), e.tiles.caps)
        e.c.focusMultiViewTile(5)
        assertEquals(1, e.tiles.audioSlots.size)
    }

    @Test
    fun smartScalingPersistsAndAppliesCapsOnlyInMultiView() = runTest(dispatcher) {
        val e = env(mvState(tiles = chans.take(2), section = NavSection.TV_GUIDE))
        e.c.setMultiViewSmartScaling(false)
        assertEquals(false, e.platform.smartScaling)
        assertFalse(e.ui.value.multiViewSmartScaling)
        assertTrue(e.tiles.caps.isEmpty())
        e.ui.update { it.copy(activeSection = NavSection.MULTI_VIEW) }
        e.c.setMultiViewSmartScaling(true)
        assertEquals(listOf("2x2/0/2/true"), e.tiles.caps)
    }

    @Test
    fun releasePlayersKeepsLayoutAndCancelsStagger() = runTest(dispatcher) {
        val e = env()
        e.c.assignMultiViewChannels(chans.take(3))
        e.c.releaseMultiViewPlayers()
        advanceUntilIdle()
        assertEquals(listOf("a"), e.host.liveRequests)
        assertEquals(MultiViewUiState(layout = "2x2"), e.ui.value.multiView)
        assertEquals(1, e.tiles.multiViewReleases)
    }

    @Test
    fun swapToDuplicateFeedFocusesExistingTile() = runTest(dispatcher) {
        val e = env(mvState(tiles = chans.take(2)))
        e.c.swapMultiViewTile(0, channel("b"))
        runCurrent()
        assertEquals(1, e.ui.value.multiView.focusedTileIndex)
        assertEquals("${VmStringKey.ERR_MULTIVIEW_ALREADY_ON_TILE}:Title b,2", e.lastToast())
    }

    @Test
    fun swapWithoutCredentialsMarksTheTileFailed() = runTest(dispatcher) {
        val e = env(mvState(tiles = chans.take(2)))
        e.c.swapMultiViewTile(0, channel("c"))
        val mv = e.ui.value.multiView
        assertEquals("c", mv.tileChannels[0].channelId)
        assertEquals(PlaybackErrorCode.UNAVAILABLE, mv.tileErrorCodes[0])
        assertEquals(listOf(0), e.tiles.released)
        assertEquals(1, mv.audioPlayingTileIndex)
    }

    @Test
    fun swapRefusedWhenChannelNotAllowed() = runTest(dispatcher) {
        val e = env(mvState(tiles = chans.take(2)))
        e.host.allows = false
        e.c.swapMultiViewTile(0, channel("c"))
        assertEquals("a", e.ui.value.multiView.tileChannels[0].channelId)
    }

    @Test
    fun returnResolvesRotatedAddressesAndDropsRemovedTile() = runTest(dispatcher) {
        val e = env(mvState(tiles = chans.take(3)))
        e.c.promoteMultiViewTileToFullscreen(2)
        val rotated = channel("a", streamRef = "https://x/rotated.ts")
        e.ui.update { it.copy(
            activeSection = NavSection.TV_GUIDE,
            allEnabledChannels = listOf(rotated, channel("c")),
            multiView = MultiViewUiState(layout = "2x2"),
        ) }
        e.c.returnToMultiView()
        assertEquals(listOf(rotated, channel("c")), e.ui.value.multiView.tileChannels)
        assertEquals(1, e.ui.value.multiView.focusedTileIndex)
    }

    @Test
    fun staggeredTileAllocationsPreserveAudibleOffset() = runTest(dispatcher) {
        val e = env()
        e.host.channelOffsets = mapOf("a" to 70, "b" to 130)
        e.host.playable = setOf("a", "b")
        e.tiles.slots[0] = FakeSlot(0, "")
        e.tiles.slots[1] = FakeSlot(1, "")
        e.c.assignMultiViewChannels(chans.take(2))
        advanceTimeBy(51)
        assertEquals(listOf(70, 70), e.tiles.allocatedOffsets)
        e.c.focusMultiViewTile(1)
        assertEquals(130, e.tiles.syncOffsets.last())
    }

    @Test
    fun promoteSnapshotsTilesAndReturnRestoresThem() = runTest(dispatcher) {
        val e = env(mvState(tiles = chans.take(3)))
        e.c.promoteMultiViewTileToFullscreen(2)
        assertEquals(listOf("c"), e.host.promoted.map { it.channelId })
        val snap = e.c.promotedMultiViewSnapshot
        assertNotNull(snap)
        assertEquals(2, snap!!.focusedTileIndex)

        e.ui.update { it.copy(activeSection = NavSection.TV_GUIDE, canReturnToMultiView = true, multiView = MultiViewUiState(layout = "2x2")) }
        e.c.returnToMultiView()
        assertNull(e.c.promotedMultiViewSnapshot)
        assertEquals(1, e.playback.closed)
        assertEquals(NavSection.MULTI_VIEW, e.ui.value.activeSection)
        assertFalse(e.ui.value.canReturnToMultiView)
        assertEquals(listOf("a", "b", "c"), e.ui.value.multiView.tileChannels.map { it.channelId })
        assertEquals(2, e.ui.value.multiView.focusedTileIndex)
        // First tile plus the restored audible tile start at once; the middle one is staggered.
        assertEquals(listOf("a", "c"), e.host.liveRequests)
    }

    @Test
    fun promoteOfRestrictedTileOpensSettings() = runTest(dispatcher) {
        val e = env(mvState(tiles = chans.take(2)))
        e.host.allows = false
        e.c.promoteMultiViewTileToFullscreen(0)
        assertEquals(listOf(NavSection.SETTINGS), e.host.sections)
        assertNull(e.c.promotedMultiViewSnapshot)
        assertTrue(e.host.promoted.isEmpty())
    }

    @Test
    fun returnWithoutBudgetClosesPlayerAndToasts() = runTest(dispatcher) {
        val e = env(mvState(tiles = chans.take(2)))
        e.c.promoteMultiViewTileToFullscreen(0)
        e.ui.update { it.copy(multiViewBudget = MultiViewBudget(1, 1, 1, false, emptyList())) }
        e.c.returnToMultiView()
        runCurrent()
        assertEquals(1, e.playback.closed)
        assertEquals("${VmStringKey.ERR_MULTIVIEW_UNAVAILABLE}", e.lastToast())
        e.c.returnToMultiView()
        assertEquals(1, e.playback.closed)
    }

    @Test
    fun savePresetGuardsAndSaves() = runTest(dispatcher) {
        val e = env(mvState())
        e.c.saveCurrentMultiViewPreset("x")
        runCurrent()
        assertEquals("${VmStringKey.ERR_MULTIVIEW_ADD_BEFORE_PRESET}", e.lastToast())

        e.ui.update { it.copy(multiView = it.multiView.copy(tileChannels = chans.take(2))) }
        e.c.saveCurrentMultiViewPreset("   ")
        runCurrent()
        val saved = e.store.saved.single()
        assertEquals("${VmStringKey.MULTIVIEW_DEFAULT_PRESET_NAME}:2", saved.name)
        assertEquals("[\"a\",\"b\"]", saved.channelIdsJson)
        assertEquals(NOW_MS, saved.createdAtEpochMs)
        assertTrue(saved.id.startsWith("mvp_"))
        assertEquals("${VmStringKey.ERR_MULTIVIEW_PRESET_SAVED}:${saved.name}", e.lastToast())

        e.store.saveResult = false
        e.c.saveCurrentMultiViewPreset("Full")
        runCurrent()
        assertEquals("${VmStringKey.ERR_LIMIT_MULTIVIEW_PRESETS}:${ConfigBackupCodec.MAX_MULTI_VIEW_PRESETS}", e.lastToast())
    }

    @Test
    fun savePresetIgnoredWhileRestricted() = runTest(dispatcher) {
        val e = env(mvState(tiles = chans.take(2)).copy(parent = ParentRules(enabled = true, unlocked = false)))
        e.c.saveCurrentMultiViewPreset("x")
        runCurrent()
        assertTrue(e.store.saved.isEmpty())
    }

    @Test
    fun loadPresetSwitchesSectionLayoutAndAssigns() = runTest(dispatcher) {
        val e = env(
            mvState(section = NavSection.TV_GUIDE, budget = MultiViewBudget(2, 2, 2, true, listOf("2-split"))),
        )
        e.host.onSelectSection = { section ->
            e.ui.update { it.copy(activeSection = section) }
        }
        val preset = MultiViewPresetEntity(
            id = "p1", name = "Sat", layoutMode = "2x2", channelIdsJson = "[\"b\",\"zz\",\"a\"]", createdAtEpochMs = 1L,
        )
        e.c.loadMultiViewPreset(preset)
        assertEquals(listOf(NavSection.MULTI_VIEW), e.host.sections)
        assertEquals(NavSection.MULTI_VIEW, e.ui.value.activeSection)
        assertEquals("2-split", e.ui.value.multiView.layout)
        assertEquals(0, e.playback.closed)
        assertEquals(listOf("b", "a"), e.ui.value.multiView.tileChannels.map { it.channelId })
        runCurrent()
        assertEquals("${VmStringKey.ERR_MULTIVIEW_PRESET_LOADED}:Sat", e.lastToast())
    }

    @Test
    fun loadPresetGuards() = runTest(dispatcher) {
        val e = env(mvState(budget = MultiViewBudget(1, 1, 1, false, emptyList())))
        val preset = MultiViewPresetEntity(id = "p", name = "N", layoutMode = "2x2", channelIdsJson = "[\"zz\"]", createdAtEpochMs = 1L)
        e.c.loadMultiViewPreset(preset)
        runCurrent()
        assertEquals("${VmStringKey.ERR_MULTIVIEW_REQUIRES_TWO}", e.lastToast())
        e.ui.update { it.copy(multiViewBudget = budget4) }
        e.c.loadMultiViewPreset(preset)
        runCurrent()
        assertEquals("${VmStringKey.ERR_MULTIVIEW_PRESET_EMPTY}:N", e.lastToast())
    }

    @Test
    fun deletePresetRunsOnIoAndToasts() = runTest(dispatcher) {
        val e = env()
        e.c.deleteMultiViewPreset(" ")
        e.c.deleteMultiViewPreset("p1")
        runCurrent()
        assertEquals(listOf("p1"), e.store.deleted)
        assertEquals("${VmStringKey.ERR_MULTIVIEW_PRESET_REMOVED}", e.lastToast())
    }

    @Test
    fun decoderCapClampsPersistsAndReenforcesBudget() = runTest(dispatcher) {
        val e = env(mvState(tiles = chans.take(2)))
        e.c.setMultiViewDecoderCap(9)
        assertEquals(4, e.platform.putCap)
        assertEquals(4, e.ui.value.multiViewDecoderCap)
        // One source with 4 connections over 4 visible channels keeps 4 tiles supported.
        assertTrue(e.ui.value.multiViewBudget.isMultiViewSupported)
        assertEquals(4, e.ui.value.multiViewBudget.maxConcurrentTiles)
    }

    @Test
    fun budgetWithoutSupportReleasesTilesAndLeavesMultiView() = runTest(dispatcher) {
        val e = env(mvState(tiles = chans.take(2)))
        e.c.enforceMultiViewBudgetOnActiveSlots(MultiViewBudget(1, 1, 1, false, emptyList()))
        assertEquals(1, e.tiles.multiViewReleases)
        assertEquals(NavSection.TV_GUIDE, e.ui.value.activeSection)
        assertEquals(MultiViewUiState(), e.ui.value.multiView)
        assertFalse(e.ui.value.multiViewBudget.isMultiViewSupported)
    }

    @Test
    fun budgetDroppingTilesOutsideMultiViewKeepsAudibleTile() = runTest(dispatcher) {
        val start = mvState(tiles = chans, section = NavSection.TV_GUIDE).let {
            it.copy(multiView = it.multiView.copy(audioPlayingTileIndex = 3, focusedTileIndex = 3))
        }
        val e = env(start)
        e.c.enforceMultiViewBudgetOnActiveSlots(MultiViewBudget(2, 2, 2, true, listOf("2-split")))
        val mv = e.ui.value.multiView
        assertEquals("2-split", mv.layout)
        assertEquals(2, mv.tileChannels.size)
        assertTrue("d" in mv.tileChannels.map { it.channelId })
        assertEquals(mv.tileChannels.indexOfFirst { it.channelId == "d" }, mv.audioPlayingTileIndex)
    }

    @Test
    fun decoderProbePersistsOnlyWithoutSavedPref() = runTest(dispatcher) {
        val e = env(mvState(budget = budget4).copy(multiViewDecoderCap = 2))
        assertEquals(2, e.c.recommendedDecoderCap)
        e.c.startDecoderCapProbe()
        runCurrent()
        assertEquals(3, e.c.recommendedDecoderCap)
        assertEquals(3, e.platform.putCap)
        assertEquals(3, e.ui.value.multiViewDecoderCap)

        val e2 = env(mvState().copy(multiViewDecoderCap = 2))
        e2.platform.hasCapPref = true
        e2.platform.probed = 1
        e2.c.startDecoderCapProbe()
        runCurrent()
        assertEquals(1, e2.c.recommendedDecoderCap)
        assertNull(e2.platform.putCap)
        assertEquals(2, e2.ui.value.multiViewDecoderCap)
    }

    @Test
    fun connectionBudgetRefreshUsesLatestRequestAndFallsBackOnSecretFailure() = runTest(dispatcher) {
        val e = env(mvState(tiles = chans.take(2)))
        e.c.refreshConnectionBudgetAsync(listOf(source()))
        e.c.refreshConnectionBudgetAsync(listOf(source()))
        runCurrent()
        assertEquals(1, e.host.secretsRefreshed)
        assertTrue(e.ui.value.multiViewBudget.isMultiViewSupported)

        e.secrets.fail = true
        e.c.refreshConnectionBudgetAsync(listOf(source()))
        runCurrent()
        assertEquals(1, e.host.secretsRefreshed)
        assertFalse(e.ui.value.multiViewBudget.isMultiViewSupported)
        assertEquals(NavSection.TV_GUIDE, e.ui.value.activeSection)
    }

    @Test
    fun cancelBudgetRefreshDropsPendingRecompute() = runTest(dispatcher) {
        val e = env(mvState(tiles = chans.take(2)))
        e.c.refreshConnectionBudgetAsync(listOf(source()))
        e.c.cancelBudgetRefresh()
        runCurrent()
        assertEquals(0, e.host.secretsRefreshed)
        assertEquals(budget4, e.ui.value.multiViewBudget)
    }

    @Test
    fun setMultiViewDecoderCapIsNotClobberedByInFlightConnectionBudgetRefresh() = runTest(dispatcher) {
        val budget2 = MultiViewBudget(2, 2, 2, true, listOf("2-split"))
        val defaultQueue = QueuedDispatcher()
        val e = env(
            initial = mvState(layout = "2-split", budget = budget2).copy(multiViewDecoderCap = 2),
            defaultDispatcher = defaultQueue,
        )
        // Start connection budget refresh while cap == 2; pause its off-Main computeBudget call.
        e.c.refreshConnectionBudgetAsync(listOf(source()))
        runCurrent()
        assertEquals(1, defaultQueue.queue.size)

        // User raises decoder cap to 4 and enters 4-way 2x2 multiview before the stale compute resumes.
        e.c.setMultiViewDecoderCap(4)
        e.c.setMultiViewLayout("2x2")
        e.c.assignMultiViewChannels(chans)
        assertEquals(4, e.ui.value.multiViewDecoderCap)
        assertEquals(4, e.ui.value.multiViewBudget.maxConcurrentTiles)
        assertEquals(listOf("a", "b", "c", "d"), e.ui.value.multiView.tileChannels.map { it.channelId })

        // Resume the stale cap-2 off-Main job and let any follow-up cap-4 refresh settle.
        repeat(4) {
            defaultQueue.drain()
            runCurrent()
        }
        advanceUntilIdle()
        defaultQueue.drain()
        advanceUntilIdle()

        assertEquals(4, e.ui.value.multiViewDecoderCap)
        assertEquals(4, e.ui.value.multiViewBudget.maxConcurrentTiles)
        assertTrue("2x2" in e.ui.value.multiViewBudget.allowedLayouts)
        assertEquals("2x2", e.ui.value.multiView.layout)
        assertEquals(listOf("a", "b", "c", "d"), e.ui.value.multiView.tileChannels.map { it.channelId })
        assertTrue("src" in e.ui.value.multiViewBudget.accountBySource)
    }

    @Test
    fun setMultiViewDecoderCapIsNotClobberedByLateDecoderCapProbe() = runTest(dispatcher) {
        val budget2 = MultiViewBudget(2, 2, 2, true, listOf("2-split"))
        val defaultQueue = QueuedDispatcher()
        val mainQueue = QueuedDispatcher()
        val platform = FakePlatform().apply {
            probed = 2
            hasCapPref = false
        }
        val e = env(
            initial = mvState(layout = "2-split", budget = budget2).copy(multiViewDecoderCap = 2),
            platform = platform,
            defaultDispatcher = defaultQueue,
            mainImmediate = mainQueue,
        )

        // Start decoder probe and run its off-Main work so the Main commit block is queued with probedCap == 2.
        e.c.startDecoderCapProbe()
        defaultQueue.drain()
        assertEquals(2, e.c.recommendedDecoderCap)
        assertEquals(1, mainQueue.queue.size)

        // User explicitly sets cap 4 and opens 4-way 2x2 multiview before the probe resumes on Main.
        e.c.setMultiViewDecoderCap(4)
        e.c.setMultiViewLayout("2x2")
        e.c.assignMultiViewChannels(chans)
        assertEquals(4, platform.putCap)
        assertEquals(4, e.ui.value.multiViewDecoderCap)
        assertEquals(4, e.ui.value.multiViewBudget.maxConcurrentTiles)

        // Now deliver the late probe commit on Main; it must NOT clobber cap 4 or saved pref 4.
        mainQueue.drain()
        defaultQueue.drain()
        advanceUntilIdle()

        assertEquals(4, platform.putCap)
        assertEquals(4, e.ui.value.multiViewDecoderCap)
        assertEquals(4, e.ui.value.multiViewBudget.maxConcurrentTiles)
        assertEquals("2x2", e.ui.value.multiView.layout)
        assertEquals(listOf("a", "b", "c", "d"), e.ui.value.multiView.tileChannels.map { it.channelId })
    }

    @Test
    fun connectionBudgetRefreshRecomputesInsteadOfWritingStaleSnapshotWhenUiMutatesOffMain() = runTest(dispatcher) {
        val budget2 = MultiViewBudget(2, 2, 2, true, listOf("2-split"))
        val defaultQueue = QueuedDispatcher()
        val e = env(
            initial = mvState(layout = "2-split", budget = budget2).copy(multiViewDecoderCap = 2),
            defaultDispatcher = defaultQueue,
        )
        e.c.refreshConnectionBudgetAsync(listOf(source()))
        runCurrent()
        assertEquals(1, defaultQueue.queue.size)

        // Mutate multiViewDecoderCap directly (without bumping budgetRefreshGen) while computeBudget is in flight.
        e.ui.update { it.copy(multiViewDecoderCap = 4) }

        repeat(4) {
            defaultQueue.drain()
            runCurrent()
        }
        advanceUntilIdle()

        assertEquals(4, e.ui.value.multiViewDecoderCap)
        assertEquals(4, e.ui.value.multiViewBudget.maxConcurrentTiles)
        assertTrue("2x2" in e.ui.value.multiViewBudget.allowedLayouts)
    }

    @Test
    fun processDeathRestoreAssignsSavedTilesOnce() = runTest(dispatcher) {
        val e = env(mvState(), FakePlatform(savedIds = listOf("b", "missing", "a")))
        e.c.maybeRestorePendingTiles(chans)
        assertEquals(listOf("b", "a"), e.ui.value.multiView.tileChannels.map { it.channelId })
        e.ui.update { it.copy(multiView = MultiViewUiState(layout = "2x2")) }
        e.c.maybeRestorePendingTiles(chans)
        assertTrue(e.ui.value.multiView.tileChannels.isEmpty())
    }

    @Test
    fun processDeathRestoreWaitsForMultiViewSection() = runTest(dispatcher) {
        val e = env(mvState(section = NavSection.TV_GUIDE), FakePlatform(savedIds = listOf("a", "b")))
        e.c.maybeRestorePendingTiles(chans)
        assertTrue(e.ui.value.multiView.tileChannels.isEmpty())
        e.ui.update { it.copy(activeSection = NavSection.MULTI_VIEW) }
        e.c.maybeRestorePendingTiles(chans)
        assertEquals(listOf("a", "b"), e.ui.value.multiView.tileChannels.map { it.channelId })
    }

    @Test
    fun firstFrameClearsTileErrorWithoutStealingAudio() = runTest(dispatcher) {
        val start = mvState(tiles = chans.take(2)).let {
            it.copy(
                multiView = it.multiView.copy(
                    focusedTileIndex = 0,
                    audioPlayingTileIndex = 1,
                    tileErrors = mapOf(0 to "x"),
                    tileErrorCodes = mapOf(0 to PlaybackErrorCode.UNAVAILABLE),
                ),
            )
        }
        val e = env(start)
        e.c.onTileFirstFrame(0)
        assertTrue(e.ui.value.multiView.tileErrors.isEmpty())
        assertEquals(1, e.ui.value.multiView.audioPlayingTileIndex)
        assertTrue(e.tiles.audioSlots.isEmpty())
        e.c.onTileFirstFrame(1)
        assertTrue(e.tiles.audioSlots.isEmpty())
    }

    @Test
    fun fallbackToSingleViewOpensFocusedTile() = runTest(dispatcher) {
        val start = mvState(tiles = chans.take(2)).let { it.copy(multiView = it.multiView.copy(focusedTileIndex = 1)) }
        val e = env(start)
        e.c.fallbackToSingleView()
        runCurrent()
        assertEquals(listOf<Pair<ChannelEntity, String?>>(channel("b") to null), e.playback.opened)
        assertEquals(1, e.tiles.multiViewReleases)
        assertEquals("${VmStringKey.ERR_TV_DECODER_LIMIT_FALLBACK}", e.lastToast())
    }

    @Test
    fun retryHydratesTileThenStartsIt() = runTest(dispatcher) {
        val bare = channel("a", streamRef = "")
        val e = env(mvState(tiles = listOf(bare, channel("b"))))
        e.store.hydrated["a"] = channel("a")
        e.c.retryMultiViewTile(0)
        runCurrent()
        assertEquals("https://x/a.ts", e.ui.value.multiView.tileChannels[0].streamRef)
        assertEquals(listOf("reset0"), e.tiles.calls)
        assertEquals(listOf("a"), e.host.liveRequests)
    }

    @Test
    fun scheduledTileReloadWithoutLiveSlotDoesNothing() = runTest(dispatcher) {
        val e = env(mvState(tiles = chans.take(2)))
        e.c.scheduleTileReloadAfterEnd(0, 1_000L, 1L, "a")
        e.c.scheduleTileRetryAfterError(0, 500L, 1L, "a", StreamFormat.AUTO, false)
        advanceUntilIdle()
        assertTrue(e.host.liveRequests.isEmpty())
    }

    @Test
    fun cancellingParentStopsStaggerAndHydrate() = runTest(dispatcher) {
        val e = env()
        e.c.assignMultiViewChannels(chans.take(3))
        e.parent.cancel()
        advanceUntilIdle()
        assertEquals(listOf("a"), e.host.liveRequests)
    }

    @Test
    fun cancelHydrateDropsPendingAssignment() = runTest(dispatcher) {
        val bare = channel("a", streamRef = "")
        val e = env(mvState().copy(allEnabledChannels = listOf(bare, channel("b"))))
        e.store.hydrated["a"] = channel("a")
        e.c.assignMultiViewChannels(listOf(bare, channel("b")))
        e.c.cancelHydrate()
        runCurrent()
        assertTrue(e.ui.value.multiView.tileChannels.isEmpty())
    }

    // ---- Budget enforcement and tile audio ----

    @Test
    fun budgetChangeThatKeepsEveryTileOnlyPublishesTheBudgetAndKeepsAudio() = runTest(dispatcher) {
        val start = mvState(tiles = chans.take(2)).let {
            it.copy(multiView = it.multiView.copy(focusedTileIndex = 1, audioPlayingTileIndex = 1))
        }
        val e = env(start)
        val budget3 = MultiViewBudget(3, 3, 3, true, listOf("2-split", "2x2"))
        e.c.enforceMultiViewBudgetOnActiveSlots(budget3)
        val mv = e.ui.value.multiView
        assertEquals(budget3, e.ui.value.multiViewBudget)
        assertEquals("2x2", mv.layout)
        assertEquals(listOf("a", "b"), mv.tileChannels.map { it.channelId })
        assertEquals(1, mv.audioPlayingTileIndex)
        assertEquals(1, mv.focusedTileIndex)
        assertEquals(0, e.tiles.multiViewReleases, "no tile restarts or releases")
        assertTrue(e.host.liveRequests.isEmpty())
    }

    @Test
    fun budgetWithoutTilesOnlyRefitsTheLayout() = runTest(dispatcher) {
        val e = env(mvState(layout = "1+3"))
        val small = MultiViewBudget(2, 2, 2, true, listOf("2-split"))
        e.c.enforceMultiViewBudgetOnActiveSlots(small)
        assertEquals("2-split", e.ui.value.multiView.layout)
        assertEquals(small, e.ui.value.multiViewBudget)
        assertTrue(e.ui.value.multiView.tileChannels.isEmpty())
        assertEquals(0, e.tiles.multiViewReleases)
    }

    @Test
    fun budgetDropsTilesFromADisabledSourceAndMovesAudioToASurvivingTile() = runTest(dispatcher) {
        val orphan = channel("e", source = "src2")
        val start = mvState(tiles = listOf(chans[0], chans[1], orphan), section = NavSection.TV_GUIDE).let {
            it.copy(
                sources = listOf(source(), source("src2").copy(enabled = false)),
                allEnabledChannels = chans + orphan,
                multiView = it.multiView.copy(focusedTileIndex = 2, audioPlayingTileIndex = 2, tileErrors = mapOf(0 to "stale")),
            )
        }
        val e = env(start)
        e.c.enforceMultiViewBudgetOnActiveSlots(budget4)
        val mv = e.ui.value.multiView
        assertEquals(listOf("a", "b"), mv.tileChannels.map { it.channelId })
        assertEquals(1, mv.focusedTileIndex, "focus clamps to the last surviving tile")
        assertEquals(1, mv.audioPlayingTileIndex, "audio follows focus")
        assertTrue(mv.tileErrors.isEmpty(), "a reshuffle clears per-index tile errors")
    }

    @Test
    fun budgetTrimsTilesToThePerSourceConnectionLimit() = runTest(dispatcher) {
        val start = mvState(tiles = chans.take(3), section = NavSection.TV_GUIDE).copy(sources = listOf(source(max = 2)))
        val e = env(start)
        e.c.enforceMultiViewBudgetOnActiveSlots(budget4)
        val mv = e.ui.value.multiView
        assertEquals(listOf("a", "b"), mv.tileChannels.map { it.channelId })
        assertEquals(0, mv.audioPlayingTileIndex)
    }

    @Test
    fun budgetThatLeavesNoTileInMultiViewReleasesSlotsAndResetsAudio() = runTest(dispatcher) {
        val orphan = channel("e", source = "src2")
        val start = mvState(tiles = listOf(orphan)).let {
            it.copy(
                sources = listOf(source(), source("src2").copy(enabled = false)),
                allEnabledChannels = chans + orphan,
                multiView = it.multiView.copy(audioPlayingTileIndex = 0, tileErrors = mapOf(0 to "x")),
            )
        }
        val e = env(start)
        e.c.enforceMultiViewBudgetOnActiveSlots(budget4)
        assertEquals(1, e.tiles.multiViewReleases)
        val mv = e.ui.value.multiView
        assertTrue(mv.tileChannels.isEmpty())
        assertEquals(0, mv.focusedTileIndex)
        assertEquals(0, mv.audioPlayingTileIndex)
        assertTrue(mv.tileErrors.isEmpty())
        assertEquals(NavSection.MULTI_VIEW, e.ui.value.activeSection, "the section is left alone")
    }

    @Test
    fun focusingAFailedTileKeepsAudioOnTheHealthyTile() = runTest(dispatcher) {
        val start = mvState(tiles = chans.take(2)).let {
            it.copy(multiView = it.multiView.copy(audioPlayingTileIndex = 0, tileErrors = mapOf(1 to "offline")))
        }
        val e = env(start)
        e.c.focusMultiViewTile(1)
        val mv = e.ui.value.multiView
        assertEquals(1, mv.focusedTileIndex)
        assertEquals(0, mv.audioPlayingTileIndex)
        assertEquals(listOf(0), e.tiles.audioSlots)
    }

    @Test
    fun firstFrameOnTheFocusedTileReclaimsAudioWhenNothingWasAudible() = runTest(dispatcher) {
        val start = mvState(tiles = chans.take(2)).let {
            it.copy(
                multiView = it.multiView.copy(
                    focusedTileIndex = 1,
                    audioPlayingTileIndex = -1,
                    tileErrors = mapOf(0 to "x", 1 to "y"),
                ),
            )
        }
        val e = env(start)
        e.c.onTileFirstFrame(1)
        val mv = e.ui.value.multiView
        assertEquals(mapOf(0 to "x"), mv.tileErrors)
        assertEquals(1, mv.audioPlayingTileIndex)
        assertEquals(listOf(1), e.tiles.audioSlots)
    }

    @Test
    fun firstFrameOnATileWithoutAnErrorChangesNothing() = runTest(dispatcher) {
        val start = mvState(tiles = chans.take(2)).let {
            it.copy(multiView = it.multiView.copy(audioPlayingTileIndex = 0))
        }
        val e = env(start)
        val before = e.ui.value
        e.c.onTileFirstFrame(1)
        assertTrue(before === e.ui.value)
        assertTrue(e.tiles.audioSlots.isEmpty())
    }

    @Test
    fun retryMultiViewTileFlipsXtreamTsToHlsAndPreservesFlippedUrl() = runTest(dispatcher) {
        val tsUrl = "https://example.invalid/live/demo/token/101.ts"
        val ch = channel("a", streamRef = tsUrl)
        val startedStreams = mutableListOf<Triple<Int, String, StreamFormat>>()
        var currentUrl = tsUrl
        var currentFmt = StreamFormat.PROGRESSIVE_TS
        var flippedFlag = false
        val recordingTiles = object : TilePlayback {
            private val slot = object : TileSlot {
                override val slotIndex: Int = 0
                override val isMultiViewMode: Boolean = true
                override val prepGen: Long = 1L
                override val currentChannelId: String = "a"
                override val currentStreamUrl: String get() = currentUrl
                override val currentFormat: StreamFormat get() = currentFmt
                override val preferExtensionAudio: Boolean = false
                override val formatFlipAttempted: Boolean get() = flippedFlag
                override val status: SlotPlaybackStatus = SlotPlaybackStatus.READY
                override val isConnecting: Boolean = false
                override val hasError: Boolean = false
                override val capacityOwner: Any = this
            }
            override fun getSlot(slotIndex: Int): TileSlot? = if (slotIndex == 0) slot else null
            override fun releaseUnusedBeforeAllocate(keepSlots: Set<Int>) = Unit
            override fun stopStream(slot: TileSlot, clearItems: Boolean) = Unit
            override fun releaseSlot(slotIndex: Int) = Unit
            override fun releaseMultiViewSlots() = Unit
            override fun setFocusedAudioSlot(focusedSlotIndex: Int) = Unit
            override fun updateAudioSyncOffsetMs(offsetMs: Int) = Unit
            override fun getOrCreateSlot(
                slotIndex: Int,
                isMultiView: Boolean,
                preferExtensionAudio: Boolean,
                config: PlayerEngineConfig,
                isLiveContent: Boolean,
            ): TileSlot = slot
            override fun playStream(
                slot: TileSlot,
                channelId: String,
                request: ResolvedPlaybackRequest,
                isLive: Boolean,
                forcedFormat: StreamFormat,
            ) {
                currentUrl = request.url
                currentFmt = forcedFormat
                startedStreams += Triple(slot.slotIndex, request.url, forcedFormat)
            }
            override fun resetSlotRetryFlags(slotIndex: Int) { flippedFlag = false }
            override fun updateMultiViewTileVideoCaps(layout: String, focusedSlotIndex: Int, tileCount: Int, smartScalingEnabled: Boolean) = Unit
        }
        val parent = CoroutineScope(SupervisorJob(backgroundScope.coroutineContext[kotlinx.coroutines.Job]) + dispatcher)
        try {
            val ui = FakeUi(mvState(tiles = listOf(ch)))
            val host = object : MultiViewHost {
                override fun isHostForeground() = true
                override fun allowsChannelWithPrefs(channel: ChannelEntity, rules: ParentRules, channelPrefs: Map<String, ChannelPrefEntity>) = true
                override suspend fun allowsCurrentBroadcast(channel: ChannelEntity) = true
                override fun resolveAuthoritativeChannel(channel: ChannelEntity) = channel
                override fun liveRequest(channel: ChannelEntity) = ResolvedPlaybackRequest(url = channel.streamRef, userAgent = "DialbirdTest")
                override fun currentEngineConfig(channelId: String?) = PlayerEngineConfig()
                override fun selectSection(section: NavSection) = Unit
                override fun openPromotedTile(channel: ChannelEntity) = Unit
                override fun refreshActiveConfiguredSecrets() = Unit
            }
            val ctrl = MultiViewController(
                parent = parent,
                ui = ui,
                host = host,
                playback = FakePlayback(ui),
                playerPool = recordingTiles,
                platform = FakePlatform(),
                store = FakeStore(),
                secretStore = FakeSecrets(),
                circuitBreaker = FailoverCircuitBreaker(),
                configMutex = Mutex(),
                toasts = ToastController(parent, mainImmediate = dispatcher),
                strings = FakeStrings,
                initialDecoderCap = 4,
                ioDispatcher = dispatcher,
                defaultDispatcher = dispatcher,
                mainImmediate = dispatcher,
                nowMs = { NOW_MS },
            )

            flippedFlag = true
            ctrl.retryMultiViewTile(tileIndex = 0, resetRecovery = false, forcedFormat = StreamFormat.HLS)
            assertEquals(
                Triple(0, "https://example.invalid/live/demo/token/101.m3u8", StreamFormat.HLS),
                startedStreams.last(),
            )

            // Subsequent hold/reload retry preserves the flipped .m3u8 URL.
            ctrl.retryMultiViewTile(tileIndex = 0, resetRecovery = false, forcedFormat = StreamFormat.HLS)
            assertEquals(
                Triple(0, "https://example.invalid/live/demo/token/101.m3u8", StreamFormat.HLS),
                startedStreams.last(),
            )

            // Explicit user reset restores original .ts URL and AUTO format.
            ctrl.retryMultiViewTile(tileIndex = 0, resetRecovery = true)
            assertEquals(
                Triple(0, tsUrl, StreamFormat.AUTO),
                startedStreams.last(),
            )
        } finally {
            parent.cancel()
        }
    }

    @Test
    fun addOrSwapMultiViewTileAssignsOnEmptyAndAppendsAndSwaps() = runTest(dispatcher) {
        val e = env(mvState(tiles = emptyList()))
        e.c.addOrSwapMultiViewTile(0, chans[0])
        assertEquals(listOf("a"), e.ui.value.multiView.tileChannels.map { it.channelId })

        e.c.addOrSwapMultiViewTile(1, chans[1])
        assertEquals(listOf("a", "b"), e.ui.value.multiView.tileChannels.map { it.channelId })

        e.c.addOrSwapMultiViewTile(0, chans[2])
        assertEquals(listOf("c", "b"), e.ui.value.multiView.tileChannels.map { it.channelId })
    }

    @Test
    fun playbackEngineTilePlaybackFencesInFlightOpenAndReleasesOnMultiViewExit() = runTest(dispatcher) {
        val parent = CoroutineScope(SupervisorJob(backgroundScope.coroutineContext[kotlinx.coroutines.Job]) + dispatcher)
        try {
            val releasedSlots = mutableListOf<Int>()
            val openedUrls = mutableListOf<String>()
            val slotsFlow = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            val fakeEngine = object : PlaybackEngine {
                override val slots: StateFlow<Map<Int, PlayerSlotState>> = slotsFlow
                override fun acquireSlot(slotId: Int): PlayerSlotHandle = object : PlayerSlotHandle {
                    @Throws(Exception::class)
                    override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {
                        gate.await()
                        openedUrls += request.url
                        slotsFlow.update { it + (slotId to PlayerSlotState(slotId = slotId, channelId = config.channelId, isMultiView = config.isMultiView, currentStreamUrl = request.url)) }
                    }
                    override fun play() = Unit
                    override fun pause() = Unit
                    override fun seekTo(positionMs: Long) = Unit
                    override fun stop() = Unit
                    override fun setVolume(volume: Float) = Unit
                    override fun setPlaybackSpeed(speed: Float) = Unit
                    override fun setAudioDelayMs(delayMs: Long) = Unit
                    override fun setLoudnessMode(mode: com.dialbird.app.player.BroadcastLoudnessMode) = Unit
                    override fun selectTrack(type: com.dialbird.app.player.TrackType, trackId: String?) = Unit
                    override fun setVideoDecoderOverride(mode: com.dialbird.app.player.VideoDecoderMode?) = Unit
                    override fun snapshotDiagnostics() = com.dialbird.app.player.StreamDiagnosticsSnapshot.EMPTY
                }
                override fun releaseSlot(slotId: Int) {
                    releasedSlots += slotId
                    slotsFlow.update { it - slotId }
                }
                override fun supportsSoftwareVideoDecoder() = false
                override fun recommendedMaxMultiViewSlots() = 2
            }
            val tiles = PlaybackEngineTilePlayback(fakeEngine, parent, mainImmediate = dispatcher)
            val slot0 = tiles.getOrCreateSlot(0, isMultiView = true)
            tiles.playStream(slot0, "a", ResolvedPlaybackRequest("https://example.invalid/a.ts", "UA"))
            runCurrent()
            assertTrue(slotsFlow.value.isEmpty(), "open is still suspended before slots map populates")

            tiles.releaseMultiViewSlots()
            gate.complete(Unit)
            runCurrent()

            assertEquals(listOf(0), releasedSlots)
            assertTrue(openedUrls.isEmpty(), "cancelled in-flight open must not finish after releaseMultiViewSlots")
        } finally {
            parent.cancel()
        }
    }

    @Test
    fun tileOpenThatThrowsIsNotAnUncaughtException() = runTest(dispatcher) {
        val parent = CoroutineScope(SupervisorJob(backgroundScope.coroutineContext[kotlinx.coroutines.Job]) + dispatcher)
        try {
            val opened = mutableListOf<String>()
            val engine = object : PlaybackEngine {
                override val slots: StateFlow<Map<Int, PlayerSlotState>> = MutableStateFlow(emptyMap())
                override fun acquireSlot(slotId: Int): PlayerSlotHandle = object : PlayerSlotHandle {
                    @Throws(Exception::class)
                    override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {
                        opened += config.channelId
                        if (config.channelId == "refused") error("no address")
                    }
                    override fun play() = Unit
                    override fun pause() = Unit
                    override fun seekTo(positionMs: Long) = Unit
                    override fun stop() = Unit
                    override fun setVolume(volume: Float) = Unit
                    override fun setPlaybackSpeed(speed: Float) = Unit
                    override fun setAudioDelayMs(delayMs: Long) = Unit
                    override fun setLoudnessMode(mode: com.dialbird.app.player.BroadcastLoudnessMode) = Unit
                    override fun selectTrack(type: com.dialbird.app.player.TrackType, trackId: String?) = Unit
                    override fun setVideoDecoderOverride(mode: com.dialbird.app.player.VideoDecoderMode?) = Unit
                    override fun snapshotDiagnostics() = com.dialbird.app.player.StreamDiagnosticsSnapshot.EMPTY
                }
                override fun releaseSlot(slotId: Int) = Unit
                override fun supportsSoftwareVideoDecoder() = false
                override fun recommendedMaxMultiViewSlots() = 2
            }
            val tiles = PlaybackEngineTilePlayback(engine, parent, mainImmediate = dispatcher)
            val slot = tiles.getOrCreateSlot(0, isMultiView = true)
            for (channel in listOf("refused", "next")) {
                tiles.playStream(slot, channel, ResolvedPlaybackRequest("https://example.invalid/$channel.ts", "UA"))
                runCurrent()
            }
            assertEquals(listOf("refused", "next"), opened)
        } finally {
            parent.cancel()
        }
    }

    @Test
    fun releaseMultiViewSlotsCancelsPendingTileHydration() = runTest(dispatcher) {
        val parent = CoroutineScope(SupervisorJob(backgroundScope.coroutineContext[kotlinx.coroutines.Job]) + dispatcher)
        try {
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            val hydratingStore = object : MultiViewStore {
                override suspend fun channelById(channelId: String): ChannelEntity? {
                    gate.await()
                    return channel(channelId, streamRef = "https://example.invalid/$channelId.ts")
                }
                override suspend fun savePresetIfRoom(entity: MultiViewPresetEntity, maxPresets: Int) = true
                override suspend fun deletePreset(id: String) = Unit
            }
            val ui = FakeUi(mvState(tiles = listOf(channel("a", streamRef = ""))))
            val tiles = FakeTiles()
            val ctrl = MultiViewController(
                parent = parent,
                ui = ui,
                host = FakeHost(),
                playback = FakePlayback(ui),
                playerPool = tiles,
                platform = FakePlatform(),
                store = hydratingStore,
                secretStore = FakeSecrets(),
                circuitBreaker = FailoverCircuitBreaker(),
                configMutex = Mutex(),
                toasts = ToastController(parent, mainImmediate = dispatcher),
                strings = FakeStrings,
                initialDecoderCap = 4,
                ioDispatcher = dispatcher,
                defaultDispatcher = dispatcher,
                mainImmediate = dispatcher,
                nowMs = { NOW_MS },
            )

            ctrl.retryMultiViewTile(0)
            runCurrent()
            ctrl.releaseMultiViewSlotsOnly()
            gate.complete(Unit)
            runCurrent()

            assertTrue(ui.value.multiView.tileChannels.single().streamRef.isEmpty())
        } finally {
            parent.cancel()
        }
    }

    @Test
    fun retryMultiViewTileFailsClosedWhenHydratedStreamStillEmpty() = runTest(dispatcher) {
        val e = env(mvState(tiles = listOf(channel("a", streamRef = ""))))
        try {
            e.store.hydrated["a"] = channel("a", streamRef = "")

            e.c.retryMultiViewTile(0)
            runCurrent()

            assertEquals(PlaybackErrorCode.UNAVAILABLE, e.ui.value.multiView.tileErrorCodes[0])
            assertEquals("ERR_SOURCE_CREDS_UNAVAILABLE", e.ui.value.multiView.tileErrors[0])
        } finally {
            e.parent.cancel()
        }
    }

    @Test
    fun manualTileReplacementSupersedesCachedAutoFill() = runTest(dispatcher) {
        val sports = listOf(channel("a").copy(title = "ESPN"), channel("b").copy(title = "Golf"))
        val news = channel("news")
        val movies = channel("movies")
        val catalog = sports + listOf(news, movies)
        val e = env(mvState(tiles = sports).copy(allEnabledChannels = catalog, visibleChannels = catalog))
        e.host.playable = catalog.map { it.channelId }.toSet()
        sports.forEachIndexed { index, feed -> e.tiles.slots[index] = FakeSlot(index, feed.channelId) }
        e.store.hydrated[news.channelId] = news
        e.store.hydrated[movies.channelId] = movies
        try {
            e.c.autoFillMultiView()
            testScheduler.advanceUntilIdle()
            assertEquals(setOf("a", "b"), e.ui.value.multiView.tileChannels.map { it.channelId }.toSet())

            e.c.autoFillMultiView()
            e.c.addOrSwapMultiViewTile(0, news.copy(streamRef = ""))
            testScheduler.advanceUntilIdle()
            assertEquals(news.channelId, e.ui.value.multiView.tileChannels.first().channelId)

            e.c.addOrSwapMultiViewTile(1, movies.copy(streamRef = ""))
            e.c.autoFillMultiView()
            testScheduler.advanceUntilIdle()
            assertEquals(setOf("a", "b"), e.ui.value.multiView.tileChannels.map { it.channelId }.toSet())
        } finally {
            e.parent.cancel()
        }
    }

    @Test
    fun swapMultiViewTilePersistsTileIds() = runTest(dispatcher) {
        val e = env(mvState(tiles = chans.take(2)))
        e.c.swapMultiViewTile(0, chans[2])
        assertEquals(listOf("c", "b"), e.platform.savedTiles)
        e.parent.cancel()
    }

    @Test
    fun pipSwapsInBothDirectionsWithoutZoomOrPlayerRestart() = runTest(dispatcher) {
        val e = recoveryEnv()
        e.c.setMultiViewLayout("PIP")
        e.tiles.calls.clear()
        for (index in listOf(1, 0)) {
            e.c.swapFocusBetweenTilesZeroRebuffer(index)
            val mv = e.ui.value.multiView
            assertEquals(index, mv.primaryTileIndex)
            assertEquals(index, mv.focusedTileIndex)
            assertEquals(index, mv.audioPlayingTileIndex)
            assertEquals(index, e.tiles.audioSlots.last())
            assertEquals("1+3/$index/2/true", e.tiles.caps.last())
            assertNull(mv.zoomedTileIndex)
            assertEquals(listOf("healthy", "a"), mv.tileChannels.map { it.channelId })
        }
        e.c.focusAndZoomTileZeroRebuffer(0)
        e.c.swapFocusBetweenTilesZeroRebuffer(1)
        assertEquals(1, e.ui.value.multiView.zoomedTileIndex)
        e.c.clearTileZoomZeroRebuffer()
        assertNull(e.ui.value.multiView.zoomedTileIndex)
        assertTrue(e.tiles.calls.isEmpty())
    }

    @Test
    fun onePlusThreePrioritizesActualHeroEvenWhenAudioMovesToAnotherTile() = runTest(dispatcher) {
        val e = env(mvState(tiles = chans, layout = "1+3"))
        e.c.swapFocusBetweenTilesZeroRebuffer(3)
        e.c.focusMultiViewTile(1)
        assertEquals(1, e.tiles.audioSlots.last())
        assertEquals(3, e.ui.value.multiView.primaryTileIndex)
        assertEquals("1+3/3/4/true", e.tiles.caps.last())
        fun cap(slot: Int) = MultiViewBudgetPolicy.computeTileVideoCap("1+3", slot, 3, 4, DeviceMemoryTier.STANDARD)
        assertEquals(1080, cap(3).maxHeight)
        assertEquals(720, cap(0).maxHeight)
        assertEquals(30, cap(0).maxFrameRate)
    }

    @Test
    fun zoomAndClearZoomApplyLowBitrateCapsAndRestoreOnClear() = runTest(dispatcher) {
        val e = env(mvState(tiles = chans.take(2)).copy(multiViewSmartScaling = false))
        e.c.focusAndZoomTileZeroRebuffer(1, toggleZoom = true)
        assertEquals(listOf("2-split/1/2/true"), e.tiles.caps)

        e.c.clearTileZoomZeroRebuffer()
        assertEquals(listOf("2-split/1/2/true", "2x2/1/2/false"), e.tiles.caps)
        e.parent.cancel()
    }

    private val restrictedRules = ParentRules(enabled = true, unlocked = false, maxRating = "TV-G")
    private val ratingMessage = VmStringKey.PARENTAL_ACCESS_REQUIRED_CHANNEL.name

    private fun Env.plays() = tiles.calls.filter { it.startsWith("play") }

    @Test
    fun overLimitProgrammeNeverStartsWhenTilesAreAssigned() = runTest(dispatcher) {
        val e = env(mvState().copy(parent = restrictedRules))
        e.host.playable = setOf("a", "b", "c")
        e.host.overLimit += listOf("a", "c")
        repeat(3) { e.tiles.slots[it] = FakeSlot(it, "") }
        e.c.assignMultiViewChannels(chans.take(3))
        advanceTimeBy(500)
        runCurrent()
        assertEquals(listOf("play1:b:https://x/b.ts"), e.plays())
        assertEquals(mapOf(0 to ratingMessage, 2 to ratingMessage), e.ui.value.multiView.tileErrors)
        e.parent.cancel()
    }

    @Test
    fun overLimitProgrammeNeverStartsWhenAPresetIsLoaded() = runTest(dispatcher) {
        val e = env(mvState().copy(parent = restrictedRules))
        e.host.playable = setOf("a", "b")
        e.host.overLimit += "b"
        repeat(2) { e.tiles.slots[it] = FakeSlot(it, "") }
        e.c.loadMultiViewPreset(
            MultiViewPresetEntity(
                id = "p1", name = "Sat", layoutMode = "2x2", channelIdsJson = "[\"a\",\"b\"]", createdAtEpochMs = 1L,
            ),
        )
        advanceTimeBy(500)
        runCurrent()
        assertEquals(listOf("play0:a:https://x/a.ts"), e.plays())
        assertEquals(mapOf(1 to ratingMessage), e.ui.value.multiView.tileErrors)
        e.parent.cancel()
    }

    @Test
    fun swapToOverLimitProgrammeKeepsThePlayingTile() = runTest(dispatcher) {
        val e = env(mvState(tiles = chans.take(2)).copy(parent = restrictedRules))
        e.host.playable = setOf("c", "d")
        e.host.overLimit += "c"
        repeat(2) { e.tiles.slots[it] = FakeSlot(it, chans[it].channelId) }
        e.c.swapMultiViewTile(0, chans[2])
        runCurrent()
        assertTrue(e.tiles.calls.isEmpty())
        assertEquals(listOf("a", "b"), e.ui.value.multiView.tileChannels.map { it.channelId })
        assertEquals(ratingMessage, e.lastToast())
        e.c.swapMultiViewTile(0, chans[3])
        runCurrent()
        assertEquals(listOf("play0:d:https://x/d.ts"), e.plays())
        e.parent.cancel()
    }

    @Test
    fun retryOfOverLimitProgrammeReleasesTheTileUntilItIsAllowed() = runTest(dispatcher) {
        val e = env(mvState(tiles = chans.take(2)).copy(parent = restrictedRules))
        e.host.playable = setOf("a", "b")
        e.host.overLimit += "b"
        repeat(2) { e.tiles.slots[it] = FakeSlot(it, chans[it].channelId) }
        e.c.retryMultiViewTile(1)
        runCurrent()
        assertTrue(e.plays().isEmpty())
        assertEquals(listOf(1), e.tiles.released)
        assertEquals(ratingMessage, e.ui.value.multiView.tileErrors[1])
        e.host.overLimit.clear()
        e.c.retryMultiViewTile(1)
        runCurrent()
        assertEquals(listOf("play1:b:https://x/b.ts"), e.plays())
        assertTrue(e.ui.value.multiView.tileErrors.isEmpty())
        e.parent.cancel()
    }

    @Test
    fun standbyShowingOverLimitProgrammeIsNotUsed() = runTest(dispatcher) {
        for (blocked in listOf(false, true)) {
            val e = recoveryEnv()
            e.ui.update { it.copy(parent = restrictedRules) }
            if (blocked) e.host.overLimit += "b"
            // The first gateway error has no mirror to try, so it goes straight to the standby.
            e.failSecondTile()
            runCurrent()
            if (blocked) {
                assertTrue(e.plays().isEmpty())
                assertEquals("a", e.ui.value.multiView.tileChannels[1].channelId)
                assertEquals("offline", e.ui.value.multiView.tileErrors[1])
            } else {
                assertEquals(listOf("play1:b:https://x/b.ts"), e.plays())
            }
            e.parent.cancel()
        }
    }

    @Test
    fun programmeCrossingTheLimitStopsOnlyItsOwnTile() = runTest(dispatcher) {
        val e = env(mvState(tiles = chans.take(3)).copy(parent = restrictedRules))
        repeat(3) { e.tiles.slots[it] = FakeSlot(it, chans[it].channelId) }
        e.c.blockTilesForBroadcast("a")
        assertEquals(listOf(0), e.tiles.released)
        assertEquals(mapOf(0 to ratingMessage), e.ui.value.multiView.tileErrors)
        assertTrue(e.ui.value.multiView.audioPlayingTileIndex != 0)
        e.parent.cancel()
    }

    private companion object {
        const val NOW_MS = 1_700_000_000_000L
    }
}
