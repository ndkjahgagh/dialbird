package com.dialbird.app.vm

import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.MainUiState
import com.dialbird.app.MultiViewUiState
import com.dialbird.app.NavSection
import com.dialbird.app.cast.CastConnectionState
import com.dialbird.app.cast.CastSessionUiState
import com.dialbird.app.data.config.DiscoveredCloneTv
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.LanOnboardingEndpoint
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.QrMatrix
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StartupCacheStats
import com.dialbird.app.data.config.StartupCatalogSnapshot
import com.dialbird.app.data.config.WebSmbSubmission
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.MultiViewPresetEntity
import com.dialbird.app.data.db.MyTeamEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.ingest.DispatcharrChangeCheckResult
import com.dialbird.app.data.ingest.DispatcharrRefreshPolicy
import com.dialbird.app.player.FailoverCircuitBreaker
import com.dialbird.app.player.MultiViewBudget
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.StreamFormat
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.StreamCapacity
import com.dialbird.app.sports.EspnFetchSnapshot
import com.dialbird.app.sports.FeedHealthStore
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.MetroRegionConfig
import com.dialbird.app.sports.ScoreboardConfig
import com.dialbird.app.sports.SportsChannelMatcher
import com.dialbird.app.sports.SportsConfigBundle
import com.dialbird.app.sports.SportsConfigLoader
import com.dialbird.app.sports.TeamCompetitor
import com.dialbird.app.sports.UserMarketPrefs
import com.dialbird.app.vm.core.DispatcharrChangeChecker
import com.dialbird.app.vm.core.EspnFetcher
import com.dialbird.app.vm.core.KeyTokenStrings
import com.dialbird.app.vm.core.LanHost
import com.dialbird.app.vm.core.LanOnboardingCallbacks
import com.dialbird.app.vm.core.LanPlatform
import com.dialbird.app.vm.core.MultiViewPlatform
import com.dialbird.app.vm.core.MultiViewStore
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.SourceSyncPlatform
import com.dialbird.app.vm.core.SportsPrefs
import com.dialbird.app.vm.core.SportsTeamStore
import com.dialbird.app.vm.core.SuspendStartupCatalogWriter
import com.dialbird.app.vm.core.SyncPrefs
import com.dialbird.app.vm.core.TilePlayback
import com.dialbird.app.vm.core.TileSlot
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VmStringKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.Executors

@OptIn(ExperimentalCoroutinesApi::class)
class MultiViewAndSyncRemediationTest {
    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private class FakeUi(initial: MainUiState = MainUiState()) : UiStateAccess {
        val flow = MutableStateFlow(initial)
        override val value: MainUiState get() = flow.value
        override fun update(transform: (MainUiState) -> MainUiState) = flow.update(transform)
    }

    // ==================== MULTIVIEW HARNESS ====================

    private class FakeMvHost : MultiViewHost {
        var foreground = true
        var allows = true
        var blockedChannelId: String? = null
        val observedRules = mutableListOf<ParentRules>()
        val liveRequests = mutableListOf<String>()
        var playable = setOf("a", "b", "c", "d")
        var mirrorCount = 1
        var nullAtDnsIndex: Int? = null
        val promoted = mutableListOf<ChannelEntity>()
        val sections = mutableListOf<NavSection>()
        var onSelectSection: ((NavSection) -> Unit)? = null

        override fun isHostForeground() = foreground
        override fun allowsChannelWithPrefs(
            channel: ChannelEntity,
            rules: ParentRules,
            channelPrefs: Map<String, ChannelPrefEntity>,
        ): Boolean {
            observedRules += rules
            return allows && channel.channelId != blockedChannelId
        }
        override suspend fun allowsCurrentBroadcast(channel: ChannelEntity) = true
        override fun resolveAuthoritativeChannel(channel: ChannelEntity) = channel
        override fun liveRequest(channel: ChannelEntity): ResolvedPlaybackRequest? {
            liveRequests += channel.channelId
            return if (channel.channelId in playable) ResolvedPlaybackRequest(channel.streamRef, "test") else null
        }
        override fun liveRequestAtDnsIndex(channel: ChannelEntity, backupDnsIndex: Int): ResolvedPlaybackRequest? {
            if (nullAtDnsIndex != null && backupDnsIndex == nullAtDnsIndex) return null
            return if (backupDnsIndex == 0) liveRequest(channel)
            else ResolvedPlaybackRequest("https://mirror.invalid/$backupDnsIndex.ts", "test")
        }
        override fun xtreamDnsCandidateCount(sourceId: String) = mirrorCount
        override fun currentEngineConfig(channelId: String?) = PlayerEngineConfig()
        override fun selectSection(section: NavSection) {
            sections += section
            onSelectSection?.invoke(section)
        }
        override fun openPromotedTile(channel: ChannelEntity) { promoted += channel }
        override fun refreshActiveConfiguredSecrets() = Unit
    }

    private class FakeMvSlot(
        override val slotIndex: Int,
        override var currentChannelId: String,
    ) : TileSlot {
        override val isMultiViewMode = true
        override var prepGen = 1L
        override val currentStreamUrl get() = "https://x/$currentChannelId.ts"
        override val currentFormat = StreamFormat.PROGRESSIVE_TS
        override val preferExtensionAudio = false
        override val formatFlipAttempted = false
        override var status = SlotPlaybackStatus.READY
        override val isConnecting = false
        override var hasError = false
        override val capacityOwner: Any = Any()
    }

    private class FakeMvTiles : TilePlayback {
        val slots = mutableMapOf<Int, FakeMvSlot>()
        val released = mutableListOf<Int>()
        val caps = mutableListOf<String>()
        val played = mutableListOf<Pair<Int, String>>()

        override fun getSlot(slotIndex: Int): TileSlot? = slots[slotIndex]
        override fun releaseUnusedBeforeAllocate(keepSlots: Set<Int>) = Unit
        override fun stopStream(slot: TileSlot, clearItems: Boolean) {
            slots[slot.slotIndex]?.let { it.prepGen++ }
        }
        override fun releaseSlot(slotIndex: Int) { released += slotIndex }
        override fun releaseMultiViewSlots() = Unit
        override fun setFocusedAudioSlot(focusedSlotIndex: Int) = Unit
        override fun updateAudioSyncOffsetMs(offsetMs: Int) = Unit
        override fun getOrCreateSlot(
            slotIndex: Int,
            isMultiView: Boolean,
            preferExtensionAudio: Boolean,
            config: PlayerEngineConfig,
            isLiveContent: Boolean,
        ): TileSlot = slots.getOrPut(slotIndex) { FakeMvSlot(slotIndex, "") }
        override fun playStream(
            slot: TileSlot,
            channelId: String,
            request: ResolvedPlaybackRequest,
            isLive: Boolean,
            forcedFormat: StreamFormat,
        ) {
            slots.getOrPut(slot.slotIndex) { FakeMvSlot(slot.slotIndex, channelId) }.currentChannelId = channelId
            played += slot.slotIndex to channelId
        }
        override fun resetSlotRetryFlags(slotIndex: Int) = Unit
        override fun updateMultiViewTileVideoCaps(
            layout: String,
            focusedSlotIndex: Int,
            tileCount: Int,
            smartScalingEnabled: Boolean,
        ) { caps += "$layout/$focusedSlotIndex/$tileCount/$smartScalingEnabled" }
    }

    private class FakeMvPlatform : MultiViewPlatform {
        var smartScaling: Boolean? = null
        override fun probeRecommendedDecoderCap() = 4
        override fun hasDecoderCapPref() = false
        override fun putDecoderCap(cap: Int) = Unit
        override fun putSmartScaling(enabled: Boolean) { smartScaling = enabled }
        override fun readSavedTileIds(): List<String>? = null
        override fun saveTileIds(ids: ArrayList<String>) = Unit
        override fun clearSavedTileIds() = Unit
    }

    private class FakeMvStore : MultiViewStore {
        val hydrated = mutableMapOf<String, ChannelEntity>()
        val deleted = mutableListOf<String>()
        var failDelete = false
        var hydrateGate: CompletableDeferred<Unit>? = null
        override suspend fun channelById(channelId: String): ChannelEntity? {
            hydrateGate?.await()
            return hydrated[channelId]
        }
        override suspend fun savePresetIfRoom(entity: MultiViewPresetEntity, maxPresets: Int) = true
        override suspend fun deletePreset(id: String) {
            if (failDelete) throw IllegalStateException("disk full")
            deleted += id
        }
    }

    private class FakePlaybackHost : PlaybackHost {
        override val activeTarget: ActivePlaybackTarget? get() = null
        override fun isSinglePlayerOpen() = false
        override fun closeSinglePlayer() = Unit
        override fun openChannelInSinglePlayer(channel: ChannelEntity, gameId: String?) = Unit
        override fun slot0PositionMs(): Long? = null
        override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) = Unit
    }

    private class FakeSecrets : SourceSecretProvider {
        override fun getSecrets(sourceId: String) = SourceSecrets()
        override fun setSecrets(sourceId: String, secrets: SourceSecrets) = Unit
        override fun deleteSecrets(sourceId: String) = Unit
        override fun allSecrets(): Map<String, SourceSecrets> = emptyMap()
    }

    private class MvEnv(
        val c: MultiViewController,
        val ui: FakeUi,
        val host: FakeMvHost,
        val tiles: FakeMvTiles,
        val platform: FakeMvPlatform,
        val store: FakeMvStore,
        val mutex: Mutex,
        val toasts: ToastController,
        val parent: CoroutineScope,
    )

    private fun mvChan(id: String, source: String = "src", streamRef: String = "https://x/$id.ts") =
        ChannelEntity(channelId = id, sourceId = source, title = "Ch $id", tvgIdLower = id, streamRef = streamRef)

    private fun mvSource(id: String = "src", max: Int = 4) =
        PlaylistSourceEntity(id = id, name = id, sourceType = "M3U", classificationMode = "AUTO", maxConnections = max)

    private val budget4 = MultiViewBudget(4, 4, 4, true, listOf("2-split", "2x2", "1+3"))
    private val mvChans = listOf(mvChan("a"), mvChan("b"), mvChan("c"), mvChan("d"))

    private fun mvState(
        tiles: List<ChannelEntity> = emptyList(),
        layout: String = "2x2",
        sources: List<PlaylistSourceEntity> = listOf(mvSource()),
        channels: List<ChannelEntity> = mvChans,
        budget: MultiViewBudget = budget4,
    ) = MainUiState(
        activeSection = NavSection.MULTI_VIEW,
        sources = sources,
        allEnabledChannels = channels,
        visibleChannels = channels,
        multiViewBudget = budget,
        multiViewDecoderCap = 4,
        multiView = MultiViewUiState(layout = layout, tileChannels = tiles),
    )

    private fun TestScope.mvEnv(initial: MainUiState = mvState()): MvEnv {
        val parent = CoroutineScope(SupervisorJob(backgroundScope.coroutineContext[Job]) + dispatcher)
        val ui = FakeUi(initial)
        val host = FakeMvHost()
        val tiles = FakeMvTiles()
        val platform = FakeMvPlatform()
        val store = FakeMvStore()
        val mutex = Mutex()
        val toasts = ToastController(parent, mainImmediate = dispatcher)
        val c = MultiViewController(
            parent = parent,
            ui = ui,
            host = host,
            playback = FakePlaybackHost(),
            playerPool = tiles,
            platform = platform,
            store = store,
            secretStore = FakeSecrets(),
            circuitBreaker = FailoverCircuitBreaker(),
            configMutex = mutex,
            toasts = toasts,
            strings = KeyTokenStrings,
            initialDecoderCap = 4,
            ioDispatcher = dispatcher,
            defaultDispatcher = dispatcher,
            mainImmediate = dispatcher,
            nowMs = { 1_700_000_000_000L },
        )
        return MvEnv(c, ui, host, tiles, platform, store, mutex, toasts, parent)
    }

    // ==================== MULTIVIEW REMEDIATION TESTS ====================

    @Test
    fun multiViewStaggerStopsForSinglePlayerCastProfilePickerAndParentalBlock() = runTest(dispatcher) {
        // 1. Single player opens during 50ms stagger delay
        val e1 = mvEnv()
        e1.c.assignMultiViewChannels(mvChans.take(3))
        e1.ui.update { it.copy(singlePlayer = ActivePlaybackState(isSinglePlayerOpen = true)) }
        advanceUntilIdle()
        assertEquals(listOf("a"), e1.host.liveRequests)
        e1.parent.cancel()

        // 2. Cast starts connecting during stagger delay
        val e2 = mvEnv()
        e2.c.assignMultiViewChannels(mvChans.take(3))
        e2.ui.update {
            it.copy(cast = CastSessionUiState(isSupported = true, connectionState = CastConnectionState.CONNECTING))
        }
        advanceUntilIdle()
        assertEquals(listOf("a"), e2.host.liveRequests)
        e2.parent.cancel()

        // 3. Cold-start / locked profile picker activates during stagger delay
        val e3 = mvEnv()
        e3.c.assignMultiViewChannels(mvChans.take(3))
        e3.ui.update {
            it.copy(
                activeProfile = UserProfileEntity(
                    id = ProfileController.LOCKED_PROFILE_ID,
                    name = "Locked",
                    isKidsProfile = true,
                ),
            )
        }
        advanceUntilIdle()
        assertEquals(listOf("a"), e3.host.liveRequests)
        e3.parent.cancel()

        // 4. Parental policy blocks deferred channel b; c still starts
        val e4 = mvEnv()
        e4.c.assignMultiViewChannels(mvChans.take(3))
        e4.host.blockedChannelId = "b"
        advanceUntilIdle()
        assertEquals(listOf("a", "c"), e4.host.liveRequests)
        e4.parent.cancel()
    }

    @Test
    fun multiViewStaggerCancelledByCancelHydrateRetryAndSwap() = runTest(dispatcher) {
        // 1. cancelHydrate stops pending stagger job
        val e1 = mvEnv()
        e1.c.assignMultiViewChannels(mvChans.take(3))
        e1.c.cancelHydrate()
        advanceUntilIdle()
        assertEquals(listOf("a"), e1.host.liveRequests)
        e1.parent.cancel()

        // 2. retryMultiViewTile(1) cancels pending stagger for slot 1 so stagger never clobbers retry
        val e2 = mvEnv()
        e2.c.assignMultiViewChannels(mvChans.take(3))
        assertEquals(listOf("a"), e2.host.liveRequests)
        e2.c.retryMultiViewTile(1)
        advanceUntilIdle()
        assertEquals(1, e2.host.liveRequests.count { it == "b" })
        assertEquals(1, e2.host.liveRequests.count { it == "c" })
        e2.parent.cancel()

        // 3. swapMultiViewTile(1, hydrating) cancels pending stagger for slot 1 before 50ms elapses
        val e3 = mvEnv()
        val gate = CompletableDeferred<Unit>()
        e3.store.hydrateGate = gate
        e3.store.hydrated["d"] = mvChan("d")
        e3.c.assignMultiViewChannels(mvChans.take(3))
        e3.c.swapMultiViewTile(1, mvChan("d", streamRef = ""))
        advanceTimeBy(150L)
        runCurrent()
        assertFalse("stagger must not start old channel b while slot 1 is swapping to d", "b" in e3.host.liveRequests)
        gate.complete(Unit)
        advanceUntilIdle()
        assertTrue("d" in e3.host.liveRequests)
        e3.parent.cancel()
    }

    @Test
    fun retryMultiViewTileNullRequestKeepsDnsCursorAndRecordsTileError() = runTest(dispatcher) {
        val e = mvEnv(mvState(tiles = mvChans.take(2)))
        e.host.mirrorCount = 3
        e.host.nullAtDnsIndex = 1
        e.tiles.slots[0] = FakeMvSlot(0, "a")

        e.c.retryMultiViewTile(tileIndex = 0, resetRecovery = false, backupDnsIndex = 1, transportRetry = false)
        assertEquals("DNS cursor must not advance when baseReq is null", 0, e.c.currentTileDnsIndex(0, "a"))
        assertEquals(listOf(0), e.tiles.released)
        assertEquals(PlaybackErrorCode.UNAVAILABLE, e.ui.value.multiView.tileErrorCodes[0])
        assertEquals(VmStringKey.ERR_SOURCE_CREDS_UNAVAILABLE.name, e.ui.value.multiView.tileErrors[0])
        e.parent.cancel()
    }

    @Test
    fun pipPreservesPrimaryTileIndexOnAssignAndRestoresSnapshotOnReturn() = runTest(dispatcher) {
        val e = mvEnv(mvState(tiles = mvChans.take(2), layout = "PIP"))
        // Focus inset tile 1 for audio while keeping tile 0 as full-screen PiP primary.
        e.c.focusMultiViewTile(1)
        assertEquals(0, e.ui.value.multiView.primaryTileIndex)
        assertEquals(1, e.ui.value.multiView.focusedTileIndex)

        // Budget refresh / re-assign in PiP must NOT flip primaryTileIndex to focusedTileIndex.
        e.c.assignMultiViewChannels(mvChans.take(2))
        assertEquals(0, e.ui.value.multiView.primaryTileIndex)
        assertEquals(1, e.ui.value.multiView.focusedTileIndex)

        // Promote to fullscreen captures primaryTileIndex & zoomedTileIndex and restores both on return.
        e.c.focusAndZoomTileZeroRebuffer(1, toggleZoom = true)
        assertEquals(1, e.ui.value.multiView.primaryTileIndex)
        assertEquals(1, e.ui.value.multiView.zoomedTileIndex)
        e.c.promoteMultiViewTileToFullscreen(0)
        val snap = e.c.promotedMultiViewSnapshot
        assertNotNull(snap)
        assertEquals(1, snap!!.primaryTileIndex)
        assertEquals(1, snap.zoomedTileIndex)

        e.ui.update { it.copy(activeSection = NavSection.TV_GUIDE, multiView = MultiViewUiState(layout = "PIP")) }
        e.c.returnToMultiView()
        assertEquals(1, e.ui.value.multiView.primaryTileIndex)
        assertEquals(1, e.ui.value.multiView.zoomedTileIndex)
        e.parent.cancel()
    }

    @Test
    fun zeroRebufferPromotionRefusesErroredTileInBothMethods() = runTest(dispatcher) {
        val start = mvState(tiles = mvChans.take(2), layout = "1+3").let { st ->
            st.copy(
                multiView = st.multiView.copy(
                    primaryTileIndex = 0,
                    focusedTileIndex = 0,
                    audioPlayingTileIndex = 0,
                    tileErrors = mapOf(1 to "Stream offline"),
                    tileErrorCodes = mapOf(1 to PlaybackErrorCode.UNAVAILABLE),
                ),
            )
        }
        val e = mvEnv(start)

        e.c.swapFocusBetweenTilesZeroRebuffer(1)
        runCurrent()
        assertEquals(0, e.ui.value.multiView.primaryTileIndex)
        assertEquals(0, e.ui.value.multiView.focusedTileIndex)
        assertNull(e.ui.value.multiView.zoomedTileIndex)
        assertTrue("healthy tile caps must not be downgraded", e.tiles.caps.isEmpty())
        assertEquals("Stream offline", e.toasts.state.value?.message)

        e.c.focusAndZoomTileZeroRebuffer(1, toggleZoom = true)
        runCurrent()
        assertEquals(0, e.ui.value.multiView.primaryTileIndex)
        assertNull(e.ui.value.multiView.zoomedTileIndex)
        assertTrue(e.tiles.caps.isEmpty())

        // Un-zooming an already-zoomed tile that later errored still clears zoom cleanly.
        e.ui.update { it.copy(multiView = it.multiView.copy(zoomedTileIndex = 1)) }
        e.c.focusAndZoomTileZeroRebuffer(1, toggleZoom = true)
        assertNull(e.ui.value.multiView.zoomedTileIndex)
        e.parent.cancel()
    }

    @Test
    fun tileSwapCandidatesSucceedsAtGlobalDeviceLimitWithExternalLease() = runTest(dispatcher) {
        val srcA = mvSource("srcA-mvremed", max = 4)
        val srcB = mvSource("srcB-mvremed", max = 2)
        val srcExt = mvSource("srcExt-mvremed", max = 1)
        val tilesA = listOf(
            mvChan("a1", "srcA-mvremed"),
            mvChan("a2", "srcA-mvremed"),
            mvChan("a3", "srcA-mvremed"),
            mvChan("a4", "srcA-mvremed"),
        )
        val chB = mvChan("b1", "srcB-mvremed")
        val chExt = mvChan("e1", "srcExt-mvremed")
        val allSources = listOf(srcA, srcB, srcExt)
        val budget = MultiViewBudget(
            sourceConnectionSum = 5,
            deviceDecoderCap = 4,
            maxConcurrentTiles = 4,
            isMultiViewSupported = true,
            allowedLayouts = listOf("2-split", "2x2", "1+3"),
            accountBySource = allSources.associate { it.id to it.id },
        )
        val e = mvEnv(
            mvState(
                tiles = tilesA,
                sources = allSources,
                channels = tilesA + chB + chExt,
                budget = budget,
            ),
        )
        e.host.playable = setOf("a1", "a2", "a3", "a4", "b1", "e1")
        tilesA.forEachIndexed { idx, ch -> e.tiles.slots[idx] = FakeMvSlot(idx, ch.channelId) }

        val externalOwner = Any()
        try {
            // 4 active tile leases on srcA + 1 external lease on srcExt = 5 == ProviderQuota.DEVICE_LIMIT
            tilesA.forEachIndexed { idx, _ ->
                assertTrue(
                    StreamCapacity.device.watch(
                        e.tiles.slots.getValue(idx).capacityOwner,
                        ProviderQuota("srcA-mvremed", 4),
                    ) {},
                )
            }
            assertTrue(StreamCapacity.device.record(externalOwner, ProviderQuota("srcExt-mvremed", 1)))

            // Swapping tile 3 to saturated srcExt must still be blocked.
            e.c.swapMultiViewTile(3, chExt)
            runCurrent()
            assertEquals("a4", e.ui.value.multiView.tileChannels[3].channelId)
            assertEquals("${VmStringKey.ERR_MULTIVIEW_ACCOUNT_LIMIT}:Ch e1", e.toasts.state.value?.message)

            // Swapping tile 3 (1-for-1) to srcB (0/2 used) MUST succeed despite global DEVICE_LIMIT == 5!
            e.c.swapMultiViewTile(3, chB)
            runCurrent()
            assertEquals("b1", e.ui.value.multiView.tileChannels[3].channelId)
        } finally {
            StreamCapacity.device.release(externalOwner)
            e.tiles.slots.values.forEach { StreamCapacity.device.release(it.capacityOwner) }
            e.parent.cancel()
        }
    }

    @Test
    fun multiViewSmartScalingPresetMutexLoadToastAndEffectiveParentRules() = runTest(dispatcher) {
        // 1. P2-15: setMultiViewSmartScaling blocked while restricted / profile picker active
        val restrictedState = mvState(tiles = mvChans.take(2)).copy(
            parent = ParentRules(enabled = true, unlocked = false),
        )
        val e1 = mvEnv(restrictedState)
        e1.c.setMultiViewSmartScaling(false)
        assertNull(e1.platform.smartScaling)
        assertTrue(e1.ui.value.multiViewSmartScaling)
        e1.parent.cancel()

        // 2. P2-15: deleteMultiViewPreset serialized under configMutex & only toasts on success
        val e2 = mvEnv()
        e2.mutex.lock()
        e2.c.deleteMultiViewPreset("p1")
        runCurrent()
        assertTrue("delete must wait for configMutex", e2.store.deleted.isEmpty())
        assertNull("must not toast optimistically before delete finishes", e2.toasts.state.value)
        e2.mutex.unlock()
        runCurrent()
        assertEquals(listOf("p1"), e2.store.deleted)
        assertEquals(VmStringKey.ERR_MULTIVIEW_PRESET_REMOVED.name, e2.toasts.state.value?.message)

        e2.toasts.dismissToast()
        e2.store.failDelete = true
        e2.c.deleteMultiViewPreset("p2")
        runCurrent()
        assertNull("must not toast success when delete throws", e2.toasts.state.value)
        e2.parent.cancel()

        // 3. P2-15: loadMultiViewPreset does NOT toast Loaded when assignment fails
        val e3 = mvEnv(
            mvState().copy(
                cast = CastSessionUiState(isSupported = true, connectionState = CastConnectionState.CONNECTED),
            ),
        )
        val preset = MultiViewPresetEntity("p1", "News", "2x2", "[\"a\",\"b\"]", 1L)
        e3.c.loadMultiViewPreset(preset)
        runCurrent()
        assertNull("must not toast Loaded when assignMultiViewChannels fails", e3.toasts.state.value)
        e3.parent.cancel()

        // 4. P3-08: Kids profile with global parent.enabled == false still passes restricted effectiveParentRules
        val kidsProfile = UserProfileEntity(id = "kids", name = "Kids", isKidsProfile = true)
        val e4 = mvEnv(
            mvState().copy(
                parent = ParentRules(enabled = false),
                activeProfile = kidsProfile,
            ),
        )
        e4.c.assignMultiViewChannels(mvChans.take(2))
        assertTrue("host.allowsChannelWithPrefs must be consulted", e4.host.observedRules.isNotEmpty())
        assertTrue(
            "MultiViewController must pass effectiveParentRules (restricted=true for Kids), never raw state.parent",
            e4.host.observedRules.all { it.restricted },
        )
        e4.parent.cancel()
    }

    // ==================== SOURCESYNC REMEDIATION TESTS ====================

    private class FakeSourceSyncHost : SourceSyncHost {
        var foreground = true
        override fun openSettings() = Unit
        override fun isHostForeground() = foreground
        override fun catalogGen() = 1L
        override fun buildUserMarketPrefs() = UserMarketPrefs()
        override suspend fun reloadCatalogFromDb() = Unit
        override fun rebuildEpgAndSportsIndex() = Unit
        override fun refreshSportsData(force: Boolean) = Unit
        override fun evaluateAutoDvrRules() = Unit
        override fun clearVodSourceCache(sourceId: String) = Unit
    }

    private class FakeSyncPrefs : SyncPrefs {
        override fun remove(key: String) = Unit
        override fun putString(key: String, value: String) = Unit
        override fun putBoolean(key: String, value: Boolean) = Unit
        override fun putInt(key: String, value: Int) = Unit
    }

    private class RacingStartupCachePlatform : SourceSyncPlatform, SuspendStartupCatalogWriter {
        val writeEntered = CompletableDeferred<Unit>()
        val allowWriteFinish = CompletableDeferred<Unit>()
        @Volatile var diskSnapshot: StartupCatalogSnapshot? = null
        val events = mutableListOf<String>()

        override suspend fun persistStartupCache(snapshot: StartupCatalogSnapshot): Pair<Boolean, StartupCacheStats> {
            events += "persist-start"
            writeEntered.complete(Unit)
            // Simulate a non-cancellable blocking disk write already mid-flight when clear runs.
            withContext(NonCancellable) {
                allowWriteFinish.await()
            }
            diskSnapshot = snapshot
            events += "persist-end"
            return true to StartupCacheStats(exists = true, channelCount = snapshot.channels.size)
        }

        override fun clearStartupCache() {
            diskSnapshot = null
            events += "clear"
        }

        override fun saveStartupCacheWithStats(snapshot: StartupCatalogSnapshot): Pair<Boolean, StartupCacheStats> {
            diskSnapshot = snapshot
            events += "sync-save"
            return true to StartupCacheStats(exists = true, channelCount = snapshot.channels.size)
        }

        override fun cancelReminderAlarm(reminderId: String) = Unit
        override fun clearVodReplayCache() = Unit
        override fun schedulePeriodicSync(intervalHours: Int, enabled: Boolean, allowMetered: Boolean?, forceUpdate: Boolean) = Unit
        override fun hasInternetCapability() = true
        override fun isActiveNetworkMetered() = false
        override fun isPlaybackActiveOrRecent() = false
        override fun hasRunningRecordings() = false
    }

    @Test
    fun startupCacheMutexPreventsInFlightPersistFromSurvivingParentalClear() = runTest(dispatcher) {
        val src = PlaylistSourceEntity("s1", "AdultSrc", SourceType.M3U_PLAYLIST.name, ClassificationMode.CURATED_PASSTHROUGH.name, enabled = true)
        val ch = mvChan("adult1", "s1")
        val ui = FakeUi(
            MainUiState(
                sources = listOf(src),
                visibleChannels = listOf(ch),
                hasLoadedCatalog = true,
                startupCatalogCacheEnabled = true,
            ),
        )
        val platform = RacingStartupCachePlatform()
        val parent = CoroutineScope(SupervisorJob(backgroundScope.coroutineContext[Job]) + dispatcher)
        val c = SourceSyncController(
            parent = parent,
            ui = ui,
            host = FakeSourceSyncHost(),
            playback = FakePlaybackHost(),
            platform = platform,
            prefs = FakeSyncPrefs(),
            secretStore = InMemorySecretStore(),
            dbProvider = { error("DB not used") },
            syncRepositoryFactory = { error("Repo not used") },
            configMutex = Mutex(),
            toasts = ToastController(parent, mainImmediate = dispatcher),
            strings = KeyTokenStrings,
            ioDispatcher = dispatcher,
            mainImmediate = dispatcher,
            nowMs = { 1_700_000_000_000L },
        )

        c.scheduleStartupCatalogCacheSave()
        advanceTimeBy(1_500L)
        runCurrent()
        assertTrue("persist must have acquired startupCacheMutex", platform.writeEntered.isCompleted)

        // Parental controls lock mid-write and invoke clearStartupCacheSilently().
        ui.update { it.copy(parent = ParentRules(enabled = true, unlocked = false)) }
        c.clearStartupCacheSilently()
        runCurrent()
        // Clear must be waiting on startupCacheMutex until persist exits.
        assertEquals(listOf("persist-start"), platform.events)

        platform.allowWriteFinish.complete(Unit)
        advanceUntilIdle()

        assertNull("disk startup cache must be cleared after serialized persist + clear", platform.diskSnapshot)
        assertEquals(StartupCacheStats(), ui.value.startupCacheStats)
        assertEquals(listOf("persist-start", "persist-end", "clear"), platform.events)
        parent.cancel()
    }

    @Test
    fun dispatcharrWatcherBlockedInKidsModeAndLockedProfilePicker() = runTest(dispatcher) {
        val dispatcharrSource = PlaylistSourceEntity(
            id = "d1",
            name = "Dispatcharr",
            sourceType = SourceType.DISPATCHARR.name,
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
            enabled = true,
        )
        var checks = 0
        val checker = DispatcharrChangeChecker { _, _, _ ->
            checks++
            DispatcharrChangeCheckResult(
                checkedSources = 1,
                refreshedSourceIds = emptyList(),
                epgRefreshedSourceIds = emptyList(),
                deferredSourceIds = emptyList(),
                errors = emptyList(),
            )
        }
        val ui = FakeUi(
            MainUiState(
                sources = listOf(dispatcharrSource),
                parent = ParentRules(enabled = false),
                activeProfile = UserProfileEntity(id = "kids", name = "Kids", isKidsProfile = true),
            ),
        )
        val parent = CoroutineScope(SupervisorJob(backgroundScope.coroutineContext[Job]) + dispatcher)
        val c = SourceSyncController(
            parent = parent,
            ui = ui,
            host = FakeSourceSyncHost(),
            playback = FakePlaybackHost(),
            platform = RacingStartupCachePlatform(),
            prefs = FakeSyncPrefs(),
            secretStore = InMemorySecretStore(),
            dbProvider = { error("DB not used") },
            syncRepositoryFactory = { error("Repo not used") },
            configMutex = Mutex(),
            toasts = ToastController(parent, mainImmediate = dispatcher),
            strings = KeyTokenStrings,
            ioDispatcher = dispatcher,
            mainImmediate = dispatcher,
            nowMs = { 1_700_000_000_000L },
            dispatcharrChangeCheckerOverride = checker,
        )

        c.startDispatcharrWatcherIfNeeded()
        advanceTimeBy(DispatcharrRefreshPolicy.FIRST_CHECK_DELAY_MS + DispatcharrRefreshPolicy.FOREGROUND_CHECK_INTERVAL_MS + 1L)
        assertEquals("Kids profile must pause Dispatcharr watcher even when global parent.enabled == false", 0, checks)

        // Cold-start locked profile placeholder must also pause the watcher.
        ui.update {
            it.copy(
                activeProfile = UserProfileEntity(
                    id = ProfileController.LOCKED_PROFILE_ID,
                    name = "Locked",
                    isKidsProfile = true,
                ),
            )
        }
        advanceTimeBy(DispatcharrRefreshPolicy.FOREGROUND_CHECK_INTERVAL_MS)
        assertEquals("locked profile picker must pause Dispatcharr watcher", 0, checks)

        // Switching to unrestricted adult profile resumes checks.
        ui.update {
            it.copy(activeProfile = UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Adult", isKidsProfile = false))
        }
        advanceTimeBy(DispatcharrRefreshPolicy.FOREGROUND_CHECK_INTERVAL_MS)
        assertEquals(1, checks)
        c.stopDispatcharrWatcher()
        parent.cancel()
    }

    // ==================== SPORTS REMEDIATION TESTS ====================

    private class FakeSportsPrefs : SportsPrefs {
        override fun hasEnabledLeagues() = false
        override fun repairEmptyEnabledLeaguesOnce() = false
        override fun putScoreAlertsEnabled(enabled: Boolean) = Unit
        override fun putScoreAlertsSpoilerSafe(spoilerSafe: Boolean) = Unit
        override fun putRegionsAndMetros(regions: Set<String>, metros: Set<String>) = Unit
        override fun putEnabledLeagues(leagues: Set<String>) = Unit
    }

    private fun sportsGame(
        id: String,
        startTs: Long,
        league: String = "nfl",
        broadcastNetworks: List<String> = emptyList(),
    ) = GameEventItem(
        gameId = id,
        league = league,
        isLive = false,
        isCompleted = false,
        startTs = startTs,
        homeTeam = TeamCompetitor(espnId = "h$id", name = "Home", abbreviation = "HOM"),
        awayTeam = TeamCompetitor(espnId = "a$id", name = "Away", abbreviation = "AWY"),
        broadcastNetworks = broadcastNetworks,
    )

    @Test
    fun sportsRefreshAndEpgExceptionsMarkScoresStaleInsteadOfAbortingSilently() = runTest(dispatcher) {
        val ui = FakeUi(MainUiState(enabledLeagues = setOf("nfl"), scoresStale = false))
        val parent = CoroutineScope(SupervisorJob(backgroundScope.coroutineContext[Job]) + dispatcher)
        var failTeams = true
        var failEspn = false
        var failEpg = false

        val host = object : SportsHost {
            override fun isHostForeground() = true
            override fun catalogGen() = 1L
            override suspend fun queryChannelProgramsAsync(
                channels: List<ChannelEntity>,
                windowStartSec: Long,
                windowEndSec: Long,
            ): Map<String, List<EpgProgramEntity>> {
                if (failEpg) throw IllegalStateException("sqlite io error")
                return emptyMap()
            }
            override fun scheduleTvHomeChannelSync() = Unit
            override fun reclassifyLocalChannelsAsync() = Unit
        }
        val teamStore = object : SportsTeamStore {
            override suspend fun seedTeams() = SportsConfigBundle()
            override suspend fun getEnabledTeams(): List<MyTeamEntity> {
                if (failTeams) throw IllegalStateException("db failed")
                return emptyList()
            }
            override suspend fun setTeamEnabled(teamKey: String, enabled: Boolean) = Unit
        }
        val espn = EspnFetcher { _, _, _, _, _ ->
            if (failEspn) throw IllegalStateException("network timeout")
            EspnFetchSnapshot(
                scoreboardEventsByLeague = emptyMap(),
                teamSchedules = emptyMap(),
                allEvents = listOf(sportsGame("g1", 1_700_003_600L, broadcastNetworks = listOf("ESPN"))),
                scoresStale = false,
                lastSuccessEpochSec = 100.0,
            )
        }
        val c = SportsController(
            parent = parent,
            ui = ui,
            host = host,
            sportsConfigLoader = SportsConfigLoader(),
            feedHealthStore = FeedHealthStore(),
            store = teamStore,
            prefs = FakeSportsPrefs(),
            espnClient = espn,
            ioDispatcher = dispatcher,
            defaultDispatcher = dispatcher,
            mainImmediate = dispatcher,
            clock = { 1_700_000_000_000L },
            epgRevision = { 1L },
        )

        // 1. store.getEnabledTeams() throws -> scoresStale = true
        c.refreshSportsData(force = true)
        runCurrent()
        assertTrue("getEnabledTeams exception must mark scoresStale = true", ui.value.scoresStale)

        // 2. espnClient.fetchMyTeamsAndLeague() throws -> scoresStale = true
        ui.update { it.copy(scoresStale = false) }
        failTeams = false
        failEspn = true
        c.refreshSportsData(force = true)
        runCurrent()
        assertTrue("ESPN exception must mark scoresStale = true", ui.value.scoresStale)

        // 3. host.queryChannelProgramsAsync() throws -> scoresStale = true
        ui.update { it.copy(scoresStale = false) }
        failEspn = false
        failEpg = true
        val sportsCh = mvChan("espn1", "s1").copy(bucket = "US Sports", network = "ESPN")
        c.catalogIndex = SportsChannelMatcher.CatalogIndex(
            channels = listOf(sportsCh),
            sourcesById = mapOf("s1" to mvSource("s1")),
            epgBySourceAndTvgIdLower = emptyMap(),
            epgByTvgIdLower = emptyMap(),
            queryProgramsOnDemand = true,
        )
        c.refreshSportsData(force = true)
        runCurrent()
        assertTrue("EPG query exception must mark scoresStale = true", ui.value.scoresStale)
        parent.cancel()
    }

    @Test
    fun sportsRecomputePostDisableGuardSuppressesStalePublishAndSynchronizesBootstrap() = exerciseSportsDisable(true)

    @Test
    fun sportsRecomputeRechecksModuleEvenWithoutCancellation() = exerciseSportsDisable(false)

    private fun exerciseSportsDisable(cancelWork: Boolean): Unit = runBlocking {
        val mainExec = Executors.newSingleThreadExecutor { r -> Thread(r, "sports-guard-main").apply { isDaemon = true } }
        val ioExec = Executors.newFixedThreadPool(2) { r -> Thread(r, "sports-guard-io").apply { isDaemon = true } }
        val mainDispatcher = mainExec.asCoroutineDispatcher()
        val ioDispatcher = ioExec.asCoroutineDispatcher()
        val parent = CoroutineScope(SupervisorJob() + mainDispatcher)
        try {
            val epgEntered = CompletableDeferred<Unit>()
            val epgRelease = CompletableDeferred<Unit>()
            val epgExited = CompletableDeferred<Unit>()
            val matchJob = CompletableDeferred<Job>()
            val tvHomeSyncs = java.util.concurrent.atomic.AtomicInteger(0)
            val host = object : SportsHost {
                override fun isHostForeground() = true
                override fun catalogGen() = 1L
                override suspend fun queryChannelProgramsAsync(
                    channels: List<ChannelEntity>,
                    windowStartSec: Long,
                    windowEndSec: Long,
                ): Map<String, List<EpgProgramEntity>> {
                    try {
                        matchJob.complete(checkNotNull(kotlinx.coroutines.currentCoroutineContext()[Job]))
                        epgEntered.complete(Unit)
                        epgRelease.await()
                        return emptyMap()
                    } finally {
                        epgExited.complete(Unit)
                    }
                }
                override fun scheduleTvHomeChannelSync() { tvHomeSyncs.incrementAndGet() }
                override fun reclassifyLocalChannelsAsync() = Unit
            }
            val bundle = SportsConfigBundle(
                regions = listOf(MetroRegionConfig("nyc", "New York", "Northeast")),
                scoreboards = listOf(ScoreboardConfig("nfl", "NFL", "football/nfl")),
            )
            val teamStore = object : SportsTeamStore {
                override suspend fun seedTeams() = bundle
                override suspend fun getEnabledTeams(): List<MyTeamEntity> = emptyList()
                override suspend fun setTeamEnabled(teamKey: String, enabled: Boolean) = Unit
            }
            val espn = EspnFetcher { _, _, _, _, _ ->
                EspnFetchSnapshot(
                    scoreboardEventsByLeague = emptyMap(),
                    teamSchedules = emptyMap(),
                    allEvents = listOf(sportsGame("g1", 1_700_003_600L, broadcastNetworks = listOf("ESPN"))),
                    scoresStale = false,
                    lastSuccessEpochSec = 100.0,
                )
            }
            val ui = FakeUi(MainUiState(enabledLeagues = setOf("nfl")))
            val c = SportsController(
                parent = parent,
                ui = ui,
                host = host,
                sportsConfigLoader = SportsConfigLoader(),
                feedHealthStore = FeedHealthStore(),
                store = teamStore,
                prefs = FakeSportsPrefs(),
                espnClient = espn,
                ioDispatcher = ioDispatcher,
                defaultDispatcher = ioDispatcher,
                mainImmediate = mainDispatcher,
                clock = { 1_700_000_000_000L },
                epgRevision = { 1L },
            )
            val sportsCh = mvChan("espn1", "s1").copy(bucket = "US Sports", network = "ESPN")
            c.catalogIndex = SportsChannelMatcher.CatalogIndex(
                channels = listOf(sportsCh),
                sourcesById = mapOf("s1" to mvSource("s1")),
                epgBySourceAndTvgIdLower = emptyMap(),
                epgByTvgIdLower = emptyMap(),
                queryProgramsOnDemand = true,
            )

            // Run bootstrap concurrently with refresh to verify matcherLock synchronization.
            val bootJob = launch(ioDispatcher) { c.bootstrap() }
            withContext(mainDispatcher) { c.refreshSportsData(force = true) }
            kotlinx.coroutines.withTimeout(10_000L) { epgEntered.await() }
            bootJob.join()

            // Disable Sports module while recomputeMatchedSports is awaiting EPG query.
            withContext(mainDispatcher) {
                ui.update { it.copy(enabledModules = EnabledAppModules(iptvLive = true, sportsHub = false)) }
                if (cancelWork) c.shutdownForModuleDisabled()
            }
            epgRelease.complete(Unit)
            kotlinx.coroutines.withTimeout(10_000L) {
                epgExited.await()
                matchJob.await().join()
            }

            // Flush main dispatcher to verify no stale publish occurred.
            withContext(mainDispatcher) { Unit }
            assertTrue("disabled Sports module must not be repopulated by stale recompute", ui.value.games.isEmpty())
            assertEquals(0, tvHomeSyncs.get())
        } finally {
            withContext(NonCancellable) {
                parent.coroutineContext[Job]?.cancelAndJoin()
            }
            mainDispatcher.close()
            ioDispatcher.close()
            mainExec.shutdownNow()
            ioExec.shutdownNow()
        }
    }

    @Test
    fun sportsOnDemandEpgPreloadBoundsWindowAndSkipsCachedChannels() = runTest(dispatcher) {
        val nowSec = 1_700_000_000L
        val earlyNearGame = sportsGame("g_today_early", startTs = nowSec + 1_800L, broadcastNetworks = listOf("ESPN", "FOX"))
        val lateNearGame = sportsGame("g_today_late", startTs = nowSec + 7_200L, broadcastNetworks = listOf("ESPN", "FOX"))
        val middleNearGame = sportsGame("g_today_mid", startTs = nowSec + 3_600L, broadcastNetworks = listOf("ESPN", "FOX"))
        val farSeasonGame = sportsGame("g_season_end", startTs = nowSec + 90L * 86_400L, broadcastNetworks = listOf("ESPN", "FOX"))

        val queries = mutableListOf<Triple<List<String>, Long, Long>>()
        val host = object : SportsHost {
            override fun isHostForeground() = true
            override fun catalogGen() = 1L
            override suspend fun queryChannelProgramsAsync(
                channels: List<ChannelEntity>,
                windowStartSec: Long,
                windowEndSec: Long,
            ): Map<String, List<EpgProgramEntity>> {
                queries += Triple(channels.map { it.channelId }, windowStartSec, windowEndSec)
                return emptyMap()
            }
            override fun scheduleTvHomeChannelSync() = Unit
            override fun reclassifyLocalChannelsAsync() = Unit
        }
        var activeEvents = listOf(earlyNearGame, lateNearGame, farSeasonGame)
        val espn = EspnFetcher { _, _, _, _, _ ->
            EspnFetchSnapshot(
                scoreboardEventsByLeague = emptyMap(),
                teamSchedules = emptyMap(),
                allEvents = activeEvents,
                scoresStale = false,
                lastSuccessEpochSec = 100.0,
            )
        }
        val teamStore = object : SportsTeamStore {
            override suspend fun seedTeams() = SportsConfigBundle()
            override suspend fun getEnabledTeams(): List<MyTeamEntity> = emptyList()
            override suspend fun setTeamEnabled(teamKey: String, enabled: Boolean) = Unit
        }
        val ui = FakeUi(MainUiState(enabledLeagues = setOf("nfl")))
        val parent = CoroutineScope(SupervisorJob(backgroundScope.coroutineContext[Job]) + dispatcher)
        val c = SportsController(
            parent = parent,
            ui = ui,
            host = host,
            sportsConfigLoader = SportsConfigLoader(),
            feedHealthStore = FeedHealthStore(),
            store = teamStore,
            prefs = FakeSportsPrefs(),
            espnClient = espn,
            ioDispatcher = dispatcher,
            defaultDispatcher = dispatcher,
            mainImmediate = dispatcher,
            clock = { nowSec * 1000L },
            epgRevision = { 7L },
        )
        val ch1 = mvChan("espn1", "s1").copy(bucket = "US Sports", network = "ESPN")
        val ch2 = mvChan("fox1", "s1").copy(bucket = "US Sports", network = "FOX")
        c.catalogIndex = SportsChannelMatcher.CatalogIndex(
            channels = listOf(ch1, ch2),
            sourcesById = mapOf("s1" to mvSource("s1")),
            epgBySourceAndTvgIdLower = emptyMap(),
            epgByTvgIdLower = emptyMap(),
            queryProgramsOnDemand = true,
        )

        c.refreshSportsData(force = true)
        runCurrent()
        assertEquals(1, queries.size)
        val (queriedIds, winStart, winEnd) = queries.single()
        assertEquals(listOf("espn1", "fox1"), queriedIds)
        assertTrue("winStart must cover earlyNearGame - 30m", winStart <= earlyNearGame.startTs - 1_800L)
        assertTrue("winEnd must cover lateNearGame + 4h", winEnd >= lateNearGame.startTs + 14_400L)
        assertEquals("bucket span must be 11h", 11L * 3_600L, winEnd - winStart)
        assertTrue("winEnd must exclude 90d far season game", winEnd < farSeasonGame.startTs - 80L * 86_400L)

        // Second recompute with another game whose [start - 2h, start + 6h] window falls strictly inside
        // the already-cached window at the same epgRev must reuse cached channels without re-querying SQLite.
        activeEvents = listOf(earlyNearGame, middleNearGame, lateNearGame, farSeasonGame)
        c.refreshSportsData(force = true)
        runCurrent()
        assertEquals(
            "channels already covered in on-demand EPG cache must not be re-queried",
            1,
            queries.size,
        )
        parent.cancel()
    }

    // ==================== LAN ONBOARDING REMEDIATION TESTS ====================

    private class CountingLanEndpoint : LanOnboardingEndpoint {
        override var isRunning: Boolean = false
        override var currentGeneration: Long = 1L
        override var boundHostIp: String = "192.168.1.50"
        override var activePin: String = "123456"
        override var certificateFingerprint: String = "AA:BB"
        var lastDefaultLang: String? = null
        var startCalls = 0
        var stopCalls = 0

        override fun setDefaultLanguage(langTag: String) {
            lastDefaultLang = langTag
        }

        override fun start(
            scope: CoroutineScope,
            port: Int,
            bindHostIp: String?,
            langTag: String?,
            cloneExportMode: Boolean,
            cloneIncludeCredentials: Boolean,
        ): Int {
            startCalls++
            isRunning = true
            boundHostIp = bindHostIp ?: boundHostIp
            return port
        }

        override fun stop(notifyTimeout: Boolean) {
            stopCalls++
            isRunning = false
        }

        override fun stopIfGeneration(expectedGen: Long, notifyTimeout: Boolean) {
            if (expectedGen == currentGeneration) stop(notifyTimeout)
        }
    }

    @Test
    fun lanOnboardingNeverConstructsServerOnSetDefaultLanguageStopOrOnCleared() = runTest(dispatcher) {
        val parent = CoroutineScope(SupervisorJob(backgroundScope.coroutineContext[Job]) + dispatcher)
        var createCalls = 0
        var editorFactoryCalls = 0
        var capturedCallbacks: LanOnboardingCallbacks? = null
        val endpoint = CountingLanEndpoint()

        val host = object : LanHost {
            override fun openSettings() = Unit
            override suspend fun persistSource(source: PlaylistSourceEntity, secrets: SourceSecrets) = Unit
            override fun syncSingleSource(sourceId: String) = Unit
            override suspend fun importBackupJson(raw: String, passphrase: String?, allowPlaintextCredentials: Boolean) = ""
            override suspend fun exportQuickClonePayload(includeCredentials: Boolean) = "{}"
            override suspend fun configureJellyfin(serverUrl: String, username: String, password: String) = ""
            override suspend fun configureSmb(sub: WebSmbSubmission) = ""
            override fun timeZone(): kotlinx.datetime.TimeZone = kotlinx.datetime.TimeZone.UTC
        }
        val platform = object : LanPlatform {
            override fun resolveLocalLanIp() = "192.168.1.50"
            override fun generateQrMatrix(url: String, sizePx: Int): QrMatrix? = null
            override fun readAssetText(assetName: String) = "<html/>"
            override fun storedLanguageTag() = ""
            override fun activeLocaleTag() = "en"
            override fun discoverSharingTvs(): List<DiscoveredCloneTv> = emptyList()
            override fun probeServerCertificateFingerprint(host: String, port: Int) = ""
            override fun pullBackupJson(host: String, port: Int, pin: String, expectedFingerprintPrefix: String) = ""
            override fun createOnboardingEndpoint(callbacks: LanOnboardingCallbacks): LanOnboardingEndpoint? {
                createCalls++
                capturedCallbacks = callbacks
                return endpoint
            }
        }
        val c1 = LanOnboardingController(
            parent = parent,
            ui = FakeUi(),
            host = host,
            platform = platform,
            toasts = ToastController(parent, mainImmediate = dispatcher),
            strings = KeyTokenStrings,
            editorHandlerFactory = { editorFactoryCalls++; null },
            ioDispatcher = dispatcher,
            mainImmediate = dispatcher,
        )

        c1.setDefaultLanguage("fr")
        c1.stopLanOnboarding()
        c1.onCleared()
        runCurrent()
        assertEquals("server must not be constructed when never started", 0, createCalls)
        assertEquals("editorHandlerFactory must not be invoked when never started", 0, editorFactoryCalls)

        // Fresh controller: pending language is applied upon first startLanOnboarding(), and onCleared stops it.
        val c2 = LanOnboardingController(
            parent = parent,
            ui = FakeUi(),
            host = host,
            platform = platform,
            toasts = ToastController(parent, mainImmediate = dispatcher),
            strings = KeyTokenStrings,
            editorHandlerFactory = { editorFactoryCalls++; null },
            ioDispatcher = dispatcher,
            mainImmediate = dispatcher,
        )
        c2.setDefaultLanguage("es")
        assertEquals(0, createCalls)

        c2.startLanOnboarding()
        runCurrent()
        assertEquals(1, createCalls)
        assertEquals(1, editorFactoryCalls)
        assertEquals("es", capturedCallbacks?.defaultLangTag)
        assertEquals("es", endpoint.lastDefaultLang)
        assertEquals(1, endpoint.startCalls)

        c2.onCleared()
        assertEquals(1, endpoint.stopCalls)
        parent.cancel()
    }
}
