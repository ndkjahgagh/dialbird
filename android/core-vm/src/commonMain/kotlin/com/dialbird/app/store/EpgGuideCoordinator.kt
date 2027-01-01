package com.dialbird.app.store

import com.dialbird.app.DialbirdStore
import com.dialbird.app.EpgSearchResult
import com.dialbird.app.GuideCombinedSearchResult
import com.dialbird.app.GuideResultPages
import com.dialbird.app.nearGuideTitle
import com.dialbird.app.GuideProgramFilter
import com.dialbird.app.LiveNowSearchHit
import com.dialbird.app.LiveSearchMatchKind
import com.dialbird.app.MainUiState
import com.dialbird.app.SavedGuideSearch
import com.dialbird.app.SavedGuideSearches
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.EpgChannelOption
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.TvgSourcePair
import com.dialbird.app.data.db.TvgSourceSupply
import com.dialbird.app.data.db.searchWinningProgramsLikeStreamed
import com.dialbird.app.sports.EpgSelectionPolicy
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.GameScorecardPolicy
import com.dialbird.app.data.ingest.GuideHealthPolicy
import com.dialbird.app.sports.GuideSummaryCache
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.data.db.FtsQuerySanitizer
import com.dialbird.app.data.mapping.EffectiveGuideIdResolver
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.sports.ProviderEvents
import com.dialbird.app.sports.SportsChannelMatcher
import com.dialbird.app.vm.core.VmAtomicLong
import com.dialbird.app.vm.core.VmAtomicReference
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlin.concurrent.Volatile
import kotlin.math.abs

/**
 * Real SQL query, loaded-row, affected-station, follow-evaluation, and refresh-duration telemetry
 * collected on every guide summary refresh pass (Section 8 EPG Performance).
 */
data class EpgRefreshTelemetry(
    val lastAffectedChannelsCount: Int = 0,
    val lastQueriedTvgIdCount: Int = 0,
    val lastLoadedProgramRows: Int = 0,
    val lastFollowEvaluations: Int = 0,
    val lastRefreshDurationMs: Long = 0L,
    val totalEpgQueryCount: Long = 0L,
    val totalLoadedProgramRows: Long = 0L,
    val totalFollowEvaluations: Long = 0L,
    val lastWasNarrowInvalidation: Boolean = false,
    val refreshCount: Long = 0L,
)

/**
 * Owns EPG summary refresh, window/catch-up program queries, guide health, directory search,
 * and EPG program/saved search (`P2-03`, `P2-04`):
 * - Passes `buildFtsPrefixQuery(query)` directly to FTS queries without double-sanitizing (`P2-03`).
 * - Expands duplicate-`tvgIdLower` visible channels via `flatMap` instead of dropping sibling feeds (`P2-03`).
 * - Throttles EPG boundary rebuilds with a floor delay (`>= 5_000L` ms) and monotonic next-boundary clamping (`P2-04`).
 */
internal class EpgGuideCoordinator(
    private val store: DialbirdStore,
) {
    private val searchTokenSplitRe = Regex("[\\s_./:-]+")
    val epgIndexGen = VmAtomicLong(0L)
    val savedGuideSearches = SavedGuideSearches(store.prefs) { store.uiStateHolder.value }

    // P41 / Section 9: Persistent now/next summary cache retained warm across epgRevision bumps,
    // cleared immediately on profile/parental/mapping/priority/source-removal changes.
    private val summaryCacheLock = SynchronizedObject()
    private var cachedSummaryPolicy: Pair<String, ParentRules>? = null
    private var cachedSummaryEpgRev: Long = Long.MIN_VALUE
    private var cachedSummarySourcesSig: Int = 0
    private var cachedSummaryMappingSig: Int = 0
    private val cachedSummaryByChannelId = HashMap<String, List<EpgProgramEntity>>()
    private val cachedSummaryRefreshAt = HashMap<String, Long>()
    private val cachedSummaryChannelSig = HashMap<String, String>()
    @Volatile private var lastReplayLoadKey: Pair<EpgRebuildKey, Int>? = null

    // Section 8: Narrow tvgIdLower invalidation queue + real query/row/follow telemetry.
    private val narrowInvalidationLock = SynchronizedObject()
    private val pendingChangedTvgIds = HashSet<String>()
    private var pendingFullRefreshRequested: Boolean = false
    private val narrowInvalidationSignal = MutableStateFlow(0L)
    private val guideInvalidationListener: (Set<String>) -> Unit = { changedIds ->
        notifyGuideTvgIdsChanged(changedIds)
    }

    /** Section 8 (C-H4): Subscribes to [SyncRepository.setGuideTvgIdsChangedListener] for narrow updates. */
    fun attachGuideInvalidationListener() {
        synchronized(listenerOwnerLock) {
            activeListenerOwner = this
            SyncRepository.setGuideTvgIdsChangedListener(guideInvalidationListener)
        }
    }

    /** Section 8 (C-H4): Detaches from [SyncRepository] only if this coordinator still owns the registration. */
    fun detachGuideInvalidationListener() {
        synchronized(listenerOwnerLock) {
            if (activeListenerOwner === this) {
                activeListenerOwner = null
                SyncRepository.setGuideTvgIdsChangedListener(null)
            }
        }
    }

    private val telemetryLock = SynchronizedObject()
    private var cumulativeEpgQueryCount: Long = 0L
    private var cumulativeLoadedProgramRows: Long = 0L
    private var cumulativeFollowEvaluations: Long = 0L
    private var cumulativeRefreshCount: Long = 0L
    private val _refreshTelemetry = VmAtomicReference(EpgRefreshTelemetry())

    /** Real EPG query/row/affected-channel/follow/duration telemetry updated on every guide refresh. */
    val refreshTelemetry: EpgRefreshTelemetry get() = _refreshTelemetry.get()

    private fun recordSqlChunkTelemetry(rowCount: Int) {
        synchronized(telemetryLock) {
            cumulativeEpgQueryCount += 1L
            cumulativeLoadedProgramRows += rowCount.toLong()
            val cur = _refreshTelemetry.get()
            _refreshTelemetry.set(
                cur.copy(
                    totalEpgQueryCount = cumulativeEpgQueryCount,
                    totalLoadedProgramRows = cumulativeLoadedProgramRows,
                ),
            )
        }
    }

    private fun recordFollowEvaluationTelemetry() {
        synchronized(telemetryLock) {
            cumulativeFollowEvaluations += 1L
            val cur = _refreshTelemetry.get()
            _refreshTelemetry.set(cur.copy(totalFollowEvaluations = cumulativeFollowEvaluations))
        }
    }

    private fun publishSweepTelemetry(
        affectedChannelsCount: Int,
        queriedTvgIdCount: Int,
        loadedProgramRows: Int,
        followEvaluations: Int,
        refreshDurationMs: Long,
        wasNarrowInvalidation: Boolean,
    ) {
        synchronized(telemetryLock) {
            cumulativeRefreshCount += 1L
            _refreshTelemetry.set(
                EpgRefreshTelemetry(
                    lastAffectedChannelsCount = affectedChannelsCount,
                    lastQueriedTvgIdCount = queriedTvgIdCount,
                    lastLoadedProgramRows = loadedProgramRows,
                    lastFollowEvaluations = followEvaluations,
                    lastRefreshDurationMs = refreshDurationMs.coerceAtLeast(0L),
                    totalEpgQueryCount = cumulativeEpgQueryCount,
                    totalLoadedProgramRows = cumulativeLoadedProgramRows,
                    totalFollowEvaluations = cumulativeFollowEvaluations,
                    lastWasNarrowInvalidation = wasNarrowInvalidation,
                    refreshCount = cumulativeRefreshCount,
                ),
            )
        }
    }

    /**
     * Section 8: Signals that guide rows changed for a specific set of `tvgIdLower` station IDs.
     * When [changedTvgIds] is non-empty and policy/source/mapping signatures are unchanged, only
     * channels mapped to those `tvgIdLower`s are invalidated and re-queried while keeping the warm
     * summary cache, channel signatures, and refresh deadlines intact for all unaffected stations.
     * Passing an empty set triggers the full warm refresh fallback.
     */
    fun notifyGuideTvgIdsChanged(
        changedTvgIds: Set<String>,
        bumpGuideRevision: Boolean = false,
    ) {
        val normalized = changedTvgIds
            .asSequence()
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toHashSet()
        synchronized(narrowInvalidationLock) {
            if (normalized.isEmpty()) {
                pendingChangedTvgIds.clear()
                pendingFullRefreshRequested = true
            } else if (!pendingFullRefreshRequested) {
                pendingChangedTvgIds.addAll(normalized)
            }
            narrowInvalidationSignal.value = narrowInvalidationSignal.value + 1L
        }
        if (bumpGuideRevision) {
            SyncRepository.invalidateGuideProjection()
        }
    }

    internal fun clearSummaryCache() {
        synchronized(summaryCacheLock) {
            cachedSummaryPolicy = null
            cachedSummaryEpgRev = Long.MIN_VALUE
            cachedSummarySourcesSig = 0
            cachedSummaryMappingSig = 0
            cachedSummaryByChannelId.clear()
            cachedSummaryRefreshAt.clear()
            cachedSummaryChannelSig.clear()
        }
        synchronized(narrowInvalidationLock) {
            pendingChangedTvgIds.clear()
            pendingFullRefreshRequested = false
        }
    }

    internal fun summaryCacheSnapshotForTest(): Map<String, List<EpgProgramEntity>> =
        synchronized(summaryCacheLock) { cachedSummaryByChannelId.toMap() }

    // P47: Cache past-window named provider events per (epgRevision, sourcesSig) so 300 s ticks
    // query only now..now+24h instead of re-reading up to 14 days of full EPG rows every 5 minutes.
    private val pastEventsCacheLock = SynchronizedObject()
    private var cachedPastEventsEpgRev: Long = Long.MIN_VALUE
    private var cachedPastEventsSourcesSig: Int = 0
    private var eventsScope: EpgRebuildKey? = null
    private var cachedPastEventsReady: Boolean = false
    private val cachedPastEventsByChannelId = HashMap<String, List<EpgProgramEntity>>()
    private var cachedFutureEventsReady: Boolean = false
    private var cachedFutureEventsFetchedAtSec: Long = Long.MIN_VALUE
    private var cachedFutureEventsWindowEndSec: Long = Long.MIN_VALUE
    private val cachedFutureEventsByChannelId = HashMap<String, List<EpgProgramEntity>>()

    /** Which sources supply each guide id. Depends on the guide and catalogue, never on the typed text. */
    private class SearchSupply(
        val catalogRev: Long,
        val epgRev: Long,
        val writeGen: Long,
        val enabledSourceIds: Set<String>,
        val tvgIds: Set<String>,
        val minEndSec: Long,
        val loadedAtMs: Long,
        val rows: List<TvgSourceSupply>,
    )
    @Volatile private var searchSupply: SearchSupply? = null
    private val searchSupplyWriteGen = VmAtomicLong(0L)

    // CAT-04: Memoize sparse A3 effectiveGuideIds overrides so unchanged rebuilds skip SQL + full-catalog resolution.
    private data class EffectiveGuideIdsCacheKey(
        val epgRev: Long,
        val writeGen: Long,
        val catalogRev: Long,
        val profileId: String,
        val parentRules: ParentRules,
        val enabledSourcesSig: List<Pair<String, String>>,
        val channelCount: Int,
        val unfilteredCount: Int,
        val customTvgByChannel: Map<String, String>,
        val customGroupByChannel: Map<String, String>,
    )
    private val effectiveGuideIdsLock = SynchronizedObject()
    private var cachedEffectiveGuideIdsKey: EffectiveGuideIdsCacheKey? = null
    private var cachedEffectiveGuideIds: Map<String, String> = emptyMap()
    internal val effectiveGuideIdsResolveCount = VmAtomicLong(0L)

    internal fun invalidateEffectiveGuideIdsCache() {
        synchronized(effectiveGuideIdsLock) {
            cachedEffectiveGuideIdsKey = null
        }
    }

    // P50: Skip heavy CatalogIndex + sports + full EPG scan on foreground return when nothing changed.
    private data class EpgRebuildKey(
        val catalogRev: Long,
        val epgRev: Long,
        val profileId: String,
        val parentRules: ParentRules,
        val sourcesSig: Int,
        val channelPrefs: Map<String, ChannelPrefEntity>,
        val profile: com.dialbird.app.data.db.UserProfileEntity,
    )
    @Volatile
    private var lastCompletedRebuildKey: EpgRebuildKey? = null
    @Volatile
    private var lastCompletedRebuildAtMs: Long = Long.MIN_VALUE

    private fun guideKey(currentState: MainUiState): EpgRebuildKey {
        val enabledSourcesPre = currentState.sources.filter { it.enabled }
        val preSourcesSig = enabledSourcesPre.fold(1) { acc, s ->
            31 * acc + (s.id.hashCode() * 31 + s.epgOffsetMinutes) * 31 + s.priority
        }
        return EpgRebuildKey(
            catalogRev = currentState.catalogRevision,
            epgRev = SyncRepository.epgRevision.value,
            profileId = currentState.activeProfile.id,
            parentRules = currentState.effectiveParentRules,
            sourcesSig = preSourcesSig,
            channelPrefs = guidePrefs(currentState.channelPrefs),
            profile = currentState.activeProfile,
        )
    }

    private fun replayKey(state: MainUiState) = guideKey(state) to state.guideMappingRevision

    fun rebuildEpgAndSportsIndex(fromForeground: Boolean = false) {
        val currentState = store.uiStateHolder.value
        if (!currentState.enabledModules.iptvLive) {
            clearSummaryCache()
            return
        }
        val currentRebuildKey = guideKey(currentState)
        // Section 9: Clear summary cache IMMEDIATELY on profile, parental, mapping/priority, or
        // sign-out/source-removal changes (preserving privacy/parental isolation), while retaining
        // warm entries across pure epgRevision bumps to eliminate transient guide blanking.
        val preEnabledSources = currentState.sources.filter { it.enabled }
        val prePolicy = currentState.activeProfile.id to currentState.effectiveParentRules
        val preSafePrefs = store.parentalSession.sanitizeChannelPrefsForParental(
            currentState.channelPrefs,
            currentState.effectiveParentRules,
        )
        val preMappingSig = 31 * currentState.guideMappingRevision + guidePrefs(preSafePrefs).hashCode()
        synchronized(summaryCacheLock) {
            if (preEnabledSources.isEmpty() ||
                cachedSummaryPolicy != prePolicy ||
                cachedSummarySourcesSig != currentRebuildKey.sourcesSig ||
                cachedSummaryMappingSig != preMappingSig
            ) {
                cachedSummaryPolicy = prePolicy
                cachedSummarySourcesSig = currentRebuildKey.sourcesSig
                cachedSummaryMappingSig = preMappingSig
                cachedSummaryByChannelId.clear()
                cachedSummaryRefreshAt.clear()
                cachedSummaryChannelSig.clear()
                cachedSummaryEpgRev = Long.MIN_VALUE
            }
        }
        // Never leave cards from a previous profile or guide mapping on screen
        // during the deferred cold sports sweep.
        if (currentState.providerEvents.isNotEmpty() &&
            synchronized(pastEventsCacheLock) { eventsScope?.copy(epgRev = currentRebuildKey.epgRev) != currentRebuildKey }
        ) {
            store.uiStateHolder.update { it.copy(providerEvents = emptyList()) }
        }
        val nowWallMs = store.storePlatform.currentTimeMs()
        val isFreshForegroundReturn = fromForeground &&
            lastCompletedRebuildKey == currentRebuildKey &&
            (nowWallMs - lastCompletedRebuildAtMs) in 0L until FOREGROUND_REBUILD_FRESH_MS &&
            store.sports.catalogIndex != null &&
            currentState.epgByChannelId.isNotEmpty()
        if (!isFreshForegroundReturn) {
            refreshGuideHealth()
        }
        if (currentState.tvGuideReplaysOnly) {
            if ((currentRebuildKey to currentState.guideMappingRevision) != lastReplayLoadKey) {
                store.uiStateHolder.update { it.copy(replayWindowProgramsByChannelId = emptyMap()) }
                loadReplayWindowProgramsAsync()
            }
        }
        store.jobs.cancel(ParentalSessionCoordinator.JOB_EPG_RELOAD)
        if (!store.hostLifecycle.isHostForeground || !currentState.isHostWindowVisible) return
        val expectedEpgGen = epgIndexGen.incrementAndGet()
        store.jobs.launchKeyed(store.parentScope, ParentalSessionCoordinator.JOB_EPG_RELOAD, store.ioDispatcher) {
            val state = store.uiStateHolder.value
            if (state.activeProfile != currentRebuildKey.profile || state.effectiveParentRules != currentRebuildKey.parentRules ||
                guidePrefs(state.channelPrefs) != currentRebuildKey.channelPrefs || state.catalogRevision != currentRebuildKey.catalogRev
            ) return@launchKeyed
            val effParent = state.effectiveParentRules
            val enabledSources = state.sources.filter { it.enabled }
            val sourcesById = enabledSources.associateBy { it.id }
            val allSourcesById = state.sources.associateBy { it.id }
            if (!isFreshForegroundReturn) {
                // Guide rows are queried on demand, so only a new channel list requires new lookups.
                val reusable = store.sports.catalogIndex?.takeIf {
                    it.queryProgramsOnDemand && it.channels === state.allEnabledChannels
                }
                val index = reusable ?: SportsChannelMatcher.CatalogIndex(
                    channels = state.allEnabledChannels,
                    sourcesById = sourcesById,
                    epgBySourceAndTvgIdLower = emptyMap(),
                    epgByTvgIdLower = emptyMap(),
                    replays = state.sportsReplays,
                    queryProgramsOnDemand = true,
                )
                withContext(store.mainImmediate) {
                    if (epgIndexGen.get() != expectedEpgGen ||
                        store.uiStateHolder.value.activeProfile.id != state.activeProfile.id ||
                        store.uiStateHolder.value.effectiveParentRules != effParent
                    ) return@withContext
                    if (reusable != null) {
                        reusable.sourcesById = sourcesById
                        reusable.replays = store.uiStateHolder.value.sportsReplays
                    }
                    store.sports.catalogIndex = index
                    store.sports.recomputeMatchedSports()
                    if (reusable == null && index.channels.isNotEmpty()) {
                        store.catalogProjection.scheduleFailoverIndexPrewarm(index)
                    }
                }
            }
            val prioritySummaryIds = HashSet<String>(state.favoriteChannelIds).apply {
                state.multiView.tileChannels.forEach { add(it.channelId) }
                if (state.singlePlayer.activeChannelId.isNotEmpty()) add(state.singlePlayer.activeChannelId)
            }
            val recentSummaryIds = state.recentChannelIds.toSet()
            val firstVisibleBucket = state.selectedBucket?.takeIf { it.isNotBlank() }
                ?: state.buckets.firstOrNull { it.isNotBlank() }
                ?: state.visibleChannels.firstOrNull()?.bucket?.takeIf { it.isNotBlank() }
            val safeChPrefs = store.parentalSession.sanitizeChannelPrefsForParental(state.channelPrefs, effParent)
            // Capture before suspending for guide IDs. A sync can commit during
            // this read and must still invalidate the initial (possibly empty) map.
            var revision = SyncRepository.epgRevision.value
            var resolvedEffectiveIds = ensureEffectiveGuideIds(state, safeChPrefs, enabledSources)
            fun buildEpgChannels(effIds: Map<String, String>): List<ChannelEntity> =
                state.visibleChannels.filterTo(ArrayList(state.visibleChannels.size)) { ch ->
                    ch.tvgIdLower.isNotEmpty() ||
                        !effIds[ch.channelId].isNullOrEmpty() ||
                        !safeChPrefs[ch.channelId]?.customEpgTvgId.isNullOrBlank()
                }.also { list ->
                    val seen = list.mapTo(HashSet(list.size)) { it.channelId }
                    for (ch in state.allEnabledChannels) {
                        if (ch.channelId in prioritySummaryIds && ch.channelId !in seen &&
                            (ch.tvgIdLower.isNotEmpty() ||
                                !effIds[ch.channelId].isNullOrEmpty() ||
                                !safeChPrefs[ch.channelId]?.customEpgTvgId.isNullOrBlank())
                        ) {
                            list.add(ch)
                            seen.add(ch.channelId)
                        }
                    }
                }
            var epgChannels = buildEpgChannels(resolvedEffectiveIds)
            var epgChannelIdSet = epgChannels.mapTo(HashSet(epgChannels.size)) { it.channelId }
            val sourcesSig = enabledSources.fold(1) { acc, s ->
                31 * acc + (s.id.hashCode() * 31 + s.epgOffsetMinutes) * 31 + s.priority
            }
            val policy = state.activeProfile.id to effParent
            val mappingSig = 31 * state.guideMappingRevision + guidePrefs(safeChPrefs).hashCode()
            val customTvgLowerByChannelId = HashMap<String, String>().apply {
                for ((id, pref) in safeChPrefs) {
                    val custom = pref.customEpgTvgId.trim().lowercase()
                    if (custom.isNotEmpty()) put(id, custom)
                }
            }
            // Section 9 Fix 2: Precompute channel signatures ONCE outside summaryCacheLock whenever
            // the channel list or effective guide-mapping snapshot changes for O(1) lookups under lock.
            fun buildChannelSigMap(
                channels: List<ChannelEntity>,
                effIds: Map<String, String>,
            ): Map<String, String> = HashMap<String, String>((channels.size * 4) / 3 + 1).apply {
                for (ch in channels) {
                    val pref = safeChPrefs[ch.channelId]
                    val effTvg = customTvgLowerByChannelId[ch.channelId]
                        ?: effIds[ch.channelId]?.takeIf { it.isNotEmpty() }
                        ?: ch.tvgIdLower
                    val offMin = (pref?.epgOffsetMinutes ?: 0) + ch.tvgShiftMinutes
                    put(ch.channelId, "$effTvg\u0000${ch.sourceId}\u0000$offMin")
                }
            }
            fun buildChannelIdsByEffectiveTvg(
                channels: List<ChannelEntity>,
                effIds: Map<String, String>,
            ): Map<String, List<String>> = HashMap<String, MutableList<String>>().apply {
                for (ch in channels) {
                    val effTvg = customTvgLowerByChannelId[ch.channelId]
                        ?: effIds[ch.channelId]?.takeIf { it.isNotEmpty() }
                        ?: ch.tvgIdLower
                    if (effTvg.isNotEmpty()) {
                        getOrPut(effTvg) { ArrayList(2) }.add(ch.channelId)
                    }
                }
            }
            var sigByChannelId: Map<String, String> = buildChannelSigMap(epgChannels, resolvedEffectiveIds)
            var channelIdsByEffectiveTvg: Map<String, List<String>> = buildChannelIdsByEffectiveTvg(epgChannels, resolvedEffectiveIds)
            var handledNarrowSignal = narrowInvalidationSignal.value
            var sweepQueriedTvgs = 0
            var sweepLoadedRows = 0
            var sweepFollowEvals = 0
            synchronized(summaryCacheLock) {
                val hardInvalidation = enabledSources.isEmpty() ||
                    cachedSummaryPolicy != policy ||
                    cachedSummarySourcesSig != sourcesSig ||
                    cachedSummaryMappingSig != mappingSig
                if (hardInvalidation) {
                    cachedSummaryPolicy = policy
                    cachedSummarySourcesSig = sourcesSig
                    cachedSummaryMappingSig = mappingSig
                    cachedSummaryByChannelId.clear()
                    cachedSummaryRefreshAt.clear()
                    cachedSummaryChannelSig.clear()
                    cachedSummaryEpgRev = revision
                } else if (cachedSummaryEpgRev != revision) {
                    // Section 9 Fix 1: Preserve warm cachedSummaryByChannelId across epgRevision bumps;
                    // only clear refreshAt & channelSig so entries refresh lazily/in-order without blanking.
                    cachedSummaryRefreshAt.clear()
                    cachedSummaryChannelSig.clear()
                    cachedSummaryEpgRev = revision
                }
            }
            var lastFollowEvaluation = Long.MIN_VALUE
            var lastFollowRevision = Long.MIN_VALUE
            var lastSummaryClock = Long.MIN_VALUE
            var nextEventRefresh = 0L
            var deferredSportsSweepDueAtMs = Long.MIN_VALUE
            val sportsChannels = state.visibleChannels.filter(ProviderEvents::candidate)
            val sportsChannelIdSet = sportsChannels.mapTo(HashSet(sportsChannels.size)) { it.channelId }
            val maxSrcOff = enabledSources.maxOfOrNull { abs(it.epgOffsetMinutes) } ?: 0

            suspend fun pauseWhileZapping() {
                var waits = 0
                while (waits < MAX_ZAP_PAUSE_ITERATIONS && store.singlePlayback.isZappingRecently()) {
                    ensureActive()
                    delay(ZAP_PAUSE_POLL_MS)
                    waits++
                }
            }

            suspend fun runSummaryBatch(
                batch: List<ChannelEntity>,
                nowSec: Long,
                horizonSec: Long,
                isFastPass: Boolean,
                fastNeedsHorizonFill: MutableList<ChannelEntity>?,
            ) {
                val rows = resolveWindow(
                    channels = batch,
                    windowStartSec = nowSec,
                    windowEndSec = nowSec + horizonSec,
                    sourcesByIdOverride = allSourcesById,
                    maxSrcOffOverride = maxSrcOff,
                    slim = true,
                    onChunkQueried = { tvgCount, rowCount ->
                        sweepQueriedTvgs += tvgCount
                        sweepLoadedRows += rowCount
                    },
                )
                synchronized(summaryCacheLock) {
                    if (cachedSummaryEpgRev == revision && cachedSummaryPolicy == policy &&
                        cachedSummarySourcesSig == sourcesSig && cachedSummaryMappingSig == mappingSig
                    ) {
                        for (ch in batch) {
                            val (cur, nxt) = EpgSelectionPolicy.selectCurrentAndNext(rows[ch.channelId].orEmpty(), nowSec)
                            val slimPair = listOfNotNull(cur, nxt)
                            if (slimPair.isEmpty()) {
                                cachedSummaryByChannelId.remove(ch.channelId)
                            } else {
                                cachedSummaryByChannelId[ch.channelId] = slimPair
                            }
                            if (isFastPass && nxt == null) {
                                // Leave refreshAt due until the full 18 h horizon pass checks beyond 3 h.
                                fastNeedsHorizonFill?.add(ch)
                            } else {
                                val boundary = cur?.endEpochSec ?: nxt?.startEpochSec ?: Long.MAX_VALUE
                                val rawNext = if (nxt == null) minOf(nowSec + 3600L, boundary) else boundary
                                cachedSummaryRefreshAt[ch.channelId] = if (rawNext == Long.MAX_VALUE) {
                                    Long.MAX_VALUE
                                } else {
                                    rawNext.coerceAtLeast(nowSec + MIN_BOUNDARY_STEP_SEC)
                                }
                                sigByChannelId[ch.channelId]?.let { sig ->
                                    cachedSummaryChannelSig[ch.channelId] = sig
                                }
                            }
                        }
                    }
                }
            }

            fun filterForParent(programs: List<EpgProgramEntity>): List<EpgProgramEntity> =
                if (effParent.restricted &&
                    programs.any { !ParentalGate.allowsEpgProgramRating(it.contentRating, effParent) }
                ) {
                    programs.filter { ParentalGate.allowsEpgProgramRating(it.contentRating, effParent) }
                } else {
                    programs
                }

            /** Single-pass merge from [cachedSummaryByChannelId] + preserved [prior] entries (DATA-4). */
            fun buildMergedSummaries(
                prior: Map<String, List<EpgProgramEntity>>,
                nowSec: Long,
            ): Map<String, List<EpgProgramEntity>> {
                val enabledById = store.catalogProjection.enabledChannelsById
                val summaries = synchronized(summaryCacheLock) {
                    val est = minOf(cachedSummaryByChannelId.size, epgChannels.size) + 16
                    HashMap<String, List<EpgProgramEntity>>((est * 4) / 3 + 1).also { out ->
                        for (ch in epgChannels) {
                            val progs = cachedSummaryByChannelId[ch.channelId]
                            if (!progs.isNullOrEmpty()) out[ch.channelId] = progs
                        }
                    }
                }
                var changed = false
                if (effParent.restricted) {
                    for (entry in summaries.entries) {
                        val filtered = filterForParent(entry.value)
                        if (filtered !== entry.value) entry.setValue(filtered)
                        if (!changed && prior[entry.key] != filtered) changed = true
                    }
                } else {
                    for ((id, progs) in summaries) {
                        if (prior[id] != progs) {
                            changed = true
                            break
                        }
                    }
                }
                for ((id, programs) in prior) {
                    if (id !in epgChannelIdSet && id in enabledById && programs.any { it.endEpochSec > nowSec }) {
                        val filtered = filterForParent(programs)
                        summaries[id] = filtered
                        if (!changed && filtered !== programs) changed = true
                    }
                }
                return if (!changed && summaries.size == prior.size) prior else summaries
            }

            /** Null means another writer replaced the map after [prior] was read, so merge again. */
            suspend fun tryPublishSummaries(
                nowSec: Long,
                mergeUnderLock: Boolean,
            ): Boolean? {
                val prior = store.uiStateHolder.value.epgByChannelId
                val merged = buildMergedSummaries(prior, nowSec)
                val enabledById = store.catalogProjection.enabledChannelsById
                return withContext(store.mainImmediate) {
                    var outcome: Boolean? = false
                    store.uiStateHolder.update { cur ->
                        if (epgIndexGen.get() != expectedEpgGen || !cur.isHostWindowVisible ||
                            cur.activeProfile.id != state.activeProfile.id || cur.effectiveParentRules != effParent
                        ) {
                            outcome = false
                            return@update cur
                        }
                        val filteredSummaries = when {
                            cur.epgByChannelId === prior -> merged
                            mergeUnderLock -> buildMergedSummaries(cur.epgByChannelId, nowSec)
                            else -> {
                                outcome = null
                                return@update cur
                            }
                        }
                        outcome = true
                        val updatedSp = if (cur.singlePlayer.isSinglePlayerOpen && cur.singlePlayer.isLiveStream) {
                            val chId = cur.singlePlayer.activeChannelId
                            val ch = enabledById[chId]
                            val nowProg = EpgSelectionPolicy.selectCurrentAndNext(filteredSummaries[chId].orEmpty(), nowSec).first
                            val canStartOver = ch != null && ch.hasCatchup && nowProg != null &&
                                StreamUrlResolver.isCatchupAvailable(ch, nowProg, nowSec) &&
                                !(cur.effectiveParentRules.restricted && cur.effectiveParentRules.lockReplays)
                            cur.singlePlayer.copy(
                                subtitle = nowProg?.title.orEmpty(),
                                currentProgramTitle = nowProg?.title.orEmpty(),
                                currentProgramStartSec = nowProg?.startEpochSec ?: 0L,
                                currentProgramProviderStartSec = nowProg?.providerStartEpochSec(),
                                currentProgramEndSec = nowProg?.endEpochSec ?: 0L,
                                canStartOverCurrentProgram = canStartOver,
                            )
                        } else {
                            cur.singlePlayer
                        }
                        cur.copy(epgByChannelId = filteredSummaries, epgSummaryEpochSec = nowSec, singlePlayer = updatedSp)
                    }
                    if (outcome != true) return@withContext outcome
                    if (effParent.restricted) store.singlePlayback.checkActiveBroadcastRatings()
                    // Rule edits have their own observer. A guide boundary alone must not
                    // schedule another seven-day scan every few seconds.
                    if (revision != lastFollowRevision || nowSec < lastFollowEvaluation || nowSec - lastFollowEvaluation >= 300L) {
                        lastFollowEvaluation = nowSec
                        lastFollowRevision = revision
                        sweepFollowEvals += 1
                        recordFollowEvaluationTelemetry()
                        store.uxPersonalization.evaluateFollowedProgrammesAsync()
                    }
                    outcome
                }
            }

            suspend fun publishSummarySnapshot(nowSec: Long): Boolean {
                for (attempt in 1..SUMMARY_PUBLISH_ATTEMPTS) {
                    // Merging off-main avoids jank. The last attempt merges under the update lock,
                    // where a concurrent short-guide write cannot make it lose again.
                    val outcome = tryPublishSummaries(nowSec, mergeUnderLock = attempt == SUMMARY_PUBLISH_ATTEMPTS)
                    if (outcome != null) return outcome
                }
                return false
            }

            fun recordRebuildResult(published: Boolean) {
                lastCompletedRebuildKey = if (published) currentRebuildKey.copy(epgRev = revision) else null
                lastCompletedRebuildAtMs = store.storePlatform.currentTimeMs()
            }

            var publishedInitialForRebuild = false
            while (true) {
                val sweepStartElapsedMs = store.storePlatform.elapsedRealtimeMs()
                sweepQueriedTvgs = 0
                sweepLoadedRows = 0
                sweepFollowEvals = 0
                var sweepWasNarrow = false
                var narrowNoOpWake = false
                var forceFollowEvalOnNarrow = false

                val published = SyncRepository.epgRevision.value
                val preCheckNarrowSignal = narrowInvalidationSignal.value
                if (published != revision || preCheckNarrowSignal != handledNarrowSignal) {
                    // C-M11: Read narrowInvalidationSignal inside the lock while draining so a concurrent
                    // notification can never leave handledNarrowSignal behind and trigger a spurious full rebuild.
                    val (changedTvgs, forceFull, currentNarrowSignal) = synchronized(narrowInvalidationLock) {
                        val copy = HashSet(pendingChangedTvgIds)
                        val full = pendingFullRefreshRequested
                        pendingChangedTvgIds.clear()
                        pendingFullRefreshRequested = false
                        Triple(copy, full, narrowInvalidationSignal.value)
                    }
                    val revisionChanged = published != revision
                    revision = published
                    handledNarrowSignal = currentNarrowSignal
                    val latestState = store.uiStateHolder.value
                    val sameScope = latestState.activeProfile.id == state.activeProfile.id &&
                        latestState.effectiveParentRules == effParent &&
                        latestState.catalogRevision == state.catalogRevision
                    // C-H5: Never swallow a concurrent full epgRevision bump via the narrow path.
                    val canUseNarrow = !revisionChanged &&
                        !forceFull &&
                        changedTvgs.isNotEmpty() &&
                        sameScope &&
                        epgChannels.isNotEmpty() &&
                        synchronized(summaryCacheLock) {
                            cachedSummaryPolicy == policy &&
                                cachedSummarySourcesSig == sourcesSig &&
                                cachedSummaryMappingSig == mappingSig &&
                                cachedSummaryChannelSig.isNotEmpty()
                        }
                    if (canUseNarrow) {
                        // Section 8: Narrow invalidation — keep warm summaries, signatures, and refresh
                        // deadlines intact for all unaffected stations and re-query ONLY changed tvgIdLowers.
                        sweepWasNarrow = true
                        val affectedChannelIds = HashSet<String>()
                        for (tvg in changedTvgs) {
                            channelIdsByEffectiveTvg[tvg]?.let { affectedChannelIds.addAll(it) }
                        }
                        synchronized(summaryCacheLock) {
                            for (chId in affectedChannelIds) {
                                cachedSummaryRefreshAt.remove(chId)
                            }
                            cachedSummaryEpgRev = revision
                        }
                        val hasAffectedFollow = affectedChannelIds.isNotEmpty() &&
                            latestState.followedProgrammes.any { rule ->
                                !rule.deleted && (rule.channelId.isNullOrBlank() || rule.channelId in affectedChannelIds)
                            }
                        if (!hasAffectedFollow) {
                            lastFollowRevision = revision
                        } else {
                            // Ensure follow evaluation runs on this narrow update even if revision didn't bump.
                            forceFollowEvalOnNarrow = true
                        }
                        if (affectedChannelIds.any { it in sportsChannelIdSet }) {
                            nextEventRefresh = 0L
                            deferredSportsSweepDueAtMs = Long.MIN_VALUE
                        }
                        if (affectedChannelIds.isEmpty()) {
                            narrowNoOpWake = true
                        }
                    } else {
                        invalidateEffectiveGuideIdsCache()
                        val stateForResolve = if (sameScope) latestState else state
                        resolvedEffectiveIds = ensureEffectiveGuideIds(
                            state = stateForResolve,
                            safeChPrefs = safeChPrefs,
                            enabledSources = enabledSources,
                            forceRefresh = true,
                        )
                        ensureActive()
                        if (epgIndexGen.get() != expectedEpgGen) break
                        epgChannels = buildEpgChannels(resolvedEffectiveIds)
                        epgChannelIdSet = epgChannels.mapTo(HashSet(epgChannels.size)) { it.channelId }
                        sigByChannelId = buildChannelSigMap(epgChannels, resolvedEffectiveIds)
                        channelIdsByEffectiveTvg = buildChannelIdsByEffectiveTvg(epgChannels, resolvedEffectiveIds)
                        synchronized(summaryCacheLock) {
                            // Section 9 Fix 1: Keep cachedSummaryByChannelId warm during the refresh sweep;
                            // dropped channel IDs are purged only once the sweep completes.
                            if (cachedSummaryPolicy == policy &&
                                cachedSummarySourcesSig == sourcesSig &&
                                cachedSummaryMappingSig == mappingSig
                            ) {
                                cachedSummaryRefreshAt.clear()
                                cachedSummaryChannelSig.clear()
                                cachedSummaryEpgRev = revision
                            } else {
                                cachedSummaryPolicy = policy
                                cachedSummarySourcesSig = sourcesSig
                                cachedSummaryMappingSig = mappingSig
                                cachedSummaryByChannelId.clear()
                                cachedSummaryRefreshAt.clear()
                                cachedSummaryChannelSig.clear()
                                cachedSummaryEpgRev = revision
                            }
                        }
                        lastSummaryClock = Long.MIN_VALUE
                        nextEventRefresh = 0L
                        deferredSportsSweepDueAtMs = Long.MIN_VALUE
                        publishedInitialForRebuild = false
                    }
                }
                val now = store.storePlatform.currentTimeMs() / 1000L
                val clockMovedBack = now < lastSummaryClock
                lastSummaryClock = now
                if (forceFollowEvalOnNarrow) {
                    lastFollowRevision = Long.MIN_VALUE
                }
                val dueChannels = synchronized(summaryCacheLock) {
                    epgChannels.filter { ch ->
                        clockMovedBack ||
                            cachedSummaryChannelSig[ch.channelId] != sigByChannelId[ch.channelId] ||
                            (cachedSummaryRefreshAt[ch.channelId] ?: Long.MIN_VALUE) <= now
                    }
                }
                if (dueChannels.isNotEmpty()) {
                    // A4: Prioritize favorites, active player/tiles, recents, and first visible bucket
                    // over a fast 3 h window before filling the full 18 h horizon, yielding while zapping.
                    val partition = partitionPrioritySummaryChannels(
                        dueChannels = dueChannels,
                        priorityIds = prioritySummaryIds,
                        recentIds = recentSummaryIds,
                        firstBucket = firstVisibleBucket,
                    )
                    val useFastWindowFirst = partition.fastChannels.isNotEmpty() &&
                        (partition.restChannels.isNotEmpty() || partition.fastChannels.size > SUMMARY_CHUNK_SIZE)
                    val fastNeedsHorizonFill = ArrayList<ChannelEntity>()
                    if (useFastWindowFirst) {
                        val fastChunks = partition.fastChannels.chunked(SUMMARY_CHUNK_SIZE)
                        for ((chunkIdx, batch) in fastChunks.withIndex()) {
                            ensureActive()
                            if (chunkIdx > 0) pauseWhileZapping()
                            runSummaryBatch(
                                batch = batch,
                                nowSec = now,
                                horizonSec = FAST_SUMMARY_HORIZON_SEC,
                                isFastPass = true,
                                fastNeedsHorizonFill = fastNeedsHorizonFill,
                            )
                            if (chunkIdx == 0 && (fastChunks.size > 1 || partition.restChannels.isNotEmpty() || fastNeedsHorizonFill.isNotEmpty())) {
                                publishSummarySnapshot(now)
                                publishedInitialForRebuild = true
                            }
                            if (chunkIdx < fastChunks.lastIndex) {
                                yield()
                            }
                        }
                        if (fastChunks.size > 1 && (partition.restChannels.isNotEmpty() || fastNeedsHorizonFill.isNotEmpty())) {
                            publishSummarySnapshot(now)
                            publishedInitialForRebuild = true
                        }
                    }
                    val horizonDue = when {
                        !useFastWindowFirst -> if (partition.fastChannels.isEmpty()) dueChannels else partition.fastChannels + partition.restChannels
                        fastNeedsHorizonFill.isEmpty() -> partition.restChannels
                        else -> fastNeedsHorizonFill + partition.restChannels
                    }
                    if (horizonDue.isNotEmpty()) {
                        val horizonChunks = horizonDue.chunked(SUMMARY_CHUNK_SIZE)
                        for ((chunkIdx, batch) in horizonChunks.withIndex()) {
                            ensureActive()
                            if (useFastWindowFirst || chunkIdx > 0) pauseWhileZapping()
                            runSummaryBatch(
                                batch = batch,
                                nowSec = now,
                                horizonSec = GuideSummaryCache.SEARCH_HORIZON,
                                isFastPass = false,
                                fastNeedsHorizonFill = null,
                            )
                            if (!useFastWindowFirst && chunkIdx == 0 && horizonChunks.size > 1 && prioritySummaryIds.isNotEmpty()) {
                                publishSummarySnapshot(now)
                                publishedInitialForRebuild = true
                            }
                            if (chunkIdx < horizonChunks.lastIndex) {
                                yield()
                            }
                        }
                    }
                    // Section 9 Fix 1: Purge dropped channel IDs only after the refresh sweep completes.
                    synchronized(summaryCacheLock) {
                        if (cachedSummaryEpgRev == revision && cachedSummaryPolicy == policy &&
                            cachedSummarySourcesSig == sourcesSig && cachedSummaryMappingSig == mappingSig
                        ) {
                            cachedSummaryByChannelId.keys.retainAll(epgChannelIdSet)
                            cachedSummaryRefreshAt.keys.retainAll(epgChannelIdSet)
                            cachedSummaryChannelSig.keys.retainAll(epgChannelIdSet)
                        }
                    }
                    publishedInitialForRebuild = publishSummarySnapshot(now)
                    recordRebuildResult(publishedInitialForRebuild)
                    publishSweepTelemetry(
                        affectedChannelsCount = dueChannels.size,
                        queriedTvgIdCount = sweepQueriedTvgs,
                        loadedProgramRows = sweepLoadedRows,
                        followEvaluations = sweepFollowEvals,
                        refreshDurationMs = store.storePlatform.elapsedRealtimeMs() - sweepStartElapsedMs,
                        wasNarrowInvalidation = sweepWasNarrow,
                    )
                } else if (!publishedInitialForRebuild) {
                    synchronized(summaryCacheLock) {
                        if (cachedSummaryEpgRev == revision && cachedSummaryPolicy == policy &&
                            cachedSummarySourcesSig == sourcesSig && cachedSummaryMappingSig == mappingSig
                        ) {
                            cachedSummaryByChannelId.keys.retainAll(epgChannelIdSet)
                            cachedSummaryRefreshAt.keys.retainAll(epgChannelIdSet)
                            cachedSummaryChannelSig.keys.retainAll(epgChannelIdSet)
                        }
                    }
                    publishedInitialForRebuild = isFreshForegroundReturn || publishSummarySnapshot(now)
                    recordRebuildResult(publishedInitialForRebuild)
                    publishSweepTelemetry(
                        affectedChannelsCount = 0,
                        queriedTvgIdCount = sweepQueriedTvgs,
                        loadedProgramRows = sweepLoadedRows,
                        followEvaluations = sweepFollowEvals,
                        refreshDurationMs = store.storePlatform.elapsedRealtimeMs() - sweepStartElapsedMs,
                        wasNarrowInvalidation = sweepWasNarrow,
                    )
                } else if (narrowNoOpWake) {
                    publishSweepTelemetry(
                        affectedChannelsCount = 0,
                        queriedTvgIdCount = 0,
                        loadedProgramRows = 0,
                        followEvaluations = 0,
                        refreshDurationMs = store.storePlatform.elapsedRealtimeMs() - sweepStartElapsedMs,
                        wasNarrowInvalidation = true,
                    )
                }
                var sportsWaitMs: Long? = null
                if (now >= nextEventRefresh) {
                    val (usePastCache, useFutureCache) = synchronized(pastEventsCacheLock) {
                        if (eventsScope != currentRebuildKey || cachedPastEventsEpgRev != revision || cachedPastEventsSourcesSig != sourcesSig) {
                            eventsScope = currentRebuildKey
                            cachedPastEventsByChannelId.clear()
                            cachedFutureEventsByChannelId.clear()
                            cachedPastEventsEpgRev = revision
                            cachedPastEventsSourcesSig = sourcesSig
                            cachedPastEventsReady = false
                            cachedFutureEventsReady = false
                            cachedFutureEventsFetchedAtSec = Long.MIN_VALUE
                            cachedFutureEventsWindowEndSec = Long.MIN_VALUE
                        }
                        val futureFresh = cachedFutureEventsReady &&
                            now >= cachedFutureEventsFetchedAtSec &&
                            (now - cachedFutureEventsFetchedAtSec) < 3_600L &&
                            now + 21_600L <= cachedFutureEventsWindowEndSec
                        cachedPastEventsReady to futureFresh
                    }
                    // A4: Defer the cold 14-day past + 1-day future full-row sports sweep until after
                    // initial guide hydration + a short grace period (cancelled on shutdown/profile change).
                    if (sportsChannels.isNotEmpty() && !usePastCache) {
                        val nowElapsed = store.storePlatform.elapsedRealtimeMs()
                        if (deferredSportsSweepDueAtMs == Long.MIN_VALUE) {
                            deferredSportsSweepDueAtMs = nowElapsed + SPORTS_SWEEP_GRACE_MS
                        }
                        val remaining = deferredSportsSweepDueAtMs - nowElapsed
                        if (remaining in 1L..SPORTS_SWEEP_GRACE_MS) {
                            sportsWaitMs = remaining
                        }
                    }
                    if (sportsWaitMs == null) {
                        val programs = mutableMapOf<String, List<EpgProgramEntity>>()
                        if (usePastCache && useFutureCache) {
                            for ((days, members) in sportsChannels.groupBy { replayDays(it) }) {
                                val pastCutoffSec = now - days * 86_400L
                                for (ch in members) {
                                    val channelId = ch.channelId
                                    val mergedForChannel = synchronized(pastEventsCacheLock) {
                                        val pastList = if (days > 0) {
                                            cachedPastEventsByChannelId[channelId].orEmpty().filter { it.endEpochSec >= pastCutoffSec }
                                        } else {
                                            emptyList()
                                        }
                                        val futureList = cachedFutureEventsByChannelId[channelId].orEmpty().filter { it.endEpochSec >= now }
                                        if (pastList.isEmpty() && futureList.isEmpty()) {
                                            emptyList()
                                        } else {
                                            val byKey = LinkedHashMap<Pair<Long, Long>, EpgProgramEntity>(pastList.size + futureList.size)
                                            for (p in pastList) byKey[p.startEpochSec to p.endEpochSec] = p
                                            for (p in futureList) byKey[p.startEpochSec to p.endEpochSec] = p
                                            byKey.values.toList()
                                        }
                                    }
                                    if (mergedForChannel.isNotEmpty()) programs[channelId] = mergedForChannel
                                }
                            }
                        } else {
                            val futureWindowEndSec = now + 86_400L
                            val nextFutureMap = HashMap<String, List<EpgProgramEntity>>()
                            for ((days, members) in sportsChannels.groupBy { replayDays(it) }) {
                                val pastCutoffSec = now - days * 86_400L
                                val queryStartSec = if (usePastCache || days == 0) now else pastCutoffSec
                                for (chunk in members.chunked(160)) {
                                    ensureActive()
                                    pauseWhileZapping()
                                    val queried = queryChannelPrograms(
                                        chunk,
                                        queryStartSec,
                                        futureWindowEndSec,
                                        sourcesByIdOverride = allSourcesById,
                                        maxSrcOffOverride = maxSrcOff,
                                    )
                                    for (ch in chunk) {
                                        val channelId = ch.channelId
                                        val freshRelevant = queried[channelId].orEmpty().filter {
                                            now in it.startEpochSec until it.endEpochSec ||
                                                SmartChannelMapper.isNamedProviderEvent(it.title) ||
                                                SmartChannelMapper.isNamedProviderEvent(it.subtitle)
                                        }
                                        if (freshRelevant.isNotEmpty()) {
                                            nextFutureMap[channelId] = freshRelevant.filter { it.endEpochSec >= now }
                                        }
                                        if (days == 0) {
                                            if (freshRelevant.isNotEmpty()) programs[channelId] = freshRelevant
                                        } else {
                                            val mergedForChannel = synchronized(pastEventsCacheLock) {
                                                if (eventsScope != currentRebuildKey || epgIndexGen.get() != expectedEpgGen) return@launchKeyed
                                        val prevCached = if (usePastCache) {
                                                    cachedPastEventsByChannelId[channelId].orEmpty()
                                                        .filter { it.endEpochSec >= pastCutoffSec }
                                                } else {
                                                    emptyList()
                                                }
                                                val byKey = LinkedHashMap<Pair<Long, Long>, EpgProgramEntity>(prevCached.size + freshRelevant.size)
                                                for (p in prevCached) byKey[p.startEpochSec to p.endEpochSec] = p
                                                for (p in freshRelevant) byKey[p.startEpochSec to p.endEpochSec] = p
                                                val combined = byKey.values.toList()
                                                val toCache = combined.filter {
                                                    SmartChannelMapper.isNamedProviderEvent(it.title) ||
                                                        SmartChannelMapper.isNamedProviderEvent(it.subtitle)
                                                }
                                                if (toCache.isEmpty()) {
                                                    cachedPastEventsByChannelId.remove(channelId)
                                                } else {
                                                    cachedPastEventsByChannelId[channelId] = toCache
                                                }
                                                combined
                                            }
                                            if (mergedForChannel.isNotEmpty()) programs[channelId] = mergedForChannel
                                        }
                                    }
                                }
                            }
                            synchronized(pastEventsCacheLock) {
                                if (eventsScope == currentRebuildKey && cachedPastEventsEpgRev == revision && cachedPastEventsSourcesSig == sourcesSig) {
                                    cachedPastEventsReady = true
                                    cachedFutureEventsByChannelId.clear()
                                    cachedFutureEventsByChannelId.putAll(nextFutureMap)
                                    cachedFutureEventsFetchedAtSec = now
                                    cachedFutureEventsWindowEndSec = futureWindowEndSec
                                    cachedFutureEventsReady = true
                                }
                            }
                        }
                        val allowedPrograms = if (!effParent.restricted) programs else programs.mapValues { (_, rows) ->
                            rows.filter { com.dialbird.app.data.config.ParentalGate.allowsEpgProgramRating(it.contentRating, effParent) }
                        }
                        val listings = ProviderEvents.discover(sportsChannels, allowedPrograms, now)
                        withContext(store.mainImmediate) {
                            if (epgIndexGen.get() == expectedEpgGen &&
                                store.uiStateHolder.value.activeProfile.id == state.activeProfile.id &&
                                store.uiStateHolder.value.effectiveParentRules == effParent
                            ) {
                                store.uiStateHolder.update {
                                    if (it.activeProfile == state.activeProfile &&
                                        it.effectiveParentRules == effParent && it.catalogRevision == state.catalogRevision
                                    ) it.copy(providerEvents = listings) else it
                                }
                            }
                        }
                        deferredSportsSweepDueAtMs = Long.MIN_VALUE
                        nextEventRefresh = now + 300L
                    }
                }
                if (epgChannels.isEmpty() && sportsChannels.isEmpty()) break
                val nowAfter = store.storePlatform.currentTimeMs() / 1000L
                val nextSummaryTarget = synchronized(summaryCacheLock) {
                    epgChannels.minOfOrNull { cachedSummaryRefreshAt[it.channelId] ?: Long.MAX_VALUE } ?: Long.MAX_VALUE
                }
                val waitSec = if (nextSummaryTarget <= nowAfter) {
                    1L
                } else if (nowAfter <= 0L && nextSummaryTarget > Long.MAX_VALUE + nowAfter) {
                    60L
                } else {
                    (nextSummaryTarget - nowAfter).coerceIn(1L, 60L)
                }
                val summaryWaitMs = (waitSec * 1_000L).coerceAtLeast(MIN_EPG_REFRESH_POLL_MS)
                val waitMs = if (sportsWaitMs != null) {
                    minOf(summaryWaitMs, sportsWaitMs.coerceAtLeast(50L))
                } else {
                    summaryWaitMs
                }
                withTimeoutOrNull(waitMs) {
                    combine(
                        SyncRepository.epgRevision,
                        narrowInvalidationSignal,
                    ) { rev, sig -> rev != revision || sig != handledNarrowSignal }.first { it }
                }
            }
        }
    }

    /**
     * Only the fields that change guide mapping or channel visibility. Decoder, engine, audio and
     * backup edits do not start a rebuild, so they must not make a running one look outdated.
     */
    private fun guidePrefs(prefs: Map<String, ChannelPrefEntity>): Map<String, ChannelPrefEntity> {
        val out = HashMap<String, ChannelPrefEntity>()
        for ((id, pref) in prefs) {
            val guideOnly = ChannelPrefEntity(
                channelId = pref.channelId,
                hidden = pref.hidden,
                customEpgTvgId = pref.customEpgTvgId,
                epgOffsetMinutes = pref.epgOffsetMinutes,
                customSortOrder = pref.customSortOrder,
                customTitle = pref.customTitle,
                customGroup = pref.customGroup,
            )
            if (!guideOnly.isDefault()) out[id] = guideOnly
        }
        return out
    }

    private fun replayDays(channel: ChannelEntity, cap: Int = 14): Int = when {
        !channel.hasCatchup -> 0
        channel.catchupDays <= 0 -> cap
        else -> channel.catchupDays.coerceAtMost(cap)
    }

    suspend fun loadProgramsForWindow(
        channels: List<ChannelEntity>,
        windowStartSec: Long,
        windowEndSec: Long,
    ): Map<String, List<EpgProgramEntity>> = withContext(store.ioDispatcher) {
        queryChannelPrograms(channels, windowStartSec, windowEndSec)
    }

    /** Use the same offsets and source selection as the guide, before it hides restricted rows. */
    suspend fun allowsCurrentBroadcast(channel: ChannelEntity): Boolean {
        val rules = store.uiStateHolder.value.effectiveParentRules
        if (!rules.restricted) return true
        return withContext(store.ioDispatcher) {
            val now = store.storePlatform.currentTimeMs() / 1000L
            val current = resolveWindow(listOf(channel), now, now + 1, ratingCheck = true)[channel.channelId].orEmpty()
            current.all { com.dialbird.app.data.config.ParentalGate.allowsEpgProgramRating(it.contentRating, rules) }
        }
    }

    /**
     * Strictest guide rating of what [channel] broadcast in [startSec, endSec), before restricted rows are hidden.
     * Blank when the guide has no rating for that time. [providerStartSec] also matches a programme by its original
     * start, for saved positions that do not include the guide's display offset.
     */
    suspend fun strictestBroadcastRating(
        channel: ChannelEntity,
        startSec: Long,
        endSec: Long,
        providerStartSec: Long? = null,
    ): String = withContext(store.ioDispatcher) {
        val padSec = if (providerStartSec == null) 0L else 86_400L
        val rows = resolveWindow(listOf(channel), startSec - padSec, endSec + padSec, ratingCheck = true)[channel.channelId].orEmpty()
        com.dialbird.app.data.config.ParentalGate.strictestRating(
            rows.filter {
                (it.startEpochSec < endSec && it.endEpochSec > startSec) ||
                    (providerStartSec != null && it.providerStartEpochSec() == providerStartSec)
            }.map { it.contentRating },
        )
    }

    /**
     * Strictest guide rating of what a saved catch-up position covers, before restricted rows are hidden. A manual
     * archive can run through several programmes. Blank when the guide has no rating for that time.
     */
    suspend fun savedCatchupRating(
        channel: ChannelEntity,
        providerStartSec: Long,
        durationSec: Long,
    ): String = withContext(store.ioDispatcher) {
        // A recording padded by a few minutes must not take the next programme's rating.
        val endSec = providerStartSec + (durationSec - 300L).coerceAtLeast(60L)
        val rows = resolveWindow(
            listOf(channel), providerStartSec - 86_400L, endSec + 86_400L, ratingCheck = true,
        )[channel.channelId].orEmpty()
        com.dialbird.app.data.config.ParentalGate.strictestRating(
            rows.filter { it.providerStartEpochSec() < endSec && it.providerEndEpochSec() > providerStartSec }.map { it.contentRating },
        )
    }

    suspend fun queryChannelPrograms(
        channels: List<ChannelEntity>,
        windowStartSec: Long,
        windowEndSec: Long,
        sourcesByIdOverride: Map<String, PlaylistSourceEntity>? = null,
        maxSrcOffOverride: Int? = null,
        slim: Boolean = false,
        sportsMatchSlim: Boolean = false,
    ) = resolveWindow(channels, windowStartSec, windowEndSec, sourcesByIdOverride, maxSrcOffOverride, slim, sportsMatchSlim)

    private suspend fun resolveWindow(
        channels: List<ChannelEntity>,
        windowStartSec: Long,
        windowEndSec: Long,
        sourcesByIdOverride: Map<String, PlaylistSourceEntity>? = null,
        maxSrcOffOverride: Int? = null,
        slim: Boolean = false,
        sportsMatchSlim: Boolean = false,
        ratingCheck: Boolean = false,
        onChunkQueried: ((tvgCount: Int, rowCount: Int) -> Unit)? = null,
    ): Map<String, List<EpgProgramEntity>> {
        if (channels.isEmpty()) return emptyMap()
        val st = store.uiStateHolder.value
        val safeChPrefs = store.parentalSession.sanitizeChannelPrefsForParental(st.channelPrefs, st.effectiveParentRules)
        val allSourcesById = sourcesByIdOverride ?: st.sources.associateBy { it.id }
        val maxSrcOff = maxSrcOffOverride
            ?: allSourcesById.values.filter { it.enabled }.maxOfOrNull { abs(it.epgOffsetMinutes) }
            ?: 0
        var maxChOff = 0
        val tvgs = LinkedHashSet<String>(channels.size)
        val effIds = st.effectiveGuideIds
        for (ch in channels) {
            val pref = safeChPrefs[ch.channelId]
            val effTvg = pref?.customEpgTvgId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                ?: effIds[ch.channelId]?.takeIf { it.isNotEmpty() }
                ?: ch.tvgIdLower
            if (effTvg.isNotEmpty()) tvgs.add(effTvg)
            val off = abs((pref?.epgOffsetMinutes ?: 0) + ch.tvgShiftMinutes)
            if (off > maxChOff) maxChOff = off
        }
        if (tvgs.isEmpty()) return emptyMap()
        val padSec = (maxSrcOff + maxChOff) * 60L
        val allTvgs = tvgs.toList()
        val epgDao = store.db.epgProgramDao()
        suspend fun fetchChunk(chunk: List<String>): List<EpgProgramEntity> {
            val fetched = when {
                slim -> epgDao.getSlimProgramsForTvgsInWindow(
                    tvgIdsLower = chunk,
                    windowStartSec = windowStartSec - padSec,
                    windowEndSec = windowEndSec + padSec,
                )
                sportsMatchSlim -> epgDao.getSportsMatchProgramsForTvgsInWindow(
                    tvgIdsLower = chunk,
                    windowStartSec = windowStartSec - padSec,
                    windowEndSec = windowEndSec + padSec,
                )
                else -> epgDao.getProgramsForTvgsInWindow(
                    tvgIdsLower = chunk,
                    windowStartSec = windowStartSec - padSec,
                    windowEndSec = windowEndSec + padSec,
                )
            }
            recordSqlChunkTelemetry(fetched.size)
            onChunkQueried?.invoke(chunk.size, fetched.size)
            return fetched
        }
        val rows = if (allTvgs.size <= 450) {
            fetchChunk(allTvgs)
        } else {
            val acc = ArrayList<EpgProgramEntity>()
            for (chunk in allTvgs.chunked(450)) {
                acc.addAll(fetchChunk(chunk))
            }
            acc
        }
        val resolved = if (rows.isEmpty()) {
            emptyMap()
        } else {
            GuideSummaryCache.resolveProgramsByChannel(
                channels = channels,
                programs = rows,
                channelPrefs = safeChPrefs,
                sourcesById = allSourcesById,
                windowStartSec = windowStartSec,
                windowEndSec = windowEndSec,
                effectiveGuideIds = effIds,
            )
        }
        val effParent = st.effectiveParentRules
        if (ratingCheck) return resolved
        val ratingFiltered = if (!effParent.restricted) {
            resolved
        } else {
            resolved.mapValues { (_, progs) ->
                progs.filter { p -> com.dialbird.app.data.config.ParentalGate.allowsEpgProgramRating(p.contentRating, effParent) }
            }
        }
        if (!store.prefs.getBoolean(PREF_DUMMY_EPG_FALLBACK, false)) {
            return ratingFiltered
        }
        val withDummy = LinkedHashMap<String, List<EpgProgramEntity>>(channels.size)
        withDummy.putAll(ratingFiltered)
        for (ch in channels) {
            if (withDummy[ch.channelId].isNullOrEmpty() &&
                store.parentalSession.allowsChannelWithPrefs(ch, st.parent, st.channelPrefs, st.activeProfile)
            ) {
                val dummy = com.dialbird.app.data.mapping.DummyEpgGenerator.generateBlocks(
                    sourceId = ch.sourceId,
                    tvgIdLower = ch.tvgIdLower.ifBlank { ch.channelId },
                    channelTitle = ch.title,
                    windowStartEpochSec = windowStartSec,
                    windowEndEpochSec = windowEndSec,
                )
                if (dummy.isNotEmpty()) withDummy[ch.channelId] = dummy
            }
        }
        return withDummy
    }

    suspend fun loadChannelCatchupPrograms(
        channel: ChannelEntity,
        targetStartSec: Long? = null,
    ): List<EpgProgramEntity> =
        withContext(store.ioDispatcher) {
            val nowSec = store.storePlatform.currentTimeMs() / 1000L
            // M82: Match M3uStreamParser's 0..30 day catch-up window (0 means provider-managed / up to 30 days).
            val days = replayDays(channel, 30)
            val defaultStart = nowSec - (days * 86_400L) - 3600L
            val windowStart = if (targetStartSec != null && targetStartSec > 0L) {
                minOf(defaultStart, targetStartSec - 86_401L)
            } else {
                defaultStart
            }
            val windowEnd = if (targetStartSec != null && targetStartSec > 0L) {
                maxOf(nowSec + 3600L, targetStartSec + 86_401L)
            } else {
                nowSec + 3600L
            }
            queryChannelPrograms(
                channels = listOf(channel),
                windowStartSec = windowStart,
                windowEndSec = windowEnd,
            )[channel.channelId].orEmpty()
        }

    fun refreshGuideHealth() {
        if (!store.uiStateHolder.value.enabledModules.iptvLive) return
        store.jobs.launchKeyed(store.parentScope, SettingsCoordinator.JOB_GUIDE_HEALTH, store.ioDispatcher) {
            val snapshot = runSuspendCatching { store.sync.readGuideHealthSnapshot() }.getOrDefault(emptyMap())
            val st = store.uiStateHolder.value
            val enabledSources = st.sources.filter { it.enabled }
            val extraSources = runSuspendCatching { store.db.extraEpgSourceDao().getAll() }.getOrDefault(st.extraEpgSources)
            val totalPrograms = (enabledSources.sumOf { it.lastSyncEpgCount.coerceAtLeast(0) } +
                extraSources.filter { it.enabled }.sumOf { it.programCount.coerceAtLeast(0) })
                .coerceAtLeast(enabledSources.sumOf { snapshot[it.id]?.programsKept?.coerceAtLeast(0) ?: 0 })
            val summary = GuideHealthPolicy.evaluate(
                enabledSources = enabledSources,
                entriesBySourceId = snapshot,
                extraEpgSources = extraSources,
                totalVisibleChannels = st.visibleChannels.size,
                totalGuidePrograms = totalPrograms,
                isSyncing = st.isSyncing,
            )
            withContext(store.mainImmediate) {
                store.uiStateHolder.update { it.copy(guideHealth = summary, guideHealthBySource = snapshot) }
            }
        }
    }

    fun setTvGuideReplaysOnly(replaysOnly: Boolean) {
        store.uiStateHolder.update {
            it.copy(
                tvGuideReplaysOnly = replaysOnly,
                replayWindowProgramsByChannelId = if (!replaysOnly) emptyMap() else it.replayWindowProgramsByChannelId,
            )
        }
        if (replaysOnly) {
            loadReplayWindowProgramsAsync()
        } else {
            lastReplayLoadKey = null
            store.jobs.cancel(SettingsCoordinator.JOB_REPLAY_GUIDE_LOAD)
        }
    }

    fun loadReplayWindowProgramsAsync() {
        store.jobs.launchKeyed(store.parentScope, SettingsCoordinator.JOB_REPLAY_GUIDE_LOAD, store.ioDispatcher) {
            val st = store.uiStateHolder.value
            val requestedKey = replayKey(st)
            val rawCatchup = st.visibleChannels.filter { it.hasCatchup }
            if (rawCatchup.isEmpty()) {
                withContext(store.mainImmediate) {
                    publishReplayWindow(requestedKey, emptyMap())
                }
                return@launchKeyed
            }
            // M209: Prioritize favorites, use per-channel catchupDays with slim projections, and bound tail rows.
            val favs = st.favoriteChannelIds
            val ordered = if (favs.isEmpty()) {
                rawCatchup
            } else {
                val hi = ArrayList<ChannelEntity>()
                val rest = ArrayList<ChannelEntity>(rawCatchup.size)
                for (ch in rawCatchup) {
                    if (ch.channelId in favs) hi.add(ch) else rest.add(ch)
                }
                hi + rest
            }
            val nowSec = store.storePlatform.currentTimeMs() / 1000L
            val winEnd = nowSec + 1800L
            val loaded = LinkedHashMap<String, List<EpgProgramEntity>>(ordered.size)
            var totalRows = 0

            val head = ordered.take(MAX_REPLAY_PRELOAD_CHANNELS)
            for ((days, group) in head.groupBy { replayDays(it) }) {
                ensureActive()
                if (totalRows >= MAX_REPLAY_PRELOAD_ROWS) break
                val winStart = nowSec - (days * 86_400L) - 3600L
                val rowsByCh = queryChannelPrograms(group, winStart, winEnd, slim = true)
                for ((chId, rows) in rowsByCh) {
                    if (rows.isEmpty()) continue
                    val remaining = MAX_REPLAY_PRELOAD_ROWS - totalRows
                    if (remaining <= 0) break
                    val kept = if (rows.size > remaining) rows.takeLast(remaining) else rows
                    loaded[chId] = kept
                    totalRows += kept.size
                }
            }

            val tail = ordered.drop(MAX_REPLAY_PRELOAD_CHANNELS)
            if (tail.isNotEmpty() && totalRows < MAX_REPLAY_PRELOAD_ROWS) {
                val tailWinStart = nowSec - 86_400L - 3600L
                for (chunk in tail.chunked(200)) {
                    ensureActive()
                    if (totalRows >= MAX_REPLAY_PRELOAD_ROWS) break
                    val rowsByCh = queryChannelPrograms(chunk, tailWinStart, winEnd, slim = true)
                    for ((chId, rows) in rowsByCh) {
                        if (rows.isEmpty()) continue
                        val remaining = MAX_REPLAY_PRELOAD_ROWS - totalRows
                        if (remaining <= 0) break
                        val cap = minOf(MAX_REPLAY_ROWS_PER_TAIL_CHANNEL, remaining)
                        val kept = if (rows.size > cap) rows.takeLast(cap) else rows
                        loaded[chId] = kept
                        totalRows += kept.size
                    }
                }
            }
            ensureActive()
            withContext(store.mainImmediate) { publishReplayWindow(requestedKey, loaded) }
        }
    }

    private fun publishReplayWindow(
        requestedKey: Pair<EpgRebuildKey, Int>,
        rows: Map<String, List<EpgProgramEntity>>,
    ) {
        store.uiStateHolder.update { current ->
            if (current.tvGuideReplaysOnly && replayKey(current) == requestedKey) {
                lastReplayLoadKey = requestedKey
                current.copy(replayWindowProgramsByChannelId = rows)
            } else current
        }
    }

    internal fun buildFtsPrefixQuery(raw: String): String? {
        if (raw.length < 2 || raw.any {
                it in charArrayOf('"', '*', '(', ')', '-', '+', '^', ':', '{', '}', '[', ']', '~') ||
                    it.code < 0x20 || it.code == 0x7F
            }
        ) {
            return null
        }
        val terms = FtsQuerySanitizer.sanitize(raw)?.split(' ')?.filter { it.isNotEmpty() } ?: return null
        if (terms.isEmpty() || terms.any { it.length < 2 }) return null
        return terms.joinToString(" ") { "$it*" }
    }

    private fun matchesQueryTerm(candidate: String?, rawTrimmed: String, normTrimmed: String): Boolean {
        if (candidate.isNullOrEmpty()) return false
        if (candidate.contains(rawTrimmed, ignoreCase = true)) return true
        if (normTrimmed.isEmpty()) return false
        return SmartChannelMapper.normalizeProviderText(candidate).uppercase().contains(normTrimmed)
    }

    private fun matchesDirectoryToken(
        ch: ChannelEntity,
        pref: ChannelPrefEntity?,
        token: String,
        normToken: String,
    ): Boolean {
        if (ch.title.contains(token, ignoreCase = true) ||
            ch.tvgName.contains(token, ignoreCase = true) ||
            ch.callSign.contains(token, ignoreCase = true) ||
            ch.network.contains(token, ignoreCase = true) ||
            ch.bucket.contains(token, ignoreCase = true) ||
            ch.rawGroup.contains(token, ignoreCase = true) ||
            ch.channelNumber?.toString()?.contains(token, ignoreCase = true) == true ||
            pref?.customTitle?.contains(token, ignoreCase = true) == true ||
            pref?.customGroup?.contains(token, ignoreCase = true) == true
        ) {
            return true
        }
        if (normToken.isEmpty()) return false
        if (ch.normBlob.ifEmpty { ch.paddedBlob }.contains(normToken, ignoreCase = true)) return true
        return matchesQueryTerm(pref?.customTitle, token, normToken) ||
            matchesQueryTerm(pref?.customGroup, token, normToken)
    }

    private fun matchesDirectoryQuery(
        ch: ChannelEntity,
        pref: ChannelPrefEntity?,
        trimmed: String,
        normTrimmed: String,
        rawTokens: List<String>,
        normTokens: List<String>,
    ): Boolean {
        if (ch.channelNumber?.toString() == trimmed) return true
        if (rawTokens.isEmpty()) {
            return matchesDirectoryToken(ch, pref, trimmed, normTrimmed)
        }
        return rawTokens.indices.all { idx ->
            val rawTok = rawTokens[idx]
            val normTok = normTokens.getOrElse(idx) { "" }
            matchesDirectoryToken(ch, pref, rawTok, normTok)
        }
    }

    private fun MainUiState.directoryShelfScope(): MainUiState {
        if (!directoryFavoritesOnly && (showUnhealthyFeeds || unhealthyChannelIds.isEmpty())) return this
        return copy(visibleChannels = visibleChannels.filter { channel ->
            (!directoryFavoritesOnly || channel.channelId in favoriteChannelIds) &&
                (showUnhealthyFeeds || channel.channelId !in unhealthyChannelIds)
        })
    }

    fun setDirectorySearchQuery(query: String) {
        val q = query.take(256)
        store.jobs.cancel(ParentalSessionCoordinator.JOB_SEARCH)
        store.uiStateHolder.update {
            it.copy(
                directorySearchQuery = q,
                ftsSearchChannelIds = null,
                epgSearchResults = emptyList(),
                liveNowSearchResults = emptyList(),
            )
        }
        val trimmed = q.trim()
        if (trimmed.isBlank()) return
        store.jobs.launchKeyed(store.parentScope, ParentalSessionCoordinator.JOB_SEARCH, store.ioDispatcher) {
            delay(180L)
            ensureActive()
            val stSnap = store.uiStateHolder.value
            val chPrefs = stSnap.channelPrefs
            val safeChPrefs = store.parentalSession.sanitizeChannelPrefsForParental(chPrefs, stSnap.effectiveParentRules)
            val visibleIds = store.catalogProjection.visiblePositions(stSnap.visibleChannels).keys
            val ftsExpr = buildFtsPrefixQuery(trimmed)
            val ftsHits = if (ftsExpr != null) {
                runSuspendCatching { store.db.channelDao().searchAllVisibleFtsIds(ftsExpr, visibleIds) }.getOrNull()
            } else null
            ensureActive()
            val normTrimmed = SmartChannelMapper.normalizeProviderText(trimmed).uppercase()
            val rawTokens = trimmed.split(searchTokenSplitRe).map { it.trim() }.filter { it.isNotEmpty() }
            val normTokens = rawTokens.map { SmartChannelMapper.normalizeProviderText(it).uppercase() }
            val directAndPrefHits = HashSet<String>()
            for ((index, ch) in stSnap.visibleChannels.withIndex()) {
                if (index % 256 == 0) ensureActive()
                val pref = safeChPrefs[ch.channelId]
                if (matchesDirectoryQuery(ch, pref, trimmed, normTrimmed, rawTokens, normTokens)) {
                    directAndPrefHits.add(ch.channelId)
                }
            }
            val likeHits = if (directAndPrefHits.isEmpty() && ftsHits.isNullOrEmpty()) {
                runSuspendCatching {
                    store.db.channelDao().searchChannelsLike(trimmed, limit = 250)
                        .mapNotNull { ch -> ch.channelId.takeIf { it in visibleIds } }
                        .toSet()
                }.getOrDefault(emptySet())
            } else emptySet()
            ensureActive()
            val mergedHits: Set<String> = directAndPrefHits + ftsHits.orEmpty() + likeHits
            // Filter before ranking and limiting. Otherwise other channels can fill both shelves.
            val shelfScope = stSnap.directoryShelfScope()
            val epgMatched = if (trimmed.length >= 2) {
                collectEligibleGuideMatches(shelfScope, trimmed, includeCatchupDays = 0, limit = 30)
            } else {
                emptyList()
            }
            val liveNowMatched = collectLiveNowMatches(
                state = shelfScope,
                trimmed = trimmed,
                limit = 40,
                precomputedEpg = epgMatched,
                precomputedChannelIds = mergedHits,
            )
            ensureActive()
            store.uiStateHolder.update { current ->
                if (current.directorySearchQuery == q && current.catalogRevision == stSnap.catalogRevision &&
                    current.directoryFavoritesOnly == stSnap.directoryFavoritesOnly &&
                    current.showUnhealthyFeeds == stSnap.showUnhealthyFeeds
                ) {
                    current.copy(
                        ftsSearchChannelIds = mergedHits,
                        epgSearchResults = epgMatched,
                        liveNowSearchResults = liveNowMatched,
                    )
                } else current
            }
        }
    }

    private fun buildChannelByTvgIndex(
        channels: List<ChannelEntity>,
        safeChPrefs: Map<String, ChannelPrefEntity>,
        effectiveGuideIds: Map<String, String> = store.uiStateHolder.value.effectiveGuideIds,
    ): Map<String, List<ChannelEntity>> {
        val chByTvg = HashMap<String, MutableList<ChannelEntity>>()
        for (ch in channels) {
            val customTvg = safeChPrefs[ch.channelId]?.customEpgTvgId?.trim()?.lowercase().orEmpty()
            val effTvg = customTvg.ifEmpty { effectiveGuideIds[ch.channelId]?.ifEmpty { ch.tvgIdLower } ?: ch.tvgIdLower }
            if (effTvg.isNotEmpty()) chByTvg.getOrPut(effTvg) { mutableListOf() }.add(ch)
        }
        return chByTvg
    }

    suspend fun runSavedGuideSearch(owner: String, search: SavedGuideSearch, limit: Int = 150): List<EpgSearchResult> =
        withContext(store.ioDispatcher) {
            val state = store.uiStateHolder.value
            if (state.activeProfile.id != owner || !savedGuideSearches.allowed(owner) || !search.valid()) {
                return@withContext emptyList()
            }
            val zone = store.localeHost.displayTimeZone(state.useDeviceLocalTimezone, state.manualTimezoneId)
            val filter = GuideProgramFilter(
                search,
                zone,
                state,
                localAllowed = store::canAccessRecording,
                serverAllowed = store::canAccessDispatcharrRecording,
            )
            val hits = collectEligibleGuideMatches(state, search.query.trim(), 7, limit.coerceIn(1, 150), filter)
            val current = store.uiStateHolder.value
            if (!savedGuideSearches.allowed(owner) || current.activeProfile != state.activeProfile ||
                current.effectiveParentRules != state.effectiveParentRules || current.visibleChannels != state.visibleChannels
            ) emptyList() else hits
        }

    suspend fun searchGuidePrograms(
        query: String,
        includeCatchupDays: Int = 7,
        limit: Int = 150,
    ): List<EpgSearchResult> = withContext(store.ioDispatcher) {
        val trimmed = query.trim()
        if (trimmed.length < 2) return@withContext emptyList()
        collectEligibleGuideMatches(store.uiStateHolder.value, trimmed, includeCatchupDays, limit.coerceIn(1, 150))
    }

    suspend fun searchLiveNowMatches(
        query: String,
        limit: Int = 60,
    ): List<LiveNowSearchHit> = withContext(store.ioDispatcher) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@withContext emptyList()
        collectLiveNowMatches(store.uiStateHolder.value, trimmed, limit.coerceIn(1, 150))
    }

    suspend fun searchGuideProgramsAndLiveNow(
        query: String,
        includeCatchupDays: Int = 7,
        programLimit: Int = 150,
        liveLimit: Int = 60,
    ): GuideCombinedSearchResult = withContext(store.ioDispatcher) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@withContext GuideCombinedSearchResult()
        val state = store.uiStateHolder.value
        val programs = if (trimmed.length >= 2) {
            collectEligibleGuideMatches(state, trimmed, includeCatchupDays, programLimit.coerceIn(1, 150))
        } else {
            emptyList()
        }
        val liveNow = collectLiveNowMatches(
            state = state,
            trimmed = trimmed,
            limit = liveLimit.coerceIn(1, 150),
            precomputedEpg = programs,
            includeChannelNameMatches = false,
        )
        GuideCombinedSearchResult(programHits = programs, liveNowHits = liveNow)
    }

    private fun gameMatchesLiveQuery(
        game: GameEventItem,
        rawTokens: List<String>,
        normTokens: List<String>,
    ): Boolean {
        if (rawTokens.isEmpty()) return false
        val hayRaw = buildString {
            append(game.title).append(' ')
            append(game.shortTitle).append(' ')
            append(game.leagueLabel).append(' ')
            append(game.homeTeam.name).append(' ')
            append(game.homeTeam.shortName).append(' ')
            append(game.homeTeam.abbreviation).append(' ')
            append(game.awayTeam.name).append(' ')
            append(game.awayTeam.shortName).append(' ')
            append(game.awayTeam.abbreviation)
        }
        val hayNorm = SmartChannelMapper.normalizeProviderText(hayRaw).uppercase()
        return rawTokens.indices.all { i ->
            val raw = rawTokens[i]
            val norm = normTokens.getOrElse(i) { "" }
            hayRaw.contains(raw, ignoreCase = true) || (norm.isNotEmpty() && hayNorm.contains(norm))
        }
    }

    internal suspend fun collectLiveNowMatches(
        state: MainUiState,
        trimmed: String,
        limit: Int,
        precomputedEpg: List<EpgSearchResult>? = null,
        precomputedChannelIds: Set<String>? = null,
        includeChannelNameMatches: Boolean = true,
    ): List<LiveNowSearchHit> {
        if (trimmed.isEmpty() || state.visibleChannels.isEmpty()) return emptyList()
        val nowSec = store.storePlatform.currentTimeMs() / 1000L
        val positions = store.catalogProjection.visiblePositions(state.visibleChannels)
        fun visible(channelId: String) = positions[channelId]?.let(state.visibleChannels::get)
        fun currentProgram(ch: ChannelEntity) = EpgSelectionPolicy.selectCurrentAndNext(
            state.epgByChannelId[ch.channelId].orEmpty(),
            nowSec,
        ).first?.takeIf { ParentalGate.allowsEpgProgramRating(it.contentRating, state.effectiveParentRules) }
        val byChannelId = LinkedHashMap<String, LiveNowSearchHit>()

        // 1. Live EPG matches (every distinct HD/SD/alternate feed stays its own row).
        val epgHits = precomputedEpg ?: collectEligibleGuideMatches(state, trimmed, includeCatchupDays = 0, limit = limit, liveNowAtSec = nowSec)
        for (hit in epgHits) {
            if (nowSec !in hit.program.startEpochSec until hit.program.endEpochSec) continue
            val ch = visible(hit.channel.channelId) ?: continue
            if (ch.channelId !in byChannelId) {
                byChannelId[ch.channelId] = LiveNowSearchHit(
                    channel = ch,
                    program = hit.program,
                    matchKind = LiveSearchMatchKind.EPG_LIVE,
                )
            }
        }

        // 2. Local Sports Hub corroboration (zero network calls; strictly filtered by the visible list / parental rules).
        // M79: Skip stale ESPN snapshots (>5 min old) and games outside their plausible live window so
        // finished games with stale isLive=true are never shown as verified live.
        val scoresStale = state.lastScoresRefreshEpochSec > 0L &&
            (nowSec - state.lastScoresRefreshEpochSec) > LIVE_SCORES_MAX_STALE_SEC
        if (scoresStale) {
            if (state.enabledModules.effectiveSports) {
                store.sports.refreshSportsData(force = false)
            }
        } else {
            val rawTokens = trimmed.split(searchTokenSplitRe).map { it.trim() }.filter { it.isNotEmpty() }
            val normTokens = rawTokens.map { SmartChannelMapper.normalizeProviderText(it).uppercase() }
            for (game in state.games) {
                if (!game.isLive || game.isCompleted) continue
                if (game.startTs > 0L) {
                    val maxEndSec = game.startTs + defaultGameDurationSec(game.league) + 3_600L
                    if (nowSec !in (game.startTs - 900L)..maxEndSec) continue
                }
                if (!gameMatchesLiveQuery(game, rawTokens, normTokens)) continue
                val gameLabel = game.shortTitle.ifBlank { game.title }
                for (feed in game.feeds) {
                    if (!GameScorecardPolicy.isVerifiedLiveBroadcast(feed)) continue
                    val ch = visible(feed.channelId) ?: continue
                    val existing = byChannelId[ch.channelId]
                    if (existing != null) {
                        byChannelId[ch.channelId] = existing.copy(
                            verifiedGameLabel = existing.verifiedGameLabel.ifBlank { gameLabel },
                            isVerifiedLiveGame = true,
                        )
                    } else {
                        byChannelId[ch.channelId] = LiveNowSearchHit(
                            channel = ch,
                            program = currentProgram(ch),
                            matchKind = LiveSearchMatchKind.SPORTS_VERIFIED_LIVE,
                            verifiedGameLabel = gameLabel,
                            isVerifiedLiveGame = true,
                        )
                    }
                }
            }
        }

        val hits = byChannelId.values.sortedWith(
            compareBy({ !it.isVerifiedLiveGame }, { -it.channel.heightPx }, { it.channel.title.lowercase() }, { it.channel.channelId }),
        )
        val maxHits = limit.coerceIn(1, 150)
        if (!includeChannelNameMatches || hits.size >= maxHits) return hits.take(maxHits)

        // 3. Matching station names not already surfaced above. They rank last, so only the free places are filled
        // (omitted for Programs-tab search per S02).
        val matchingChannels = precomputedChannelIds?.asSequence()?.mapNotNull(::visible)
            ?: searchGuideChannels(trimmed, limit = limit).asSequence()
        return hits + matchingChannels.filter { it.channelId !in byChannelId }
            .map { it.title.lowercase() to it }
            .smallest(maxHits - hits.size, compareBy({ -it.second.heightPx }, { it.first }, { it.second.channelId }))
            .map { (_, ch) -> LiveNowSearchHit(ch, currentProgram(ch), LiveSearchMatchKind.CHANNEL_NAME) }
    }

    /** The first [count] items in [order], without sorting the rest. */
    private fun <T> Sequence<T>.smallest(count: Int, order: Comparator<T>): List<T> {
        val kept = ArrayList<T>(count + 1)
        for (item in this) {
            if (kept.size == count && order.compare(item, kept.last()) >= 0) continue
            val at = kept.binarySearch(item, order)
            kept.add(if (at < 0) -at - 1 else at + 1, item)
            if (kept.size > count) kept.removeAt(count)
        }
        return kept
    }

    suspend fun searchGuideChannels(query: String, limit: Int = 80): List<ChannelEntity> =
        channelMatches(query, limit.coerceIn(1, 150))

    suspend fun browseGuideChannels(query: String): List<ChannelEntity> = channelMatches(query, null)

    private suspend fun channelMatches(query: String, limit: Int?): List<ChannelEntity> = withContext(store.ioDispatcher) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@withContext emptyList()
        val state = store.uiStateHolder.value
        val safePrefs = store.parentalSession.sanitizeChannelPrefsForParental(state.channelPrefs, state.effectiveParentRules)
        val normalized = SmartChannelMapper.normalizeProviderText(trimmed).uppercase()
        val tokens = trimmed.split(searchTokenSplitRe).filter { it.isNotBlank() }
        val normalizedTokens = tokens.map { SmartChannelMapper.normalizeProviderText(it).uppercase() }
        fun rankOf(index: Int, channel: ChannelEntity): Int? {
            if (index % 128 == 0) ensureActive()
            val pref = safePrefs[channel.channelId]
            if (!matchesDirectoryQuery(channel, pref, trimmed, normalized, tokens, normalizedTokens)) {
                return null
            }
            val title = pref?.customTitle?.takeIf { it.isNotBlank() } ?: channel.title
            return when {
                channel.channelNumber?.toString() == trimmed -> 0
                title.equals(trimmed, ignoreCase = true) || channel.callSign.equals(trimmed, ignoreCase = true) -> 1
                channel.callSign.startsWith(trimmed, ignoreCase = true) -> 2
                title.startsWith(trimmed, ignoreCase = true) || channel.tvgName.startsWith(trimmed, ignoreCase = true) -> 3
                matchesQueryTerm(title, trimmed, normalized) ||
                    matchesQueryTerm(channel.tvgName, trimmed, normalized) -> 4
                else -> 5
            }
        }
        if (limit != null) {
            val matches = state.visibleChannels.asSequence().mapIndexedNotNull { i, channel ->
                val rank = rankOf(i, channel) ?: return@mapIndexedNotNull null
                val title = safePrefs[channel.channelId]?.customTitle?.takeIf { it.isNotBlank() } ?: channel.title
                Triple(rank, title.lowercase(), channel)
            }
            return@withContext matches.smallest(limit, compareBy({ it.first }, { it.second }, { it.third.channelId })).map { it.third }
        }
        // Full search retains references, avoiding a lowercase copy of every matching title.
        val ranks = List(6) { mutableListOf<ChannelEntity>() }
        state.visibleChannels.forEachIndexed { i, channel ->
            rankOf(i, channel)?.let { rank -> ranks[rank].add(channel) }
        }
        val index = GuideResultPages.Builder { _, item -> item as ChannelEntity }
        fun title(ch: ChannelEntity) = safePrefs[ch.channelId]?.customTitle?.takeIf { it.isNotBlank() } ?: ch.title
        var comparisons = 0
        for (rank in ranks) {
            ensureActive()
            rank.sortWith { a, b ->
                if (++comparisons % 1024 == 0) ensureActive()
                val comparison = title(a).compareTo(title(b), ignoreCase = true)
                if (comparison != 0) comparison else a.channelId.compareTo(b.channelId)
            }
            rank.forEachIndexed { i, channel ->
                if (i % 128 == 0) ensureActive()
                index.add("gs_ch_${channel.channelId}", channel)
            }
            rank.clear()
        }
        val exact = index.size
        // Suggestions never change automatic tuning, saved queries or program matching.
        if (exact < 3 && trimmed.length in 4..40) {
            for ((i, ch) in state.visibleChannels.withIndex()) {
                if (i % 128 == 0) ensureActive()
                val title = safePrefs[ch.channelId]?.customTitle?.takeIf { it.isNotBlank() } ?: ch.title
                if (nearGuideTitle(trimmed, title) || nearGuideTitle(trimmed, ch.callSign)) {
                    index.add("gs_ch_${ch.channelId}", ch)
                    if (index.size >= exact + 8) break
                }
            }
        }
        index.build(exact, state.catalogRevision)
    }

    suspend fun searchEpgChannels(query: String, limit: Int = 80): List<EpgChannelOption> {
        val st = store.uiStateHolder.value
        if (st.isMutationRestricted || st.effectiveParentRules.restricted) return emptyList()
        return withContext(store.ioDispatcher) {
            runSuspendCatching {
                store.db.epgProgramDao().searchDistinctEpgChannels(query.trim(), limit.coerceIn(1, 200))
            }.getOrDefault(emptyList())
        }
    }

    internal suspend fun ensureEffectiveGuideIds(
        state: MainUiState,
        safeChPrefs: Map<String, ChannelPrefEntity> = store.parentalSession.sanitizeChannelPrefsForParental(
            state.channelPrefs,
            state.effectiveParentRules,
        ),
        enabledSources: List<PlaylistSourceEntity> = state.sources.filter { it.enabled },
        forceRefresh: Boolean = false,
    ): Map<String, String> {
        val channels = state.allEnabledChannels.ifEmpty { state.visibleChannels }
        if (channels.isEmpty()) return emptyMap()
        val unfiltered = store.catalogProjection.catalogIndex.channels.ifEmpty { channels }
        val restricted = state.effectiveParentRules.restricted
        val customTvgByChannel = HashMap<String, String>()
        for ((id, pref) in safeChPrefs) {
            val custom = pref.customEpgTvgId.trim().lowercase()
            if (custom.isNotEmpty()) customTvgByChannel[id] = custom
        }
        val customGroupByChannel = if (!restricted) emptyMap() else {
            val out = HashMap<String, String>()
            for ((id, pref) in state.channelPrefs) {
                val grp = pref.customGroup?.trim().orEmpty()
                if (grp.isNotEmpty()) out[id] = grp
            }
            out
        }
        val cacheKey = EffectiveGuideIdsCacheKey(
            epgRev = SyncRepository.epgRevision.value,
            writeGen = searchSupplyWriteGen.get(),
            catalogRev = state.catalogRevision,
            profileId = state.activeProfile.id,
            parentRules = state.effectiveParentRules,
            enabledSourcesSig = enabledSources.map { it.id to it.sourceType },
            channelCount = channels.size,
            unfilteredCount = unfiltered.size,
            customTvgByChannel = customTvgByChannel,
            customGroupByChannel = customGroupByChannel,
        )
        if (!forceRefresh) {
            val cached = synchronized(effectiveGuideIdsLock) {
                if (cachedEffectiveGuideIdsKey == cacheKey) cachedEffectiveGuideIds else null
            }
            if (cached != null) {
                if (cached != store.uiStateHolder.value.effectiveGuideIds) {
                    store.uiStateHolder.update { cur ->
                        if (cur.activeProfile.id == state.activeProfile.id && cur.effectiveGuideIds != cached) {
                            cur.copy(
                                effectiveGuideIds = cached,
                                guideMappingRevision = cur.guideMappingRevision + 1,
                                replayWindowProgramsByChannelId = emptyMap(),
                            )
                        } else {
                            cur
                        }
                    }
                    if (store.uiStateHolder.value.tvGuideReplaysOnly) loadReplayWindowProgramsAsync()
                }
                return cached
            }
        }
        val nowSec = store.storePlatform.currentTimeMs() / 1000L
        effectiveGuideIdsResolveCount.incrementAndGet()
        val availableIdsResult = withContext(store.ioDispatcher) {
            runSuspendCatching {
                store.db.epgProgramDao().getActiveDistinctTvgIds(nowSec - 24L * 3600L).toHashSet()
            }
        }
        val availableIds = availableIdsResult.getOrDefault(emptySet())
        val resolved: Map<String, String> = if (availableIds.isEmpty()) {
            emptyMap()
        } else {
            val blockedGuideIds: Set<String> = if (!restricted) {
                emptySet()
            } else {
                val allowedIds = HashSet<String>()
                val blockedIds = HashSet<String>()
                for (ch in unfiltered) {
                    val own = ch.tvgIdLower
                    if (own.isBlank() || own.startsWith("dialbird-name:")) continue
                    if (ParentalGate.allowsChannel(ch, state.effectiveParentRules, state.channelPrefs[ch.channelId]?.customGroup)) {
                        allowedIds.add(own)
                    } else {
                        blockedIds.add(own)
                    }
                }
                blockedIds - allowedIds
            }
            val resolvedFull = EffectiveGuideIdResolver.resolveAll(
                channels = channels,
                channelPrefs = safeChPrefs,
                availableTvgIds = availableIds,
                sourceTypeById = enabledSources.associate { it.id to it.sourceType },
                parentRules = state.effectiveParentRules,
                blockedGuideIds = blockedGuideIds,
            )
            // CAT-04: Store only sparse overrides where effectiveId != ch.tvgIdLower (every reader falls back to ch.tvgIdLower).
            val sparse = HashMap<String, String>()
            for (ch in channels) {
                val eff = resolvedFull[ch.channelId].orEmpty()
                if (eff.isNotEmpty() && eff != ch.tvgIdLower) {
                    sparse[ch.channelId] = eff
                }
            }
            if (sparse.isEmpty()) emptyMap() else sparse
        }
        if (availableIdsResult.isSuccess) {
            synchronized(effectiveGuideIdsLock) {
                cachedEffectiveGuideIdsKey = cacheKey
                cachedEffectiveGuideIds = resolved
            }
        }
        if (resolved != store.uiStateHolder.value.effectiveGuideIds) {
            store.uiStateHolder.update { cur ->
                if (cur.activeProfile.id == state.activeProfile.id && cur.effectiveGuideIds != resolved) {
                    cur.copy(
                        effectiveGuideIds = resolved,
                        guideMappingRevision = cur.guideMappingRevision + 1,
                        replayWindowProgramsByChannelId = emptyMap(),
                    )
                } else {
                    cur
                }
            }
            if (store.uiStateHolder.value.tvGuideReplaysOnly) loadReplayWindowProgramsAsync()
        }
        return resolved
    }

    /** Dry-run A3 guide auto-remap preview (excludes Dispatcharr; fail-closed under parental/PIN restriction). */
    suspend fun previewFuzzyEpgRemap(
        sourceId: String? = null,
        @Suppress("UNUSED_PARAMETER") minScore: Double = 0.7,
        channelId: String? = null,
    ): List<EffectiveGuideIdResolver.ProposedMapping> = withContext(store.ioDispatcher) {
        val st = store.uiStateHolder.value
        if (st.isMutationRestricted || st.effectiveParentRules.restricted || st.isProfileSelectionRequired) {
            return@withContext emptyList()
        }
        val supportedSources = st.sources.filter { it.enabled && it.sourceType != com.dialbird.app.data.db.SourceType.DISPATCHARR.name }
            .mapTo(HashSet()) { it.id }
        val unmapped = st.visibleChannels.asSequence().filter { ch ->
            (channelId == null || ch.channelId == channelId) &&
                (sourceId == null || ch.sourceId == sourceId) &&
                ch.sourceId in supportedSources &&
                (ch.tvgIdLower.isBlank() || ch.tvgIdLower.startsWith("dialbird-name:")) &&
                st.channelPrefs[ch.channelId]?.customEpgTvgId.isNullOrBlank()
        }.map { it.channelId to it.title }.toList()
        if (unmapped.isEmpty()) return@withContext emptyList()
        val nowSec = store.storePlatform.currentTimeMs() / 1000L
        val candidates = runSuspendCatching {
            store.db.epgProgramDao().getActiveDistinctTvgIds(nowSec - 24L * 3600L)
        }.getOrDefault(emptyList()).filterNot { it.startsWith("dialbird-name:") }.map { it to it }
        ensureActive()
        val proposals = EffectiveGuideIdResolver.suggestMappings(unmapped, candidates)
        val current = store.uiStateHolder.value
        if (current.activeProfile.id != st.activeProfile.id || current.isMutationRestricted ||
            current.effectiveParentRules.restricted || current.isProfileSelectionRequired
        ) emptyList() else proposals.filter { current.channelPrefs[it.channelId]?.customEpgTvgId.isNullOrBlank() }
    }

    /** For guide rows written outside a sync, which do not publish a new guide revision. */
    fun invalidateSearchSupply() {
        searchSupplyWriteGen.incrementAndGet()
    }

    private suspend fun availableTvgSources(
        tvgIds: Set<String>,
        enabledSourceIds: Set<String>,
        minEndSec: Long,
    ): List<TvgSourcePair> {
        // Read the revisions first, so a publication during the query leaves the stored entry stale.
        val catalogRev = SyncRepository.catalogRevision.value
        val epgRev = SyncRepository.epgRevision.value
        val writeGen = searchSupplyWriteGen.get()
        val nowMs = store.storePlatform.elapsedRealtimeMs()
        val supply = searchSupply?.takeIf {
            it.catalogRev == catalogRev && it.epgRev == epgRev && it.writeGen == writeGen &&
                it.minEndSec <= minEndSec && (nowMs - it.loadedAtMs) in 0L until SEARCH_SUPPLY_MAX_AGE_MS &&
                it.enabledSourceIds == enabledSourceIds && it.tvgIds == tvgIds
        } ?: SearchSupply(
            catalogRev = catalogRev,
            epgRev = epgRev,
            writeGen = writeGen,
            enabledSourceIds = enabledSourceIds.toSet(),
            tvgIds = tvgIds.toSet(),
            minEndSec = minEndSec,
            loadedAtMs = nowMs,
            rows = store.db.epgProgramDao().getTvgSourceSupply(tvgIds, minEndSec),
        ).also { searchSupply = it }
        return supply.rows.mapNotNull { row ->
            if (row.lastEndEpochSec > minEndSec) TvgSourcePair(row.tvgIdLower, row.sourceId) else null
        }
    }

    internal suspend fun collectEligibleGuideMatches(
        state: MainUiState,
        query: String,
        includeCatchupDays: Int,
        limit: Int,
        savedFilter: GuideProgramFilter? = null,
        liveNowAtSec: Long? = null,
    ): List<EpgSearchResult> {
        if (savedFilter == null && query.trim().length < 2) return emptyList()
        val nowSec = store.storePlatform.currentTimeMs() / 1000L
        val allSources = state.sources.associateBy { it.id }
        val enabledSources = allSources.filterValues { it.enabled }
        val channelPrefs = state.channelPrefs
        val safePrefs = store.parentalSession.sanitizeChannelPrefsForParental(channelPrefs, state.effectiveParentRules)
        val channelsByTvg = buildChannelByTvgIndex(state.visibleChannels, safePrefs, state.effectiveGuideIds)
        if (channelsByTvg.isEmpty()) return emptyList()
        val sourceOffset = enabledSources.values.maxOfOrNull { abs(it.epgOffsetMinutes) } ?: 0
        val channelOffset = (channelPrefs.values.maxOfOrNull { abs(it.epgOffsetMinutes) } ?: 0) +
            (state.visibleChannels.maxOfOrNull { abs(it.tvgShiftMinutes) } ?: 0)
        val offsetPaddingSec = ((sourceOffset + channelOffset).coerceAtMost(24 * 60)) * 60L
        val lockReplays = state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays
        val catchupDays = if (lockReplays) 0 else includeCatchupDays.coerceIn(0, 14)
        val minDisplayEnd = nowSec - catchupDays * 86_400L
        val minDatabaseEnd = minDisplayEnd - offsetPaddingSec
        val epgDao = store.db.epgProgramDao()
        val availablePairs = runSuspendCatching {
            availableTvgSources(channelsByTvg.keys, enabledSources.keys, minDatabaseEnd)
        }.getOrDefault(emptyList())
        val winnerByChannel = GuideSummaryCache.resolveWinningSourceByChannel(
            channels = state.visibleChannels,
            availableTvgSources = availablePairs,
            channelPrefs = safePrefs,
            sourcesById = allSources,
            effectiveGuideIds = state.effectiveGuideIds,
        )
        val selectedChannels = linkedMapOf<String, MutableMap<String, MutableList<ChannelEntity>>>()
        for ((tvgId, channels) in channelsByTvg) {
            for (channel in channels) {
                val sourceId = winnerByChannel[channel.channelId] ?: continue
                val tvgs = selectedChannels.getOrPut(sourceId) { linkedMapOf() }
                tvgs.getOrPut(tvgId) { mutableListOf() }.add(channel)
            }
        }
        val order = compareBy<EpgSearchResult>(
            {
                when {
                    nowSec in it.program.startEpochSec until it.program.endEpochSec -> 0
                    it.program.startEpochSec >= nowSec -> 1
                    else -> 2
                }
            },
            { if (it.program.endEpochSec <= nowSec) -it.program.startEpochSec else it.program.startEpochSec },
            { it.channel.channelId },
            { it.program.id },
        )
        suspend fun collect(ftsQuery: String?): List<EpgSearchResult> {
            var best: List<EpgSearchResult> = emptyList()
            val pageSize = 512
            val mergeThreshold = (limit * 4).coerceAtLeast(128)
            fun mergeIntoBest(incoming: List<EpgSearchResult>) {
                if (incoming.isEmpty()) return
                best = (best + incoming).sortedWith(order)
                    .distinctBy { savedFilter?.airingKey(it) ?: (it.channel.channelId to it.program.startEpochSec) }
                    .take(limit)
            }
            for ((sourceId, tvgs) in selectedChannels) {
                val channelOptions = tvgs.mapValues { (_, channels) -> channels.sortedBy { it.sourceId != sourceId } }
                val sourceShift = enabledSources[sourceId]?.epgOffsetMinutes ?: 0
                if (ftsQuery != null) {
                    for (tvgsChunk in channelOptions.keys.chunked(900)) {
                        var afterId = Long.MIN_VALUE
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val page = runSuspendCatching {
                                if (liveNowAtSec != null) {
                                    epgDao.searchWinningProgramsFtsPageInWindow(
                                        ftsQuery = ftsQuery,
                                        sourceId = sourceId,
                                        tvgIdsLower = tvgsChunk,
                                        windowStartSec = liveNowAtSec - offsetPaddingSec,
                                        windowEndSec = liveNowAtSec + offsetPaddingSec,
                                        afterId = afterId,
                                        pageSize = pageSize,
                                    )
                                } else {
                                    epgDao.searchWinningProgramsFtsPage(ftsQuery, sourceId, tvgsChunk, minDatabaseEnd, afterId, pageSize)
                                }
                            }.getOrDefault(emptyList())
                            // P2-03: expand all eligible sibling channels sharing tvgIdLower instead of dropping after the first.
                            val matches = page.flatMap { rawProgram ->
                                channelOptions[rawProgram.tvgIdLower].orEmpty().mapNotNull { channel ->
                                    val channelShift = (channelPrefs[channel.channelId]?.epgOffsetMinutes ?: 0) + channel.tvgShiftMinutes
                                    val display = rawProgram.withDisplayOffset(sourceShift + channelShift)
                                    val eligible = display.endEpochSec > nowSec ||
                                        (catchupDays > 0 && display.endEpochSec >= minDisplayEnd &&
                                            StreamUrlResolver.isCatchupAvailable(channel, display, nowSec))
                                    if (eligible &&
                                        com.dialbird.app.data.config.ParentalGate.allowsEpgProgramRating(display.contentRating, state.effectiveParentRules) &&
                                        savedFilter?.accepts(channel, display) != false
                                    ) EpgSearchResult(channel, display) else null
                                }
                            }
                            mergeIntoBest(matches)
                            if (page.size < pageSize) break
                            afterId = page.last().id
                        }
                    }
                } else {
                    // M195: Single streamed pass per 900-tvg chunk pinned to the tvgIdLower index, no ORDER BY/LIMIT paging.
                    val pending = ArrayList<EpgSearchResult>(mergeThreshold)
                    runSuspendCatching {
                        store.db.searchWinningProgramsLikeStreamed(
                            query = query,
                            sourceId = sourceId,
                            tvgIdsLower = channelOptions.keys.toList(),
                            minEndSec = minDatabaseEnd,
                        ) { rawProgram ->
                            val channels = channelOptions[rawProgram.tvgIdLower].orEmpty()
                            for (channel in channels) {
                                val channelShift = (channelPrefs[channel.channelId]?.epgOffsetMinutes ?: 0) + channel.tvgShiftMinutes
                                val display = rawProgram.withDisplayOffset(sourceShift + channelShift)
                                val eligible = display.endEpochSec > nowSec ||
                                    (catchupDays > 0 && display.endEpochSec >= minDisplayEnd &&
                                        StreamUrlResolver.isCatchupAvailable(channel, display, nowSec))
                                if (eligible &&
                                    com.dialbird.app.data.config.ParentalGate.allowsEpgProgramRating(display.contentRating, state.effectiveParentRules) &&
                                    savedFilter?.accepts(channel, display) != false
                                ) {
                                    pending.add(EpgSearchResult(channel, display))
                                    if (pending.size >= mergeThreshold) {
                                        mergeIntoBest(pending)
                                        pending.clear()
                                    }
                                }
                            }
                        }
                    }
                    if (pending.isNotEmpty()) {
                        mergeIntoBest(pending)
                        pending.clear()
                    }
                }
            }
            return best
        }

        // P2-03: buildFtsPrefixQuery already invokes FtsQuerySanitizer.sanitize; do NOT double-sanitize its `*` tokens.
        val fts = buildFtsPrefixQuery(query)
        if (fts != null) {
            val matches = collect(fts)
            if (matches.isNotEmpty()) return matches
        }
        return collect(ftsQuery = null)
    }

    companion object {
        private const val MIN_EPG_REFRESH_POLL_MS = 5_000L
        private const val MIN_BOUNDARY_STEP_SEC = 5L
        private const val SUMMARY_CHUNK_SIZE = 256
        private const val SUMMARY_PUBLISH_ATTEMPTS = 3
        internal const val FAST_SUMMARY_HORIZON_SEC = 3L * 3600L
        internal const val SPORTS_SWEEP_GRACE_MS = 6_000L
        private const val ZAP_PAUSE_POLL_MS = 150L
        private const val MAX_ZAP_PAUSE_ITERATIONS = 20
        private const val MAX_REPLAY_PRELOAD_CHANNELS = 60
        private const val MAX_REPLAY_ROWS_PER_TAIL_CHANNEL = 4
        private const val MAX_REPLAY_PRELOAD_ROWS = 20_000
        private const val FOREGROUND_REBUILD_FRESH_MS = 5L * 60_000L
        private const val LIVE_SCORES_MAX_STALE_SEC = 300L
        private const val SEARCH_SUPPLY_MAX_AGE_MS = 5L * 60_000L

        internal data class PriorityChannelPartition(
            val fastChannels: List<ChannelEntity>,
            val restChannels: List<ChannelEntity>,
        )

        internal fun partitionPrioritySummaryChannels(
            dueChannels: List<ChannelEntity>,
            priorityIds: Set<String>,
            recentIds: Set<String>,
            firstBucket: String?,
        ): PriorityChannelPartition {
            if (dueChannels.isEmpty()) return PriorityChannelPartition(emptyList(), emptyList())
            if (priorityIds.isEmpty() && recentIds.isEmpty() && firstBucket.isNullOrBlank()) {
                return PriorityChannelPartition(emptyList(), dueChannels)
            }
            val tier0 = ArrayList<ChannelEntity>()
            val tier1 = ArrayList<ChannelEntity>()
            val tier2 = ArrayList<ChannelEntity>()
            val rest = ArrayList<ChannelEntity>(dueChannels.size)
            for (ch in dueChannels) {
                when {
                    ch.channelId in priorityIds -> tier0.add(ch)
                    ch.channelId in recentIds -> tier1.add(ch)
                    !firstBucket.isNullOrBlank() && ch.bucket == firstBucket -> tier2.add(ch)
                    else -> rest.add(ch)
                }
            }
            val fast = ArrayList<ChannelEntity>(tier0.size + tier1.size + tier2.size)
            fast.addAll(tier0)
            fast.addAll(tier1)
            fast.addAll(tier2)
            return PriorityChannelPartition(fastChannels = fast, restChannels = rest)
        }

        internal fun defaultGameDurationSec(league: String): Long = when (league.trim().lowercase()) {
            "nba", "wnba", "nhl", "ncaab", "ncaaw", "mls", "epl", "ucl", "laliga", "bundesliga", "seriea", "ligue1", "ufc", "boxing" -> 10_800L
            "pga", "lpga", "golf", "nascar", "f1", "indycar", "tennis", "atp", "wta" -> 18_000L
            else -> 14_400L // NFL, NCAAF, MLB, etc.
        }

        const val PREF_DUMMY_EPG_FALLBACK = "enable_dummy_epg_fallback"
        private val listenerOwnerLock = SynchronizedObject()
        private var activeListenerOwner: EpgGuideCoordinator? = null
    }
}
