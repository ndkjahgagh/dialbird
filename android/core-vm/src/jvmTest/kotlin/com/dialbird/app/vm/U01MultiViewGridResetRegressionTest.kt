package com.dialbird.app.vm

import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.MainUiState
import com.dialbird.app.MultiViewUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.MultiViewPresetEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.player.FailoverCircuitBreaker
import com.dialbird.app.player.MultiViewBudget
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.StreamFormat
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.vm.core.MultiViewPlatform
import com.dialbird.app.vm.core.MultiViewStore
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.TilePlayback
import com.dialbird.app.vm.core.TileSlot
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VmPluralKey
import com.dialbird.app.vm.core.VmStringKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Permanent regression suite for U01 (converted from AuditDeepGrid):
 * emptying a Multi-View grid (source disabled, budget reset, clear) must reset zoom, primary,
 * focus, and audio so a subsequent grid never inherits stale indices from removed channels.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class U01MultiViewGridResetRegressionTest {
    private val dispatcher = StandardTestDispatcher()

    @BeforeTest fun setUp() { Dispatchers.setMain(dispatcher) }
    @AfterTest fun tearDown() { Dispatchers.resetMain() }

    private class FakeUi(initial: MainUiState) : UiStateAccess {
        val flow = MutableStateFlow(initial)
        override val value: MainUiState get() = flow.value
        override fun update(transform: (MainUiState) -> MainUiState) = flow.update(transform)
    }

    private class FakeHost : MultiViewHost {
        override fun isHostForeground() = true
        override fun allowsChannelWithPrefs(
            channel: ChannelEntity,
            rules: ParentRules,
            channelPrefs: Map<String, ChannelPrefEntity>,
        ) = true
        override suspend fun allowsCurrentBroadcast(channel: ChannelEntity) = true
        override fun resolveAuthoritativeChannel(channel: ChannelEntity) = channel
        override fun liveRequest(channel: ChannelEntity): ResolvedPlaybackRequest =
            ResolvedPlaybackRequest(channel.streamRef, "test")
        override fun currentEngineConfig(channelId: String?) = PlayerEngineConfig()
        override fun selectSection(section: NavSection) = Unit
        override fun openPromotedTile(channel: ChannelEntity) = Unit
        override fun refreshActiveConfiguredSecrets() = Unit
    }

    private class FakePlayback(private val ui: FakeUi) : PlaybackHost {
        override val activeTarget: ActivePlaybackTarget? get() = null
        override fun isSinglePlayerOpen() = ui.value.singlePlayer.isSinglePlayerOpen
        override fun closeSinglePlayer() = Unit
        override fun openChannelInSinglePlayer(channel: ChannelEntity, gameId: String?) = Unit
        override fun slot0PositionMs(): Long? = null
        override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) = Unit
    }

    private class FakeSlot(override val slotIndex: Int, override var currentChannelId: String) : TileSlot {
        override val isMultiViewMode = true
        override var prepGen = 1L
        override val currentStreamUrl get() = "https://media.example.invalid/$currentChannelId.ts"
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
        val audioSlots = mutableListOf<Int>()
        override fun getSlot(slotIndex: Int): TileSlot? = slots[slotIndex]
        override fun releaseUnusedBeforeAllocate(keepSlots: Set<Int>) = Unit
        override fun stopStream(slot: TileSlot, clearItems: Boolean) {
            slots.getValue(slot.slotIndex).prepGen++
        }
        override fun releaseSlot(slotIndex: Int) = Unit
        override fun releaseMultiViewSlots() = Unit
        override fun setFocusedAudioSlot(focusedSlotIndex: Int) { audioSlots += focusedSlotIndex }
        override fun updateAudioSyncOffsetMs(offsetMs: Int) = Unit
        override fun getOrCreateSlot(
            slotIndex: Int,
            isMultiView: Boolean,
            preferExtensionAudio: Boolean,
            config: PlayerEngineConfig,
            isLiveContent: Boolean,
        ): TileSlot = slots.getOrPut(slotIndex) { FakeSlot(slotIndex, "") }
        override fun playStream(
            slot: TileSlot,
            channelId: String,
            request: ResolvedPlaybackRequest,
            isLive: Boolean,
            forcedFormat: StreamFormat,
        ) {
            slots.getOrPut(slot.slotIndex) { FakeSlot(slot.slotIndex, channelId) }.currentChannelId = channelId
        }
        override fun resetSlotRetryFlags(slotIndex: Int) = Unit
        override fun updateMultiViewTileVideoCaps(
            layout: String,
            focusedSlotIndex: Int,
            tileCount: Int,
            smartScalingEnabled: Boolean,
        ) = Unit
    }

    private class FakePlatform : MultiViewPlatform {
        override fun probeRecommendedDecoderCap() = 4
        override fun hasDecoderCapPref() = true
        override fun putDecoderCap(cap: Int) = Unit
        override fun putSmartScaling(enabled: Boolean) = Unit
        override fun readSavedTileIds(): List<String>? = null
        override fun saveTileIds(ids: ArrayList<String>) = Unit
        override fun clearSavedTileIds() = Unit
    }

    private class FakeStore : MultiViewStore {
        override suspend fun channelById(channelId: String): ChannelEntity? = null
        override suspend fun savePresetIfRoom(entity: MultiViewPresetEntity, maxPresets: Int) = true
        override suspend fun deletePreset(id: String) = Unit
    }

    private class FakeSecrets : SourceSecretProvider {
        override fun getSecrets(sourceId: String) = SourceSecrets()
        override fun setSecrets(sourceId: String, secrets: SourceSecrets) = Unit
        override fun deleteSecrets(sourceId: String) = Unit
        override fun allSecrets(): Map<String, SourceSecrets> = emptyMap()
    }

    private object FakeStrings : Strings {
        override fun str(key: VmStringKey, vararg args: Any) = key.name
        override fun quantity(key: VmPluralKey, count: Int, vararg args: Any) = "${key.name}#$count"
    }

    private class Env(
        val c: MultiViewController,
        val ui: FakeUi,
        val tiles: FakeTiles,
        val parent: CoroutineScope,
    )

    private fun TestScope.env(initial: MainUiState): Env {
        val parent = CoroutineScope(SupervisorJob(backgroundScope.coroutineContext[Job]) + dispatcher)
        val ui = FakeUi(initial)
        val tiles = FakeTiles()
        val c = MultiViewController(
            parent = parent,
            ui = ui,
            host = FakeHost(),
            playback = FakePlayback(ui),
            playerPool = tiles,
            platform = FakePlatform(),
            store = FakeStore(),
            secretStore = FakeSecrets(),
            circuitBreaker = FailoverCircuitBreaker(),
            configMutex = Mutex(),
            toasts = ToastController(parent, mainImmediate = dispatcher),
            strings = FakeStrings,
            initialDecoderCap = initial.multiViewDecoderCap,
            ioDispatcher = dispatcher,
            defaultDispatcher = dispatcher,
            mainImmediate = dispatcher,
            nowMs = { 1_700_000_000_000L },
        )
        return Env(c, ui, tiles, parent)
    }

    private fun channel(id: String, source: String = "src") = ChannelEntity(
        channelId = id,
        sourceId = source,
        title = "Title $id",
        tvgIdLower = id,
        streamRef = "https://media.example.invalid/$id.ts",
    )

    private fun source(id: String = "src", max: Int = 4, enabled: Boolean = true) = PlaylistSourceEntity(
        id = id,
        name = id,
        sourceType = "M3U",
        classificationMode = "AUTO",
        maxConnections = max,
        enabled = enabled,
    )

    private val budget4 = MultiViewBudget(4, 4, 4, true, listOf("2-split", "2x2", "1+3"))
    private val chans = listOf(channel("a"), channel("b"), channel("c"), channel("d"))

    private fun mvState(
        tiles: List<ChannelEntity> = emptyList(),
        sources: List<PlaylistSourceEntity> = listOf(source()),
        allChannels: List<ChannelEntity> = chans,
        layout: String = "2x2",
    ) = MainUiState(
        activeSection = NavSection.MULTI_VIEW,
        sources = sources,
        allEnabledChannels = allChannels,
        visibleChannels = allChannels,
        multiViewBudget = budget4,
        multiViewDecoderCap = 4,
        multiView = MultiViewUiState(layout = layout, tileChannels = tiles),
    )

    @Test
    fun disabledSourceClearsGridAndAssigning1_2_Or4NewTilesStartsClean() = runTest(dispatcher) {
        for (newTileCount in listOf(1, 2, 4)) {
            val old = listOf(channel("e", "src2"), channel("f", "src2"))
            val start = mvState(
                tiles = old,
                sources = listOf(source(), source("src2", enabled = false)),
                allChannels = chans + old,
            ).let {
                it.copy(
                    multiView = it.multiView.copy(
                        zoomedTileIndex = 1,
                        primaryTileIndex = 1,
                        audioPlayingTileIndex = 1,
                        focusedTileIndex = 1,
                    ),
                )
            }
            val e = env(start)
            e.c.enforceMultiViewBudgetOnActiveSlots(budget4)

            val cleared = e.ui.value.multiView
            assertTrue(cleared.tileChannels.isEmpty(), "count=$newTileCount cleared tiles")
            assertNull(cleared.zoomedTileIndex, "count=$newTileCount empty grid must reset zoomedTileIndex")
            assertEquals(0, cleared.primaryTileIndex, "count=$newTileCount empty grid must reset primaryTileIndex")
            assertEquals(0, cleared.focusedTileIndex, "count=$newTileCount empty grid must reset focusedTileIndex")
            assertEquals(0, cleared.audioPlayingTileIndex, "count=$newTileCount empty grid must reset audioPlayingTileIndex")

            e.c.assignMultiViewChannels(chans.take(newTileCount))
            val assigned = e.ui.value.multiView
            assertEquals(newTileCount, assigned.tileChannels.size)
            assertEquals(0, assigned.focusedTileIndex, "count=$newTileCount new grid focus must start at 0")
            assertEquals(0, assigned.audioPlayingTileIndex, "count=$newTileCount new grid audio must start at 0")
            assertEquals(0, assigned.primaryTileIndex, "count=$newTileCount new grid primary must start at 0")
            assertNull(assigned.zoomedTileIndex, "count=$newTileCount new grid must not inherit old zoom")
            e.parent.cancel()
        }
    }

    @Test
    fun reorderingGridWithSurvivingChannelPreservesChannelIdentityAndZoom() = runTest(dispatcher) {
        val start = mvState(tiles = chans.take(3)).let {
            it.copy(
                multiView = it.multiView.copy(
                    focusedTileIndex = 1,
                    audioPlayingTileIndex = 1,
                    primaryTileIndex = 1,
                    zoomedTileIndex = 1,
                ),
            )
        }
        val e = env(start)
        // Reorder [a, b, c] -> [c, a, b]: surviving channel "b" moves from index 1 to index 2.
        e.c.assignMultiViewChannels(listOf(chans[2], chans[0], chans[1]))

        val mv = e.ui.value.multiView
        assertEquals(listOf("c", "a", "b"), mv.tileChannels.map { it.channelId })
        assertEquals(2, mv.zoomedTileIndex, "zoom must follow surviving channel identity")
        assertEquals(2, mv.focusedTileIndex, "focus must stay aligned with zoomed surviving channel")
        assertEquals(2, mv.audioPlayingTileIndex, "audio must stay aligned with zoomed surviving channel")
        assertEquals(2, mv.primaryTileIndex, "primary must follow surviving channel identity")
        e.parent.cancel()
    }

    @Test
    fun removingOnlyZoomedChannelClearsZoomCleanly() = runTest(dispatcher) {
        val doomed = channel("z", "src2")
        val start = mvState(
            tiles = listOf(chans[0], doomed, chans[1]),
            sources = listOf(source(), source("src2", enabled = false)),
            allChannels = chans + doomed,
        ).let {
            it.copy(
                multiView = it.multiView.copy(
                    focusedTileIndex = 1,
                    audioPlayingTileIndex = 1,
                    primaryTileIndex = 1,
                    zoomedTileIndex = 1,
                ),
            )
        }
        val e = env(start)
        e.c.enforceMultiViewBudgetOnActiveSlots(budget4)

        val mv = e.ui.value.multiView
        assertEquals(listOf("a", "b"), mv.tileChannels.map { it.channelId })
        assertNull(mv.zoomedTileIndex, "removing the zoomed channel must clear zoomedTileIndex")
        assertTrue(mv.focusedTileIndex in mv.tileChannels.indices)
        assertEquals(mv.focusedTileIndex, mv.audioPlayingTileIndex)
        assertTrue(mv.primaryTileIndex in mv.tileChannels.indices)
        e.parent.cancel()
    }

    @Test
    fun enteringPipSyncsPrimaryToAudibleTileAndClearsZoom() = runTest(dispatcher) {
        val start = mvState(tiles = chans.take(2), layout = "2x2").let {
            it.copy(
                multiView = it.multiView.copy(
                    focusedTileIndex = 1,
                    audioPlayingTileIndex = 1,
                    primaryTileIndex = 0,
                    zoomedTileIndex = 1,
                ),
            )
        }
        val e = env(start)
        e.c.setMultiViewLayout("PIP")

        val mv = e.ui.value.multiView
        assertEquals("PIP", mv.layout)
        assertNull(mv.zoomedTileIndex, "layout transition to PIP must clear zoom")
        assertEquals(1, mv.primaryTileIndex, "entering PIP must make the audible tile primary")
        assertEquals(1, mv.focusedTileIndex)
        assertEquals(1, mv.audioPlayingTileIndex)
        e.parent.cancel()
    }

    @Test
    fun returnToMultiViewRestoresSavedPrimaryAndZoomSeparatelyFromEmptyLiveGrid() = runTest(dispatcher) {
        val e = env(mvState(tiles = chans.take(2), layout = "PIP"))
        e.c.focusAndZoomTileZeroRebuffer(1, toggleZoom = true)
        e.c.promoteMultiViewTileToFullscreen(0)
        assertNotNull(e.c.promotedMultiViewSnapshot)

        // Live grid is cleared while away in fullscreen; returnToMultiView still restores saved snapshot layout.
        e.ui.update { it.copy(activeSection = NavSection.TV_GUIDE, multiView = MultiViewUiState(layout = "PIP")) }
        e.c.returnToMultiView()

        val mv = e.ui.value.multiView
        assertEquals(listOf("a", "b"), mv.tileChannels.map { it.channelId })
        assertEquals(1, mv.primaryTileIndex)
        assertEquals(1, mv.zoomedTileIndex)
        e.parent.cancel()
    }

    @Test
    fun normalizeMultiViewStateEnforcesEmptyResetAndPinnedAudioInvariants() {
        val dirtyEmpty = MultiViewUiState(
            layout = "2x2",
            tileChannels = emptyList(),
            focusedTileIndex = 2,
            audioPlayingTileIndex = 2,
            primaryTileIndex = 2,
            zoomedTileIndex = 2,
        )
        val normalizedEmpty = normalizeMultiViewState(dirtyEmpty, emptyList())
        assertEquals(0, normalizedEmpty.focusedTileIndex)
        assertEquals(0, normalizedEmpty.audioPlayingTileIndex)
        assertEquals(0, normalizedEmpty.primaryTileIndex)
        assertNull(normalizedEmpty.zoomedTileIndex)

        // Brand-new non-empty grid after dirty empty state ignores stale indices unless explicitly restored.
        val freshGrid = normalizeMultiViewState(dirtyEmpty, chans.take(2))
        assertEquals(0, freshGrid.focusedTileIndex)
        assertEquals(0, freshGrid.audioPlayingTileIndex)
        assertEquals(0, freshGrid.primaryTileIndex)
        assertNull(freshGrid.zoomedTileIndex)

        // Same non-empty grid with zoomed channel surviving aligns focus, while respecting pinned different audio.
        val pinnedAudioPrev = MultiViewUiState(
            layout = "2x2",
            tileChannels = chans.take(3),
            focusedTileIndex = 1,
            audioPlayingTileIndex = 2,
            primaryTileIndex = 1,
            zoomedTileIndex = 1,
        )
        val reordered = normalizeMultiViewState(pinnedAudioPrev, listOf(chans[2], chans[0], chans[1]))
        assertEquals(2, reordered.zoomedTileIndex)
        assertEquals(2, reordered.focusedTileIndex)
        assertEquals(0, reordered.audioPlayingTileIndex, "explicitly pinned different surviving audio tile stays pinned")
        assertEquals(2, reordered.primaryTileIndex)
    }
}
