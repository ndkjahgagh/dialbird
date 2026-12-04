package com.dialbird.app.vm

import com.dialbird.app.MainUiState
import com.dialbird.app.MultiViewUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.MultiViewPresetEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.player.FailoverCircuitBreaker
import com.dialbird.app.player.MultiViewBudget
import com.dialbird.app.player.MultiViewBudgetPolicy
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.StreamFormat
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.StreamCapacity
import com.dialbird.app.recording.forSource
import com.dialbird.app.vm.core.DomainController
import com.dialbird.app.vm.core.MultiViewPlatform
import com.dialbird.app.vm.core.MultiViewStore
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.VmPluralKey
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.vm.core.TilePlayback
import com.dialbird.app.vm.core.TileSlot
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VmAtomicLong
import com.dialbird.app.vm.core.vmCurrentTimeMs
import com.dialbird.app.vm.core.vmIoDispatcher
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** What the multi-view controller needs from the parts of MainViewModel that stay there. */
interface MultiViewHost {
    fun isHostForeground(): Boolean
    fun allowsChannelWithPrefs(
        channel: ChannelEntity,
        rules: ParentRules,
        channelPrefs: Map<String, ChannelPrefEntity>,
    ): Boolean
    fun resolveAuthoritativeChannel(channel: ChannelEntity): ChannelEntity
    /** liveRequest(channel) with the default backup/preparingSinglePlayer flags. */
    fun liveRequest(channel: ChannelEntity): ResolvedPlaybackRequest?
    fun currentEngineConfig(channelId: String?): PlayerEngineConfig
    fun selectSection(section: NavSection)
    /** openChannelInSinglePlayerInternal(channel, no feeds, no game/team, preservePromotedMultiView = true). */
    fun openPromotedTile(channel: ChannelEntity)
    fun refreshActiveConfiguredSecrets()
}

/**
 * Local multi-view: layout, tile assignment with staggered starts, per-tile retry and recovery,
 * swap/focus/audio tile, smart video caps, the connection budget and decoder cap,
 * promote-to-fullscreen and return, presets and process-death tile restore.
 *
 * Code moved verbatim from MainViewModel; viewModelScope became [scope], playerPool is the
 * [TilePlayback] port and the remaining player-core calls go through [host] / [playback].
 */
class MultiViewController(
    parent: CoroutineScope,
    private val ui: UiStateAccess,
    private val host: MultiViewHost,
    private val playback: PlaybackHost,
    private val playerPool: TilePlayback,
    private val platform: MultiViewPlatform,
    private val store: MultiViewStore,
    private val secretStore: SourceSecretProvider,
    private val circuitBreaker: FailoverCircuitBreaker,
    private val configMutex: Mutex,
    private val toasts: ToastController,
    private val strings: Strings,
    initialDecoderCap: Int,
    private val ioDispatcher: CoroutineDispatcher = vmIoDispatcher,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val mainImmediate: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val nowMs: () -> Long = { vmCurrentTimeMs() },
) : DomainController(parent) {
    private companion object {
        const val RECORDING_HANDOFF_LEGACY = "Watching paused for recording. You can watch again when a connection is free."
    }
    private val prefJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private var multiViewHydrateJob: Job? = null
    private var budgetRefreshJob: Job? = null
    private val budgetRefreshGen = VmAtomicLong(0L)
    private var multiViewStaggerJob: Job? = null
    private val multiViewRecoveryJobs = HashMap<Int, Job>()
    private var pendingRestoredMultiViewIds: List<String>? = platform.readSavedTileIds()

    /**
     * The explicit cancels the VM's onCleared made before step 9. ViewModel.clear() already cancels
     * viewModelScope (and so [scope]) before onCleared, so this is redundant today; it keeps the
     * teardown order explicit so no stagger, recovery or hydrate job can reach the player pool
     * after the VM calls playerPool.releaseAll().
     */
    override fun onCleared() {
        budgetRefreshJob?.cancel()
        multiViewStaggerJob?.cancel()
        multiViewRecoveryJobs.values.forEach { it.cancel() }
        multiViewRecoveryJobs.clear()
        multiViewHydrateJob?.cancel()
    }

    var recommendedDecoderCap: Int = initialDecoderCap
        private set

    data class PromotedMultiViewSnapshot(
        val layout: String,
        val tileChannels: List<ChannelEntity>,
        val focusedTileIndex: Int,
        val audioPlayingTileIndex: Int,
    )
    var promotedMultiViewSnapshot: PromotedMultiViewSnapshot? = null

    private fun MainUiState.quotaFor(id: String) =
        ProviderQuota.forSource(id, sources, multiViewBudget.accountBySource)

    /** The decoder-cap probe coroutine from the VM init block. */
    fun startDecoderCapProbe() {
        scope.launch(defaultDispatcher) {
            val probedCap = platform.probeRecommendedDecoderCap()
            recommendedDecoderCap = probedCap
            if (!platform.hasDecoderCapPref()) {
                platform.putDecoderCap(probedCap)
                withContext(mainImmediate) {
                    ui.update { it.copy(multiViewDecoderCap = probedCap) }
                    refreshProfileBudget()
                }
            }
        }
    }

    /** The async full-budget recompute from the catalogue projection (recomputeConnectionBudget). */
    fun refreshConnectionBudgetAsync(enabled: List<PlaylistSourceEntity>) {
        val bGen = budgetRefreshGen.incrementAndGet()
        budgetRefreshJob?.cancel()
        budgetRefreshJob = scope.launch {
            val accounts = withContext(ioDispatcher) {
                connectionBudgetAccounts(enabled)
            }
            if (budgetRefreshGen.get() == bGen) {
                val cur = ui.value
                val fullBudget = if (accounts != null) {
                    MultiViewBudgetPolicy.computeBudget(
                        cur.sources.filter { it.enabled },
                        cur.multiViewDecoderCap,
                        accounts,
                        cur.allEnabledChannels,
                        maxDistinctVisibleChannels = cur.visibleChannels.size,
                    )
                } else {
                    MultiViewBudgetPolicy.computeBudget(emptyList(), cur.multiViewDecoderCap)
                }
                enforceMultiViewBudgetOnActiveSlots(fullBudget)
            }
        }
    }

    /** applyParentRules: budgetRefreshJob?.cancel() */
    fun cancelBudgetRefresh() {
        budgetRefreshJob?.cancel()
    }

    /** lockParentalControls: multiViewHydrateJob cancel + null */
    fun cancelHydrate() {
        multiViewHydrateJob?.cancel()
        multiViewHydrateJob = null
    }

    /** The multi-view half of maybeRestoreProcessDeathState (its last statement in the VM). */
    fun maybeRestorePendingTiles(allowedChannels: List<ChannelEntity>) {
        val restoredMvIds = pendingRestoredMultiViewIds ?: return
        val st = ui.value
        if (st.activeSection == NavSection.MULTI_VIEW && st.multiView.tileChannels.isEmpty() && st.multiViewBudget.isMultiViewSupported && !st.cast.isConnectingOrConnected) {
            pendingRestoredMultiViewIds = null
            val byId = allowedChannels.associateBy { it.channelId }
            val resolved = restoredMvIds.mapNotNull { byId[it] }.filter { host.allowsChannelWithPrefs(it, st.parent, st.channelPrefs) }
            if (resolved.isNotEmpty()) {
                assignMultiViewChannels(resolved)
            }
        }
    }

    /** The slot>0 branch of playerPool.onFirstVideoFrame (the VM keeps the MULTI_VIEW section check). */
    fun onTileFirstFrame(slotIdx: Int) {
        val prevAudio = ui.value.multiView.audioPlayingTileIndex
        ui.update { cur ->
            if (slotIdx in cur.multiView.tileErrors || slotIdx in cur.multiView.tileErrorCodes) {
                val cleared = cur.multiView.copy(
                    tileErrors = cur.multiView.tileErrors - slotIdx,
                    tileErrorCodes = cur.multiView.tileErrorCodes - slotIdx,
                )
                val restoredAudio = if (cleared.audioPlayingTileIndex !in cleared.tileChannels.indices || cleared.audioPlayingTileIndex in cleared.tileErrors) {
                    cleared.availableAudioTile(cleared.focusedTileIndex)
                } else {
                    cleared.audioPlayingTileIndex
                }
                cur.copy(multiView = cleared.copy(audioPlayingTileIndex = restoredAudio))
            } else {
                cur
            }
        }
        val nextAudio = ui.value.multiView.audioPlayingTileIndex
        if (nextAudio != prevAudio) {
            playerPool.setFocusedAudioSlot(nextAudio)
        }
    }

    /** handleSlotStreamEnded, RELOAD_SAME_URL_ZERO_PENALTY on a multi-view tile. */
    fun scheduleTileReloadAfterEnd(slotIndex: Int, delayMs: Long, expectedGen: Long, expectedChId: String) {
        multiViewRecoveryJobs.remove(slotIndex)?.cancel()
        multiViewRecoveryJobs[slotIndex] = scope.launch {
            if (delayMs > 0L) delay(delayMs)
            val liveSlot = playerPool.getSlot(slotIndex) ?: return@launch
            if (liveSlot.isMultiViewMode &&
                liveSlot.prepGen == expectedGen &&
                liveSlot.currentChannelId == expectedChId &&
                ui.value.activeSection == NavSection.MULTI_VIEW
            ) {
                retryMultiViewTile(
                    tileIndex = slotIndex,
                    resetRecovery = false,
                    forcedFormat = liveSlot.currentFormat,
                    preferExtAudio = liveSlot.preferExtensionAudio,
                )
            }
        }
    }

    /** handleSlotPlayerError, reload / alternate-format retry on a multi-view tile. */
    fun scheduleTileRetryAfterError(
        slotIndex: Int,
        delayMs: Long,
        expectedGen: Long,
        expectedChannelId: String,
        nextFormat: StreamFormat,
        useExt: Boolean,
    ) {
        multiViewRecoveryJobs.remove(slotIndex)?.cancel()
        multiViewRecoveryJobs[slotIndex] = scope.launch {
            if (delayMs > 0L) delay(delayMs)
            val liveSlot = playerPool.getSlot(slotIndex) ?: return@launch
            if (liveSlot.isMultiViewMode &&
                liveSlot.prepGen == expectedGen &&
                liveSlot.currentChannelId == expectedChannelId &&
                ui.value.activeSection == NavSection.MULTI_VIEW
            ) {
                retryMultiViewTile(
                    tileIndex = slotIndex,
                    resetRecovery = false,
                    forcedFormat = nextFormat,
                    preferExtAudio = useExt,
                )
            }
        }
    }

    /** The terminal tile-error branch of handleSlotStreamEnded / handleSlotPlayerError. */
    fun markTileFailed(slot: TileSlot, slotIndex: Int, message: String, code: PlaybackErrorCode) {
        playerPool.stopStream(slot, clearItems = false)
        val prevAudio = ui.value.multiView.audioPlayingTileIndex
        ui.update { cur ->
            val updated = cur.multiView.copy(
                tileErrors = cur.multiView.tileErrors + (slotIndex to message),
                tileErrorCodes = cur.multiView.tileErrorCodes + (slotIndex to code),
            )
            cur.copy(multiView = updated.copy(audioPlayingTileIndex = updated.availableAudioTile(prevAudio)))
        }
        val nextAudio = ui.value.multiView.audioPlayingTileIndex
        if (nextAudio != prevAudio) playerPool.setFocusedAudioSlot(nextAudio)
    }

    /** handleSlotPlayerError, FALLBACK_SINGLE_VIEW on a multi-view tile (decoder exhaustion). */
    fun fallbackToSingleView() {
        val chosen = ui.value.multiView.tileChannels.getOrNull(ui.value.multiView.focusedTileIndex)
            ?: ui.value.multiView.tileChannels.firstOrNull()
        releaseMultiViewPlayers()
        if (chosen != null) {
            toasts.showToast(strings.str(VmStringKey.ERR_TV_DECODER_LIMIT_FALLBACK))
            playback.openChannelInSinglePlayer(chosen, gameId = null)
        }
    }

    fun connectionBudgetAccounts(
        enabled: List<PlaylistSourceEntity>,
    ): Map<String, String>? {
        val accounts = try {
            MultiViewBudgetPolicy.groupAccounts(enabled) { id ->
                secretStore.getSecrets(id)
            }
        } catch (_: Exception) {
            return null
        }
        host.refreshActiveConfiguredSecrets()
        return accounts
    }

    private fun connectionBudget(
        enabled: List<PlaylistSourceEntity>,
        decoderCap: Int,
        eligibleChannels: List<ChannelEntity>,
        visibleCount: Int,
    ): MultiViewBudget {
        val accounts = connectionBudgetAccounts(enabled)
            ?: return MultiViewBudgetPolicy.computeBudget(emptyList(), decoderCap)
        return MultiViewBudgetPolicy.computeBudget(enabled, decoderCap, accounts, eligibleChannels, maxDistinctVisibleChannels = visibleCount)
    }

    fun refreshProfileBudget() {
        val state = ui.value
        enforceMultiViewBudgetOnActiveSlots(MultiViewBudgetPolicy.computeBudget(
            state.sources.filter { it.enabled },
            state.multiViewDecoderCap,
            state.multiViewBudget.accountBySource,
            state.allEnabledChannels,
            maxDistinctVisibleChannels = state.visibleChannels.size,
        ))
    }

    fun enforceMultiViewBudgetOnActiveSlots(budget: MultiViewBudget) {
        val st = ui.value
        val curMv = st.multiView
        if (!budget.isMultiViewSupported) {
            if (curMv.tileChannels.isNotEmpty() || st.activeSection == NavSection.MULTI_VIEW) {
                releaseMultiViewSlotsOnly()
            }
            ui.update { cur ->
                cur.copy(
                    multiViewBudget = budget,
                    activeSection = if (cur.activeSection == NavSection.MULTI_VIEW) NavSection.TV_GUIDE else cur.activeSection,
                    multiView = MultiViewUiState(),
                )
            }
            return
        }
        val nextLayout = if (curMv.layout in budget.allowedLayouts) {
            curMv.layout
        } else {
            budget.allowedLayouts.firstOrNull() ?: "2-split"
        }
        val layoutCap = budget.maxTilesForLayout(nextLayout)
        if (curMv.tileChannels.isEmpty()) {
            ui.update { cur ->
                cur.copy(
                    multiViewBudget = budget,
                    multiView = cur.multiView.copy(layout = nextLayout),
                )
            }
            return
        }
        val enabledSourcesById = st.sources.filter { it.enabled }.associateBy { it.id }
        val enabledById = st.allEnabledChannels.associateBy { it.channelId }
        val surviving = curMv.tileChannels.mapNotNull { old ->
            enabledById[old.channelId]?.takeIf { it.sourceId in enabledSourcesById }
        }
        val audibleId = curMv.tileChannels.getOrNull(curMv.audioPlayingTileIndex)?.channelId
        val retained = MultiViewBudgetPolicy.fitSelectionToLayout(surviving, surviving.indexOfFirst { it.channelId == audibleId }, layoutCap)
        val validAssigned = MultiViewBudgetPolicy.assignChannelsRespectingSourceLimits(
            requestedChannels = retained + (surviving - retained.toSet()),
            allEnabledChannels = st.allEnabledChannels,
            sourcesById = enabledSourcesById,
            maxTiles = layoutCap,
            accountBySource = budget.accountBySource,
        )
        val changedIds = validAssigned.map { it.channelId } != curMv.tileChannels.map { it.channelId }
        if (validAssigned.isEmpty()) {
            if (st.activeSection == NavSection.MULTI_VIEW) {
                releaseMultiViewSlotsOnly()
            }
            ui.update { cur ->
                cur.copy(
                    multiViewBudget = budget,
                    multiView = cur.multiView.copy(
                        layout = nextLayout,
                        tileChannels = emptyList(),
                        focusedTileIndex = 0,
                        audioPlayingTileIndex = 0,
                        tileErrors = emptyMap(),
                        tileErrorCodes = emptyMap(),
                    ),
                )
            }
        } else if (changedIds) {
            if (st.activeSection == NavSection.MULTI_VIEW) {
                // Keep previous tileChannels/tileErrors intact so assignMultiViewChannels preserves recording-paused tiles.
                ui.update { cur ->
                    cur.copy(
                        multiViewBudget = budget,
                        multiView = cur.multiView.copy(layout = nextLayout),
                    )
                }
                assignMultiViewChannels(validAssigned)
            } else {
                val retainedIndex = validAssigned.indexOfFirst { it.channelId == audibleId }
                val nextFocus = if (retainedIndex >= 0) retainedIndex else curMv.focusedTileIndex.coerceIn(0, validAssigned.lastIndex)
                ui.update { cur ->
                    cur.copy(
                        multiViewBudget = budget,
                        multiView = cur.multiView.copy(
                            layout = nextLayout,
                            tileChannels = validAssigned,
                            focusedTileIndex = nextFocus,
                            audioPlayingTileIndex = nextFocus,
                            tileErrors = emptyMap(),
                            tileErrorCodes = emptyMap(),
                        ),
                    )
                }
            }
        } else {
            ui.update { cur ->
                cur.copy(
                    multiViewBudget = budget,
                    multiView = cur.multiView.copy(
                        layout = nextLayout,
                        tileChannels = validAssigned,
                    ),
                )
            }
        }
    }

    fun setMultiViewLayout(layout: String) {
        val allowed = ui.value.multiViewBudget.allowedLayouts
        val effective = if (layout in allowed) layout else allowed.firstOrNull() ?: "2-split"
        val cap = ui.value.multiViewBudget.maxTilesForLayout(effective)
        val current = ui.value.multiView
        val fitted = if (current.tileChannels.isNotEmpty()) {
            MultiViewBudgetPolicy.fitSelectionToLayout(current.tileChannels, current.audioPlayingTileIndex, cap)
        } else {
            emptyList()
        }
        val state = ui.value
        val canAssignNow = host.isHostForeground() && !state.singlePlayer.isSinglePlayerOpen &&
            !state.cast.isConnectingOrConnected && state.activeSection == NavSection.MULTI_VIEW
        ui.update { cur ->
            val mv = cur.multiView
            if (canAssignNow || fitted.isEmpty()) {
                cur.copy(multiView = mv.copy(layout = effective))
            } else {
                val maxIdx = fitted.lastIndex.coerceAtLeast(0)
                cur.copy(
                    multiView = mv.copy(
                        layout = effective,
                        tileChannels = fitted,
                        focusedTileIndex = mv.focusedTileIndex.coerceIn(0, maxIdx),
                        audioPlayingTileIndex = mv.audioPlayingTileIndex.coerceIn(0, maxIdx),
                        tileErrors = mv.tileErrors.filterKeys { it in fitted.indices },
                        tileErrorCodes = mv.tileErrorCodes.filterKeys { it in fitted.indices },
                    )
                )
            }
        }
        if (fitted.isNotEmpty() && canAssignNow) {
            assignMultiViewChannels(fitted)
        }
    }

    fun autoFillMultiView() {
        val state = ui.value
        if (state.cast.isConnectingOrConnected) return
        val budget = state.multiViewBudget
        if (!budget.isMultiViewSupported) {
            toasts.showToast(strings.str(VmStringKey.ERR_MULTIVIEW_REQUIRES_TWO))
            return
        }
        val maxTiles = budget.maxTilesForLayout(state.multiView.layout)
        val sourcesById = state.sources.filter { it.enabled }.associateBy { it.id }
        val picked = MultiViewBudgetPolicy.pickAutoFillSportsChannels(
            channels = state.visibleChannels.filter { host.allowsChannelWithPrefs(it, state.parent, state.channelPrefs) },
            sourcesById = sourcesById,
            maxTiles = maxTiles,
            unhealthyIds = state.unhealthyChannelIds,
            accountBySource = budget.accountBySource,
            peerPool = state.allEnabledChannels.filter { host.allowsChannelWithPrefs(it, state.parent, state.channelPrefs) },
        )
        assignMultiViewChannels(picked, sportsOnly = true)
        if (picked.size < 2) toasts.showToast(strings.str(VmStringKey.ERR_MULTIVIEW_FEWER_SPORTS))
    }

    fun assignMultiViewChannels(requested: List<ChannelEntity>) = assignMultiViewChannels(requested, sportsOnly = false)

    private fun assignMultiViewChannels(requested: List<ChannelEntity>, sportsOnly: Boolean) {
        val state = ui.value
        if (!host.isHostForeground() || state.singlePlayer.isSinglePlayerOpen ||
            state.cast.isConnectingOrConnected || state.activeSection != NavSection.MULTI_VIEW
        ) return
        val budget = state.multiViewBudget
        if (!budget.isMultiViewSupported) {
            toasts.showToast(strings.str(VmStringKey.ERR_MULTIVIEW_DISABLED_SINGLE))
            return
        }
        multiViewHydrateJob?.cancel()
        multiViewHydrateJob = null
        val maxTiles = budget.maxTilesForLayout(state.multiView.layout)
        val sourcesById = state.sources.filter { it.enabled }.associateBy { it.id }
        val assigned = MultiViewBudgetPolicy.assignChannelsRespectingSourceLimits(
            requestedChannels = requested.filter { host.allowsChannelWithPrefs(it, state.parent, state.channelPrefs) },
            allEnabledChannels = state.allEnabledChannels.filter {
                host.allowsChannelWithPrefs(it, state.parent, state.channelPrefs) &&
                    (!sportsOnly || MultiViewBudgetPolicy.isEligibleSports(it))
            },
            sourcesById = sourcesById,
            maxTiles = maxTiles,
            accountBySource = budget.accountBySource,
        )
        if (assigned.any { it.streamRef.isEmpty() }) {
            multiViewHydrateJob = scope.launch {
                val hydratedList = withContext(ioDispatcher) {
                    assigned.mapNotNull { ch ->
                        if (ch.streamRef.isEmpty()) store.channelById(ch.channelId) else ch
                    }
                }
                val cur = ui.value
                if (!host.isHostForeground() || cur.singlePlayer.isSinglePlayerOpen ||
                    cur.cast.isConnectingOrConnected || cur.activeSection != NavSection.MULTI_VIEW
                ) return@launch
                val allowedHydrated = hydratedList.filter { host.allowsChannelWithPrefs(it, cur.parent, cur.channelPrefs) }
                if (allowedHydrated.isNotEmpty() && allowedHydrated.none { it.streamRef.isEmpty() }) {
                    assignMultiViewChannels(allowedHydrated, sportsOnly)
                }
            }
            return
        }
        if (assigned.isEmpty()) {
            platform.clearSavedTileIds()
            if (ui.value.multiView.tileChannels.isNotEmpty() || ui.value.activeSection == NavSection.MULTI_VIEW) {
                releaseMultiViewSlotsOnly()
            }
            ui.update {
                it.copy(
                    multiView = it.multiView.copy(
                        tileChannels = emptyList(),
                        focusedTileIndex = 0,
                        audioPlayingTileIndex = 0,
                        tileErrors = emptyMap(),
                        tileErrorCodes = emptyMap(),
                    )
                )
            }
            toasts.showToast(strings.str(VmStringKey.ERR_MULTIVIEW_BUDGET_ALLOC))
            return
        }
        multiViewRecoveryJobs.values.forEach { it.cancel() }
        multiViewRecoveryJobs.clear()
        playerPool.releaseUnusedBeforeAllocate(assigned.indices.toSet())
        val previous = ui.value.multiView
        // Close replaced/stopped/errored streams before opening new connections to avoid transient per-source limit spikes.
        // Preserve tiles intentionally paused for a recording (even if shifted across indices) so they never steal freed slots.
        val prevErrorByChannelId = previous.tileErrors.entries.mapNotNull { (i, err) ->
            previous.tileChannels.getOrNull(i)?.channelId?.to(err)
        }.toMap()
        val prevCodeByChannelId = previous.tileErrorCodes.entries.mapNotNull { (i, code) ->
            previous.tileChannels.getOrNull(i)?.channelId?.to(code)
        }.toMap()
        val changedSlots = LinkedHashSet<Int>()
        val unchangedRetrySlots = LinkedHashSet<Int>()
        val preservedErrors = LinkedHashMap<Int, String>()
        val preservedCodes = LinkedHashMap<Int, PlaybackErrorCode>()
        for ((idx, ch) in assigned.withIndex()) {
            val existing = playerPool.getSlot(idx)
            val prevError = previous.tileErrors[idx]
            val prevCode = previous.tileErrorCodes[idx]
            val prevChannelErr = prevErrorByChannelId[ch.channelId]
            val prevChannelCode = prevCodeByChannelId[ch.channelId]
            val sameChannel = existing != null && existing.isMultiViewMode && existing.currentChannelId == ch.channelId
            if (!sameChannel) {
                if (existing != null) playerPool.stopStream(existing)
                val handoffMsg = strings.str(VmStringKey.ERR_RECORDING_HANDOFF)
                if (prevChannelCode == PlaybackErrorCode.RECORDING_HANDOFF ||
                    prevChannelErr == RECORDING_HANDOFF_LEGACY ||
                    prevChannelErr == handoffMsg
                ) {
                    preservedErrors[idx] = prevChannelErr ?: handoffMsg
                    preservedCodes[idx] = PlaybackErrorCode.RECORDING_HANDOFF
                } else {
                    changedSlots.add(idx)
                }
            } else {
                val pStatus = existing.status
                val isConnecting = existing.isConnecting
                val isPausedWithError = prevError != null && !isConnecting && (pStatus == SlotPlaybackStatus.IDLE || pStatus == SlotPlaybackStatus.ENDED)
                if (isPausedWithError) {
                    preservedErrors[idx] = prevError
                    if (prevCode != null) preservedCodes[idx] = prevCode
                } else if (!isConnecting && (existing.hasError || pStatus == SlotPlaybackStatus.IDLE || pStatus == SlotPlaybackStatus.ENDED)) {
                    unchangedRetrySlots.add(idx)
                    playerPool.stopStream(existing)
                }
            }
        }
        val baseCfg = host.currentEngineConfig(null).copy(multiViewTileCount = assigned.size)
        val audibleId = previous.tileChannels.getOrNull(previous.audioPlayingTileIndex)?.channelId
        val retainedIndex = assigned.indexOfFirst { it.channelId == audibleId }
        val focusedIdx = if (retainedIndex >= 0) retainedIndex else previous.focusedTileIndex.coerceIn(0, assigned.lastIndex)
        val updatedMulti = previous.copy(
            tileChannels = assigned,
            focusedTileIndex = focusedIdx,
            audioPlayingTileIndex = focusedIdx,
            tileErrors = preservedErrors,
            tileErrorCodes = preservedCodes,
            statusNotice = when {
                assigned.size < minOf(requested.size, maxTiles) -> strings.quantity(VmPluralKey.MULTIVIEW_LIMITED_TILES_NOTICE, assigned.size)
                requested.size > maxTiles -> strings.quantity(VmPluralKey.MULTIVIEW_LAYOUT_SUPPORTS_TILES, maxTiles)
                else -> ""
            },
        )
        val effectiveAudioIdx = updatedMulti.availableAudioTile(focusedIdx)
        playerPool.setFocusedAudioSlot(effectiveAudioIdx)
        assigned.getOrNull(effectiveAudioIdx)?.let { audCh ->
            playerPool.updateAudioSyncOffsetMs(host.currentEngineConfig(audCh.channelId).audioSyncOffsetMs)
        }

        ui.update {
            it.copy(multiView = updatedMulti.copy(audioPlayingTileIndex = effectiveAudioIdx))
        }
        platform.saveTileIds(ArrayList(assigned.map { it.channelId }))
        multiViewStaggerJob?.cancel()
        multiViewStaggerJob = null
        // Start focused/first tile immediately and stagger subsequent concurrent decoders by 50ms to cut decode/DNS burst.
        val orderedIndices = (changedSlots + unchangedRetrySlots).distinct()
        val deferredIndices = ArrayList<Int>(orderedIndices.size)
        for ((orderPos, idx) in orderedIndices.withIndex()) {
            if (orderPos == 0 || idx == effectiveAudioIdx) {
                startMultiViewTileSlot(idx, assigned, baseCfg)
            } else {
                deferredIndices.add(idx)
            }
        }
        applyMultiViewTileVideoCaps()
        if (deferredIndices.isNotEmpty()) {
            multiViewStaggerJob = scope.launch {
                for (idx in deferredIndices) {
                    delay(50L)
                    if (!host.isHostForeground() || ui.value.activeSection != NavSection.MULTI_VIEW) break
                    startMultiViewTileSlot(idx, assigned, baseCfg)
                    applyMultiViewTileVideoCaps()
                }
            }
        }
    }

    private fun startMultiViewTileSlot(
        idx: Int,
        assigned: List<ChannelEntity>,
        baseCfg: PlayerEngineConfig,
    ) {
        val ch = assigned.getOrNull(idx) ?: return
        val req = host.liveRequest(ch)
        if (req == null) {
            playerPool.releaseSlot(idx)
            val prevAudio = ui.value.multiView.audioPlayingTileIndex
            ui.update { cur ->
                val errMv = cur.multiView.copy(
                    tileErrors = cur.multiView.tileErrors + (idx to strings.str(VmStringKey.ERR_SOURCE_CREDS_UNAVAILABLE)),
                    tileErrorCodes = cur.multiView.tileErrorCodes + (idx to PlaybackErrorCode.UNAVAILABLE),
                )
                cur.copy(multiView = errMv.copy(audioPlayingTileIndex = errMv.availableAudioTile(prevAudio)))
            }
            val nextAudio = ui.value.multiView.audioPlayingTileIndex
            if (nextAudio != prevAudio) playerPool.setFocusedAudioSlot(nextAudio)
            return
        }
        val slot = playerPool.getOrCreateSlot(idx, isMultiView = true, config = baseCfg, isLiveContent = true)
        playerPool.playStream(slot, ch.channelId, req, isLive = true)
    }

    fun retryMultiViewTile(
        tileIndex: Int,
        resetRecovery: Boolean = true,
        forcedFormat: StreamFormat = StreamFormat.AUTO,
        preferExtAudio: Boolean = false,
    ) {
        val state = ui.value
        if (!host.isHostForeground() || state.cast.isConnectingOrConnected || state.activeSection != NavSection.MULTI_VIEW) return
        multiViewRecoveryJobs.remove(tileIndex)?.cancel()
        val ch = state.multiView.tileChannels.getOrNull(tileIndex) ?: return
        if (ch.streamRef.isEmpty()) {
            scope.launch {
                val hydrated = withContext(ioDispatcher) { store.channelById(ch.channelId) } ?: return@launch
                val cur = ui.value
                if (!host.isHostForeground() || cur.cast.isConnectingOrConnected || cur.activeSection != NavSection.MULTI_VIEW) return@launch
                if (!host.allowsChannelWithPrefs(hydrated, cur.parent, cur.channelPrefs)) return@launch
                val tiles = cur.multiView.tileChannels.toMutableList()
                if (tileIndex !in tiles.indices || tiles[tileIndex].channelId != hydrated.channelId) return@launch
                tiles[tileIndex] = hydrated
                ui.update { it.copy(multiView = it.multiView.copy(tileChannels = tiles)) }
                retryMultiViewTile(tileIndex, resetRecovery, forcedFormat, preferExtAudio)
            }
            return
        }
        if (resetRecovery) {
            circuitBreaker.resetChannelFailures(playerPool.getSlot(tileIndex)?.currentStreamUrl)
            playerPool.resetSlotRetryFlags(tileIndex)
        }
        val req = host.liveRequest(ch) ?: return
        val cfg = host.currentEngineConfig(null).copy(multiViewTileCount = ui.value.multiView.tileChannels.size)
        val slot = playerPool.getOrCreateSlot(
            slotIndex = tileIndex,
            isMultiView = true,
            preferExtensionAudio = if (resetRecovery) false else preferExtAudio,
            config = cfg,
            isLiveContent = true,
        )
        ui.update {
            it.copy(
                multiView = it.multiView.copy(
                    tileErrors = it.multiView.tileErrors - tileIndex,
                    tileErrorCodes = it.multiView.tileErrorCodes - tileIndex,
                )
            )
        }
        playerPool.playStream(
            slot = slot,
            channelId = ch.channelId,
            request = req,
            forcedFormat = if (resetRecovery) StreamFormat.AUTO else forcedFormat,
            isLive = true,
        )
        focusMultiViewTile(ui.value.multiView.focusedTileIndex)
    }

    internal fun isSameMultiViewFeed(a: ChannelEntity, b: ChannelEntity): Boolean =
        a.channelId == b.channelId ||
            (a.canonicalKey.isNotEmpty() && a.canonicalKey == b.canonicalKey) ||
            (a.sourceId == b.sourceId && a.streamRef.isNotEmpty() && a.streamRef == b.streamRef)

    fun swapMultiViewTile(tileIndex: Int, newChannel: ChannelEntity) {
        val state = ui.value
        if (!host.isHostForeground() || state.singlePlayer.isSinglePlayerOpen ||
            state.cast.isConnectingOrConnected || state.activeSection != NavSection.MULTI_VIEW
        ) return
        if (!host.allowsChannelWithPrefs(newChannel, state.parent, state.channelPrefs)) return
        if (newChannel.streamRef.isEmpty()) {
            scope.launch {
                val hydrated = withContext(ioDispatcher) { store.channelById(newChannel.channelId) } ?: return@launch
                val cur = ui.value
                if (!host.isHostForeground() || cur.singlePlayer.isSinglePlayerOpen ||
                    cur.cast.isConnectingOrConnected || cur.activeSection != NavSection.MULTI_VIEW
                ) return@launch
                if (!host.allowsChannelWithPrefs(hydrated, cur.parent, cur.channelPrefs)) return@launch
                swapMultiViewTile(tileIndex, hydrated)
            }
            return
        }
        val cur = state.multiView.tileChannels.toMutableList()
        if (tileIndex !in cur.indices) return
        val dupIndex = cur.indexOfFirst { existing -> isSameMultiViewFeed(existing, newChannel) }
        if (dupIndex >= 0 && dupIndex != tileIndex) {
            focusMultiViewTile(dupIndex)
            toasts.showToast(strings.str(VmStringKey.ERR_MULTIVIEW_ALREADY_ON_TILE, newChannel.title, dupIndex + 1))
            return
        }
        // Resolve newChannel against remaining active tiles AND active recording leases in StreamCapacity.device
        // so source limits & peer failover are honored without mutating or reconnecting non-swapped tiles.
        val accountBySource = state.multiViewBudget.accountBySource
        fun accountFor(sourceId: String): String = accountBySource[sourceId] ?: sourceId
        val sourcesById = state.sources.filter { it.enabled }.associateBy { it.id }

        val others = cur.filterIndexed { i, _ -> i != tileIndex }
        val reservedByAccount = HashMap<String, Int>()
        val handoffMsg = strings.str(VmStringKey.ERR_RECORDING_HANDOFF)
        for (i in cur.indices) {
            if (i == tileIndex) continue
            val handoffPaused = state.multiView.tileErrorCodes[i] == PlaybackErrorCode.RECORDING_HANDOFF ||
                state.multiView.tileErrors[i] == RECORDING_HANDOFF_LEGACY ||
                state.multiView.tileErrors[i] == handoffMsg
            if (!handoffPaused) {
                val acct = accountFor(cur[i].sourceId)
                reservedByAccount[acct] = (reservedByAccount[acct] ?: 0) + 1
            }
        }
        for (rec in state.recordings) {
            if (rec.status == Recording.ACTIVE && rec.sourceId != Recording.NAS_SHARED_SOURCE_ID) {
                val acct = accountFor(rec.sourceId)
                reservedByAccount[acct] = (reservedByAccount[acct] ?: 0) + 1
            }
        }
        // Cross-check live StreamCapacity.device leases per account (catches recordings whose lease is already
        // active before Room emits status == ACTIVE) without mutating any existing viewer/recording lease.
        val currentSlot = playerPool.getSlot(tileIndex)
        val currentTileOwnsLease = currentSlot != null && StreamCapacity.device.owns(currentSlot.capacityOwner)
        val currentTileAccount = if (currentTileOwnsLease) accountFor(cur[tileIndex].sourceId) else null
        val knownActiveLeases = reservedByAccount.values.sum() + if (currentTileOwnsLease) 1 else 0
        if (knownActiveLeases < ProviderQuota.DEVICE_LIMIT) {
            val probedAccounts = HashSet<String>()
            for (src in sourcesById.values) {
                val quota = state.quotaFor(src.id)
                if (!probedAccounts.add(quota.account)) continue
                if (quota.account == currentTileAccount) continue
                val probeOwner = Any()
                val acquired = try {
                    StreamCapacity.device.watch(probeOwner, quota) {}
                } finally {
                    StreamCapacity.device.release(probeOwner)
                }
                if (!acquired) {
                    val prev = reservedByAccount[quota.account] ?: 0
                    if (quota.limit > prev) {
                        reservedByAccount[quota.account] = quota.limit
                    }
                }
            }
        }

        val eligiblePeers = state.allEnabledChannels.filter { cand ->
            host.allowsChannelWithPrefs(cand, state.parent, state.channelPrefs) &&
                others.none { other -> isSameMultiViewFeed(other, cand) }
        }
        val resolvedChannel = MultiViewBudgetPolicy.assignChannelsRespectingSourceLimits(
            requestedChannels = listOf(newChannel),
            allEnabledChannels = eligiblePeers,
            sourcesById = sourcesById,
            maxTiles = 1,
            accountBySource = accountBySource,
            reservedByAccount = reservedByAccount,
        ).firstOrNull()
        if (resolvedChannel == null) {
            toasts.showToast(strings.str(VmStringKey.ERR_MULTIVIEW_ACCOUNT_LIMIT, newChannel.title))
            return
        }

        multiViewRecoveryJobs.remove(tileIndex)?.cancel()
        playerPool.getSlot(tileIndex)?.let { existing ->
            playerPool.stopStream(existing)
        }
        cur[tileIndex] = resolvedChannel
        val nextErrors = state.multiView.tileErrors - tileIndex
        val nextErrorCodes = state.multiView.tileErrorCodes - tileIndex
        val prevAudio = state.multiView.audioPlayingTileIndex
        val nextMulti = state.multiView.copy(
            tileChannels = cur,
            focusedTileIndex = tileIndex,
            tileErrors = nextErrors,
            tileErrorCodes = nextErrorCodes,
        )
        val nextAudio = nextMulti.availableAudioTile(if (prevAudio == tileIndex) tileIndex else prevAudio)
        ui.update { it.copy(multiView = nextMulti.copy(audioPlayingTileIndex = nextAudio)) }
        playerPool.setFocusedAudioSlot(nextAudio)
        cur.getOrNull(nextAudio)?.let { audCh ->
            playerPool.updateAudioSyncOffsetMs(host.currentEngineConfig(audCh.channelId).audioSyncOffsetMs)
        }

        val req = host.liveRequest(resolvedChannel)
        if (req == null) {
            playerPool.releaseSlot(tileIndex)
            val errPrevAudio = ui.value.multiView.audioPlayingTileIndex
            ui.update { curSt ->
                val errMv = curSt.multiView.copy(
                    tileErrors = curSt.multiView.tileErrors + (tileIndex to strings.str(VmStringKey.ERR_SOURCE_CREDS_UNAVAILABLE)),
                    tileErrorCodes = curSt.multiView.tileErrorCodes + (tileIndex to PlaybackErrorCode.UNAVAILABLE),
                )
                curSt.copy(multiView = errMv.copy(audioPlayingTileIndex = errMv.availableAudioTile(errPrevAudio)))
            }
            val errNextAudio = ui.value.multiView.audioPlayingTileIndex
            if (errNextAudio != errPrevAudio) playerPool.setFocusedAudioSlot(errNextAudio)
            return
        }
        val cfg = host.currentEngineConfig(null).copy(multiViewTileCount = cur.size)
        val slot = playerPool.getOrCreateSlot(tileIndex, isMultiView = true, config = cfg, isLiveContent = true)
        playerPool.playStream(slot, resolvedChannel.channelId, req, isLive = true)
        applyMultiViewTileVideoCaps()
    }

    fun focusMultiViewTile(tileIndex: Int) {
        val mv = ui.value.multiView
        if (tileIndex !in mv.tileChannels.indices) return
        val audio = mv.availableAudioTile(tileIndex)
        ui.update {
            it.copy(
                multiView = it.multiView.copy(
                    focusedTileIndex = tileIndex,
                    audioPlayingTileIndex = audio,
                )
            )
        }
        playerPool.setFocusedAudioSlot(audio)
        applyMultiViewTileVideoCaps()
        mv.tileChannels.getOrNull(audio)?.let { audCh ->
            playerPool.updateAudioSyncOffsetMs(host.currentEngineConfig(audCh.channelId).audioSyncOffsetMs)
        }
    }

    private fun applyMultiViewTileVideoCaps() {
        val st = ui.value
        val mv = st.multiView
        if (mv.tileChannels.isEmpty()) return
        playerPool.updateMultiViewTileVideoCaps(
            layout = mv.layout,
            focusedSlotIndex = mv.focusedTileIndex,
            tileCount = mv.tileChannels.size,
            smartScalingEnabled = st.multiViewSmartScaling,
        )
    }

    fun setMultiViewSmartScaling(enabled: Boolean) {
        platform.putSmartScaling(enabled)
        ui.update { it.copy(multiViewSmartScaling = enabled) }
        if (ui.value.activeSection == NavSection.MULTI_VIEW) {
            applyMultiViewTileVideoCaps()
        }
    }

    fun releaseMultiViewSlotsOnly() {
        multiViewStaggerJob?.cancel()
        multiViewStaggerJob = null
        multiViewHydrateJob?.cancel()
        multiViewHydrateJob = null
        multiViewRecoveryJobs.values.forEach { it.cancel() }
        multiViewRecoveryJobs.clear()
        playerPool.releaseMultiViewSlots()
    }

    fun releaseMultiViewPlayers() {
        releaseMultiViewSlotsOnly()
        ui.update { it.copy(multiView = MultiViewUiState(layout = it.multiView.layout)) }
    }

    fun promoteMultiViewTileToFullscreen(tileIndex: Int) {
        val state = ui.value
        val mv = state.multiView
        val chosen = mv.tileChannels.getOrNull(tileIndex) ?: return
        val rawChosen = host.resolveAuthoritativeChannel(chosen)
        if (!host.allowsChannelWithPrefs(rawChosen, state.parent, state.channelPrefs) ||
            !host.allowsChannelWithPrefs(chosen, state.parent, state.channelPrefs)
        ) {
            host.selectSection(NavSection.SETTINGS)
            return
        }
        promotedMultiViewSnapshot = PromotedMultiViewSnapshot(
            layout = mv.layout,
            tileChannels = mv.tileChannels,
            focusedTileIndex = tileIndex,
            audioPlayingTileIndex = tileIndex,
        )
        host.openPromotedTile(chosen)
    }

    fun returnToMultiView() {
        val snap = promotedMultiViewSnapshot ?: return
        promotedMultiViewSnapshot = null
        if (!ui.value.multiViewBudget.isMultiViewSupported) {
            playback.closeSinglePlayer()
            toasts.showToast(strings.str(VmStringKey.ERR_MULTIVIEW_UNAVAILABLE))
            return
        }
        playback.closeSinglePlayer()
        val allowed = ui.value.multiViewBudget.allowedLayouts
        val targetLayout = if (snap.layout in allowed) snap.layout else allowed.firstOrNull() ?: "2-split"
        ui.update { cur ->
            cur.copy(
                activeSection = NavSection.MULTI_VIEW,
                canReturnToMultiView = false,
                multiView = cur.multiView.copy(
                    layout = targetLayout,
                    focusedTileIndex = snap.focusedTileIndex.coerceIn(0, snap.tileChannels.lastIndex.coerceAtLeast(0)),
                    audioPlayingTileIndex = snap.audioPlayingTileIndex.coerceIn(0, snap.tileChannels.lastIndex.coerceAtLeast(0)),
                ),
            )
        }
        assignMultiViewChannels(snap.tileChannels)
    }

    fun saveCurrentMultiViewPreset(name: String) {
        val st = ui.value
        if (st.parent.restricted) return
        val mv = st.multiView
        if (mv.tileChannels.isEmpty()) {
            toasts.showToast(strings.str(VmStringKey.ERR_MULTIVIEW_ADD_BEFORE_PRESET))
            return
        }
        if (st.multiViewPresets.size >= ConfigBackupCodec.MAX_MULTI_VIEW_PRESETS) {
            toasts.showToast(strings.str(VmStringKey.ERR_LIMIT_MULTIVIEW_PRESETS, ConfigBackupCodec.MAX_MULTI_VIEW_PRESETS))
            return
        }
        val cleanName = name.trim().take(60).ifBlank { strings.str(VmStringKey.MULTIVIEW_DEFAULT_PRESET_NAME, mv.tileChannels.size) }
        val idsJson = prefJson.encodeToString(mv.tileChannels.map { it.channelId })
        val entity = MultiViewPresetEntity(
            id = "mvp_${PlatformCrypto.generateUuid().take(8)}",
            name = cleanName,
            layoutMode = mv.layout,
            channelIdsJson = idsJson,
            createdAtEpochMs = nowMs(),
        )
        scope.launch(ioDispatcher) {
            val saved = configMutex.withLock {
                store.savePresetIfRoom(entity, ConfigBackupCodec.MAX_MULTI_VIEW_PRESETS)
            }
            if (!saved) {
                toasts.showToast(strings.str(VmStringKey.ERR_LIMIT_MULTIVIEW_PRESETS, ConfigBackupCodec.MAX_MULTI_VIEW_PRESETS))
                return@launch
            }
            toasts.showToast(strings.str(VmStringKey.ERR_MULTIVIEW_PRESET_SAVED, cleanName))
        }
    }

    fun loadMultiViewPreset(preset: MultiViewPresetEntity) {
        val state = ui.value
        val budget = state.multiViewBudget
        if (!budget.isMultiViewSupported) {
            toasts.showToast(strings.str(VmStringKey.ERR_MULTIVIEW_REQUIRES_TWO))
            return
        }
        val ids = runCatching { prefJson.decodeFromString<List<String>>(preset.channelIdsJson) }
            .getOrDefault(emptyList())
        val byId = state.allEnabledChannels
            .filter { host.allowsChannelWithPrefs(it, state.parent, state.channelPrefs) }
            .associateBy { it.channelId }
        val resolved = ids.mapNotNull { byId[it] }
        if (resolved.isEmpty()) {
            toasts.showToast(strings.str(VmStringKey.ERR_MULTIVIEW_PRESET_EMPTY, preset.name))
            return
        }
        if (state.singlePlayer.isSinglePlayerOpen) {
            playback.closeSinglePlayer()
        }
        val targetLayout = if (preset.layoutMode in budget.allowedLayouts) {
            preset.layoutMode
        } else {
            budget.allowedLayouts.firstOrNull() ?: "2-split"
        }
        if (ui.value.activeSection != NavSection.MULTI_VIEW) {
            host.selectSection(NavSection.MULTI_VIEW)
        }
        ui.update { cur ->
            cur.copy(multiView = cur.multiView.copy(layout = targetLayout))
        }
        assignMultiViewChannels(resolved)
        toasts.showToast(strings.str(VmStringKey.ERR_MULTIVIEW_PRESET_LOADED, preset.name))
    }

    fun deleteMultiViewPreset(id: String) {
        if (ui.value.parent.restricted || id.isBlank()) return
        scope.launch(ioDispatcher) {
            store.deletePreset(id)
        }
        toasts.showToast(strings.str(VmStringKey.ERR_MULTIVIEW_PRESET_REMOVED))
    }

    fun setMultiViewDecoderCap(cap: Int) {
        val safe = cap.coerceIn(1, 4)
        platform.putDecoderCap(safe)
        ui.update { it.copy(multiViewDecoderCap = safe) }
        refreshProfileBudget()
    }}
