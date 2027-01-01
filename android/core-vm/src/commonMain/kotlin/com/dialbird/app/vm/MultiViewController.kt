package com.dialbird.app.vm

import com.dialbird.app.MainUiState
import com.dialbird.app.MultiViewLayoutPreset
import com.dialbird.app.MultiViewUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.MultiViewPresetEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.ingest.DispatcharrFailoverPolicy
import com.dialbird.app.data.mapping.SmartChannelMapper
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
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.GameFeedOption
import com.dialbird.app.store.StreamFormatHintCache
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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.concurrent.Volatile

/** What the multi-view controller needs from the parts of MainViewModel that stay there. */
interface MultiViewHost {
    /** The profile's channel with this id, or null when it is unknown or blocked. */
    fun enabledChannel(channelId: String, state: MainUiState): ChannelEntity? =
        state.allEnabledChannels.firstOrNull { it.channelId == channelId }
    /** O(1) lookup of profile-permitted channels sharing [canonicalKey] via CatalogIndex. */
    fun enabledChannelsByFeedKey(canonicalKey: String, state: MainUiState): List<ChannelEntity> {
        val key = canonicalKey.trim()
        if (key.isEmpty()) return emptyList()
        return state.allEnabledChannels.filter { it.canonicalKey.trim() == key }
    }
    fun providerPenalty(sourceId: String): Int = 0
    fun isHostForeground(): Boolean
    fun allowsChannelWithPrefs(
        channel: ChannelEntity,
        rules: ParentRules,
        channelPrefs: Map<String, ChannelPrefEntity>,
    ): Boolean
    fun compileChannelPredicate(
        rules: ParentRules,
        channelPrefs: Map<String, ChannelPrefEntity>,
    ): (ChannelEntity) -> Boolean = { ch -> allowsChannelWithPrefs(ch, rules, channelPrefs) }
    /** Whether the programme airing now on [channel] is within the active profile's rating limit. */
    suspend fun allowsCurrentBroadcast(channel: ChannelEntity): Boolean
    fun resolveAuthoritativeChannel(channel: ChannelEntity): ChannelEntity
    /** liveRequest(channel) with the default backup/preparingSinglePlayer flags. */
    fun liveRequest(channel: ChannelEntity): ResolvedPlaybackRequest?
    fun liveRequestAtDnsIndex(channel: ChannelEntity, backupDnsIndex: Int): ResolvedPlaybackRequest? =
        liveRequest(channel)
    fun xtreamDnsCandidateCount(sourceId: String): Int = 1
    fun currentEngineConfig(channelId: String?): PlayerEngineConfig
    fun selectSection(section: NavSection)
    /** openChannelInSinglePlayerInternal(channel, no feeds, no game/team, preservePromotedMultiView = true). */
    fun openPromotedTile(channel: ChannelEntity)
    fun openPromotedTile(channel: ChannelEntity, preferredDnsIndex: Int) = openPromotedTile(channel)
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
    private val tileSustainedPlayResetMs: Long = 8_000L,
) : DomainController(parent) {
    private var streamFormatHintCache: StreamFormatHintCache? = null

    internal fun attachStreamFormatHintCache(cache: StreamFormatHintCache) {
        streamFormatHintCache = cache
    }
    internal companion object {
        const val RECORDING_HANDOFF_LEGACY = "Watching paused for recording. You can watch again when a connection is free."
        /** Threshold above which [refreshProfileBudget] offloads `computeBudget` to [defaultDispatcher]. */
        const val PROFILE_BUDGET_SYNC_THRESHOLD = 512
    }
    private val prefJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private data class TileDnsCursor(val channelId: String, val dnsIndex: Int)

    private var multiViewHydrateJob: Job? = null
    private val multiViewHydrateGen = VmAtomicLong(0L)
    private var autoFillJob: Job? = null
    private val autoFillGen = VmAtomicLong(0L)
    @Volatile private var cachedSportsEligibility: Pair<Long, Set<String>>? = null
    private val tileHydrateJobs = HashMap<Int, Job>()
    private val pickerJobs = HashMap<Int, Job>()
    private val flippedUrlsByTile = HashMap<Int, String>()
    private val tileDnsCursors = HashMap<Int, TileDnsCursor>()
    private val tileUsedFormatHintChannel = HashMap<Int, String>()
    private val tileFormatFlipAltUrl = HashMap<Int, Boolean>()
    private var budgetRefreshJob: Job? = null
    private val budgetRefreshGen = VmAtomicLong(0L)
    @Volatile private var pendingBudgetRefreshSources: List<PlaylistSourceEntity>? = null
    private val decoderCapGen = VmAtomicLong(0L)
    private var profileBudgetJob: Job? = null
    private val profileBudgetGen = VmAtomicLong(0L)
    private var multiViewStaggerJob: Job? = null
    private val pendingStaggerSlots = HashSet<Int>()
    /** First starts waiting for the current-programme rating check. Retries and swaps wait in [tileHydrateJobs]. */
    private val tileStartChecks = HashMap<Int, Job>()
    private class TileRecovery(
        val channelId: String,
        val generation: Long,
        val profileId: String,
        val job: Job,
    ) {
        fun matches(slot: TileSlot?, channel: ChannelEntity?, state: MainUiState): Boolean =
            slot != null && slot.isMultiViewMode && slot.prepGen == generation &&
                slot.currentChannelId == channelId && channel?.channelId == channelId &&
                state.activeProfile.id == profileId && !state.isProfileSelectionRequired

        fun cancel() = job.cancel()
    }

    private val multiViewRecoveryJobs = HashMap<Int, TileRecovery>()
    // M108: Keyed per-tile sustained-play reset jobs so recovered tiles regain their transport retry budget after 8 s.
    private val tileSustainedPlayJobs = HashMap<Int, SustainedPlay>()
    // Track by feed, not tile position. A layout change can move a standby or a refresh can promote it.
    data class StandbyRecovery(val originalId: String, val orderedPins: List<String>)
    private val originalIdByStandby = HashMap<String, StandbyRecovery>()
    // One transport retry (mirror when present), the fixed saved order, then at most one automatic standby.
    private val retriedChannels = mutableSetOf<String>()
    private var pendingRestoredMultiViewIds: List<String>? = platform.readSavedTileIds()

    /**
     * The explicit cancels the VM's onCleared made before step 9. ViewModel.clear() already cancels
     * viewModelScope (and so [scope]) before onCleared, so this is redundant today; it keeps the
     * teardown order explicit so no stagger, recovery or hydrate job can reach the player pool
     * after the VM calls playerPool.releaseAll().
     */
    override fun onCleared() {
        super.onCleared()
        cancelHydrate()
        pendingBudgetRefreshSources = null
        budgetRefreshJob?.cancel()
        profileBudgetJob?.cancel()
        multiViewRecoveryJobs.values.forEach { it.cancel() }
        multiViewRecoveryJobs.clear()
        tileSustainedPlayJobs.values.forEach { it.cancel() }
        tileSustainedPlayJobs.clear()
        originalIdByStandby.clear()
        retriedChannels.clear()
        flippedUrlsByTile.clear()
        tileDnsCursors.clear()
        tileUsedFormatHintChannel.clear()
        tileFormatFlipAltUrl.clear()
    }

    @Volatile
    var recommendedDecoderCap: Int = initialDecoderCap
        private set

    data class PromotedTile(val id: String, val sourceId: String, val feed: String, val network: String)

    /** Ephemeral origin of a live-player handoff. Never restored from disk or saved presets. */
    data class LiveGridOrigin(
        val profileId: String,
        val catalogRevision: Long,
        val section: NavSection,
        val channelId: String,
        val sourceId: String,
        val canonicalKey: String,
        val gameId: String?,
        val originTeamKey: String?,
        val feeds: List<GameFeedOption>,
    )
    internal var liveGridOrigin: LiveGridOrigin? = null

    data class PromotedMultiViewSnapshot(
        val layout: String,
        val tiles: List<PromotedTile>,
        val focusedTileIndex: Int,
        val audioPlayingTileIndex: Int,
        val originalIdByStandby: Map<String, StandbyRecovery> = emptyMap(),
        val liveGridOrigin: LiveGridOrigin? = null,
        val primaryTileIndex: Int = 0,
        val zoomedTileIndex: Int? = null,
    )
    var promotedMultiViewSnapshot: PromotedMultiViewSnapshot? = null

    private fun MainUiState.quotaFor(id: String) =
        ProviderQuota.forSource(id, sources, multiViewBudget.accountBySource)

    /** The decoder-cap probe coroutine from the VM init block. */
    fun startDecoderCapProbe() {
        val expectedCapGen = decoderCapGen.get()
        val initialCap = ui.value.multiViewDecoderCap
        scope.launch(defaultDispatcher) {
            val probedCap = platform.probeRecommendedDecoderCap()
            recommendedDecoderCap = probedCap
            if (decoderCapGen.get() != expectedCapGen || platform.hasDecoderCapPref()) return@launch
            val preComputeBudgetGen = budgetRefreshGen.get()
            val snap = ui.value
            if (snap.multiViewDecoderCap != initialCap) return@launch
            val probedBudget = MultiViewBudgetPolicy.computeBudget(
                snap.sources.filter { it.enabled },
                probedCap,
                snap.multiViewBudget.accountBySource,
                snap.allEnabledChannels,
                maxDistinctVisibleChannels = snap.visibleChannels.size,
            )
            withContext(mainImmediate) {
                if (decoderCapGen.get() != expectedCapGen || platform.hasDecoderCapPref()) return@withContext
                var applied = false
                ui.update { cur ->
                    if (decoderCapGen.get() != expectedCapGen ||
                        platform.hasDecoderCapPref() ||
                        cur.multiViewDecoderCap != initialCap
                    ) {
                        applied = false
                        cur
                    } else {
                        applied = true
                        cur.copy(multiViewDecoderCap = probedCap)
                    }
                }
                if (!applied) return@withContext
                decoderCapGen.incrementAndGet()
                platform.putDecoderCap(probedCap)
                val cur = ui.value
                val pendingSources = pendingBudgetRefreshSources.takeIf { budgetRefreshJob?.isActive == true }
                if (pendingSources == null &&
                    budgetRefreshGen.get() == preComputeBudgetGen &&
                    cur.sources === snap.sources &&
                    cur.allEnabledChannels === snap.allEnabledChannels &&
                    cur.visibleChannels.size == snap.visibleChannels.size &&
                    cur.multiViewBudget.accountBySource == snap.multiViewBudget.accountBySource
                ) {
                    budgetRefreshGen.incrementAndGet()
                    budgetRefreshJob?.cancel()
                    profileBudgetGen.incrementAndGet()
                    profileBudgetJob?.cancel()
                    enforceMultiViewBudgetOnActiveSlots(probedBudget)
                } else if (pendingSources != null) {
                    if (cur.allEnabledChannels.size <= PROFILE_BUDGET_SYNC_THRESHOLD) {
                        refreshProfileBudget()
                    }
                    refreshConnectionBudgetAsync(pendingSources)
                } else {
                    refreshProfileBudget()
                }
            }
        }
    }

    /** The async full-budget recompute from the catalogue projection (recomputeConnectionBudget). */
    fun refreshConnectionBudgetAsync(enabled: List<PlaylistSourceEntity>) =
        refreshConnectionBudgetAsync(enabled, rescheduleCount = 0)

    private fun refreshConnectionBudgetAsync(
        enabled: List<PlaylistSourceEntity>,
        rescheduleCount: Int,
    ) {
        pendingBudgetRefreshSources = enabled
        val bGen = budgetRefreshGen.incrementAndGet()
        budgetRefreshJob?.cancel()
        profileBudgetGen.incrementAndGet()
        profileBudgetJob?.cancel()
        budgetRefreshJob = scope.launch {
            val accounts = withContext(ioDispatcher) {
                connectionBudgetAccounts(enabled)
            }
            if (budgetRefreshGen.get() != bGen) return@launch
            var attempts = 0
            var lastBudget: MultiViewBudget? = null
            while (budgetRefreshGen.get() == bGen && attempts < 3) {
                attempts++
                val cur = ui.value
                val fullBudget = withContext(defaultDispatcher) {
                    if (accounts != null) {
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
                }
                lastBudget = fullBudget
                if (budgetRefreshGen.get() != bGen) return@launch
                val latest = ui.value
                if (latest.multiViewDecoderCap == cur.multiViewDecoderCap &&
                    latest.sources === cur.sources &&
                    latest.allEnabledChannels === cur.allEnabledChannels &&
                    latest.visibleChannels.size == cur.visibleChannels.size
                ) {
                    pendingBudgetRefreshSources = null
                    enforceMultiViewBudgetOnActiveSlots(fullBudget)
                    return@launch
                }
            }
            if (budgetRefreshGen.get() == bGen) {
                if (rescheduleCount < 3) {
                    val retrySources = pendingBudgetRefreshSources ?: enabled
                    refreshConnectionBudgetAsync(retrySources, rescheduleCount + 1)
                } else {
                    pendingBudgetRefreshSources = null
                    lastBudget?.let(::enforceMultiViewBudgetOnActiveSlots)
                    refreshProfileBudget()
                }
            }
        }
    }

    /** applyParentRules: budgetRefreshJob?.cancel() */
    fun cancelBudgetRefresh() {
        pendingBudgetRefreshSources = null
        budgetRefreshGen.incrementAndGet()
        budgetRefreshJob?.cancel()
        profileBudgetGen.incrementAndGet()
        profileBudgetJob?.cancel()
    }

    private fun cancelPendingGridSelection() {
        autoFillGen.incrementAndGet()
        autoFillJob?.cancel()
        autoFillJob = null
        multiViewHydrateJob?.cancel()
        multiViewHydrateJob = null
    }

    private fun cancelPendingChannelSelections() {
        cancelPendingGridSelection()
        multiViewHydrateGen.incrementAndGet()
        tileHydrateJobs.values.forEach { it.cancel() }
        tileHydrateJobs.clear()
        pickerJobs.clear()
    }

    fun cancelHydrate() {
        cancelPendingChannelSelections()
        cancelPendingStarts()
    }

    private fun cancelPendingStarts() {
        multiViewStaggerJob?.cancel()
        multiViewStaggerJob = null
        pendingStaggerSlots.clear()
        tileStartChecks.values.forEach { it.cancel() }
        tileStartChecks.clear()
    }

    private fun cancelPendingStaggerForSlot(slotIndex: Int) {
        tileStartChecks.remove(slotIndex)?.cancel()
        pendingStaggerSlots.remove(slotIndex)
        if (pendingStaggerSlots.isEmpty()) {
            multiViewStaggerJob?.cancel()
            multiViewStaggerJob = null
        }
    }

    private fun canPlayTiles(state: MainUiState): Boolean =
        host.isHostForeground() && !state.singlePlayer.isSinglePlayerOpen &&
            !state.cast.isConnectingOrConnected && state.activeSection == NavSection.MULTI_VIEW &&
            !state.isProfileSelectionRequired

    /**
     * Looks up the rating of the programme airing on [channel] and reports the answer for the rules in force
     * when the lookup ends. A failed lookup counts as refused. Nothing is reported after a profile change.
     */
    private fun launchBroadcastCheck(
        jobs: HashMap<Int, Job>,
        tileIndex: Int,
        channel: ChannelEntity,
        fromPicker: Boolean = false,
        onResult: (allowed: Boolean) -> Unit,
    ) {
        jobs.remove(tileIndex)?.cancel()
        val profileId = ui.value.activeProfile.id
        // Register before starting because the check can finish, and start a follow-up, without suspending.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            while (true) {
                val rules = ui.value.effectiveParentRules
                val allowed = runSuspendCatching { host.allowsCurrentBroadcast(channel) }.getOrDefault(false)
                ensureActive()
                val current = ui.value
                if (current.activeProfile.id != profileId) return@launch
                if (current.effectiveParentRules != rules) continue
                onResult(allowed)
                return@launch
            }
        }
        jobs[tileIndex] = job
        if (fromPicker) pickerJobs[tileIndex] = job
        job.start()
    }

    /** Stops every tile whose channel [channelId] is now airing a programme over the profile's rating limit. */
    fun blockTilesForBroadcast(channelId: String) {
        val state = ui.value
        if (state.activeSection != NavSection.MULTI_VIEW) return
        state.multiView.tileChannels.forEachIndexed { index, channel ->
            if (channel.channelId == channelId && !state.multiView.isRecordingHandoff(index)) blockTile(index)
        }
    }

    // A pending swap or retry of this tile may continue: each one checks the rating of the feed it would start.
    private fun blockTile(tileIndex: Int) {
        cancelPendingStaggerForSlot(tileIndex)
        multiViewRecoveryJobs.remove(tileIndex)?.cancel()
        tileSustainedPlayJobs.remove(tileIndex)?.cancel()
        playerPool.releaseSlot(tileIndex)
        failMultiViewTileUnavailable(tileIndex, strings.str(VmStringKey.PARENTAL_ACCESS_REQUIRED_CHANNEL))
    }

    private fun saveSelectedTileIds(channels: List<ChannelEntity>) {
        platform.saveTileIds(channels.mapTo(ArrayList()) { originalIdByStandby[it.channelId]?.originalId ?: it.channelId })
    }

    /** The multi-view half of maybeRestoreProcessDeathState (its last statement in the VM). */
    fun maybeRestorePendingTiles(allowedChannels: List<ChannelEntity>) {
        val restoredMvIds = pendingRestoredMultiViewIds ?: return
        val st = ui.value
        if (st.activeSection == NavSection.MULTI_VIEW && st.multiView.tileChannels.isEmpty() && st.multiViewBudget.isMultiViewSupported && !st.cast.isConnectingOrConnected) {
            pendingRestoredMultiViewIds = null
            val allows = host.compileChannelPredicate(st.effectiveParentRules, st.channelPrefs)
            val resolved = if (allowedChannels === st.allEnabledChannels) {
                restoredMvIds.mapNotNull { id -> host.enabledChannel(id, st)?.takeIf(allows) }
            } else {
                val wanted = restoredMvIds.toHashSet()
                val found = HashMap<String, ChannelEntity>(wanted.size)
                for (ch in allowedChannels) {
                    if (ch.channelId in wanted) {
                        found[ch.channelId] = ch
                        if (found.size == wanted.size) break
                    }
                }
                restoredMvIds.mapNotNull { found[it]?.takeIf(allows) }
            }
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
            focusRecoveredAudio(nextAudio)
        }
        // M108: After 8 s of sustained playback on the same tile/prepGen, reset its one-shot transport retry budget.
        tileSustainedPlayJobs.remove(slotIdx)?.cancel()
        val slot = playerPool.getSlot(slotIdx)
        val expectedGen = slot?.prepGen ?: -1L
        val expectedChId = slot?.currentChannelId.orEmpty()
        val streamUrl = slot?.currentStreamUrl.orEmpty()
        if (slot != null && slot.isMultiViewMode && expectedChId.isNotEmpty()) {
            val chSourceId = ui.value.multiView.tileChannels.getOrNull(slotIdx)?.sourceId.orEmpty()
            if (slot.formatFlipAttempted && slot.currentFormat != StreamFormat.AUTO && chSourceId.isNotEmpty()) {
                streamFormatHintCache?.put(expectedChId, chSourceId, slot.currentFormat, tileFormatFlipAltUrl[slotIdx] == true)
            }
            tileUsedFormatHintChannel.remove(slotIdx)
            tileFormatFlipAltUrl.remove(slotIdx)
            if (slotIdx in multiViewRecoveryJobs) return
            tileSustainedPlayJobs[slotIdx] = SustainedPlay(
                scope,
                tileSustainedPlayResetMs,
                expectedGen,
                currentStatus = {
                    playerPool.getSlot(slotIdx)?.takeIf {
                        it.isMultiViewMode && it.prepGen == expectedGen && it.currentChannelId == expectedChId &&
                            slotIdx !in multiViewRecoveryJobs
                    }?.status
                },
            ) {
                retriedChannels.remove(expectedChId)
                flippedUrlsByTile.remove(slotIdx)
                if (streamUrl.isNotEmpty()) circuitBreaker.resetChannelFailures(streamUrl)
            }
            onTilePlaybackStatusChanged(slotIdx, slot.status)
        }
    }

    internal fun onTilePlaybackStatusChanged(slotIdx: Int, status: SlotPlaybackStatus) {
        tileSustainedPlayJobs[slotIdx]?.onStatus(status)
    }

    private fun scheduleTileRecovery(
        slotIndex: Int,
        delayMs: Long,
        expectedGen: Long,
        expectedChannelId: String,
        recover: (TileSlot) -> Unit,
    ) {
        // The failed preparation still owns this slot until the retry delay elapses.
        // Its first-frame timer must not restore the retry budget during that delay.
        tileSustainedPlayJobs.remove(slotIndex)?.cancel()
        multiViewRecoveryJobs.remove(slotIndex)?.cancel()
        // Register before starting because a zero-delay recovery can run immediately on Main.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            if (delayMs > 0L) delay(delayMs)
            val pending = multiViewRecoveryJobs[slotIndex] ?: return@launch
            if (pending.job !== coroutineContext[Job]) return@launch
            multiViewRecoveryJobs.remove(slotIndex)
            val liveSlot = playerPool.getSlot(slotIndex) ?: return@launch
            val state = ui.value
            val channel = state.multiView.tileChannels.getOrNull(slotIndex) ?: return@launch
            if (pending.matches(liveSlot, channel, state) &&
                state.activeSection == NavSection.MULTI_VIEW && !state.singlePlayer.isSinglePlayerOpen &&
                !state.multiView.isRecordingHandoff(slotIndex) &&
                host.allowsChannelWithPrefs(channel, state.effectiveParentRules, state.channelPrefs)
            ) {
                recover(liveSlot)
            }
        }
        multiViewRecoveryJobs[slotIndex] = TileRecovery(expectedChannelId, expectedGen, ui.value.activeProfile.id, job)
        job.start()
    }

    /** handleSlotStreamEnded, RELOAD_SAME_URL_ZERO_PENALTY on a multi-view tile. */
    fun scheduleTileReloadAfterEnd(slotIndex: Int, delayMs: Long, expectedGen: Long, expectedChId: String) {
        scheduleTileRecovery(slotIndex, delayMs, expectedGen, expectedChId) { liveSlot ->
            retryMultiViewTile(
                tileIndex = slotIndex,
                resetRecovery = false,
                forcedFormat = liveSlot.currentFormat,
                preferExtAudio = liveSlot.preferExtensionAudio,
            )
        }
    }

    fun currentTileDnsIndex(tileIndex: Int, channelId: String): Int =
        tileDnsCursors[tileIndex]?.takeIf { it.channelId == channelId }?.dnsIndex ?: 0

    fun nextTileDnsIndex(tileIndex: Int, channelId: String, sourceId: String): Int? {
        val ch = ui.value.multiView.tileChannels.getOrNull(tileIndex) ?: return null
        if (ch.channelId != channelId) return null
        val candidateCount = host.xtreamDnsCandidateCount(sourceId).coerceAtLeast(1)
        val currentIdx = currentTileDnsIndex(tileIndex, channelId)
        val nextIdx = currentIdx + 1
        // The retry commits the new cursor only after validating the slot and its generation.
        return nextIdx.takeIf { it < candidateCount }
    }

    /** handleSlotPlayerError, reload / alternate-format / rate-limit retry on a multi-view tile. */
    fun scheduleTileRetryAfterError(
        slotIndex: Int,
        delayMs: Long,
        expectedGen: Long,
        expectedChannelId: String,
        nextFormat: StreamFormat,
        useExt: Boolean,
        overrideUrl: String? = null,
        backupDnsIndex: Int? = null,
        transportRetry: Boolean = false,
    ) {
        scheduleTileRecovery(slotIndex, delayMs, expectedGen, expectedChannelId) {
            retryMultiViewTile(
                tileIndex = slotIndex,
                resetRecovery = false,
                forcedFormat = nextFormat,
                preferExtAudio = useExt,
                overrideUrl = overrideUrl,
                backupDnsIndex = backupDnsIndex,
                transportRetry = transportRetry,
            )
        }
    }

    /** A visible feed can follow its own pins. An automatic standby never initiates another hop. */
    fun handleTerminalTileError(
        slot: TileSlot,
        expectedGen: Long,
        expectedChannelId: String,
        httpCode: Int?,
        message: String,
        code: PlaybackErrorCode,
        transportFailure: Boolean = false,
    ) {
        val state = ui.value
        val index = slot.slotIndex
        val mv = state.multiView
        val failed = mv.tileChannels.getOrNull(index) ?: return
        if (!slot.isMultiViewMode || slot.prepGen != expectedGen || slot.currentChannelId != expectedChannelId ||
            failed.channelId != expectedChannelId || mv.isRecordingHandoff(index)
        ) return
        if (tileUsedFormatHintChannel.remove(index) == expectedChannelId) {
            streamFormatHintCache?.invalidate(expectedChannelId)
        }
        val recovery = originalIdByStandby[failed.channelId]
        val gateway = httpCode != null && httpCode in 502..504
        if (code == PlaybackErrorCode.UNAVAILABLE && (gateway || (transportFailure && httpCode == null)) &&
            (recovery == null || failed.channelId in recovery.orderedPins) &&
            state.activeSection == NavSection.MULTI_VIEW && host.isHostForeground() &&
            !state.singlePlayer.isSinglePlayerOpen && !state.cast.isConnectingOrConnected &&
            state.enabledModules.iptvLive && state.multiViewBudget.isMultiViewSupported &&
            !state.isProfileSelectionRequired && multiViewHydrateJob?.isActive != true &&
            tileHydrateJobs[index]?.isActive != true && host.allowsChannelWithPrefs(failed, state.effectiveParentRules, state.channelPrefs)
        ) {
            if (recovery == null && retriedChannels.add(expectedChannelId)) {
                val mirror = nextTileDnsIndex(index, expectedChannelId, failed.sourceId)
                if (mirror != null || !gateway) {
                    scheduleTileRetryAfterError(
                        index, 350L, expectedGen, expectedChannelId,
                        if (mirror == null) slot.currentFormat else StreamFormat.AUTO,
                        slot.preferExtensionAudio, backupDnsIndex = mirror, transportRetry = true,
                    )
                    return
                }
            }
            if ((recovery != null || failed.visibility == "visible") && failed.canonicalKey.isNotBlank() && failed.bucket != "Live Events" &&
                tryStandby(state, slot, failed, message, code)
            ) return
        }
        markTileFailed(slot, index, message, code)
    }

    /**
     * Returns false when no standby can replace the tile. For a restricted profile true can also mean that the
     * rating check of a candidate is pending. That check replaces the tile or marks it failed when it ends.
     */
    private fun tryStandby(
        state: MainUiState,
        slot: TileSlot,
        previous: ChannelEntity,
        message: String,
        code: PlaybackErrorCode,
        clearedPeerId: String? = null,
        refusedPeerIds: Set<String> = emptySet(),
    ): Boolean {
        val failed = host.enabledChannel(previous.channelId, state) ?: return false
        val index = slot.slotIndex
        val accounts = state.multiViewBudget.accountBySource
        val currentAccount = accounts[failed.sourceId] ?: return false
        val enabled = state.sources.filter { it.enabled }.associateBy { it.id }
        if (failed.sourceId !in enabled || !host.allowsChannelWithPrefs(failed, state.effectiveParentRules, state.channelPrefs)) return false
        val types = enabled.mapValues { it.value.sourceType }
        val others = state.multiView.tileChannels.filterIndexed { i, _ -> i != index }
        val recovery = originalIdByStandby[failed.channelId]
        val origin = recovery?.let { host.enabledChannel(it.originalId, state) ?: return false } ?: failed
        if (origin.canonicalKey != failed.canonicalKey || origin.sourceId !in enabled ||
            state.channelPrefs[origin.channelId]?.hidden == true ||
            !host.allowsChannelWithPrefs(origin, state.effectiveParentRules, state.channelPrefs)
        ) return false
        val saved = state.channelPrefs[origin.channelId]?.effectiveBackupChannelIds().orEmpty()
        // Freeze the order for this recovery. Editing the preferences or a standby's own chain
        // during playback can remove a pending choice but can never introduce a loop.
        val order = recovery?.orderedPins ?: saved
        val remaining = if (recovery == null) order else order.dropWhile { it != failed.channelId }.drop(1)
        val pinned = remaining.filter { it in saved }
        fun guideCountry(ch: ChannelEntity) =
            SmartChannelMapper.normalizeEpgIdentity(ch.tvgId.ifBlank { ch.tvgIdLower })?.countryCode
        // A refresh may have regrouped the playing feed or removed its guide ID.
        // Honor both known regions and refuse a hop if they no longer agree.
        val playingCountry = guideCountry(previous)
        val country = guideCountry(failed) ?: playingCountry
        if (playingCountry != null && playingCountry != country) return false
        if (country != null && guideCountry(origin)?.let { it != country } == true) return false
        val explicit = pinned.mapNotNull { host.enabledChannel(it, state) }
        // A user pin to a different station does not authorize an automatic switch of station.
        val incompatible = explicit.isNotEmpty() && explicit.none { it.canonicalKey == origin.canonicalKey }
        val automatic = if (incompatible || origin.canonicalKey.isBlank()) emptyList() else {
            host.enabledChannelsByFeedKey(origin.canonicalKey, state).filter {
                it.channelId != origin.channelId && it.channelId !in order && it.channelId !in saved
            }
        }
        val standbyCandidates = explicit + automatic
        val peers = standbyCandidates.filter { ch ->
            ch.channelId !in refusedPeerIds && ch.visibility == "standby" && ch.canonicalKey == failed.canonicalKey && ch.bucket != "Live Events" &&
                (ch.channelId in pinned || (SmartChannelMapper.networksCompatibleForSameCallSign(origin, ch) &&
                    SmartChannelMapper.networksCompatibleForSameCallSign(failed, ch) &&
                    SmartChannelMapper.networksCompatibleForSameCallSign(previous, ch))) &&
                (country == null || guideCountry(ch)?.let { it == country } != false) &&
                ch.channelId != failed.channelId && ch.sourceId != failed.sourceId && ch.streamRef.isNotBlank() &&
                ch.sourceId in enabled && ch.sourceId in accounts && accounts[ch.sourceId] != currentAccount &&
                accounts[ch.sourceId] != accounts[origin.sourceId] && !DispatcharrFailoverPolicy.isRedundantHop(origin, ch, types) &&
                ch.channelId !in state.unhealthyChannelIds && state.channelPrefs[ch.channelId]?.hidden != true &&
                !DispatcharrFailoverPolicy.isRedundantHop(failed, ch, types) &&
                others.none { isSameMultiViewFeed(it, ch) } &&
                host.allowsChannelWithPrefs(ch, state.effectiveParentRules, state.channelPrefs)
        }.sortedWith(compareBy(
            { pinned.indexOf(it.channelId).let { rank -> if (rank < 0) Int.MAX_VALUE else rank } },
            { host.providerPenalty(it.sourceId) },
            { enabled.getValue(it.sourceId).priority },
        ))
        if (peers.isEmpty()) return false
        for (peer in tileSwapCandidates(state, index, peers, allowSubstitution = false)) {
            val request = host.liveRequest(peer) ?: continue
            if (request.url.isBlank() || request.url == slot.currentStreamUrl) continue
            if (state.effectiveParentRules.restricted && peer.channelId != clearedPeerId) {
                val generation = slot.prepGen
                launchBroadcastCheck(tileHydrateJobs, index, peer) { allowed ->
                    val current = ui.value
                    val liveSlot = playerPool.getSlot(index)
                    if (liveSlot == null || !liveSlot.isMultiViewMode || liveSlot.prepGen != generation ||
                        liveSlot.currentChannelId != previous.channelId || current.multiView.isRecordingHandoff(index) ||
                        current.multiView.tileChannels.getOrNull(index)?.channelId != previous.channelId
                    ) return@launchBroadcastCheck
                    val handled = canPlayTiles(current) && tryStandby(
                        current, liveSlot, previous, message, code,
                        clearedPeerId = peer.channelId.takeIf { allowed },
                        refusedPeerIds = if (allowed) refusedPeerIds else refusedPeerIds + peer.channelId,
                    )
                    if (!handled) markTileFailed(liveSlot, index, message, code)
                }
                return true
            }
            applyTileSwap(state, index, peer, request, StandbyRecovery(origin.channelId, order))
            return true
        }
        return false
    }

    private fun MultiViewUiState.isRecordingHandoff(index: Int): Boolean =
        tileErrorCodes[index] == PlaybackErrorCode.RECORDING_HANDOFF ||
            tileErrors[index] == RECORDING_HANDOFF_LEGACY ||
            tileErrors[index] == strings.str(VmStringKey.ERR_RECORDING_HANDOFF)

    /** The terminal tile-error branch of handleSlotStreamEnded / handleSlotPlayerError. */
    fun markTileFailed(slot: TileSlot, slotIndex: Int, message: String, code: PlaybackErrorCode) {
        multiViewRecoveryJobs.remove(slotIndex)?.cancel()
        tileSustainedPlayJobs.remove(slotIndex)?.cancel()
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
        if (nextAudio != prevAudio) focusRecoveredAudio(nextAudio)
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

    fun refreshProfileBudget() {
        pendingBudgetRefreshSources = null
        val connGen = budgetRefreshGen.incrementAndGet()
        budgetRefreshJob?.cancel()
        val pGen = profileBudgetGen.incrementAndGet()
        profileBudgetJob?.cancel()
        val state = ui.value
        if (state.allEnabledChannels.size <= PROFILE_BUDGET_SYNC_THRESHOLD) {
            enforceMultiViewBudgetOnActiveSlots(
                MultiViewBudgetPolicy.computeBudget(
                    state.sources.filter { it.enabled },
                    state.multiViewDecoderCap,
                    state.multiViewBudget.accountBySource,
                    state.allEnabledChannels,
                    maxDistinctVisibleChannels = state.visibleChannels.size,
                ),
            )
            return
        }
        profileBudgetJob = scope.launch(mainImmediate) {
            val budget = withContext(defaultDispatcher) {
                MultiViewBudgetPolicy.computeBudget(
                    state.sources.filter { it.enabled },
                    state.multiViewDecoderCap,
                    state.multiViewBudget.accountBySource,
                    state.allEnabledChannels,
                    maxDistinctVisibleChannels = state.visibleChannels.size,
                )
            }
            val latest = ui.value
            if (profileBudgetGen.get() == pGen &&
                budgetRefreshGen.get() == connGen &&
                latest.multiViewDecoderCap == state.multiViewDecoderCap &&
                latest.sources === state.sources &&
                latest.allEnabledChannels === state.allEnabledChannels &&
                latest.visibleChannels.size == state.visibleChannels.size &&
                latest.multiViewBudget.accountBySource == state.multiViewBudget.accountBySource
            ) {
                enforceMultiViewBudgetOnActiveSlots(budget)
            }
        }
    }

    fun enforceMultiViewBudgetOnActiveSlots(budget: MultiViewBudget) {
        val st = ui.value
        val curMv = st.multiView
        if (!budget.isMultiViewSupported) {
            originalIdByStandby.clear()
            retriedChannels.clear()
            if (curMv.tileChannels.isNotEmpty() || st.activeSection == NavSection.MULTI_VIEW) {
                releaseMultiViewSlotsOnly()
            }
            ui.update { cur ->
                cur.copy(
                    multiViewBudget = budget,
                    activeSection = if (cur.activeSection == NavSection.MULTI_VIEW) NavSection.TV_GUIDE else cur.activeSection,
                    multiView = normalizeMultiViewState(MultiViewUiState(), emptyList()),
                )
            }
            return
        }
        val nextLayout = normalizeRequestedLayout(curMv.layout, budget)
        val layoutCap = maxTilesForEffectiveLayout(budget, nextLayout)
        if (curMv.tileChannels.isEmpty()) {
            ui.update { cur ->
                cur.copy(
                    multiViewBudget = budget,
                    multiView = normalizeMultiViewState(
                        prev = cur.multiView,
                        nextTiles = emptyList(),
                        nextLayout = nextLayout,
                    ),
                )
            }
            return
        }
        val enabledSourcesById = st.sources.filter { it.enabled }.associateBy { it.id }
        val surviving = curMv.tileChannels.mapNotNull { old ->
            host.enabledChannel(old.channelId, st)?.takeIf { it.sourceId in enabledSourcesById }
        }
        val audibleId = curMv.tileChannels.getOrNull(curMv.audioPlayingTileIndex)?.channelId
        val retained = MultiViewBudgetPolicy.fitSelectionToLayout(surviving, surviving.indexOfFirst { it.channelId == audibleId }, layoutCap)
        val allows = host.compileChannelPredicate(st.effectiveParentRules, st.channelPrefs)
        val validAssigned = MultiViewBudgetPolicy.assignChannelsRespectingSourceLimits(
            requestedChannels = retained + (surviving - retained.toSet()),
            allEnabledChannels = st.allEnabledChannels,
            peerAllowed = peerAllowedPredicate(st, allows),
            sourcesById = enabledSourcesById,
            maxTiles = layoutCap,
            accountBySource = budget.accountBySource,
        )
        val changedIds = validAssigned.map { it.channelId } != curMv.tileChannels.map { it.channelId }
        if (validAssigned.isEmpty()) {
            originalIdByStandby.clear()
            retriedChannels.clear()
            if (st.activeSection == NavSection.MULTI_VIEW) {
                releaseMultiViewSlotsOnly()
            }
            ui.update { cur ->
                cur.copy(
                    multiViewBudget = budget,
                    multiView = normalizeMultiViewState(
                        prev = cur.multiView,
                        nextTiles = emptyList(),
                        nextLayout = nextLayout,
                    ),
                )
            }
        } else if (changedIds) {
            if (st.activeSection == NavSection.MULTI_VIEW) {
                // Keep previous tileChannels/tileErrors intact so assignMultiViewChannels preserves recording-paused tiles.
                ui.update { cur ->
                    cur.copy(
                        multiViewBudget = budget,
                        multiView = normalizeMultiViewState(
                            prev = cur.multiView,
                            nextTiles = cur.multiView.tileChannels,
                            nextLayout = nextLayout,
                            nextTileErrors = cur.multiView.tileErrors,
                            nextTileErrorCodes = cur.multiView.tileErrorCodes,
                            nextStatusNotice = cur.multiView.statusNotice,
                        ),
                    )
                }
                assignMultiViewChannels(validAssigned)
            } else {
                ui.update { cur ->
                    cur.copy(
                        multiViewBudget = budget,
                        multiView = normalizeMultiViewState(
                            prev = cur.multiView,
                            nextTiles = validAssigned,
                            nextLayout = nextLayout,
                        ),
                    )
                }
            }
        } else {
            ui.update { cur ->
                cur.copy(
                    multiViewBudget = budget,
                    multiView = normalizeMultiViewState(
                        prev = cur.multiView,
                        nextTiles = validAssigned,
                        nextLayout = nextLayout,
                        nextTileErrors = cur.multiView.tileErrors,
                        nextTileErrorCodes = cur.multiView.tileErrorCodes,
                        nextStatusNotice = cur.multiView.statusNotice,
                    ),
                )
            }
        }
    }

    private fun normalizeRequestedLayout(rawLayout: String, budget: MultiViewBudget): String {
        val trimmed = rawLayout.trim()
        val mapped = when (trimmed.uppercase()) {
            "1+1", "TWO_SIDE_BY_SIDE" -> MultiViewLayoutPreset.TWO_SIDE_BY_SIDE.wireId
            "PIP", "PICTURE_IN_PICTURE" -> MultiViewLayoutPreset.PIP.wireId
            else -> trimmed
        }
        val isTwoTilePreset = mapped == MultiViewLayoutPreset.TWO_SIDE_BY_SIDE.wireId ||
            mapped == MultiViewLayoutPreset.PIP.wireId
        if (isTwoTilePreset && budget.isMultiViewSupported && budget.maxConcurrentTiles >= 2) {
            return mapped
        }
        val allowed = budget.allowedLayouts
        return if (mapped in allowed) mapped else allowed.firstOrNull() ?: "2-split"
    }

    private fun maxTilesForEffectiveLayout(budget: MultiViewBudget, layout: String): Int =
        budget.maxTilesForLayout(layout)

    fun availableLayoutPresets(budget: MultiViewBudget = ui.value.multiViewBudget): List<MultiViewLayoutPreset> {
        if (!budget.isMultiViewSupported || budget.maxConcurrentTiles < 2) return emptyList()
        return buildList {
            add(MultiViewLayoutPreset.TWO_SIDE_BY_SIDE)
            add(MultiViewLayoutPreset.PIP)
            if ("2x2" in budget.allowedLayouts) add(MultiViewLayoutPreset.GRID_2X2)
            if ("1+3" in budget.allowedLayouts) add(MultiViewLayoutPreset.FOCUS_1_PLUS_3)
        }
    }

    fun setMultiViewLayoutPreset(preset: MultiViewLayoutPreset) {
        setMultiViewLayout(preset.wireId)
    }

    fun setMultiViewLayout(layout: String) {
        val budget = ui.value.multiViewBudget
        val effective = normalizeRequestedLayout(layout, budget)
        val cap = maxTilesForEffectiveLayout(budget, effective)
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
            val normalized = when {
                fitted.isEmpty() -> normalizeMultiViewState(
                    prev = cur.multiView,
                    nextTiles = emptyList(),
                    nextLayout = effective,
                )
                canAssignNow -> normalizeMultiViewState(
                    prev = cur.multiView,
                    nextTiles = cur.multiView.tileChannels,
                    nextLayout = effective,
                    nextTileErrors = cur.multiView.tileErrors,
                    nextTileErrorCodes = cur.multiView.tileErrorCodes,
                    nextStatusNotice = cur.multiView.statusNotice,
                )
                else -> normalizeMultiViewState(
                    prev = cur.multiView,
                    nextTiles = fitted,
                    nextLayout = effective,
                    nextTileErrors = cur.multiView.tileErrors,
                    nextTileErrorCodes = cur.multiView.tileErrorCodes,
                    nextStatusNotice = cur.multiView.statusNotice,
                )
            }
            cur.copy(multiView = normalized)
        }
        if (fitted.isNotEmpty() && canAssignNow) {
            assignMultiViewChannels(fitted)
        } else if (fitted.isNotEmpty()) {
            applyMultiViewTileVideoCaps()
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
        val maxTiles = maxTilesForEffectiveLayout(budget, state.multiView.layout)
        val sourcesById = state.sources.filter { it.enabled }.associateBy { it.id }
        val cached = cachedSportsEligibility?.takeIf { it.first == state.catalogRevision }?.second
        cancelPendingChannelSelections()
        val expectedGen = autoFillGen.get()
        autoFillJob = scope.launch {
            val (sportsIds, picked) = withContext(defaultDispatcher) {
                val computedSports = cached ?: MultiViewBudgetPolicy.computeEligibleSportsIds(state.allEnabledChannels)
                val allows = host.compileChannelPredicate(state.effectiveParentRules, state.channelPrefs)
                val allowedAll = state.allEnabledChannels.filter(allows)
                val allowedIds = allowedAll.mapTo(HashSet(allowedAll.size)) { it.channelId }
                val allowedVisible = state.visibleChannels.filter { it.channelId in allowedIds }
                val selected = MultiViewBudgetPolicy.pickAutoFillSportsChannels(
                    channels = allowedVisible,
                    sourcesById = sourcesById,
                    maxTiles = maxTiles,
                    unhealthyIds = state.unhealthyChannelIds,
                    accountBySource = budget.accountBySource,
                    peerPool = allowedAll,
                    precomputedSportsIds = computedSports,
                )
                computedSports to selected
            }
            ensureActive()
            withContext(mainImmediate) {
                if (autoFillGen.get() != expectedGen) return@withContext
                val cur = ui.value
                if (!host.isHostForeground() || cur.singlePlayer.isSinglePlayerOpen ||
                    cur.cast.isConnectingOrConnected || cur.activeSection != NavSection.MULTI_VIEW ||
                    cur.isProfileSelectionRequired || cur.catalogRevision != state.catalogRevision
                ) return@withContext
                if (cached == null) cachedSportsEligibility = state.catalogRevision to sportsIds
                if (picked.size < 2) {
                    toasts.showToast(strings.str(VmStringKey.ERR_MULTIVIEW_FEWER_SPORTS))
                    return@withContext
                }
                assignMultiViewChannelsInternal(picked, sportsOnly = true, precomputedSportsIds = sportsIds)
            }
        }
    }

    fun assignMultiViewChannels(requested: List<ChannelEntity>) {
        assignMultiViewChannelsInternal(requested, sportsOnly = false)
    }

    private fun assignMultiViewChannelsInternal(
        requested: List<ChannelEntity>,
        sportsOnly: Boolean,
        onHydratedSuccess: (() -> Unit)? = null,
        precomputedSportsIds: Set<String>? = null,
        presetLayout: String? = null,
        restoredFocusedTileIndex: Int? = null,
        restoredAudioTileIndex: Int? = null,
        restoredPrimaryTileIndex: Int? = null,
        restoredZoomedTileIndex: Int? = null,
    ): Boolean {
        val state = ui.value
        if (!host.isHostForeground() || state.singlePlayer.isSinglePlayerOpen ||
            state.cast.isConnectingOrConnected || state.activeSection != NavSection.MULTI_VIEW ||
            state.isProfileSelectionRequired
        ) return false
        val budget = state.multiViewBudget
        if (!budget.isMultiViewSupported) {
            toasts.showToast(strings.str(VmStringKey.ERR_MULTIVIEW_DISABLED_SINGLE))
            return false
        }
        cancelPendingChannelSelections()
        val expectedHydrateGen = multiViewHydrateGen.get()
        val layout = presetLayout?.let { normalizeRequestedLayout(it, budget) } ?: state.multiView.layout
        val maxTiles = maxTilesForEffectiveLayout(budget, layout)
        val sourcesById = state.sources.filter { it.enabled }.associateBy { it.id }
        val allows = host.compileChannelPredicate(state.effectiveParentRules, state.channelPrefs)
        val sportsIds = if (sportsOnly) {
            precomputedSportsIds ?: cachedSportsEligibility?.takeIf { it.first == state.catalogRevision }?.second
        } else {
            null
        }
        val basePeerAllowed = peerAllowedPredicate(state, allows)
        val assigned = MultiViewBudgetPolicy.assignChannelsRespectingSourceLimits(
            requestedChannels = requested.filter(allows),
            allEnabledChannels = state.allEnabledChannels,
            peerAllowed = {
                basePeerAllowed(it) && (!sportsOnly || (if (sportsIds != null) it.channelId in sportsIds else MultiViewBudgetPolicy.isEligibleSports(it)))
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
                ensureActive()
                if (multiViewHydrateGen.get() != expectedHydrateGen) return@launch
                val cur = ui.value
                if (!host.isHostForeground() || cur.singlePlayer.isSinglePlayerOpen ||
                    cur.cast.isConnectingOrConnected || cur.activeSection != NavSection.MULTI_VIEW ||
                    cur.isProfileSelectionRequired
                ) return@launch
                val curAllows = host.compileChannelPredicate(cur.effectiveParentRules, cur.channelPrefs)
                val allowedHydrated = hydratedList.filter(curAllows)
                if (allowedHydrated.isNotEmpty() && allowedHydrated.none { it.streamRef.isEmpty() }) {
                    if (
                        assignMultiViewChannelsInternal(
                            requested = allowedHydrated,
                            sportsOnly = sportsOnly,
                            precomputedSportsIds = sportsIds,
                            presetLayout = presetLayout,
                            restoredFocusedTileIndex = restoredFocusedTileIndex,
                            restoredAudioTileIndex = restoredAudioTileIndex,
                            restoredPrimaryTileIndex = restoredPrimaryTileIndex,
                            restoredZoomedTileIndex = restoredZoomedTileIndex,
                        )
                    ) {
                        onHydratedSuccess?.invoke()
                    }
                }
            }
            return false
        }
        if (assigned.isEmpty()) {
            if (presetLayout != null) {
                toasts.showToast(strings.str(VmStringKey.ERR_MULTIVIEW_BUDGET_ALLOC))
                return false
            }
            originalIdByStandby.clear()
            retriedChannels.clear()
            platform.clearSavedTileIds()
            if (ui.value.multiView.tileChannels.isNotEmpty() || ui.value.activeSection == NavSection.MULTI_VIEW) {
                releaseMultiViewSlotsOnly()
            }
            ui.update {
                it.copy(
                    multiView = normalizeMultiViewState(
                        prev = it.multiView,
                        nextTiles = emptyList(),
                        nextLayout = it.multiView.layout,
                    ),
                )
            }
            toasts.showToast(strings.str(VmStringKey.ERR_MULTIVIEW_BUDGET_ALLOC))
            return false
        }
        // A layout change may leave a failed player in place during its retry delay.
        // Keep the original deadline and mirror choice only for the same preparation.
        for (index in multiViewRecoveryJobs.keys.toList()) {
            val pending = multiViewRecoveryJobs.getValue(index)
            if (!pending.job.isActive || !pending.matches(playerPool.getSlot(index), assigned.getOrNull(index), state) ||
                state.multiView.isRecordingHandoff(index)
            ) {
                multiViewRecoveryJobs.remove(index)?.cancel()
            }
        }
        originalIdByStandby.keys.retainAll(assigned.map { it.channelId }.toSet())
        retriedChannels.retainAll(assigned.map { it.channelId }.toSet())
        flippedUrlsByTile.keys.retainAll(assigned.indices.toSet())
        tileDnsCursors.keys.retainAll(assigned.indices.toSet())
        tileUsedFormatHintChannel.keys.retainAll(assigned.indices.toSet())
        tileFormatFlipAltUrl.keys.retainAll(assigned.indices.toSet())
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
                flippedUrlsByTile.remove(idx)
                tileDnsCursors.remove(idx)
                tileUsedFormatHintChannel.remove(idx)
                tileFormatFlipAltUrl.remove(idx)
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
                } else if (idx !in multiViewRecoveryJobs && !isConnecting &&
                    (existing.hasError || pStatus == SlotPlaybackStatus.IDLE || pStatus == SlotPlaybackStatus.ENDED)
                ) {
                    unchangedRetrySlots.add(idx)
                    playerPool.stopStream(existing)
                }
            }
        }
        fun remapRestored(index: Int?, clampFallback: Boolean): Int? {
            if (index == null) return null
            val target = requested.getOrNull(index)
            if (target != null) {
                val matched = assigned.indexOfFirst { it.sourceId == target.sourceId && it.channelId == target.channelId }
                if (matched >= 0) return matched
            }
            return if (clampFallback) index.coerceIn(0, assigned.lastIndex) else null
        }
        val statusNotice = when {
            assigned.size < minOf(requested.size, maxTiles) -> strings.quantity(VmPluralKey.MULTIVIEW_LIMITED_TILES_NOTICE, assigned.size)
            requested.size > maxTiles -> strings.quantity(VmPluralKey.MULTIVIEW_LAYOUT_SUPPORTS_TILES, maxTiles)
            else -> ""
        }
        val updatedMulti = normalizeMultiViewState(
            prev = previous,
            nextTiles = assigned,
            explicitFocusedIndex = remapRestored(restoredFocusedTileIndex, clampFallback = true),
            explicitAudioIndex = remapRestored(restoredAudioTileIndex, clampFallback = true),
            explicitPrimaryIndex = remapRestored(restoredPrimaryTileIndex, clampFallback = true),
            explicitZoomedIndex = remapRestored(restoredZoomedTileIndex, clampFallback = false),
            preservePreviousIndicesWhenPrevEmpty = false,
            nextLayout = layout,
            nextTileErrors = preservedErrors,
            nextTileErrorCodes = preservedCodes,
            nextStatusNotice = statusNotice,
        )
        val effectiveAudioIdx = updatedMulti.audioPlayingTileIndex
        playerPool.setFocusedAudioSlot(effectiveAudioIdx)
        assigned.getOrNull(effectiveAudioIdx)?.let { audCh ->
            playerPool.updateAudioSyncOffsetMs(host.currentEngineConfig(audCh.channelId).audioSyncOffsetMs)
        }

        if (presetLayout != null) liveGridOrigin = null
        ui.update {
            it.copy(multiView = updatedMulti)
        }
        saveSelectedTileIds(assigned)
        cancelPendingStarts()
        // Start focused/first tile immediately and stagger subsequent concurrent decoders by 50ms to cut decode/DNS burst.
        val orderedIndices = (changedSlots + unchangedRetrySlots).distinct()
        val deferredIndices = ArrayList<Int>(orderedIndices.size)
        for ((orderPos, idx) in orderedIndices.withIndex()) {
            if (orderPos == 0 || idx == effectiveAudioIdx) {
                startMultiViewTileSlot(idx, assigned)
            } else {
                deferredIndices.add(idx)
            }
        }
        applyMultiViewTileVideoCaps()
        if (deferredIndices.isNotEmpty()) {
            val profileId = state.activeProfile.id
            pendingStaggerSlots.addAll(deferredIndices)
            multiViewStaggerJob = scope.launch {
                for (idx in deferredIndices) {
                    delay(50L)
                    val st = ui.value
                    if (!host.isHostForeground() ||
                        st.activeSection != NavSection.MULTI_VIEW ||
                        st.singlePlayer.isSinglePlayerOpen ||
                        st.cast.isConnectingOrConnected ||
                        st.isProfileSelectionRequired
                    ) {
                        pendingStaggerSlots.clear()
                        break
                    }
                    // Wait only this slot. A committed swap consumes its pending start,
                    // while a rejected lookup leaves the original selection eligible.
                    launch startTile@{
                        while (idx in pendingStaggerSlots) {
                            val lookup = tileHydrateJobs[idx]?.takeIf { it.isActive } ?: break
                            lookup.join()
                        }
                        ensureActive()
                        if (!pendingStaggerSlots.remove(idx)) return@startTile
                        val current = ui.value
                        if (!host.isHostForeground() || current.activeSection != NavSection.MULTI_VIEW ||
                            current.singlePlayer.isSinglePlayerOpen || current.cast.isConnectingOrConnected ||
                            current.isProfileSelectionRequired || current.activeProfile.id != profileId ||
                            current.multiView.isRecordingHandoff(idx)
                        ) return@startTile
                        val channel = current.multiView.tileChannels.getOrNull(idx) ?: return@startTile
                        if (channel != assigned[idx] ||
                            !host.allowsChannelWithPrefs(channel, current.effectiveParentRules, current.channelPrefs)
                        ) return@startTile
                        startMultiViewTileSlot(idx, assigned)
                        applyMultiViewTileVideoCaps()
                    }
                }
            }
        }
        return true
    }

    private fun startMultiViewTileSlot(
        idx: Int,
        assigned: List<ChannelEntity>,
    ) {
        val ch = assigned.getOrNull(idx) ?: return
        if (!ui.value.effectiveParentRules.restricted) {
            openTileSlot(idx, ch)
            return
        }
        launchBroadcastCheck(tileStartChecks, idx, ch) { allowed ->
            val current = ui.value
            if (!canPlayTiles(current) || current.multiView.isRecordingHandoff(idx) ||
                current.multiView.tileChannels.getOrNull(idx)?.channelId != ch.channelId ||
                !host.allowsChannelWithPrefs(ch, current.effectiveParentRules, current.channelPrefs)
            ) return@launchBroadcastCheck
            if (allowed) {
                openTileSlot(idx, ch)
                applyMultiViewTileVideoCaps()
            } else {
                blockTile(idx)
            }
        }
    }

    // Android's pool shares one offset. Even delayed starts must use the currently audible tile.
    private fun tileEngineConfig(): PlayerEngineConfig {
        val mv = ui.value.multiView
        val audio = mv.tileChannels.getOrNull(mv.audioPlayingTileIndex)
        return host.currentEngineConfig(null).copy(
            multiViewTileCount = mv.tileChannels.size,
            audioSyncOffsetMs = host.currentEngineConfig(audio?.channelId).audioSyncOffsetMs,
        )
    }

    private fun focusRecoveredAudio(index: Int) {
        playerPool.setFocusedAudioSlot(index)
        ui.value.multiView.tileChannels.getOrNull(index)?.let {
            playerPool.updateAudioSyncOffsetMs(host.currentEngineConfig(it.channelId).audioSyncOffsetMs)
        }
    }

    private fun openTileSlot(idx: Int, ch: ChannelEntity) {
        val req = host.liveRequestAtDnsIndex(ch, currentTileDnsIndex(idx, ch.channelId))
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
            if (nextAudio != prevAudio) focusRecoveredAudio(nextAudio)
            return
        }
        val slot = playerPool.getOrCreateSlot(idx, isMultiView = true, config = tileEngineConfig(), isLiveContent = true)
        playerPool.playStream(slot, ch.channelId, req, isLive = true)
    }

    fun retryMultiViewTile(
        tileIndex: Int,
        resetRecovery: Boolean = true,
        forcedFormat: StreamFormat = StreamFormat.AUTO,
        preferExtAudio: Boolean = false,
        overrideUrl: String? = null,
        backupDnsIndex: Int? = null,
        transportRetry: Boolean = false,
    ) = retryTile(
        tileIndex, resetRecovery, forcedFormat, preferExtAudio, overrideUrl, backupDnsIndex, transportRetry,
        broadcastCleared = false,
    )

    private fun retryTile(
        tileIndex: Int,
        resetRecovery: Boolean,
        forcedFormat: StreamFormat,
        preferExtAudio: Boolean,
        overrideUrl: String?,
        backupDnsIndex: Int?,
        transportRetry: Boolean,
        broadcastCleared: Boolean,
    ) {
        val state = ui.value
        if (!host.isHostForeground() || state.singlePlayer.isSinglePlayerOpen ||
            state.cast.isConnectingOrConnected || state.activeSection != NavSection.MULTI_VIEW ||
            state.isProfileSelectionRequired
        ) return
        cancelPendingStaggerForSlot(tileIndex)
        multiViewRecoveryJobs.remove(tileIndex)?.cancel()
        tileHydrateJobs.remove(tileIndex)?.cancel()
        val ch = state.multiView.tileChannels.getOrNull(tileIndex) ?: return
        if (ch.streamRef.isEmpty()) {
            val expectedGen = multiViewHydrateGen.get()
            tileHydrateJobs[tileIndex] = scope.launch {
                val hydrated = withContext(ioDispatcher) { store.channelById(ch.channelId) }
                ensureActive()
                if (multiViewHydrateGen.get() != expectedGen) return@launch
                val cur = ui.value
                if (!host.isHostForeground() || cur.singlePlayer.isSinglePlayerOpen ||
                    cur.cast.isConnectingOrConnected || cur.activeSection != NavSection.MULTI_VIEW ||
                    cur.isProfileSelectionRequired
                ) return@launch
                if (hydrated == null || hydrated.streamRef.isEmpty()) {
                    val curTiles = cur.multiView.tileChannels
                    if (tileIndex in curTiles.indices && curTiles[tileIndex].channelId == ch.channelId) {
                        playerPool.releaseSlot(tileIndex)
                        failMultiViewTileUnavailable(tileIndex)
                    }
                    return@launch
                }
                if (!host.allowsChannelWithPrefs(hydrated, cur.effectiveParentRules, cur.channelPrefs)) return@launch
                val tiles = cur.multiView.tileChannels.toMutableList()
                if (tileIndex !in tiles.indices || tiles[tileIndex].channelId != hydrated.channelId) return@launch
                tiles[tileIndex] = hydrated
                ui.update { it.copy(multiView = it.multiView.copy(tileChannels = tiles)) }
                retryMultiViewTile(tileIndex, resetRecovery, forcedFormat, preferExtAudio, overrideUrl, backupDnsIndex, transportRetry)
            }
            return
        }
        if (state.effectiveParentRules.restricted && !broadcastCleared) {
            val wasRecordingHandoff = state.multiView.isRecordingHandoff(tileIndex)
            launchBroadcastCheck(tileHydrateJobs, tileIndex, ch) { allowed ->
                val current = ui.value
                if (current.multiView.tileChannels.getOrNull(tileIndex)?.channelId != ch.channelId ||
                    (!wasRecordingHandoff && current.multiView.isRecordingHandoff(tileIndex)) ||
                    !host.allowsChannelWithPrefs(ch, current.effectiveParentRules, current.channelPrefs)
                ) return@launchBroadcastCheck
                if (allowed) {
                    retryTile(
                        tileIndex, resetRecovery, forcedFormat, preferExtAudio, overrideUrl, backupDnsIndex,
                        transportRetry, broadcastCleared = true,
                    )
                } else {
                    blockTile(tileIndex)
                }
            }
            return
        }
        val prevSlot = playerPool.getSlot(tileIndex)
        val prevCursor = currentTileDnsIndex(tileIndex, ch.channelId)
        val nextDnsIndex = backupDnsIndex?.coerceAtLeast(0)
        val effectiveDnsIndex = if (resetRecovery) 0 else (nextDnsIndex ?: prevCursor)
        val baseReq = host.liveRequestAtDnsIndex(ch, effectiveDnsIndex)
        if (baseReq == null || baseReq.url.isBlank() || (transportRetry && nextDnsIndex != null && baseReq.url == prevSlot?.currentStreamUrl)) {
            if (resetRecovery) {
                retriedChannels.remove(ch.channelId)
                flippedUrlsByTile.remove(tileIndex)
                tileDnsCursors.remove(tileIndex)
                tileUsedFormatHintChannel.remove(tileIndex)
                tileFormatFlipAltUrl.remove(tileIndex)
                circuitBreaker.resetChannelFailures(prevSlot?.currentStreamUrl)
                playerPool.resetSlotRetryFlags(tileIndex)
            }
            if (transportRetry && prevSlot != null) {
                handleTerminalTileError(
                    prevSlot,
                    prevSlot.prepGen,
                    ch.channelId,
                    null,
                    strings.str(VmStringKey.ERR_CHANNEL_COULD_NOT_PLAY),
                    PlaybackErrorCode.UNAVAILABLE,
                    transportFailure = true,
                )
            } else {
                playerPool.releaseSlot(tileIndex)
                failMultiViewTileUnavailable(tileIndex)
            }
            return
        }
        // A tuner gives a new address each time it is opened, in a format the server chooses.
        val isTuner = baseReq.url.startsWith(StreamUrlResolver.JELLYFIN_LIVE_SCHEME)
        if (resetRecovery) {
            retriedChannels.remove(ch.channelId)
            flippedUrlsByTile.remove(tileIndex)
            tileDnsCursors.remove(tileIndex)
            tileUsedFormatHintChannel.remove(tileIndex)
            tileFormatFlipAltUrl.remove(tileIndex)
            circuitBreaker.resetChannelFailures(prevSlot?.currentStreamUrl)
            playerPool.resetSlotRetryFlags(tileIndex)
        } else {
            val rotatedHost = nextDnsIndex != null && nextDnsIndex != prevCursor
            if (nextDnsIndex != null) {
                tileDnsCursors[tileIndex] = TileDnsCursor(ch.channelId, nextDnsIndex)
                if (rotatedHost && overrideUrl.isNullOrBlank()) {
                    flippedUrlsByTile.remove(tileIndex)
                    tileFormatFlipAltUrl.remove(tileIndex)
                }
            }
            val prevUrl = prevSlot?.currentStreamUrl.orEmpty()
            val prevFormat = prevSlot?.currentFormat ?: StreamFormat.AUTO
            when {
                isTuner -> {
                    flippedUrlsByTile.remove(tileIndex)
                    tileFormatFlipAltUrl.remove(tileIndex)
                }
                !overrideUrl.isNullOrBlank() -> {
                    flippedUrlsByTile[tileIndex] = overrideUrl
                    tileFormatFlipAltUrl[tileIndex] = true
                }
                forcedFormat != StreamFormat.AUTO && forcedFormat != prevFormat && prevUrl.isNotBlank() && !rotatedHost -> {
                    StreamUrlResolver.alternateXtreamLiveUrl(prevUrl)?.let {
                        flippedUrlsByTile[tileIndex] = it
                        tileFormatFlipAltUrl[tileIndex] = true
                    }
                }
                prevSlot?.formatFlipAttempted == true && prevUrl.isNotBlank() && !rotatedHost -> {
                    flippedUrlsByTile[tileIndex] = prevUrl
                }
            }
        }
        if (transportRetry && prevSlot != null) playerPool.stopStream(prevSlot)
        val hint = if (!isTuner && resetRecovery && forcedFormat == StreamFormat.AUTO && overrideUrl.isNullOrBlank() && ch.drmScheme.isBlank()) {
            streamFormatHintCache?.get(ch.channelId)?.takeIf { it.sourceId == ch.sourceId && it.format != StreamFormat.AUTO }
        } else null
        val hintedAltUrl = if (hint?.flipXtreamUrl == true) {
            StreamUrlResolver.alternateXtreamLiveUrl(baseReq.url)
        } else null
        if (hint != null) {
            tileUsedFormatHintChannel[tileIndex] = ch.channelId
            if (!hintedAltUrl.isNullOrBlank()) {
                flippedUrlsByTile[tileIndex] = hintedAltUrl
                tileFormatFlipAltUrl[tileIndex] = true
            }
        }
        val effectiveOverrideUrl = if (resetRecovery) hintedAltUrl else flippedUrlsByTile[tileIndex]
        val req = if (!effectiveOverrideUrl.isNullOrBlank()) baseReq.copy(url = effectiveOverrideUrl) else baseReq
        val cfg = tileEngineConfig()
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
            forcedFormat = if (resetRecovery || isTuner) (hint?.format ?: StreamFormat.AUTO) else forcedFormat,
            isLive = true,
        )
        if (resetRecovery) focusMultiViewTile(ui.value.multiView.focusedTileIndex)
        else if (ui.value.multiView.audioPlayingTileIndex == tileIndex) focusRecoveredAudio(tileIndex)
    }

    internal fun isSameMultiViewFeed(a: ChannelEntity, b: ChannelEntity): Boolean =
        a.channelId == b.channelId ||
            (a.canonicalKey.isNotEmpty() && a.canonicalKey == b.canonicalKey &&
                SmartChannelMapper.networksCompatibleForSameCallSign(a, b)) ||
            (a.sourceId == b.sourceId && a.streamRef.isNotEmpty() && a.streamRef == b.streamRef)

    /**
     * Assigns [newChannel] to [tileIndex] when that tile exists, or appends it when Multi-View
     * currently has empty / fewer tiles than the layout capacity ("Choose Channels" empty state).
     */
    fun addOrSwapMultiViewTile(tileIndex: Int, newChannel: ChannelEntity) {
        addOrSwapTile(tileIndex, newChannel, null)
    }

    private fun addOrSwapTile(
        tileIndex: Int,
        newChannel: ChannelEntity,
        onAccepted: (() -> Unit)?,
        exactLiveFeed: Boolean = false,
    ) {
        val state = ui.value
        if (exactLiveFeed && !canSelectLiveFeed(state, newChannel)) return
        val curTiles = state.multiView.tileChannels
        if (tileIndex in curTiles.indices) {
            swapTile(tileIndex, newChannel, null, onAccepted, exactLiveFeed)
            return
        }
        if (!host.isHostForeground() || state.singlePlayer.isSinglePlayerOpen ||
            state.cast.isConnectingOrConnected || state.activeSection != NavSection.MULTI_VIEW ||
            state.isProfileSelectionRequired
        ) return
        if (!host.allowsChannelWithPrefs(newChannel, state.effectiveParentRules, state.channelPrefs)) return
        cancelPendingGridSelection()
        if (newChannel.streamRef.isEmpty()) {
            val expectedGen = multiViewHydrateGen.get()
            tileHydrateJobs.remove(tileIndex)?.cancel()
            val lookup = scope.launch(start = CoroutineStart.LAZY) {
                val hydrated = com.dialbird.app.data.config.runSuspendCatching {
                    withContext(ioDispatcher) { store.channelById(newChannel.channelId) }
                }.getOrNull() ?: run {
                    toasts.showToast(strings.str(VmStringKey.ERR_CHANNEL_NO_LONGER_AVAILABLE))
                    return@launch
                }
                ensureActive()
                if (multiViewHydrateGen.get() != expectedGen) return@launch
                val cur = ui.value
                if (!host.isHostForeground() || cur.singlePlayer.isSinglePlayerOpen ||
                    cur.cast.isConnectingOrConnected || cur.activeSection != NavSection.MULTI_VIEW ||
                    cur.isProfileSelectionRequired
                ) return@launch
                if (hydrated.streamRef.isEmpty() || !host.allowsChannelWithPrefs(hydrated, cur.effectiveParentRules, cur.channelPrefs)) return@launch
                addOrSwapTile(tileIndex, hydrated, onAccepted, exactLiveFeed)
            }
            tileHydrateJobs[tileIndex] = lookup
            if (onAccepted != null) pickerJobs[tileIndex] = lookup
            lookup.start()
            return
        }
        val budget = state.multiViewBudget
        if (!budget.isMultiViewSupported) {
            toasts.showToast(strings.str(VmStringKey.ERR_MULTIVIEW_DISABLED_SINGLE))
            return
        }
        val dupIndex = curTiles.indexOfFirst { existing -> isSameMultiViewFeed(existing, newChannel) }
        if (dupIndex >= 0) {
            if (onAccepted == null) focusMultiViewTile(dupIndex)
            toasts.showToast(strings.str(VmStringKey.ERR_MULTIVIEW_ALREADY_ON_TILE, newChannel.title, dupIndex + 1))
            return
        }
        val maxTiles = maxTilesForEffectiveLayout(budget, state.multiView.layout)
        if (curTiles.size >= maxTiles) {
            toasts.showToast(strings.str(VmStringKey.SPORTS_MULTIVIEW_FULL))
            return
        }
        // Adding a tile has the same account constraints as replacing one, including
        // recorder leases acquired before the corresponding database update arrives.
        val resolved = tileSwapCandidates(state, curTiles.size, listOf(newChannel), allowSubstitution = !exactLiveFeed)
            .firstOrNull()
        if (resolved == null) {
            toasts.showToast(strings.str(VmStringKey.ERR_MULTIVIEW_ACCOUNT_LIMIT, newChannel.title))
            return
        }
        if (resolved.streamRef.isEmpty()) {
            // A fallback can itself be a lightweight row. Keep its lookup cancellable by the picker.
            addOrSwapTile(tileIndex, resolved, onAccepted, exactLiveFeed)
            return
        }
        val requested = curTiles + resolved
        fun accepted() {
            if (ui.value.multiView.tileChannels.size > curTiles.size) {
                if (onAccepted != null && !exactLiveFeed) focusMultiViewTile(curTiles.size)
                onAccepted?.invoke()
            }
        }
        if (assignMultiViewChannelsInternal(requested, sportsOnly = false, onHydratedSuccess = ::accepted)) accepted()
    }

    fun swapMultiViewTile(tileIndex: Int, newChannel: ChannelEntity) =
        swapTile(tileIndex, newChannel, clearedChannelId = null)

    private fun swapTile(
        tileIndex: Int, newChannel: ChannelEntity, clearedChannelId: String?,
        onAccepted: (() -> Unit)? = null,
        exactLiveFeed: Boolean = false,
    ) {
        val state = ui.value
        if (exactLiveFeed && !canSelectLiveFeed(state, newChannel)) return
        if (!host.isHostForeground() || state.singlePlayer.isSinglePlayerOpen ||
            state.cast.isConnectingOrConnected || state.activeSection != NavSection.MULTI_VIEW ||
            state.isProfileSelectionRequired
        ) return
        if (!host.allowsChannelWithPrefs(newChannel, state.effectiveParentRules, state.channelPrefs)) return
        if (tileIndex !in state.multiView.tileChannels.indices) return
        cancelPendingGridSelection()
        // Keep the original start pending until applyTileSwap commits a replacement.
        tileHydrateJobs.remove(tileIndex)?.cancel()
        if (newChannel.streamRef.isEmpty()) {
            val expectedGen = multiViewHydrateGen.get()
            val lookup = scope.launch(start = CoroutineStart.LAZY) {
                val hydrated = try {
                    withContext(ioDispatcher) { store.channelById(newChannel.channelId) }
                } catch (c: kotlinx.coroutines.CancellationException) {
                    throw c
                } catch (_: Exception) {
                    null
                } ?: run {
                    toasts.showToast(strings.str(VmStringKey.ERR_CHANNEL_NO_LONGER_AVAILABLE))
                    return@launch
                }
                ensureActive()
                if (multiViewHydrateGen.get() != expectedGen) return@launch
                val cur = ui.value
                if (!host.isHostForeground() || cur.singlePlayer.isSinglePlayerOpen ||
                    cur.cast.isConnectingOrConnected || cur.activeSection != NavSection.MULTI_VIEW ||
                    cur.isProfileSelectionRequired
                ) return@launch
                if (hydrated.streamRef.isEmpty() || !host.allowsChannelWithPrefs(hydrated, cur.effectiveParentRules, cur.channelPrefs)) return@launch
                swapTile(tileIndex, hydrated, null, onAccepted, exactLiveFeed)
            }
            tileHydrateJobs[tileIndex] = lookup
            if (onAccepted != null) pickerJobs[tileIndex] = lookup
            lookup.start()
            return
        }
        val cur = state.multiView.tileChannels
        val dupIndex = cur.indexOfFirst { existing -> isSameMultiViewFeed(existing, newChannel) }
        if (dupIndex >= 0 && dupIndex != tileIndex) {
            if (onAccepted == null) focusMultiViewTile(dupIndex)
            toasts.showToast(strings.str(VmStringKey.ERR_MULTIVIEW_ALREADY_ON_TILE, newChannel.title, dupIndex + 1))
            return
        }
        val resolvedChannel = tileSwapCandidates(state, tileIndex, listOf(newChannel), allowSubstitution = !exactLiveFeed).firstOrNull()
        if (resolvedChannel == null) {
            toasts.showToast(strings.str(VmStringKey.ERR_MULTIVIEW_ACCOUNT_LIMIT, newChannel.title))
            return
        }
        if (resolvedChannel.streamRef.isEmpty()) {
            swapTile(tileIndex, resolvedChannel, null, onAccepted, exactLiveFeed)
            return
        }
        if (state.effectiveParentRules.restricted && resolvedChannel.channelId != clearedChannelId) {
            launchBroadcastCheck(tileHydrateJobs, tileIndex, resolvedChannel, fromPicker = onAccepted != null) { allowed ->
                if (allowed) swapTile(tileIndex, newChannel, resolvedChannel.channelId, onAccepted, exactLiveFeed)
                else if (canPlayTiles(ui.value)) toasts.showToast(strings.str(VmStringKey.PARENTAL_ACCESS_REQUIRED_CHANNEL))
            }
            return
        }
        applyTileSwap(state, tileIndex, resolvedChannel)
        onAccepted?.invoke()
    }

    private fun tileSwapCandidates(
        state: MainUiState,
        tileIndex: Int,
        requested: List<ChannelEntity>,
        allowSubstitution: Boolean,
    ): Sequence<ChannelEntity> {
        val cur = state.multiView.tileChannels
        // Resolve against remaining active tiles AND active recording leases in StreamCapacity.device
        // so source limits & peer failover are honored without mutating or reconnecting non-swapped tiles.
        val accountBySource = state.multiViewBudget.accountBySource
        fun accountFor(sourceId: String): String = accountBySource[sourceId] ?: sourceId
        val sourcesById = state.sources.filter { it.enabled }.associateBy { it.id }

        val others = cur.filterIndexed { i, _ -> i != tileIndex }
        val reservedByAccount = HashMap<String, Int>()
        for (i in cur.indices) {
            if (i == tileIndex) continue
            if (!state.multiView.isRecordingHandoff(i)) {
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
        // Cross-check live StreamCapacity.device leases per account (catches recordings/catch-up transfers whose
        // lease is already active before Room emits status == ACTIVE) via read-only accountUsage so external leases
        // hitting global DEVICE_LIMIT never poison per-account availability for 1-for-1 tile swaps.
        val currentSlot = if (tileIndex in cur.indices) playerPool.getSlot(tileIndex) else null
        val currentTileOwnsLease = currentSlot != null && StreamCapacity.device.owns(currentSlot.capacityOwner)
        val currentTileAccount = if (currentTileOwnsLease) accountFor(cur[tileIndex].sourceId) else null
        val checkedAccounts = HashSet<String>()
        for (src in sourcesById.values) {
            val quota = state.quotaFor(src.id)
            if (!checkedAccounts.add(quota.account)) continue
            val liveUsage = StreamCapacity.device.accountUsage(quota.account)
            val liveOtherUsage = (liveUsage - if (quota.account == currentTileAccount) 1 else 0).coerceAtLeast(0)
            val prev = reservedByAccount[quota.account] ?: 0
            if (liveOtherUsage > prev) {
                reservedByAccount[quota.account] = liveOtherUsage
            }
        }

        // Automatic recovery must never expand an exact match into a secondary network match.
        val eligiblePeers = if (allowSubstitution) state.allEnabledChannels else emptyList()
        val allows = host.compileChannelPredicate(state.effectiveParentRules, state.channelPrefs)
        val basePeerAllowed = peerAllowedPredicate(state, allows)
        // Check alternatives lazily against one reservation snapshot. Only the first usable URL is played.
        return requested.asSequence().mapNotNull { candidate ->
            MultiViewBudgetPolicy.assignChannelsRespectingSourceLimits(
                requestedChannels = listOf(candidate),
                allEnabledChannels = eligiblePeers,
                peerAllowed = { cand -> basePeerAllowed(cand) && others.none { other -> isSameMultiViewFeed(other, cand) } },
                sourcesById = sourcesById,
                maxTiles = 1,
                accountBySource = accountBySource,
                reservedByAccount = reservedByAccount,
            ).firstOrNull()
        }
    }

    private fun applyTileSwap(
        state: MainUiState,
        tileIndex: Int,
        resolvedChannel: ChannelEntity,
        recoveryRequest: ResolvedPlaybackRequest? = null,
        recovery: StandbyRecovery? = null,
    ) {
        val cur = state.multiView.tileChannels.toMutableList()
        val previousId = cur[tileIndex].channelId
        cancelPendingStaggerForSlot(tileIndex)
        originalIdByStandby.remove(previousId)
        retriedChannels.remove(previousId)
        if (recovery != null) originalIdByStandby[resolvedChannel.channelId] = recovery
        multiViewRecoveryJobs.remove(tileIndex)?.cancel()
        flippedUrlsByTile.remove(tileIndex)
        tileDnsCursors.remove(tileIndex)
        tileUsedFormatHintChannel.remove(tileIndex)
        tileFormatFlipAltUrl.remove(tileIndex)
        playerPool.getSlot(tileIndex)?.let { existing ->
            playerPool.stopStream(existing)
        }
        cur[tileIndex] = resolvedChannel
        val nextErrors = state.multiView.tileErrors - tileIndex
        val nextErrorCodes = state.multiView.tileErrorCodes - tileIndex
        val prevAudio = state.multiView.audioPlayingTileIndex
        val nextMulti = state.multiView.copy(
            tileChannels = cur,
            focusedTileIndex = if (recoveryRequest == null) tileIndex else state.multiView.focusedTileIndex,
            tileErrors = nextErrors,
            tileErrorCodes = nextErrorCodes,
        )
        val nextAudio = nextMulti.availableAudioTile(if (prevAudio == tileIndex) tileIndex else prevAudio)
        ui.update { it.copy(multiView = nextMulti.copy(audioPlayingTileIndex = nextAudio)) }
        if (recoveryRequest == null) saveSelectedTileIds(cur)
        if (recoveryRequest == null || nextAudio != prevAudio || nextAudio == tileIndex) {
            playerPool.setFocusedAudioSlot(nextAudio)
            cur.getOrNull(nextAudio)?.let { audCh ->
                playerPool.updateAudioSyncOffsetMs(host.currentEngineConfig(audCh.channelId).audioSyncOffsetMs)
            }
        }

        val req = recoveryRequest ?: host.liveRequest(resolvedChannel)
        if (req == null) {
            playerPool.releaseSlot(tileIndex)
            failMultiViewTileUnavailable(tileIndex)
            return
        }
        val cfg = tileEngineConfig()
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

    /**
     * Zero-rebuffer zoom/focus swap: updates UI focus, primary tile slot, zoom state, and
     * active audio slot without tearing down or reopening any underlying playback decoder.
     */
    fun focusAndZoomTileZeroRebuffer(tileIndex: Int, toggleZoom: Boolean = true) {
        val mv = ui.value.multiView
        if (tileIndex !in mv.tileChannels.indices) return
        if (tileIndex in mv.tileErrors) {
            if (toggleZoom && mv.zoomedTileIndex == tileIndex) {
                clearTileZoomZeroRebuffer()
            } else {
                toasts.showToast(
                    mv.tileErrors[tileIndex]?.takeIf { it.isNotBlank() }
                        ?: strings.str(VmStringKey.ERR_CHANNEL_UNAVAILABLE),
                )
            }
            return
        }
        val audio = mv.availableAudioTile(tileIndex)
        val nextZoom = when {
            !toggleZoom -> mv.zoomedTileIndex?.let { tileIndex }
            mv.zoomedTileIndex == tileIndex -> null
            else -> tileIndex
        }
        ui.update {
            it.copy(
                multiView = it.multiView.copy(
                    focusedTileIndex = tileIndex,
                    audioPlayingTileIndex = audio,
                    primaryTileIndex = tileIndex,
                    zoomedTileIndex = nextZoom,
                ),
            )
        }
        playerPool.setFocusedAudioSlot(audio)
        applyMultiViewTileVideoCaps()
        mv.tileChannels.getOrNull(audio)?.let { audCh ->
            playerPool.updateAudioSyncOffsetMs(host.currentEngineConfig(audCh.channelId).audioSyncOffsetMs)
        }
    }

    /**
     * Zero-rebuffer focus/primary swap: swaps the UI hero/primary tile and audio focus to
     * [targetTileIndex] without stopping or recreating decoders.
     */
    fun swapFocusBetweenTilesZeroRebuffer(targetTileIndex: Int) {
        val mv = ui.value.multiView
        if (targetTileIndex !in mv.tileChannels.indices) return
        if (targetTileIndex in mv.tileErrors) {
            toasts.showToast(
                mv.tileErrors[targetTileIndex]?.takeIf { it.isNotBlank() }
                    ?: strings.str(VmStringKey.ERR_CHANNEL_UNAVAILABLE),
            )
            return
        }
        focusAndZoomTileZeroRebuffer(targetTileIndex, toggleZoom = false)
    }

    fun clearTileZoomZeroRebuffer() {
        val mv = ui.value.multiView
        if (mv.zoomedTileIndex == null) return
        ui.update { it.copy(multiView = it.multiView.copy(zoomedTileIndex = null)) }
        applyMultiViewTileVideoCaps()
    }

    /** Live sports games that have at least one allowed, healthy channel feed for the in-tile match picker. */
    fun liveMatchOptionsForTilePicker(): List<GameEventItem> {
        val state = ui.value
        if (!state.enabledModules.effectiveSports || state.effectiveParentRules.restricted) return emptyList()
        val liveCandidates = buildList {
            for (game in state.games) {
                if (game.isLive && !game.isCompleted) add(game)
            }
            for (team in state.myTeams) {
                val live = team.liveGame
                if (live != null && live.isLive && !live.isCompleted) add(live)
            }
        }.distinctBy { it.gameId }
        if (liveCandidates.isEmpty()) return emptyList()
        val allows = host.compileChannelPredicate(state.effectiveParentRules, state.channelPrefs)
        return liveCandidates.mapNotNull { game ->
            val feeds = game.feeds.filter { feed ->
                val ch = host.enabledChannel(feed.channelId, state) ?: return@filter false
                (feed.sourceId.isBlank() || feed.sourceId == ch.sourceId) &&
                    canSelectLiveFeed(state, ch) && allows(ch) &&
                    state.multiView.tileChannels.none { isSameMultiViewFeed(it, ch) }
            }
            if (feeds.isEmpty()) null else if (feeds.size == game.feeds.size) game else game.copy(feeds = feeds)
        }
    }

    /** In-tile live match picker helper: assigns a live sports game feed directly to [slotIndex]. */
    fun assignLiveMatchToTile(slotIndex: Int, game: GameEventItem, feedIndex: Int = 0): Boolean {
        var accepted = false
        pickLiveMatchToTile(slotIndex, game, feedIndex) { accepted = true }
        return accepted
    }

    /** Notify the picker only after the tile has committed, including a deferred Room lookup. */
    fun pickLiveMatchToTile(slotIndex: Int, game: GameEventItem, feedIndex: Int, onAccepted: () -> Unit) {
        val state = ui.value
        if (!state.enabledModules.effectiveSports || state.effectiveParentRules.restricted ||
            !game.isLive || game.isCompleted
        ) return
        val budget = state.multiViewBudget
        if (!budget.isMultiViewSupported) return
        val cap = maxTilesForEffectiveLayout(budget, state.multiView.layout)
        if (slotIndex !in 0 until cap) return
        val feed = game.feeds.getOrNull(feedIndex)
        val id = feed?.channelId ?: game.primaryChannelId?.takeIf { game.feeds.isEmpty() && feedIndex == 0 } ?: return
        val channel = host.enabledChannel(id, state) ?: return
        if (feed != null && feed.sourceId.isNotBlank() && feed.sourceId != channel.sourceId) return
        addOrSwapTile(slotIndex, channel, onAccepted, exactLiveFeed = true)
    }

    private fun canSelectLiveFeed(state: MainUiState, channel: ChannelEntity): Boolean =
        state.enabledModules.effectiveSports && !state.effectiveParentRules.restricted &&
            channel.channelId !in state.unhealthyChannelIds && state.channelPrefs[channel.channelId]?.hidden != true &&
            state.sources.any { it.enabled && it.id == channel.sourceId }

    fun assignChannelToTile(slotIndex: Int, channel: ChannelEntity): Boolean {
        var accepted = false
        pickChannelToTile(slotIndex, channel) { accepted = true }
        return accepted
    }

    fun pickChannelToTile(slotIndex: Int, channel: ChannelEntity, onAccepted: () -> Unit) {
        val state = ui.value
        val cap = maxTilesForEffectiveLayout(state.multiViewBudget, state.multiView.layout)
        if (!state.multiViewBudget.isMultiViewSupported || slotIndex !in 0 until cap) return
        addOrSwapTile(slotIndex, channel, onAccepted)
    }

    fun cancelTilePick(slotIndex: Int) {
        val pending = pickerJobs.remove(slotIndex) ?: return
        if (tileHydrateJobs[slotIndex] === pending) tileHydrateJobs.remove(slotIndex)
        pending.cancel()
    }

    private fun failMultiViewTileUnavailable(
        tileIndex: Int,
        message: String = strings.str(VmStringKey.ERR_SOURCE_CREDS_UNAVAILABLE),
    ) {
        val errPrevAudio = ui.value.multiView.audioPlayingTileIndex
        ui.update { curSt ->
            val errMv = curSt.multiView.copy(
                tileErrors = curSt.multiView.tileErrors + (tileIndex to message),
                tileErrorCodes = curSt.multiView.tileErrorCodes + (tileIndex to PlaybackErrorCode.UNAVAILABLE),
            )
            curSt.copy(multiView = errMv.copy(audioPlayingTileIndex = errMv.availableAudioTile(errPrevAudio)))
        }
        val errNextAudio = ui.value.multiView.audioPlayingTileIndex
        if (errNextAudio != errPrevAudio) focusRecoveredAudio(errNextAudio)
    }

    private fun applyMultiViewTileVideoCaps() {
        val st = ui.value
        val mv = st.multiView
        if (mv.tileChannels.isEmpty()) return
        val zoomedTile = mv.zoomedTileIndex?.takeIf { it in mv.tileChannels.indices }
        val effectiveCapLayout = when {
            zoomedTile != null -> "2-split"
            mv.layoutPreset == MultiViewLayoutPreset.TWO_SIDE_BY_SIDE -> "2-split"
            mv.layoutPreset == MultiViewLayoutPreset.PIP -> "1+3"
            mv.layoutPreset == MultiViewLayoutPreset.GRID_2X2 -> "2x2"
            mv.layoutPreset == MultiViewLayoutPreset.FOCUS_1_PLUS_3 -> "1+3"
            else -> "2x2"
        }
        // The large picture can differ from the audible tile when browsing 1+3.
        val videoFocus = when {
            zoomedTile != null -> zoomedTile
            effectiveCapLayout == "1+3" -> mv.primaryTileIndex.coerceIn(mv.tileChannels.indices)
            else -> mv.focusedTileIndex
        }
        playerPool.updateMultiViewTileVideoCaps(
            layout = effectiveCapLayout,
            focusedSlotIndex = videoFocus,
            tileCount = mv.tileChannels.size,
            smartScalingEnabled = st.multiViewSmartScaling || zoomedTile != null,
        )
    }

    fun setMultiViewSmartScaling(enabled: Boolean) {
        if (ControllerAccessPolicy.isMutationBlocked(ui.value)) return
        platform.putSmartScaling(enabled)
        ui.update { it.copy(multiViewSmartScaling = enabled) }
        if (ui.value.activeSection == NavSection.MULTI_VIEW) {
            applyMultiViewTileVideoCaps()
        }
    }

    private var pendingCompanion: Pair<String, String>? = null

    internal fun offerLiveCompanion(channelId: String) {
        pendingCompanion = ui.value.activeProfile.id to channelId
    }

    /** Only the first composition of the original single-channel handoff may open the add picker. */
    fun consumeLiveCompanionOffer(): Boolean {
        val state = ui.value
        val pending = pendingCompanion ?: return false
        val first = state.multiView.tileChannels.singleOrNull() ?: return false
        pendingCompanion = null
        return canPlayTiles(state) && pending == (state.activeProfile.id to first.channelId) &&
            state.multiView.effectiveMaxTiles(state.multiViewBudget) > 1
    }

    fun releaseMultiViewSlotsOnly() {
        liveGridOrigin = null
        pendingCompanion = null
        cancelHydrate()
        flippedUrlsByTile.clear()
        tileDnsCursors.clear()
        tileUsedFormatHintChannel.clear()
        tileFormatFlipAltUrl.clear()
        multiViewRecoveryJobs.values.forEach { it.cancel() }
        multiViewRecoveryJobs.clear()
        tileSustainedPlayJobs.values.forEach { it.cancel() }
        tileSustainedPlayJobs.clear()
        // Backgrounding releases the players but retains the layout and its original selections.
        playerPool.releaseMultiViewSlots()
    }

    fun releaseMultiViewPlayers() {
        releaseMultiViewSlotsOnly()
        originalIdByStandby.clear()
        retriedChannels.clear()
        ui.update {
            it.copy(
                multiView = normalizeMultiViewState(
                    prev = it.multiView,
                    nextTiles = emptyList(),
                    nextLayout = it.multiView.layout,
                ),
            )
        }
    }

    fun promoteMultiViewTileToFullscreen(tileIndex: Int) {
        val state = ui.value
        val mv = state.multiView
        val chosen = mv.tileChannels.getOrNull(tileIndex) ?: return
        val rawChosen = host.resolveAuthoritativeChannel(chosen)
        if (!host.allowsChannelWithPrefs(rawChosen, state.effectiveParentRules, state.channelPrefs) ||
            !host.allowsChannelWithPrefs(chosen, state.effectiveParentRules, state.channelPrefs)
        ) {
            host.selectSection(NavSection.SETTINGS)
            return
        }
        cancelPendingStarts()
        val preferredDnsIndex = currentTileDnsIndex(tileIndex, chosen.channelId)
        promotedMultiViewSnapshot = PromotedMultiViewSnapshot(
            layout = mv.layout,
            tiles = mv.tileChannels.map { ch ->
                PromotedTile(ch.channelId, ch.sourceId, ch.canonicalKey, SmartChannelMapper.detectSubchannelNetwork(ch.title))
            },
            focusedTileIndex = tileIndex,
            audioPlayingTileIndex = tileIndex,
            originalIdByStandby = originalIdByStandby.toMap(),
            liveGridOrigin = liveGridOrigin,
            primaryTileIndex = mv.primaryTileIndex.coerceIn(0, mv.tileChannels.lastIndex.coerceAtLeast(0)),
            zoomedTileIndex = mv.zoomedTileIndex?.takeIf { it in mv.tileChannels.indices },
        )
        host.openPromotedTile(chosen, preferredDnsIndex)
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
        val budget = ui.value.multiViewBudget
        val targetLayout = normalizeRequestedLayout(snap.layout, budget)
        val state = ui.value
        val allows = host.compileChannelPredicate(state.effectiveParentRules, state.channelPrefs)
        val restored = snap.tiles.mapNotNull { saved ->
            host.enabledChannel(saved.id, state)?.takeIf { channel ->
                channel.sourceId == saved.sourceId && channel.canonicalKey == saved.feed &&
                    (!saved.feed.startsWith("cs:") || saved.network.isEmpty() ||
                        SmartChannelMapper.detectSubchannelNetwork(channel.title) == saved.network) &&
                    state.channelPrefs[channel.channelId]?.hidden != true && allows(channel)
            }
        }
        fun remap(index: Int): Int? = restored.indexOfFirst { it.channelId == snap.tiles.getOrNull(index)?.id }
            .takeIf { it >= 0 }
        val restoredFocused = remap(snap.focusedTileIndex) ?: 0
        val restoredAudio = remap(snap.audioPlayingTileIndex) ?: restoredFocused
        val restoredPrimary = remap(snap.primaryTileIndex) ?: 0
        val restoredZoomed = snap.zoomedTileIndex?.let(::remap)
        ui.update { cur ->
            cur.copy(
                activeSection = NavSection.MULTI_VIEW,
                canReturnToMultiView = false,
                multiView = normalizeMultiViewState(
                    prev = cur.multiView,
                    nextTiles = emptyList(),
                    nextLayout = targetLayout,
                ),
            )
        }
        originalIdByStandby.clear()
        retriedChannels.clear()
        originalIdByStandby.putAll(snap.originalIdByStandby)
        liveGridOrigin = snap.liveGridOrigin
        assignMultiViewChannelsInternal(
            requested = restored,
            sportsOnly = false,
            restoredFocusedTileIndex = restoredFocused,
            restoredAudioTileIndex = restoredAudio,
            restoredPrimaryTileIndex = restoredPrimary,
            restoredZoomedTileIndex = restoredZoomed,
        )
        if (restored.isNotEmpty() && restored.size < snap.tiles.size) {
            toasts.showToast(strings.quantity(VmPluralKey.MULTIVIEW_LIMITED_TILES_NOTICE, restored.size))
        }
    }

    fun saveCurrentMultiViewPreset(name: String) {
        if (ControllerAccessPolicy.isMutationBlocked(ui.value)) return
        val st = ui.value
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
        val idsJson = prefJson.encodeToString(mv.tileChannels.map { originalIdByStandby[it.channelId]?.originalId ?: it.channelId })
        val entity = MultiViewPresetEntity(
            id = "mvp_${PlatformCrypto.generateUuid().take(8)}",
            name = cleanName,
            layoutMode = mv.layout,
            channelIdsJson = idsJson,
            createdAtEpochMs = nowMs(),
        )
        scope.launch(ioDispatcher) {
            var blocked = false
            val saved = configMutex.withLock {
                if (ControllerAccessPolicy.isMutationBlocked(ui.value)) {
                    blocked = true
                    return@withLock false
                }
                store.savePresetIfRoom(entity, ConfigBackupCodec.MAX_MULTI_VIEW_PRESETS)
            }
            if (blocked) return@launch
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
        val allows = host.compileChannelPredicate(state.effectiveParentRules, state.channelPrefs)
        val resolved = ids.mapNotNull { id ->
            host.enabledChannel(id, state)?.takeIf(allows)
        }
        if (resolved.isEmpty()) {
            toasts.showToast(strings.str(VmStringKey.ERR_MULTIVIEW_PRESET_EMPTY, preset.name))
            return
        }
        if (state.singlePlayer.isSinglePlayerOpen) {
            playback.closeSinglePlayer()
        }
        val targetLayout = normalizeRequestedLayout(preset.layoutMode, budget)
        if (ui.value.activeSection != NavSection.MULTI_VIEW) {
            host.selectSection(NavSection.MULTI_VIEW)
        }
        val assignedNow = assignMultiViewChannelsInternal(
            requested = resolved,
            presetLayout = targetLayout,
            sportsOnly = false,
            onHydratedSuccess = {
                toasts.showToast(strings.str(VmStringKey.ERR_MULTIVIEW_PRESET_LOADED, preset.name))
            },
        )
        if (assignedNow) {
            toasts.showToast(strings.str(VmStringKey.ERR_MULTIVIEW_PRESET_LOADED, preset.name))
        }
    }

    fun deleteMultiViewPreset(id: String) {
        if (ControllerAccessPolicy.isMutationBlocked(ui.value) || id.isBlank()) return
        scope.launch(ioDispatcher) {
            val deleted = try {
                configMutex.withLock {
                    if (ControllerAccessPolicy.isMutationBlocked(ui.value)) return@withLock false
                    store.deletePreset(id)
                    true
                }
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (_: Throwable) {
                false
            }
            if (deleted) {
                toasts.showToast(strings.str(VmStringKey.ERR_MULTIVIEW_PRESET_REMOVED))
            }
        }
    }

    private fun peerAllowedPredicate(
        state: MainUiState,
        allows: (ChannelEntity) -> Boolean,
    ): (ChannelEntity) -> Boolean = { ch ->
        allows(ch) &&
            state.channelPrefs[ch.channelId]?.hidden != true &&
            ch.channelId !in state.unhealthyChannelIds
    }

    fun setMultiViewDecoderCap(cap: Int) {
        if (ControllerAccessPolicy.isMutationBlocked(ui.value)) return
        val safe = cap.coerceIn(1, 4)
        val pendingSources = pendingBudgetRefreshSources.takeIf { budgetRefreshJob?.isActive == true }
        decoderCapGen.incrementAndGet()
        budgetRefreshGen.incrementAndGet()
        budgetRefreshJob?.cancel()
        platform.putDecoderCap(safe)
        ui.update { it.copy(multiViewDecoderCap = safe) }
        if (pendingSources != null) {
            if (ui.value.allEnabledChannels.size <= PROFILE_BUDGET_SYNC_THRESHOLD) {
                refreshProfileBudget()
            }
            refreshConnectionBudgetAsync(pendingSources)
        } else {
            refreshProfileBudget()
        }
    }
}

/**
 * Single canonical Multi-View state normalizer (U01).
 *
 * Guarantees:
 * - An empty grid (`nextTiles.isEmpty()`) NEVER retains stale zoom, primary, focus, audio, or tile errors.
 * - A non-empty grid remaps surviving channels by stable `(sourceId, channelId)` identity, clearing
 *   zoom when the zoomed channel is removed or the layout changes.
 * - A brand-new grid after an empty grid (without explicit restored indices) starts cleanly at
 *   `focus = 0`, `audio = 0`, `primary = 0`, `zoomedTileIndex = null`.
 * - Explicit restored indices (from `returnToMultiView()`) clamp cleanly into `nextTiles.indices`.
 * - Active zoom keeps focus and audio aligned to the zoomed tile unless the user explicitly pinned
 *   a different surviving audio tile on the same non-empty grid.
 */
internal fun normalizeMultiViewState(
    prev: MultiViewUiState,
    nextTiles: List<ChannelEntity>,
    explicitFocusedIndex: Int? = null,
    explicitAudioIndex: Int? = null,
    explicitPrimaryIndex: Int? = null,
    explicitZoomedIndex: Int? = null,
    preservePreviousIndicesWhenPrevEmpty: Boolean = false,
    nextLayout: String = prev.layout,
    nextTileErrors: Map<Int, String> = emptyMap(),
    nextTileErrorCodes: Map<Int, PlaybackErrorCode> = emptyMap(),
    nextStatusNotice: String = "",
): MultiViewUiState {
    if (nextTiles.isEmpty()) {
        return prev.copy(
            layout = nextLayout,
            tileChannels = emptyList(),
            focusedTileIndex = 0,
            audioPlayingTileIndex = 0,
            primaryTileIndex = 0,
            zoomedTileIndex = null,
            tileErrors = emptyMap(),
            tileErrorCodes = emptyMap(),
            statusNotice = nextStatusNotice,
        )
    }

    val maxIdx = nextTiles.lastIndex
    val prevHadTiles = prev.tileChannels.isNotEmpty()
    val layoutChanged = !nextLayout.equals(prev.layout, ignoreCase = true)
    val isEnteringPip = nextLayout.equals(MultiViewLayoutPreset.PIP.wireId, ignoreCase = true) &&
        !prev.layout.equals(MultiViewLayoutPreset.PIP.wireId, ignoreCase = true)

    fun indexOfPrevSlot(prevIndex: Int): Int? {
        val ch = prev.tileChannels.getOrNull(prevIndex) ?: return null
        return nextTiles.indexOfFirst { it.sourceId == ch.sourceId && it.channelId == ch.channelId }
            .takeIf { it >= 0 }
    }

    val anyChannelSurvived = prevHadTiles && prev.tileChannels.any { old ->
        nextTiles.any { it.sourceId == old.sourceId && it.channelId == old.channelId }
    }

    val nextZoomed: Int? = when {
        explicitZoomedIndex != null -> explicitZoomedIndex.takeIf { it in nextTiles.indices }
        !prevHadTiles -> if (preservePreviousIndicesWhenPrevEmpty && !layoutChanged) {
            prev.zoomedTileIndex?.coerceIn(0, maxIdx)
        } else {
            null
        }
        layoutChanged -> null
        else -> prev.zoomedTileIndex?.let(::indexOfPrevSlot)
    }

    val survivingAudio = if (prevHadTiles) indexOfPrevSlot(prev.audioPlayingTileIndex) else null
    val survivingFocus = if (prevHadTiles) indexOfPrevSlot(prev.focusedTileIndex) else null
    val userPinnedDifferentAudio = prevHadTiles &&
        anyChannelSurvived &&
        prev.audioPlayingTileIndex != prev.focusedTileIndex &&
        survivingAudio != null

    val baseFocused: Int = when {
        explicitFocusedIndex != null -> explicitFocusedIndex.coerceIn(0, maxIdx)
        !prevHadTiles -> if (preservePreviousIndicesWhenPrevEmpty) prev.focusedTileIndex.coerceIn(0, maxIdx) else 0
        !anyChannelSurvived -> 0
        survivingFocus != null -> survivingFocus
        survivingAudio != null && prev.focusedTileIndex == prev.audioPlayingTileIndex -> survivingAudio
        else -> prev.focusedTileIndex.coerceIn(0, maxIdx)
    }

    val baseAudio: Int = when {
        explicitAudioIndex != null -> explicitAudioIndex.coerceIn(0, maxIdx)
        !prevHadTiles -> if (preservePreviousIndicesWhenPrevEmpty) prev.audioPlayingTileIndex.coerceIn(0, maxIdx) else baseFocused
        !anyChannelSurvived -> baseFocused
        survivingAudio != null -> survivingAudio
        else -> baseFocused
    }

    val nextFocused: Int = when {
        explicitFocusedIndex != null -> baseFocused
        nextZoomed != null -> nextZoomed
        else -> baseFocused
    }

    val nextAudioRaw: Int = when {
        explicitAudioIndex != null -> baseAudio
        nextZoomed != null && !userPinnedDifferentAudio -> nextZoomed
        else -> baseAudio
    }

    val nextPrimary: Int = when {
        explicitPrimaryIndex != null -> explicitPrimaryIndex.coerceIn(0, maxIdx)
        isEnteringPip -> nextAudioRaw.coerceIn(0, maxIdx)
        !prevHadTiles -> if (preservePreviousIndicesWhenPrevEmpty) prev.primaryTileIndex.coerceIn(0, maxIdx) else 0
        !anyChannelSurvived -> 0
        else -> indexOfPrevSlot(prev.primaryTileIndex) ?: nextFocused
    }

    val filteredErrors = nextTileErrors.filterKeys { it in nextTiles.indices }
    val filteredCodes = nextTileErrorCodes.filterKeys { it in nextTiles.indices }
    val candidate = prev.copy(
        layout = nextLayout,
        tileChannels = nextTiles,
        focusedTileIndex = nextFocused.coerceIn(0, maxIdx),
        audioPlayingTileIndex = nextAudioRaw.coerceIn(0, maxIdx),
        primaryTileIndex = nextPrimary.coerceIn(0, maxIdx),
        zoomedTileIndex = nextZoomed,
        tileErrors = filteredErrors,
        tileErrorCodes = filteredCodes,
        statusNotice = nextStatusNotice,
    )
    val effectiveAudio = if (filteredErrors.isEmpty()) {
        candidate.audioPlayingTileIndex
    } else {
        candidate.availableAudioTile(candidate.audioPlayingTileIndex)
    }
    return if (effectiveAudio == candidate.audioPlayingTileIndex) {
        candidate
    } else {
        candidate.copy(audioPlayingTileIndex = effectiveAudio)
    }
}
