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
import com.dialbird.app.player.MultiViewBudget
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.StreamFormat
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
        override fun isHostForeground() = foreground
        override fun allowsChannelWithPrefs(
            channel: ChannelEntity,
            rules: ParentRules,
            channelPrefs: Map<String, ChannelPrefEntity>,
        ) = allows
        override fun resolveAuthoritativeChannel(channel: ChannelEntity) = channel
        // Null keeps every tile start on the credentials-unavailable path (no real player needed).
        override fun liveRequest(channel: ChannelEntity): ResolvedPlaybackRequest? {
            liveRequests += channel.channelId
            return null
        }
        override fun currentEngineConfig(channelId: String?) = PlayerEngineConfig(audioSyncOffsetMs = 42)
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

    /** No slots ever exist: getSlot is null and creating one is a test failure. */
    private class FakeTiles : TilePlayback {
        val calls = mutableListOf<String>()
        val audioSlots = mutableListOf<Int>()
        val syncOffsets = mutableListOf<Int>()
        val released = mutableListOf<Int>()
        var multiViewReleases = 0
        val caps = mutableListOf<String>()
        override fun getSlot(slotIndex: Int): TileSlot? = null
        override fun releaseUnusedBeforeAllocate(keepSlots: Set<Int>) { calls += "keep$keepSlots" }
        override fun stopStream(slot: TileSlot, clearItems: Boolean) = error("no slots in tests")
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
        ): TileSlot = error("no slots in tests")
        override fun playStream(
            slot: TileSlot,
            channelId: String,
            request: ResolvedPlaybackRequest,
            isLive: Boolean,
            forcedFormat: StreamFormat,
        ) = error("no slots in tests")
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
        override suspend fun channelById(channelId: String) = hydrated[channelId]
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

    private fun TestScope.env(
        initial: MainUiState = mvState(),
        platform: FakePlatform = FakePlatform(),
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
            ioDispatcher = dispatcher,
            defaultDispatcher = dispatcher,
            mainImmediate = dispatcher,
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
    fun firstFrameClearsTileErrorAndRestoresAudio() = runTest(dispatcher) {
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
        val parent = CoroutineScope(SupervisorJob() + dispatcher)
        val ui = FakeUi(mvState(tiles = listOf(ch)))
        val host = object : MultiViewHost {
            override fun isHostForeground() = true
            override fun allowsChannelWithPrefs(channel: ChannelEntity, rules: ParentRules, channelPrefs: Map<String, ChannelPrefEntity>) = true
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
        parent.cancel()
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
        val parent = CoroutineScope(SupervisorJob() + dispatcher)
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
        parent.cancel()
    }

    @Test
    fun releaseMultiViewSlotsCancelsPendingTileHydration() = runTest(dispatcher) {
        val parent = CoroutineScope(SupervisorJob() + dispatcher)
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
        parent.cancel()
    }

    @Test
    fun retryMultiViewTileFailsClosedWhenHydratedStreamStillEmpty() = runTest(dispatcher) {
        val e = env(mvState(tiles = listOf(channel("a", streamRef = ""))))
        e.store.hydrated["a"] = channel("a", streamRef = "")

        e.c.retryMultiViewTile(0)
        runCurrent()

        assertEquals(PlaybackErrorCode.UNAVAILABLE, e.ui.value.multiView.tileErrorCodes[0])
        assertEquals("ERR_SOURCE_CREDS_UNAVAILABLE", e.ui.value.multiView.tileErrors[0])
        e.parent.cancel()
    }

    @Test
    fun swapMultiViewTilePersistsTileIds() = runTest(dispatcher) {
        val e = env(mvState(tiles = chans.take(2)))
        e.c.swapMultiViewTile(0, chans[2])
        assertEquals(listOf("c", "b"), e.platform.savedTiles)
        e.parent.cancel()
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

    private companion object {
        const val NOW_MS = 1_700_000_000_000L
    }
}
