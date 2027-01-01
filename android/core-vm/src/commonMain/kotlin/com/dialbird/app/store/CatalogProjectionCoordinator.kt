package com.dialbird.app.store

import com.dialbird.app.data.db.readChannelCatalog
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.UnifiedContinueWatchingItem
import com.dialbird.app.ContinueWatchingSource
import com.dialbird.app.data.mapping.ChannelGrouping
import com.dialbird.app.data.mapping.CountryFilterConfig
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.StartupCacheStats
import com.dialbird.app.data.config.StartupCatalogCache
import com.dialbird.app.data.config.UxPreferencesStore
import com.dialbird.app.data.config.VodWatchlistItem
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.FavoriteChannelEntity
import com.dialbird.app.data.db.GroupPrefEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.RecentChannelEntity
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.data.mapping.CatalogSortPolicy
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.sports.ChannelDirectoryPolicy
import com.dialbird.app.sports.SportsChannelMatcher
import com.dialbird.app.data.mapping.SportsReplayFilter
import com.dialbird.app.data.mapping.TitleOptimizer
import com.dialbird.app.data.mapping.TitleOptimizerConfig
import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.MultiViewBudget
import com.dialbird.app.player.MultiViewBudgetPolicy
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.data.ingest.withDispatcharrConnectionPolicy
import com.dialbird.app.recording.Recording
import com.dialbird.app.vod.OfflineDownloadMetadataCodec
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.vm.OfflineDownloadPolicy
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.ToastAction
import com.dialbird.app.vm.core.VmAtomicLong
import com.dialbird.app.vm.core.SuspendStartupCatalogReader
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.core.audioOutputLabel
import com.dialbird.app.vm.core.decoderLabel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile

/**
 * Owns Room catalog/progress/favorites/downloads observers, off-main catalog projection,
 * channel/group/favorite ordering mutations, unified Continue Watching enrichment, and
 * Android TV Home Channel / Watch Next publishing.
 *
 * Incorporates:
 * - `P0-03`: Cross-profile/locked-session guard in `toggleFavorite` Undo action.
 * - `P0-06`: Fail-closed DVR recording filtering in `computeUnifiedContinueWatching` when `recording == null`.
 * - `P1-19`: Equal-size delete+insert channel-preference diff fix in `observeDatabase()`.
 * - `P1-20`: Mutex + transaction serialization for `moveGroupOrder`, `toggleGroupHidden`, and `moveChannelOrder`.
 * - `P3-11`: Dead `hasGroupFilter` local removed.
 */
internal class CatalogProjectionCoordinator(
    private val store: DialbirdStore,
) {
    /** The loaded catalogue before profile and parental rules. */
    @Volatile
    var catalogIndex: CatalogIndex = CatalogIndex.EMPTY

    val rawEnabledChannelsById: Map<String, ChannelEntity> get() = catalogIndex.byId

    @Volatile
    private var visibleIndex = VisibleIndex(emptyList())

    @Volatile
    var enabledChannelsById: Map<String, ChannelEntity> = emptyMap()

    // M81: Full-profile resume index (bounded by 30-day startup prune) so items beyond the 30-row CW rail still resume.
    @Volatile
    internal var allProgressByKey: Map<String, PlaybackProgressEntity> = emptyMap()

    // P14: Throttle Android TV Watch Next publishes during active non-live playback (flush on pause/stop/end/background).
    @Volatile
    private var lastWatchNextPublishElapsedMs: Long = 0L

    @Volatile
    internal var pendingWatchNextDeferred: Boolean = false

    @Volatile
    var manualFeedGroups: Map<String, List<ChannelEntity>> = emptyMap()

    @Volatile
    // Retain all rows for progressByKey. Only the visible rail is capped at 30.
    internal var allProgressRows: List<PlaybackProgressEntity> = emptyList()
    var rawContinueWatching: List<PlaybackProgressEntity>
        get() = allProgressRows.take(30)
        set(rows) { allProgressRows = rows }

    @Volatile
    var rawReplays: List<SportsReplayEntity> = emptyList()

    @Volatile
    var rawRecordings: List<Recording> = emptyList()

    @Volatile
    var rawVodDownloads: List<VodDownloadEntity> = emptyList()

    // P48 / C1: Shared fingerprint & mutex so observeDatabase() and reloadCatalogFromDb() do not
    // run full 150k-channel DB reloads/projections for metadata-only playlist_sources writes
    // (name, connection limits, epgOffsetMinutes, userAgent, serverTimezone, sync counters).
    internal data class CatalogSourceKey(
        val id: String,
        val enabled: Boolean,
        val priority: Int,
        val sourceType: String,
    )

    internal fun sourceKeysOf(sources: List<PlaylistSourceEntity>): List<CatalogSourceKey> = sources.map {
        CatalogSourceKey(
            id = it.id,
            enabled = it.enabled,
            priority = it.priority,
            sourceType = it.sourceType,
        )
    }

    private fun sourceEpgOffsetsOf(sources: List<PlaylistSourceEntity>): List<Pair<String, Int>> =
        sources.map { it.id to it.epgOffsetMinutes }

    private fun sourceConnLimitsOf(sources: List<PlaylistSourceEntity>): List<Triple<String, Int, Int?>> =
        sources.map { Triple(it.id, it.maxConnections, it.providerConnectionLimit) }

    private val catalogLoadMutex = Mutex()
    @Volatile private var lastObservedSourceKeys: List<CatalogSourceKey>? = null
    @Volatile private var lastObservedSourceEpgOffsets: List<Pair<String, Int>>? = null
    @Volatile private var lastObservedSourceConnLimits: List<Triple<String, Int, Int?>>? = null
    @Volatile private var lastObservedGroupPrefs: List<GroupPrefEntity>? = null
    @Volatile private var lastObservedChannelPrefsById: Map<String, ChannelPrefEntity>? = null
    @Volatile private var lastObservedCatalogRev: Long = -1L
    @Volatile private var lastObservedParentRules: ParentRules? = null
    @Volatile private var lastObservedProfileId: String? = null

    // H34: Latest DB-observed sources and prefs so competing projections never publish stale/empty defaults.
    @Volatile
    var latestDbSources: List<PlaylistSourceEntity>? = null

    @Volatile
    var latestDbGroupPrefs: Map<String, GroupPrefEntity>? = null

    @Volatile
    var latestDbHiddenGroups: Set<String>? = null

    @Volatile
    var latestDbChannelPrefs: Map<String, ChannelPrefEntity>? = null

    @Volatile
    var hasLoadedRecordings: Boolean = false

    @Volatile
    var hasLoadedReplays: Boolean = false

    @Volatile
    var hasLoadedVodDownloads: Boolean = false

    @Volatile
    var hasLoadedFavoritesFromRoom: Boolean = false

    @Volatile
    var hasLoadedRecentsFromRoom: Boolean = false

    val catalogProjectionGen = VmAtomicLong(0L)

    internal val channelGroupingMutex = Mutex()
    private val favoriteMutex = Mutex()
    private var dbObserverJobs: List<Job> = emptyList()

    fun clearProfileIndexes() {
        enabledChannelsById = emptyMap()
        manualFeedGroups = emptyMap()
        visibleIndex = VisibleIndex(emptyList())
    }

    /** Each channel's position in [channels], ready made when that list is the published one. */
    fun visiblePositions(channels: List<ChannelEntity>): Map<String, Int> =
        visibleIndex.let { if (it.channels === channels) it.positions else channelPositions(channels) }

    /** A channel in the shown list, so never one from a hidden group. */
    fun visibleChannel(channelId: String, state: MainUiState): ChannelEntity? {
        val index = visibleIndex
        if (index.channels !== state.visibleChannels) return state.visibleChannels.firstOrNull { it.channelId == channelId }
        return index.positions[channelId]?.let(index.channels::get)
    }

    /** A channel the profile's rules allow. The state is searched only while no catalogue has loaded. */
    fun enabledChannel(channelId: String, state: MainUiState): ChannelEntity? = enabledChannelsById[channelId]
        ?: if (catalogIndex.channels.isEmpty()) state.allEnabledChannels.firstOrNull { it.channelId == channelId } else null

    /** O(1) lookup of profile-permitted channels sharing [canonicalKey], honoring manual grouping. */
    fun enabledChannelsByFeedKey(canonicalKey: String, state: MainUiState): List<ChannelEntity> {
        val key = canonicalKey.trim()
        if (key.isEmpty()) return emptyList()
        manualFeedGroups[key]?.let { return it }
        val raw = catalogIndex
        if (raw.channels.isEmpty()) {
            return state.allEnabledChannels.filter { it.canonicalKey.trim() == key }
        }
        val rawMatches = raw.byFeedKey[key].orEmpty()
        if (rawMatches.isEmpty()) return emptyList()
        val byId = enabledChannelsById
        return rawMatches.mapNotNull { byId[it.channelId] }
    }

    internal fun scheduleCatalogIndexPrewarm(rawIndex: CatalogIndex = catalogIndex) {
        if (rawIndex.channels.isEmpty() || (rawIndex.isByFeedKeyInitialized && rawIndex.isByTvgIdLowerInitialized)) return
        store.jobs.launchKeyed(store.parentScope, JOB_CATALOG_INDEX_PREWARM, store.defaultDispatcher) {
            if (catalogIndex === rawIndex && rawIndex.channels.isNotEmpty()) {
                rawIndex.prewarmPlaybackLookups()
            }
        }
    }

    internal fun scheduleFailoverIndexPrewarm(sportsIndex: SportsChannelMatcher.CatalogIndex? = store.sports.catalogIndex) {
        if (sportsIndex == null || sportsIndex.channels.isEmpty()) return
        store.jobs.launchKeyed(store.parentScope, JOB_FAILOVER_INDEX_PREWARM, store.defaultDispatcher) {
            if (store.sports.catalogIndex === sportsIndex && sportsIndex.channels.isNotEmpty()) {
                sportsIndex.candidatesByCanonKey
            }
        }
    }

    fun favoriteNavigationChannelsFor(state: MainUiState): List<ChannelEntity> {
        val index = visibleIndex
        return if (index.channels === state.visibleChannels) index.favorites(state.favoriteChannelIds)
        else ChannelDirectoryPolicy.resolveFavoriteChannels(state.visibleChannels, state.favoriteChannelIds)
    }

    fun bucketNavigationChannelsFor(state: MainUiState): List<ChannelEntity> {
        val bucket = state.selectedBucket ?: return state.visibleChannels
        val index = visibleIndex
        return if (index.channels === state.visibleChannels) index.inBucket(bucket)
        else state.visibleChannels.filter { it.bucket == bucket }
    }

    fun launchStartupCatalogCacheLoad() {
        store.jobs.launchTracked(store.parentScope, store.ioDispatcher) {
            loadStartupCatalogCacheNow()
        }
    }

    suspend fun loadStartupCatalogCacheNow(allowAutoResume: Boolean = true) {
        val stSnap = store.uiStateHolder.value
        if (!stSnap.enabledModules.iptvLive) return
        // PAR-01: behind the locked placeholder the cache is neither shown nor deleted (it belongs to the
        // restored profile and is applied once that profile's PIN is verified).
        if (stSnap.isProfileSelectionRequired) return
        val parentRules = store.parental.rules()
        val activeProf = stSnap.activeProfile
        val profileCacheDisallowed = activeProf.isKidsProfile ||
            !ChannelGrouping.read(store.prefs, activeProf.id).isEmpty ||
            !activeProf.allowedGroupsJson.isNullOrBlank() ||
            !activeProf.countryFilterJson.isNullOrBlank()
        val cacheEnabled = stSnap.startupCatalogCacheEnabled
        if (parentRules.enabled || profileCacheDisallowed) {
            store.storePlatform.clearStartupCatalogCache()
            withContext(store.mainImmediate) {
                store.uiStateHolder.update { it.copy(startupCacheStats = StartupCacheStats()) }
            }
            return
        }
        val (snap, stats) = if (store.storePlatform is SuspendStartupCatalogReader) {
            store.storePlatform.readStartupCatalog(cacheEnabled, parentRules.enabled)
        } else {
            store.storePlatform.loadStartupCatalog(cacheEnabled, parentRules.enabled)
        }
        if (snap != null && !snap.profileId.equals(activeProf.id, ignoreCase = false)) {
            store.storePlatform.clearStartupCatalogCache()
            withContext(store.mainImmediate) {
                store.uiStateHolder.update { it.copy(startupCacheStats = StartupCacheStats()) }
            }
            return
        }
        if (cacheEnabled && snap != null && catalogProjectionGen.get() == 0L && catalogIndex.channels.isEmpty()) {
                val cachedSources = StartupCatalogCache.toSourceEntities(snap)
                    .map { it.withDispatcharrConnectionPolicy(store.secretStore::getSecrets) }
                val cachedChannels = StartupCatalogCache.toChannelEntities(snap, parentRules, activeProfile = activeProf)
                val cachedEpg = StartupCatalogCache.toEpgSummaryMap(snap)
                val cachedById = cachedChannels.associateBy { it.channelId }
                val cachedVisible = VisibleIndex(cachedChannels)
                withContext(store.mainImmediate) {
                    var appliedStartupCache = false
                    store.uiStateHolder.update { cur ->
                        if (catalogProjectionGen.get() == 0L &&
                            catalogIndex.channels.isEmpty() &&
                            cur.activeProfile == activeProf &&
                            !cur.effectiveParentRules.enabled
                        ) {
                            enabledChannelsById = cachedById
                            visibleIndex = cachedVisible
                            appliedStartupCache = true
                            val baseNext = cur.copy(
                                hasLoadedCatalog = true,
                                sources = cachedSources,
                                visibleChannels = cachedChannels,
                                allEnabledChannels = cachedChannels,
                                catalogRevision = cur.catalogRevision + 1L,
                                buckets = snap.buckets,
                                favoriteOrderIds = if (hasLoadedFavoritesFromRoom) cur.favoriteOrderIds else snap.favoriteOrderIds,
                                favoriteChannelIds = if (hasLoadedFavoritesFromRoom) cur.favoriteChannelIds else snap.favoriteOrderIds.toSet(),
                                recentChannelIds = if (hasLoadedRecentsFromRoom) cur.recentChannelIds else snap.recentChannelIds,
                                epgByChannelId = if (cur.epgByChannelId.isEmpty()) cachedEpg else cur.epgByChannelId,
                                epgSummaryEpochSec = if (cur.epgSummaryEpochSec == 0L) snap.savedAtEpochSec else cur.epgSummaryEpochSec,
                                startupCacheStats = stats,
                            )
                            // H16: Re-filter any catch-up downloads that emitted before startup cache published channels.
                            val rawDls = rawVodDownloads
                            if (rawDls.isNotEmpty()) {
                                baseNext.copy(
                                    vodDownloads = rawDls.filter {
                                        store.parentalSession.canAccessOfflineDownload(it, baseNext)
                                    },
                                )
                            } else {
                                baseNext
                            }
                        } else {
                            cur.copy(startupCacheStats = stats)
                        }
                    }
                    if (appliedStartupCache && !store.uiStateHolder.value.isSyncing) {
                        store.sync.publishSyncStatusText(
                            store.sync.computeIdleSyncStatusText(cachedSources, snap.totalVisibleCount),
                        )
                        // P38: Auto-resume the last tuned channel directly from startup cache without
                        // waiting for the full 5k-40k Room catalog projection.
                        if (allowAutoResume && cachedChannels.isNotEmpty()) {
                            store.deepLinks.maybeAutoResumeLastChannel(cachedChannels)
                        }
                    }
                }
                return
            }
            withContext(store.mainImmediate) {
                store.uiStateHolder.update { it.copy(startupCacheStats = stats) }
            }
    }

    fun applyChannelFiltersAndBuckets(
        allEnabled: List<ChannelEntity>,
        hiddenGroups: Set<String>,
        groupPrefs: Map<String, GroupPrefEntity>,
        channelPrefs: Map<String, ChannelPrefEntity>,
        parent: ParentRules = store.uiStateHolder.value.parent,
        sources: List<PlaylistSourceEntity> = store.uiStateHolder.value.sources,
        activeProfile: UserProfileEntity = store.uiStateHolder.value.activeProfile,
        parentAlreadyFiltered: Boolean = false,
        favoriteChannelIds: Set<String> = store.uiStateHolder.value.favoriteChannelIds,
    ): Pair<List<ChannelEntity>, List<String>> {
        val st = store.uiStateHolder.value
        val sourceTypes = HashMap<String, String>(sources.size)
        val sourcePriorities = HashMap<String, Int>(sources.size)
        for (src in sources) {
            sourceTypes[src.id] = src.sourceType
            sourcePriorities[src.id] = src.priority
        }
        val effectiveCountryFilter = ProfileController.effectiveCountryFilter(
            CountryFilterConfig(
                allowedCountries = st.allowedCountries,
                includeUntagged = st.countryFilterIncludeUntagged,
                mode = st.countryFilterMode,
            ),
            activeProfile,
        )
        return CatalogSortPolicy.filterAndSortVisible(
            allEnabled = allEnabled,
            hiddenGroups = hiddenGroups,
            groupPrefs = groupPrefs,
            channelPrefs = channelPrefs,
            parent = if (parentAlreadyFiltered) null else parent,
            countryFilter = effectiveCountryFilter,
            titleOptimizer = TitleOptimizerConfig(
                enabled = st.titleOptimizerEnabled,
                stripCountryPrefixes = st.titleOptimizerStripCountryPrefixes,
                words = st.titleOptimizerWords,
            ),
            sourceTypeBySourceId = sourceTypes,
            sourcePriorityById = sourcePriorities,
            favoriteChannelIds = favoriteChannelIds,
        )
    }

    fun extractAvailableCustomGroups(
        channelPrefs: Map<String, ChannelPrefEntity>,
        parent: ParentRules,
    ): List<String> = channelPrefs.values
        .mapNotNull { it.customGroup?.trim()?.takeIf { g -> g.isNotEmpty() } }
        .filterNot { g -> parent.restricted && g in parent.groups }
        .distinct()
        .sorted()

    fun scheduleTvHomeChannelSync() {
        if (!store.tvHomeHook.isSupported || !store.uiStateHolder.value.enabledModules.iptvLive) return
        // AND-4: the locked placeholder's empty favorites must not wipe the launcher row; re-synced after the switch.
        if (store.uiStateHolder.value.isProfileSelectionRequired) return
        val snap = store.uiStateHolder.value
        val rawChannels = catalogIndex.channels.ifEmpty { snap.allEnabledChannels }
        if (!snap.hasLoadedCatalog || (rawChannels.isEmpty() && snap.sources.any { it.enabled })) return
        store.jobs.launchKeyed(store.parentScope, SettingsCoordinator.JOB_TV_HOME_SYNC, store.ioDispatcher) {
            delay(500L)
            val st = store.uiStateHolder.value
            if (st.isProfileSelectionRequired) return@launchKeyed
            val latestRaw = catalogIndex.channels.ifEmpty { st.allEnabledChannels }
            if (!st.hasLoadedCatalog || (latestRaw.isEmpty() && st.sources.any { it.enabled })) return@launchKeyed
            val byId = enabledChannelsById
            val orderedFavs = st.favoriteOrderIds.mapNotNull { byId[it] }
            val favSeen = orderedFavs.map { it.channelId }.toSet()
            val extraFavs = st.visibleChannels.filter { it.channelId in st.favoriteChannelIds && it.channelId !in favSeen }
            val favChannels = orderedFavs + extraFavs
            if (st.favoriteChannelIds.isNotEmpty() && favChannels.isEmpty() && st.visibleChannels.isEmpty()) return@launchKeyed
            val liveGames = (st.games + st.providerEvents).filter { it.isLive }
            store.tvHomeHook.syncHomeChannel(
                favoriteChannels = favChannels,
                liveGames = liveGames,
                allEnabledChannels = latestRaw,
                channelPrefs = st.channelPrefs,
                channelsByIdOverride = rawEnabledChannelsById.takeIf { it.isNotEmpty() },
            )
        }
    }

    fun scheduleTvHomeWatchNextSync(progressItems: List<PlaybackProgressEntity>, force: Boolean = false) {
        if (!store.tvHomeHook.isSupported || !store.uiStateHolder.value.enabledModules.iptvLive) return
        // AND-4: never delete the Watch Next rows for the locked placeholder's empty progress list.
        if (store.uiStateHolder.value.isProfileSelectionRequired) return
        val snap = store.uiStateHolder.value
        if (!snap.hasLoadedCatalog || !hasLoadedRecordings || !hasLoadedReplays) return
        // P14: Hold back Watch Next provider writes during active non-live playback (publish at most every 3 min;
        // flushed immediately on pause, close/stop, end, and background).
        val sp = snap.singlePlayer
        val isActivelyPlayingNonLive = sp.isSinglePlayerOpen && !sp.isLiveStream && !sp.isPaused && store.playbackEngine.hasSlot(0)
        if (!force && isActivelyPlayingNonLive) {
            val nowElapsed = store.storePlatform.elapsedRealtimeMs()
            val lastPub = lastWatchNextPublishElapsedMs
            if (lastPub > 0L && (nowElapsed - lastPub) in 0L until WATCH_NEXT_ACTIVE_PLAYBACK_THROTTLE_MS) {
                pendingWatchNextDeferred = true
                return
            }
        }
        store.jobs.launchKeyed(store.parentScope, SettingsCoordinator.JOB_TV_HOME_WATCH_NEXT, store.ioDispatcher) {
            delay(400L)
            val st = store.uiStateHolder.value
            if (st.isProfileSelectionRequired) return@launchKeyed
            val raw = catalogIndex.takeIf { it.channels.isNotEmpty() }
            if (!st.hasLoadedCatalog || !hasLoadedRecordings || !hasLoadedReplays) return@launchKeyed
            val trashed = st.trashedRecordingIds
            val downloads = currentRawDownloads(st).associateBy { it.downloadId }
            fun canPublish(dl: VodDownloadEntity): Boolean {
                val current = store.uiStateHolder.value
                return dl.status == VodDownloadEntity.STATUS_COMPLETED && dl.localPath.isNotBlank() &&
                    !current.isProfileSelectionRequired && current.activeProfile.id == st.activeProfile.id &&
                    store.parentalSession.canAccessOfflineDownload(dl, current)
            }
            val visibleProgress = progressItems.filterNot {
                if (it.itemType.equals("offline_vod", ignoreCase = true)) {
                    return@filterNot downloads[it.itemId]?.let(::canPublish) != true
                }
                (it.itemType.equals("recording", ignoreCase = true) || it.itemType.equals("dvr", ignoreCase = true)) &&
                    it.itemId in trashed
            }
            val visibleRecordings = if (trashed.isEmpty()) st.recordings else st.recordings.filterNot { it.id in trashed }
            val restricted = st.effectiveParentRules.restricted
            store.tvHomeHook.publishWatchNext(
                progressItems = visibleProgress,
                canPublishDownload = ::canPublish,
                recordings = visibleRecordings,
                allEnabledChannels = raw?.channels ?: st.allEnabledChannels,
                liveReplayIds = st.sportsReplays.map { it.replayId }.toSet(),
                channelPrefs = st.channelPrefs,
                channelsByIdOverride = raw?.byId,
                channelsByFeedKey = if (restricted) raw?.byFeedKey else null,
                channelsByNormTitle = if (restricted) raw?.byNormTitle else null,
            )
            lastWatchNextPublishElapsedMs = store.storePlatform.elapsedRealtimeMs()
            pendingWatchNextDeferred = false
        }
    }

    internal fun flushDeferredTvHomeWatchNextSync() {
        if (pendingWatchNextDeferred) {
            pendingWatchNextDeferred = false
            scheduleTvHomeWatchNextSync(rawContinueWatching, force = true)
        }
    }

    suspend fun reloadCatalogFromDb(force: Boolean = false) {
        catalogLoadMutex.withLock {
            val catalogRev = SyncRepository.catalogRevision.value
            val (sources, groupPrefsList, channelPrefsList) = withContext(store.ioDispatcher) {
                val srcs = store.db.playlistSourceDao().getAll()
                val gps = store.db.groupPrefDao().getAll()
                val cps = store.db.channelPrefDao().getAll()
                Triple(srcs, gps, cps)
            }
            val curSourceKeys = sourceKeysOf(sources)
            val curSourceEpgOffsets = sourceEpgOffsetsOf(sources)
            val curSourceConnLimits = sourceConnLimitsOf(sources)
            val channelMap = channelPrefsList.associateBy { it.channelId }
            val uiSnap = store.uiStateHolder.value
            val alreadyPublishedSame = !force &&
                catalogProjectionGen.get() > 0L &&
                catalogIndex.channels.isNotEmpty() &&
                lastObservedCatalogRev == catalogRev &&
                lastObservedSourceKeys == curSourceKeys &&
                lastObservedGroupPrefs == groupPrefsList &&
                lastObservedChannelPrefsById == channelMap &&
                lastObservedParentRules == uiSnap.parent &&
                lastObservedProfileId == uiSnap.activeProfile.id
            if (alreadyPublishedSame) {
                latestDbSources = sources
                if (uiSnap.sources != sources) {
                    store.uiStateHolder.update { it.copy(sources = sources) }
                }
                val epgOffsetsChanged = lastObservedSourceEpgOffsets != null && lastObservedSourceEpgOffsets != curSourceEpgOffsets
                val connLimitsChanged = lastObservedSourceConnLimits != null && lastObservedSourceConnLimits != curSourceConnLimits
                lastObservedSourceEpgOffsets = curSourceEpgOffsets
                lastObservedSourceConnLimits = curSourceConnLimits
                if (connLimitsChanged) {
                    store.multiView.refreshConnectionBudgetAsync(sources.filter { it.enabled })
                }
                if (epgOffsetsChanged) {
                    store.epgGuide.rebuildEpgAndSportsIndex()
                }
                return@withLock
            }
            val rawAllEnabled = if (!force &&
                catalogIndex.channels.isNotEmpty() &&
                lastObservedCatalogRev == catalogRev &&
                lastObservedSourceKeys == curSourceKeys
            ) {
                catalogIndex.channels
            } else {
                withContext(store.ioDispatcher) {
                    store.db.readChannelCatalog(rawEnabledChannelsById).also {
                        catalogIndex = CatalogIndex.forPlayback(it)
                    }
                }
            }
            val groupMap = groupPrefsList.associateBy { it.groupKey }
            val hiddenSet = groupPrefsList.filter { it.hidden }.map { it.groupKey }.toSet()
            latestDbSources = sources
            latestDbGroupPrefs = groupMap
            latestDbHiddenGroups = hiddenSet
            latestDbChannelPrefs = channelMap
            seedInitialFavoritesIfNeeded(hiddenSet)
            val published = projectCatalogOffMain(
                sources = sources,
                rawAllEnabled = rawAllEnabled,
                groupPrefsOverride = groupMap,
                hiddenGroupsOverride = hiddenSet,
                channelPrefsOverride = channelMap,
                recomputeConnectionBudget = true,
                rebuildEpgAndSports = true,
                triggerPostLoadActions = false,
            )
            if (published) {
                lastObservedSourceKeys = curSourceKeys
                lastObservedSourceEpgOffsets = curSourceEpgOffsets
                lastObservedSourceConnLimits = curSourceConnLimits
                lastObservedGroupPrefs = groupPrefsList
                lastObservedChannelPrefsById = channelMap
                lastObservedCatalogRev = catalogRev
                lastObservedParentRules = store.uiStateHolder.value.parent
                lastObservedProfileId = store.uiStateHolder.value.activeProfile.id
            }
        }
    }

    suspend fun projectCatalogOffMain(
        sources: List<PlaylistSourceEntity>,
        rawAllEnabled: List<ChannelEntity>,
        groupPrefsOverride: Map<String, GroupPrefEntity>? = null,
        hiddenGroupsOverride: Set<String>? = null,
        channelPrefsOverride: Map<String, ChannelPrefEntity>? = null,
        recomputeConnectionBudget: Boolean = false,
        rebuildEpgAndSports: Boolean = false,
        triggerPostLoadActions: Boolean = false,
        authoritativeFromDb: Boolean = false,
    ): Boolean {
        val gen = catalogProjectionGen.incrementAndGet()
        val snap = store.uiStateHolder.value
        // H34: Prefer latest DB-observed truth over snap defaults so competing projections cannot
        // publish empty sources or drop hidden groups / channel prefs during startup or profile switches.
        val effSources = if (authoritativeFromDb) sources else (latestDbSources ?: sources)
        val effGroupPrefs = groupPrefsOverride ?: latestDbGroupPrefs ?: snap.groupPrefs
        val effHiddenGroups = hiddenGroupsOverride ?: latestDbHiddenGroups ?: snap.hiddenGroups
        val effChannelPrefs = channelPrefsOverride ?: latestDbChannelPrefs ?: snap.channelPrefs
        val effParent = ParentalGate.effectiveRules(snap.parent, snap.activeProfile)
        val effProfile = snap.activeProfile
        val hasProfileGroupFilter = !effProfile.allowedGroupsJson.isNullOrBlank()
        val hasProfileCountryFilter = ProfileController.parseCountryFilter(effProfile.countryFilterJson)?.isActive == true
        val hasProfileFilter = hasProfileGroupFilter || hasProfileCountryFilter
        val effRecordings = snap.recordings
        val effContinueWatching = allProgressRows
        val effVodDownloads = currentRawDownloads(snap)
        val enabled = effSources.filter { it.enabled }
        val loadedIndex = catalogIndex

        val computed = withContext(store.defaultDispatcher) {
            val profilePredicate = if (hasProfileFilter) {
                ProfileController.compileChannelFilter(effProfile)
            } else {
                null
            }
            val sourceTypesById = if (hasProfileCountryFilter) {
                effSources.associate { it.id to it.sourceType }
            } else {
                emptyMap()
            }
            val permitted = if (!effParent.restricted && (profilePredicate == null || profilePredicate.isUnrestricted)) {
                rawAllEnabled
            } else {
                rawAllEnabled.filter { ch ->
                    val customGroup = effChannelPrefs[ch.channelId]?.customGroup
                    (!effParent.restricted || ParentalGate.allowsChannel(
                        channel = ch,
                        rules = effParent,
                        customGroup = customGroup,
                    )) && (profilePredicate == null || profilePredicate.allows(
                        channel = ch,
                        customGroup = customGroup,
                        sourceType = sourceTypesById[ch.sourceId],
                    ))
                }
            }
            val grouping = ChannelGrouping.read(store.prefs, effProfile.id)
            val allowed = grouping.project(permitted, enabled)
            val (visibleFiltered, orderedBuckets) = applyChannelFiltersAndBuckets(
                allEnabled = allowed,
                hiddenGroups = effHiddenGroups,
                groupPrefs = effGroupPrefs,
                channelPrefs = effChannelPrefs,
                parent = effParent,
                sources = effSources,
                activeProfile = effProfile,
                parentAlreadyFiltered = true,
                favoriteChannelIds = snap.favoriteChannelIds,
            )
            val raw = if (loadedIndex.channels === rawAllEnabled) loadedIndex else CatalogIndex(rawAllEnabled)
            val allowedById = if (allowed === rawAllEnabled) raw.byId else allowed.associateBy { it.channelId }
            val filteredCw = store.parentalSession.filterContinueWatchingForParent(
                items = effContinueWatching,
                parent = snap.parent,
                recordings = effRecordings,
                raw = raw,
                channelPrefs = effChannelPrefs,
                activeProfile = effProfile,
                vodDownloads = effVodDownloads,
                stateForOfflineCheck = snap,
            )
            val progressMap = filteredCw.associateBy { it.itemKey }
            val customGroups = extractAvailableCustomGroups(effChannelPrefs, effParent)
            if (recomputeConnectionBudget) {
                store.feedHealthStore.reconcileCatalogTitles(allowedById)
            }
            val fastBudget = MultiViewBudgetPolicy.computeBudget(
                enabledSources = enabled,
                deviceDecoderCap = snap.multiViewDecoderCap,
                accountBySource = snap.multiViewBudget.accountBySource,
                eligibleChannels = allowed,
                maxDistinctVisibleChannels = visibleFiltered.size,
            )
            val previewState = snap.copy(
                hasLoadedCatalog = true,
                catalogFromDatabase = true,
                sources = effSources,
                groupPrefs = effGroupPrefs,
                hiddenGroups = effHiddenGroups,
                channelPrefs = effChannelPrefs,
                allEnabledChannels = allowed,
                visibleChannels = visibleFiltered,
                buckets = orderedBuckets,
                selectedBucket = snap.selectedBucket?.takeIf { it in orderedBuckets },
                availableCustomGroups = customGroups,
                continueWatching = filteredCw.take(30),
                progressByKey = progressMap,
            )
            // H16: Re-filter offline downloads (including saved catch-up rows) against the newly projected channels.
            val filteredDownloads = effVodDownloads.filter {
                store.parentalSession.canAccessOfflineDownload(it, previewState)
            }
            val unifiedCw = computeUnifiedContinueWatching(previewState.copy(vodDownloads = filteredDownloads))
            CatalogProjectionResult(
                grouping = grouping,
                manualGroups = if (allowed === permitted) emptyMap() else allowed.asSequence()
                    .filter { ChannelGrouping.isManualKey(it.canonicalKey) }.groupBy { it.canonicalKey },
                allowed = allowed,
                allowedById = allowedById,
                visible = VisibleIndex(visibleFiltered),
                buckets = orderedBuckets,
                continueWatching = filteredCw.take(30),
                progressByKey = progressMap,
                unifiedContinueWatching = unifiedCw,
                vodDownloads = filteredDownloads,
                customGroups = customGroups,
                unhealthyIds = store.feedHealthStore.unhealthyChannelIds(),
                budget = fastBudget,
            )
        }

        var published = false
        store.uiStateHolder.update { cur ->
            // Check under the same lock that publishes a profile change. Updating lookup
            // indexes outside that boundary could reintroduce the previous profile's feeds.
            if (catalogProjectionGen.get() != gen || cur.parent != snap.parent || cur.activeProfile != effProfile) {
                return@update cur
            }
            enabledChannelsById = computed.allowedById
            visibleIndex = computed.visible
            manualFeedGroups = computed.manualGroups
            published = true
            val next = cur.copy(
                hasLoadedCatalog = true,
                catalogFromDatabase = true,
                sources = effSources,
                groupPrefs = effGroupPrefs,
                hiddenGroups = effHiddenGroups,
                channelPrefs = effChannelPrefs,
                channelGrouping = computed.grouping,
                channelGroupingProfileId = effProfile.id,
                allEnabledChannels = computed.allowed,
                visibleChannels = computed.visible.channels,
                ftsSearchChannelIds = null,
                epgSearchResults = emptyList(),
                liveNowSearchResults = emptyList(),
                catalogRevision = cur.catalogRevision + 1L,
                buckets = computed.buckets,
                selectedBucket = cur.selectedBucket?.takeIf { it in computed.buckets },
                availableCustomGroups = computed.customGroups,
                continueWatching = computed.continueWatching,
                progressByKey = computed.progressByKey,
                unifiedContinueWatching = computed.unifiedContinueWatching,
                vodDownloads = computed.vodDownloads,
                unhealthyChannelIds = computed.unhealthyIds,
            )
            // Download rows and session changes do not invalidate a projection, so rows
            // captured before the computation must not replace newer ones here.
            val latestDownloads = currentRawDownloads(cur)
            if (latestDownloads === effVodDownloads && sameProjectionSessionGuard(cur, snap)) {
                next.withLatestWatchProgress(effContinueWatching)
            } else {
                projectWatchProgress(
                    next.copy(
                        vodDownloads = latestDownloads.filter { store.parentalSession.canAccessOfflineDownload(it, next) },
                    ),
                    allProgressRows,
                )
            }
        }
        if (!published) return false
        scheduleCatalogIndexPrewarm(catalogIndex)
        // A nonempty previous result may still omit a newly visible group.
        store.uiStateHolder.value.directorySearchQuery.takeIf { it.isNotBlank() }?.let {
            store.epgGuide.setDirectorySearchQuery(it)
        }
        store.diagnostics.retainSources(enabled.mapTo(mutableSetOf()) { it.id })
        store.sports.invalidateMatchCache()
        if (!store.uiStateHolder.value.isSyncing) {
            store.sync.publishSyncStatusText(store.sync.computeIdleSyncStatusText(effSources, computed.visible.channels.size))
        }
        val latestForBudget = store.uiStateHolder.value
        if (latestForBudget.multiViewDecoderCap == snap.multiViewDecoderCap &&
            latestForBudget.multiViewBudget.accountBySource == snap.multiViewBudget.accountBySource
        ) {
            store.multiView.enforceMultiViewBudgetOnActiveSlots(computed.budget)
        } else {
            store.multiView.refreshProfileBudget()
        }
        store.rehydratePendingCastTargetIfNeededInternal()
        if (recomputeConnectionBudget) {
            store.multiView.refreshConnectionBudgetAsync(enabled)
        }
        store.sync.scheduleStartupCatalogCacheSave()
        store.epgGuide.refreshGuideHealth()
        if (rebuildEpgAndSports) {
            store.epgGuide.rebuildEpgAndSportsIndex()
            scheduleTvHomeChannelSync()
            scheduleTvHomeWatchNextSync(rawContinueWatching)
        }
        if (triggerPostLoadActions) {
            maybeRestoreProcessDeathState(computed.allowed)
            val deepLinkConsumed = store.deepLinks.maybeExecutePendingDeepLink()
            if (!deepLinkConsumed && store.deepLinks.pendingDeepLink == null) {
                store.deepLinks.maybeAutoResumeLastChannel(computed.visible.channels)
            }
        }
        return true
    }

    private data class CatalogProjectionResult(
        val grouping: ChannelGrouping,
        val manualGroups: Map<String, List<ChannelEntity>>,
        val allowed: List<ChannelEntity>,
        val allowedById: Map<String, ChannelEntity>,
        val visible: VisibleIndex,
        val buckets: List<String>,
        val continueWatching: List<PlaybackProgressEntity>,
        val progressByKey: Map<String, PlaybackProgressEntity>,
        val unifiedContinueWatching: List<UnifiedContinueWatchingItem>,
        val vodDownloads: List<VodDownloadEntity>,
        val customGroups: List<String>,
        val unhealthyIds: Set<String>,
        val budget: MultiViewBudget,
    )

    private fun maybeRestoreProcessDeathState(allowedChannels: List<ChannelEntity>) {
        if (allowedChannels.isEmpty()) return
        // D-17: keep restored Multi-View tiles pending until a PIN-verified profile replaces the locked placeholder.
        if (store.uiStateHolder.value.isProfileSelectionRequired) {
            store.hostLifecycle.multiViewRestoreDeferredByProfilePicker = true
            return
        }
        store.multiView.maybeRestorePendingTiles(allowedChannels)
    }

    /** Raw rows once they have loaded, even when empty, so a deleted last download stays deleted. */
    fun currentRawDownloads(state: MainUiState): List<VodDownloadEntity> {
        val raw = rawVodDownloads
        return if (hasLoadedVodDownloads || raw.isNotEmpty()) raw else state.vodDownloads
    }

    private fun sameDownloadAccess(a: List<VodDownloadEntity>, b: List<VodDownloadEntity>): Boolean =
        a === b || (a.size == b.size && a.indices.all { i ->
            val left = a[i]
            val right = b[i]
            left.downloadId == right.downloadId && left.profileId == right.profileId &&
                left.sourceId == right.sourceId && left.itemId == right.itemId && left.status == right.status &&
                left.subtitle == right.subtitle && left.markersJson == right.markersJson &&
                left.plexUserUuid == right.plexUserUuid && left.plexServerMachineId == right.plexServerMachineId
        })

    // Room can publish a bookmark change while another observer is computing off-main.
    // Check the captured list under the UI update lock so an older projection cannot
    // drop a newly loaded bookmark or restore one that playback just cleared.
    private fun MainUiState.withLatestWatchProgress(captured: List<PlaybackProgressEntity>): MainUiState {
        val latest = allProgressRows
        return if (latest === captured) this else projectWatchProgress(this, latest)
    }

    fun projectWatchProgress(state: MainUiState, items: List<PlaybackProgressEntity>): MainUiState {
        val progress = store.parentalSession.filterContinueWatchingForParent(
            items = items.filter { it.profileId == state.activeProfile.id },
            parent = state.parent,
            recordings = state.recordings,
            channelPrefs = state.channelPrefs,
            activeProfile = state.activeProfile,
            vodDownloads = state.vodDownloads,
            stateForOfflineCheck = state,
        )
        val projected = state.copy(continueWatching = progress.take(30), progressByKey = progress.associateBy { it.itemKey })
        return projected.copy(unifiedContinueWatching = computeUnifiedContinueWatching(projected))
    }

    private fun sameProjectionSessionGuard(cur: MainUiState, snap: MainUiState): Boolean =
        cur.parent == snap.parent &&
            cur.activeProfile == snap.activeProfile &&
            cur.plex.homeSessionLocked == snap.plex.homeSessionLocked &&
            cur.plex.activeHomeUserUuid == snap.plex.activeHomeUserUuid &&
            cur.plex.serverMachineId == snap.plex.serverMachineId &&
            cur.jellyfin.isConfigured == snap.jellyfin.isConfigured &&
            cur.jellyfin.serverUrl == snap.jellyfin.serverUrl &&
            cur.jellyfin.userId == snap.jellyfin.userId

    private data class ContinueWatchingSnapshot(
        val continueWatching: List<PlaybackProgressEntity>,
        val progressByKey: Map<String, PlaybackProgressEntity>,
        val unifiedContinueWatching: List<UnifiedContinueWatchingItem>,
    )

    private fun computeContinueWatchingSnapshot(
        snap: MainUiState,
        progress: List<PlaybackProgressEntity>,
        recordings: List<Recording> = snap.recordings,
        rawDownloads: List<VodDownloadEntity> = currentRawDownloads(snap),
        previewState: MainUiState = snap,
    ): ContinueWatchingSnapshot {
        val cw = store.parentalSession.filterContinueWatchingForParent(
            items = progress,
            parent = snap.parent,
            recordings = recordings,
            channelPrefs = snap.channelPrefs,
            activeProfile = snap.activeProfile,
            vodDownloads = rawDownloads,
            stateForOfflineCheck = snap,
        )
        val map = cw.associateBy { it.itemKey }
        val top30 = cw.take(30)
        val ucw = computeUnifiedContinueWatching(
            previewState.copy(continueWatching = top30, progressByKey = map),
        )
        return ContinueWatchingSnapshot(top30, map, ucw)
    }

    private fun publishContinueWatchingSnapshot(
        snap: MainUiState,
        snapshot: ContinueWatchingSnapshot,
        capturedProgress: List<PlaybackProgressEntity>? = null,
        fallbackProgress: () -> List<PlaybackProgressEntity> = { allProgressRows },
        abortIf: (MainUiState) -> Boolean = { false },
        guardMatch: (MainUiState) -> Boolean = { sameProjectionSessionGuard(it, snap) },
        onGuardMatch: (MainUiState) -> MainUiState = { it },
        onGuardMismatch: (MainUiState) -> MainUiState = { it },
    ) {
        store.uiStateHolder.update { cur ->
            if (abortIf(cur)) return@update cur
            if (!guardMatch(cur)) {
                return@update projectWatchProgress(onGuardMismatch(cur), fallbackProgress())
            }
            val applied = onGuardMatch(cur).copy(
                continueWatching = snapshot.continueWatching,
                progressByKey = snapshot.progressByKey,
                unifiedContinueWatching = snapshot.unifiedContinueWatching,
            )
            if (capturedProgress != null) applied.withLatestWatchProgress(capturedProgress) else applied
        }
    }

    /** C7: Seed initial favorites before the first hidden-group projection so favoriteDao.observeAll does not re-project. */
    private suspend fun seedInitialFavoritesIfNeeded(hiddenGroups: Set<String>) {
        if (hiddenGroups.isEmpty() || hasLoadedFavoritesFromRoom) return
        val pid = store.uiStateHolder.value.activeProfile.id
        val dbFavs = withContext(store.ioDispatcher) { store.db.favoriteDao().getAll(pid) }
        val favOrder = dbFavs.map { it.channelId }
        val favIds = favOrder.toSet()
        store.uiStateHolder.update { cur ->
            if (hasLoadedFavoritesFromRoom || cur.activeProfile.id != pid) {
                cur
            } else {
                cur.copy(favoriteChannelIds = favIds, favoriteOrderIds = favOrder)
            }
        }
    }

    fun cancelDbObservers() {
        dbObserverJobs.forEach { it.cancel() }
        dbObserverJobs = emptyList()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeDatabase() {
        cancelDbObservers()
        val observed = mutableListOf<Job>()
        val activeProfileIds = store.uiStateHolder.raw.map { it.activeProfile.id }.distinctUntilChanged()
        val iptvLiveEnabled = store.uiStateHolder.raw.map { it.enabledModules.iptvLive }.distinctUntilChanged()

        observed += store.jobs.launchTracked(store.parentScope) {
            store.db.recordingDao().observe().collectLatest { all ->
                rawRecordings = all
                val snap = store.uiStateHolder.value
                val progress = allProgressRows
                val (recs, cwSnap) = withContext(store.defaultDispatcher) {
                    val filteredRecs = store.parentalSession.filterRecordingsForState(all, snap)
                    filteredRecs to computeContinueWatchingSnapshot(
                        snap = snap,
                        progress = progress,
                        recordings = filteredRecs,
                        previewState = snap.copy(recordings = filteredRecs),
                    )
                }
                publishContinueWatchingSnapshot(
                    snap = snap,
                    snapshot = cwSnap,
                    capturedProgress = progress,
                    onGuardMatch = { it.copy(recordings = recs) },
                    onGuardMismatch = { it.copy(recordings = store.parentalSession.filterRecordingsForState(all, it)) },
                )
                hasLoadedRecordings = true
                scheduleTvHomeWatchNextSync(rawContinueWatching)
                store.deepLinks.maybeExecutePendingDeepLink()
            }
        }
        observed += store.jobs.launchTracked(store.parentScope) {
            activeProfileIds.flatMapLatest { pid ->
                store.db.playbackProgressDao().observeAll(pid)
            }.collectLatest { items ->
                allProgressByKey = items.associateBy { it.itemKey }
                allProgressRows = items
                val snap = store.uiStateHolder.value
                val cwSnap = withContext(store.defaultDispatcher) {
                    computeContinueWatchingSnapshot(snap = snap, progress = items)
                }
                publishContinueWatchingSnapshot(
                    snap = snap,
                    snapshot = cwSnap,
                    fallbackProgress = { items },
                    guardMatch = { sameProjectionSessionGuard(it, snap) && sameDownloadAccess(it.vodDownloads, snap.vodDownloads) },
                )
                scheduleTvHomeWatchNextSync(items)
            }
        }
        observed += store.jobs.launchTracked(store.parentScope) {
            iptvLiveEnabled.flatMapLatest { enabled ->
                if (!enabled) emptyFlow() else store.db.multiViewPresetDao().observeAll()
            }.collectLatest { presets ->
                store.uiStateHolder.update { it.copy(multiViewPresets = presets) }
            }
        }
        observed += store.jobs.launchTracked(store.parentScope) {
            iptvLiveEnabled.flatMapLatest { enabled ->
                if (!enabled) emptyFlow() else store.db.extraEpgSourceDao().observeAll()
            }.collectLatest { extraSources ->
                val hosts = withContext(store.ioDispatcher) {
                    val encHosts = store.sync.buildExtraEpgDisplayHosts()
                    val merged = HashMap<String, String>(extraSources.size)
                    for (src in extraSources) {
                        val origin = encHosts[src.id]?.takeIf { it.isNotBlank() }
                            ?: store.sync.extractDisplayOrigin(src.epgUrl)
                        if (origin.isNotEmpty()) merged[src.id] = origin
                    }
                    merged
                }
                store.uiStateHolder.update { it.copy(extraEpgSources = extraSources, extraEpgDisplayHosts = hosts) }
            }
        }
        observed += store.jobs.launchTracked(store.parentScope) {
            store.db.autoDvrRuleDao().observeAll().collectLatest { rules ->
                store.uiStateHolder.update { it.copy(autoDvrRules = rules) }
            }
        }
        observed += store.jobs.launchTracked(store.parentScope) {
            iptvLiveEnabled.flatMapLatest { enabled ->
                if (!enabled) emptyFlow() else SyncRepository.epgRevision
            }.collectLatest { revision ->
                store.uiStateHolder.update { it.copy(epgRevision = revision) }
            }
        }
        observed += store.jobs.launchTracked(store.parentScope) {
            data class CombineTuple(
                val sources: List<PlaylistSourceEntity>,
                val groupPrefs: List<GroupPrefEntity>,
                val channelPrefs: List<ChannelPrefEntity>,
                val catalogRev: Long,
            )
            iptvLiveEnabled.flatMapLatest { enabled ->
                if (!enabled) {
                    lastObservedSourceKeys = null
                    lastObservedSourceEpgOffsets = null
                    lastObservedSourceConnLimits = null
                    lastObservedChannelPrefsById = null
                    lastObservedGroupPrefs = null
                    lastObservedCatalogRev = -1L
                    lastObservedParentRules = null
                    lastObservedProfileId = null
                    emptyFlow()
                } else {
                    combine(
                        store.db.playlistSourceDao().observeAll(),
                        store.db.groupPrefDao().observeAll(),
                        store.db.channelPrefDao().observeAll(),
                        SyncRepository.catalogRevision,
                    ) { sources, groupPrefsList, channelPrefsList, catalogRev ->
                        CombineTuple(sources, groupPrefsList, channelPrefsList, catalogRev)
                    }
                }
            }.collectLatest { (sources, groupPrefsList, channelPrefsList, catalogRev) ->
                catalogLoadMutex.withLock {
                val curSourceKeys = sourceKeysOf(sources)
                val curSourceEpgOffsets = sourceEpgOffsetsOf(sources)
                val curSourceConnLimits = sourceConnLimitsOf(sources)
                val sourcesCatalogChanged = lastObservedSourceKeys != curSourceKeys || lastObservedCatalogRev != catalogRev
                val sourceEpgOffsetsChanged = lastObservedSourceEpgOffsets != null && lastObservedSourceEpgOffsets != curSourceEpgOffsets
                val sourceConnLimitsChanged = lastObservedSourceConnLimits != null && lastObservedSourceConnLimits != curSourceConnLimits
                val groupPrefsChanged = lastObservedGroupPrefs != groupPrefsList
                val channelMap = channelPrefsList.associateBy { it.channelId }
                val prevChMap = lastObservedChannelPrefsById
                var visibilityPrefsChanged = prevChMap == null
                var epgPrefsChanged = prevChMap == null
                // P1-19: Count matched existing keys so equal-size delete+insert swaps never skip deletion checks.
                if (prevChMap != null) {
                    var matchedExisting = 0
                    for ((k, nextP) in channelMap) {
                        val prevP = prevChMap[k]
                        if (prevP == null) {
                            if (nextP.hidden || nextP.customTitle != null || nextP.customGroup != null || nextP.customSortOrder != 0) visibilityPrefsChanged = true
                            if (nextP.customEpgTvgId.isNotEmpty() || nextP.epgOffsetMinutes != 0) epgPrefsChanged = true
                        } else {
                            matchedExisting++
                            if (prevP != nextP) {
                                if (prevP.hidden != nextP.hidden ||
                                    prevP.customTitle != nextP.customTitle ||
                                    prevP.customGroup != nextP.customGroup ||
                                    prevP.customSortOrder != nextP.customSortOrder
                                ) visibilityPrefsChanged = true
                                if (prevP.customEpgTvgId != nextP.customEpgTvgId ||
                                    prevP.epgOffsetMinutes != nextP.epgOffsetMinutes
                                ) epgPrefsChanged = true
                            }
                        }
                    }
                    if (matchedExisting < prevChMap.size) {
                        for ((k, old) in prevChMap) {
                            if (k !in channelMap) {
                                if (old.hidden || old.customTitle != null || old.customGroup != null || old.customSortOrder != 0) visibilityPrefsChanged = true
                                if (old.customEpgTvgId.isNotEmpty() || old.epgOffsetMinutes != 0) epgPrefsChanged = true
                            }
                        }
                    }
                }
                val rawAllEnabled = if (sourcesCatalogChanged) {
                    withContext(store.ioDispatcher) {
                        store.db.readChannelCatalog(rawEnabledChannelsById).also {
                            catalogIndex = CatalogIndex.forPlayback(it)
                        }
                    }
                } else {
                    catalogIndex.channels
                }
                val groupMap = groupPrefsList.associateBy { it.groupKey }
                val hiddenSet = groupPrefsList.filter { it.hidden }.map { it.groupKey }.toSet()
                // H34: Publish latest DB truth before projecting so competing projections use fresh sources/prefs.
                latestDbSources = sources
                latestDbGroupPrefs = groupMap
                latestDbHiddenGroups = hiddenSet
                latestDbChannelPrefs = channelMap
                val needsProjection = sourcesCatalogChanged || groupPrefsChanged || visibilityPrefsChanged || lastObservedSourceKeys == null
                if (!needsProjection || !store.uiStateHolder.value.enabledModules.iptvLive) {
                    store.uiStateHolder.update {
                        it.copy(
                            sources = sources,
                            channelPrefs = channelMap,
                            replayWindowProgramsByChannelId = if (epgPrefsChanged || sourceEpgOffsetsChanged) {
                                emptyMap()
                            } else it.replayWindowProgramsByChannelId,
                        )
                    }
                    if (store.uiStateHolder.value.enabledModules.iptvLive) {
                        if (sourceConnLimitsChanged) {
                            store.multiView.refreshConnectionBudgetAsync(sources.filter { it.enabled })
                        }
                        if (epgPrefsChanged || sourceEpgOffsetsChanged) {
                            store.epgGuide.rebuildEpgAndSportsIndex()
                        }
                        lastObservedSourceKeys = curSourceKeys
                        lastObservedSourceEpgOffsets = curSourceEpgOffsets
                        lastObservedSourceConnLimits = curSourceConnLimits
                        lastObservedGroupPrefs = groupPrefsList
                        lastObservedChannelPrefsById = channelMap
                        lastObservedCatalogRev = catalogRev
                        lastObservedParentRules = store.uiStateHolder.value.parent
                        lastObservedProfileId = store.uiStateHolder.value.activeProfile.id
                    }
                    return@withLock
                }
                seedInitialFavoritesIfNeeded(hiddenSet)
                var published = false
                var attempt = 0
                while (!published && attempt < 5) {
                    attempt++
                    published = projectCatalogOffMain(
                        sources = sources,
                        rawAllEnabled = rawAllEnabled,
                        groupPrefsOverride = groupMap,
                        hiddenGroupsOverride = hiddenSet,
                        channelPrefsOverride = channelMap,
                        recomputeConnectionBudget = sourcesCatalogChanged || sourceConnLimitsChanged,
                        rebuildEpgAndSports = sourcesCatalogChanged || groupPrefsChanged || epgPrefsChanged || sourceEpgOffsetsChanged || visibilityPrefsChanged,
                        triggerPostLoadActions = sourcesCatalogChanged,
                        authoritativeFromDb = true,
                    )
                    if (!published) {
                        kotlinx.coroutines.yield()
                    }
                }
                if (published) {
                    lastObservedSourceKeys = curSourceKeys
                    lastObservedSourceEpgOffsets = curSourceEpgOffsets
                    lastObservedSourceConnLimits = curSourceConnLimits
                    lastObservedGroupPrefs = groupPrefsList
                    lastObservedChannelPrefsById = channelMap
                    lastObservedCatalogRev = catalogRev
                    lastObservedParentRules = store.uiStateHolder.value.parent
                    lastObservedProfileId = store.uiStateHolder.value.activeProfile.id
                }
                }
            }
        }
        observed += store.jobs.launchTracked(store.parentScope) {
            combine(iptvLiveEnabled, activeProfileIds) { enabled, pid -> enabled to pid }
                .distinctUntilChanged()
                .flatMapLatest { (enabled, pid) ->
                    if (!enabled) emptyFlow() else store.db.favoriteDao().observeAll(pid)
                }.collectLatest { favs ->
                    hasLoadedFavoritesFromRoom = true
                    val favIds = favs.map { f -> f.channelId }.toSet()
                    val prevFavIds = store.uiStateHolder.value.favoriteChannelIds
                    store.uiStateHolder.update {
                        it.copy(
                            favoriteChannelIds = favIds,
                            favoriteOrderIds = favs.map { f -> f.channelId },
                        )
                    }
                    // A1 (Noah's decision): Favourites remain visible even when their group is switched off;
                    // re-project when favourite membership changes while any group is hidden.
                    if (favIds != prevFavIds && latestDbHiddenGroups?.isNotEmpty() == true && catalogProjectionGen.get() > 0L) {
                        val rawAll = catalogIndex.channels
                        val srcs = latestDbSources ?: store.uiStateHolder.value.sources
                        if (rawAll.isNotEmpty()) {
                            projectCatalogOffMain(
                                sources = srcs,
                                rawAllEnabled = rawAll,
                                groupPrefsOverride = latestDbGroupPrefs,
                                hiddenGroupsOverride = latestDbHiddenGroups,
                                channelPrefsOverride = latestDbChannelPrefs,
                                recomputeConnectionBudget = false,
                                rebuildEpgAndSports = false,
                                triggerPostLoadActions = false,
                            )
                        }
                    }
                    scheduleTvHomeChannelSync()
                    if (catalogProjectionGen.get() > 0L) store.sync.scheduleStartupCatalogCacheSave()
                }
        }
        observed += store.jobs.launchTracked(store.parentScope) {
            combine(iptvLiveEnabled, activeProfileIds) { enabled, pid -> enabled to pid }
                .distinctUntilChanged()
                .flatMapLatest { (enabled, pid) ->
                    if (!enabled) emptyFlow() else store.db.recentChannelDao().observeRecents(40, pid)
                }.collectLatest { recents ->
                    hasLoadedRecentsFromRoom = true
                    store.uiStateHolder.update { it.copy(recentChannelIds = recents.map { r -> r.channelId }) }
                    if (catalogProjectionGen.get() > 0L) store.sync.scheduleStartupCatalogCacheSaveForRecents()
                }
        }
        observed += store.jobs.launchTracked(store.parentScope) {
            var lastDownloadEmitAtMs = 0L
            var lastDownloadStatusSignature: List<Triple<String, String, String>>? = null
            activeProfileIds.flatMapLatest { pid ->
                store.db.vodDownloadDao().observeForProfile(pid).distinctUntilChanged()
            }.collectLatest { downloads ->
                val statusSignature = downloads.map { Triple(it.downloadId, it.status, it.errorDetail) }
                if (statusSignature == lastDownloadStatusSignature) {
                    val elapsed = store.storePlatform.currentTimeMs() - lastDownloadEmitAtMs
                    if (elapsed in 0L until 450L) {
                        kotlinx.coroutines.delay(450L - elapsed)
                    }
                }
                rawVodDownloads = downloads
                val snap = store.uiStateHolder.value
                val progress = allProgressRows
                val (dls, cwSnap) = withContext(store.defaultDispatcher) {
                    val filteredDls = downloads.filter { store.parentalSession.canAccessOfflineDownload(it, snap) }
                    filteredDls to computeContinueWatchingSnapshot(
                        snap = snap,
                        progress = progress,
                        rawDownloads = downloads,
                        previewState = snap.copy(vodDownloads = filteredDls),
                    )
                }
                lastDownloadEmitAtMs = store.storePlatform.currentTimeMs()
                val priorDownloadStatus = lastDownloadStatusSignature
                lastDownloadStatusSignature = statusSignature
                publishContinueWatchingSnapshot(
                    snap = snap,
                    snapshot = cwSnap,
                    capturedProgress = progress,
                    onGuardMatch = { it.copy(vodDownloads = dls) },
                    onGuardMismatch = {
                        it.copy(vodDownloads = downloads.filter { dl -> store.parentalSession.canAccessOfflineDownload(dl, it) })
                    },
                )
                hasLoadedVodDownloads = true
                if (statusSignature != priorDownloadStatus) scheduleTvHomeWatchNextSync(allProgressRows)
                store.deepLinks.maybeExecutePendingDeepLink()
            }
        }
        observed += store.jobs.launchTracked(store.parentScope) {
            combine(
                store.db.playbackProgressDao().observeUnratedCatchup().distinctUntilChanged(),
                SyncRepository.epgRevision,
                // Offsets, guide overrides and channels can load after the saved rows.
                store.uiStateHolder.raw.map { Triple(it.sources, it.channelPrefs, it.catalogRevision) }.distinctUntilChanged(),
            ) { rows, epgRevision, (sources, channelPrefs, _) ->
                rows to Triple(epgRevision, sources, channelPrefs)
            }.collectLatest { (rows, guide) -> saveMissingCatchupRatings(rows, guide) }
        }
        observed += store.jobs.launchTracked(store.parentScope) {
            store.uiState.map { Triple(it.iptvVod.items, it.vodDownloads, it.effectiveParentRules.restricted) }
                .distinctUntilChanged { a, b -> a.first === b.first && a.second === b.second && a.third == b.third }
                .collectLatest { saveMissingAdultFlags() }
        }
        if (store.resolvedReminderAlarms.deliversWithoutAppCode) {
            observed += store.jobs.launchTracked(store.parentScope) {
                combine(
                    store.uiState.map { st ->
                        listOf(st.parent, st.activeProfile, st.channelPrefs, st.sources, st.catalogRevision, st.reminders)
                    }.distinctUntilChanged(),
                    SyncRepository.epgRevision,
                ) { snapshot, epgRev -> snapshot to epgRev }
                    .distinctUntilChanged()
                    .collect { store.reminders.reconcileDeliveryAccess() }
            }
        }
        observed += store.jobs.launchTracked(store.parentScope) {
            var firstLoad = true
            iptvLiveEnabled.flatMapLatest { enabled ->
                if (!enabled) emptyFlow() else store.db.reminderDao().observePending()
            }.collectLatest { pendingReminders ->
                if (firstLoad) {
                    firstLoad = false
                    store.reminders.onStoredRemindersLoaded(pendingReminders)
                }
                store.uiStateHolder.update { it.copy(reminders = pendingReminders) }
                val activeId = store.uiStateHolder.value.activeReminderBanner?.reminder?.reminderId
                if (activeId != null && pendingReminders.none { it.reminderId == activeId }) {
                    val stillExists = withContext(store.ioDispatcher) {
                        store.db.reminderDao().getById(activeId) != null
                    }
                    if (!stillExists) store.dismissReminderBanner(acknowledge = false)
                }
            }
        }
        observed += store.jobs.launchTracked(store.parentScope) {
            // Every sync metadata write re-emits both queries. Only replays and priorities affect this projection.
            combine(
                store.db.sportsReplayDao().observeAll().distinctUntilChanged(),
                store.db.playlistSourceDao().observeAll()
                    .map { srcs -> srcs.associate { it.id to it.priority } }
                    .distinctUntilChanged(),
            ) { reps, priorities ->
                reps to priorities
            }.collectLatest { (reps, priorities) ->
                val (deduped, countsBySource) = withContext(store.defaultDispatcher) {
                    val valid = reps.filter { SportsReplayFilter.isReplayItem(it.categoryName, it.title) }
                    val counts = valid.groupingBy { it.sourceId }.eachCount()
                    SportsReplayFilter.deduplicateReplays(valid, priorities) to counts
                }
                rawReplays = deduped
                store.sports.bumpReplaysGen()
                store.uiStateHolder.update { cur ->
                    val effRules = ParentalGate.effectiveRules(cur.parent, cur.activeProfile)
                    val visibleReplays = if (effRules.restricted && effRules.lockReplays) {
                        emptyList()
                    } else {
                        rawReplays.filter {
                            ParentalGate.allowsVodCategory(it.categoryName, effRules) &&
                                ProfileController.allowsVodCategory(it.categoryName, cur.activeProfile)
                        }
                    }
                    cur.copy(
                        sportsReplays = visibleReplays,
                        replayCountsBySource = countsBySource,
                    )
                }
                hasLoadedReplays = true
                scheduleTvHomeWatchNextSync(allProgressRows)
                store.sports.catalogIndex?.replays = store.uiStateHolder.value.sportsReplays
                store.sports.recomputeMatchedSports()
                store.rehydratePendingCastTargetIfNeededInternal()
                store.deepLinks.maybeExecutePendingDeepLink()
            }
        }
        observed += store.jobs.launchTracked(store.parentScope) {
            store.db.myTeamDao().observeAll().collectLatest { teams ->
                store.uiStateHolder.update { it.copy(myTeamEntities = teams) }
                store.sports.recomputeMatchedSports()
            }
        }
        observed += store.jobs.launchTracked(store.parentScope) {
            store.uiStateHolder.raw
                .map { Triple(it.plex.hubs, it.jellyfin.resumeItems, it.enabledModules) }
                .distinctUntilChanged()
                .collectLatest {
                    withContext(store.defaultDispatcher) { refreshUnifiedContinueWatching() }
                }
        }
        observed += store.jobs.launchTracked(store.parentScope) {
            store.uiStateHolder.raw.map { it.isParentPinVerified }.distinctUntilChanged().collect { verified ->
                if (!verified) store.plexController.onParentAccessRevoked()
            }
        }
        observed += store.jobs.launchTracked(store.parentScope, store.mainImmediate) {
            store.localMediaController.state.collect { localState ->
                store.uiStateHolder.update { cur ->
                    if (cur.localMedia == localState) cur else cur.copy(localMedia = localState)
                }
            }
        }
        observed += store.jobs.launchTracked(store.parentScope, store.mainImmediate) {
            store.hostLifecycle.backgroundPipEndedRevision.collect { rev ->
                store.uiStateHolder.update { cur ->
                    if (cur.backgroundPipEndedRevision == rev) cur else cur.copy(backgroundPipEndedRevision = rev)
                }
            }
        }
        observed += store.jobs.launchTracked(store.parentScope, store.mainImmediate) {
            store.dvr.pendingDispatcharrBookings.collect { bookings ->
                store.uiStateHolder.update { cur ->
                    if (cur.pendingDispatcharrBookings == bookings) cur else cur.copy(pendingDispatcharrBookings = bookings)
                }
            }
        }
        observed += store.jobs.launchTracked(store.parentScope, store.mainImmediate) {
            store.dvr.autoDvrRuleExplanations.collect { explanations ->
                store.uiStateHolder.update { cur ->
                    if (cur.autoDvrRuleExplanations == explanations) cur else cur.copy(autoDvrRuleExplanations = explanations)
                }
            }
        }
        observed += store.jobs.launchTracked(store.parentScope) {
            data class PlexSessionKey(
                val locked: Boolean,
                val homeUserUuid: String,
                val serverMachineId: String,
                val configured: Boolean,
                val jellyfinServerId: String,
                val jellyfinServer: String,
                val jellyfinUser: String,
                val jellyfinConfigured: Boolean,
                val profileId: String,
            )
            store.uiStateHolder.raw
                .map {
                    PlexSessionKey(
                        it.plex.homeSessionLocked,
                        it.plex.activeHomeUserUuid,
                        it.plex.serverMachineId,
                        it.plex.isConfigured,
                        it.jellyfin.serverId,
                        it.jellyfin.serverUrl,
                        it.jellyfin.userId,
                        it.jellyfin.isConfigured,
                        it.activeProfile.id,
                    )
                }
                .distinctUntilChanged()
                .collectLatest { session ->
                    val curOffline = store.singlePlayback.activeOfflineDownload
                    val curTarget = store.activeTarget
                    val snap = store.uiStateHolder.value
                    if (curOffline != null && !store.parentalSession.canAccessOfflineDownload(curOffline, snap)) {
                        store.closeSinglePlayer()
                    } else if (curTarget is ActivePlaybackTarget.PlexItemTarget &&
                        (session.locked || !session.configured || !store.parentalSession.isTargetAllowedByRules(curTarget, snap.parent))
                    ) {
                        store.closeSinglePlayer()
                    } else if (curTarget is ActivePlaybackTarget.JellyfinItemTarget &&
                        (!session.jellyfinConfigured || !store.parentalSession.isTargetAllowedByRules(curTarget, snap.parent))
                    ) {
                        store.closeSinglePlayer()
                    }
                    store.castBridge.stopCastPlaybackIfMatches { castTarget ->
                        (castTarget is ActivePlaybackTarget.PlexItemTarget &&
                            (session.locked || !session.configured || !store.parentalSession.isTargetAllowedByRules(castTarget, snap.parent))) ||
                            (castTarget is ActivePlaybackTarget.JellyfinItemTarget &&
                                (!session.jellyfinConfigured || !store.parentalSession.isTargetAllowedByRules(castTarget, snap.parent)))
                    }
                    val rawDls = currentRawDownloads(snap)
                    val watchlistForProfile = withContext(store.ioDispatcher) {
                        UxPreferencesStore.readVodWatchlist(store.prefs, profileId = snap.activeProfile.id)
                    }
                    val progress = allProgressRows
                    val (dls, wl, cwSnap) = withContext(store.defaultDispatcher) {
                        val filteredDls = rawDls.filter { store.parentalSession.canAccessOfflineDownload(it, snap) }
                        val filteredWl = store.parentalSession.filterVodWatchlistForState(watchlistForProfile, snap)
                        Triple(
                            filteredDls,
                            filteredWl,
                            computeContinueWatchingSnapshot(
                                snap = snap,
                                progress = progress,
                                rawDownloads = rawDls,
                                previewState = snap.copy(vodDownloads = filteredDls, vodWatchlist = filteredWl),
                            ),
                        )
                    }
                    // A toggle can commit while the preference read or filtering is in flight.
                    // On contention, re-read under the preference lock and apply the current profile and parental rules.
                    publishContinueWatchingSnapshot(
                        snap = snap,
                        snapshot = cwSnap,
                        capturedProgress = progress,
                        abortIf = { it.activeProfile.id != snap.activeProfile.id },
                        guardMatch = {
                            sameProjectionSessionGuard(it, snap) && it.vodWatchlist === snap.vodWatchlist &&
                                currentRawDownloads(it) === rawDls
                        },
                        onGuardMatch = { it.copy(vodDownloads = dls, vodWatchlist = wl) },
                        onGuardMismatch = {
                            it.copy(
                                vodDownloads = currentRawDownloads(it).filter { dl -> store.parentalSession.canAccessOfflineDownload(dl, it) },
                                vodWatchlist = latestVisibleWatchlist(it),
                            )
                        },
                    )
                    scheduleTvHomeWatchNextSync(allProgressRows, force = true)
                }
        }
        dbObserverJobs = observed
    }

    private fun latestVisibleWatchlist(cur: MainUiState): List<VodWatchlistItem> =
        store.parentalSession.filterVodWatchlistForState(
            UxPreferencesStore.readVodWatchlist(store.prefs, profileId = cur.activeProfile.id), cur,
        )

    /** Lets downloads made before the adult flag was stored be hidden after the next relock. */
    private suspend fun saveMissingAdultFlags() {
        val snap = store.uiStateHolder.value
        val missing = withContext(store.defaultDispatcher) { OfflineDownloadPolicy.missingAdultFlag(snap) }
        if (missing.isEmpty()) return
        runSuspendCatching {
            withContext(store.ioDispatcher) {
                val dao = store.db.vodDownloadDao()
                store.db.runInWriteTransaction {
                    for (row in missing) {
                        val current = dao.getById(row.downloadId)
                            ?.takeIf { it.status == VodDownloadEntity.STATUS_COMPLETED } ?: continue
                        dao.upsert(current.copy(markersJson = OfflineDownloadMetadataCodec.withAdultFlag(current.markersJson)))
                    }
                }
            }
        }
    }

    // Rows that the guide state in unratedCatchupGuide has no rating for. Used only by the observer.
    private val unratedCatchupKeys = HashSet<String>()
    private var unratedCatchupGuide: Any? = null

    /** Looks up saved catch-up in the unfiltered guide while it still has the programme, so a relock can hide it. */
    private suspend fun saveMissingCatchupRatings(rows: List<PlaybackProgressEntity>, guide: Any) {
        if (guide != unratedCatchupGuide) {
            unratedCatchupKeys.clear()
            unratedCatchupGuide = guide
        }
        val ratings = LinkedHashMap<String, String>()
        for (row in rows) {
            if (row.itemKey in unratedCatchupKeys || row.itemKey in ratings) continue
            val channel = rawEnabledChannelsById[row.channelId ?: continue] ?: continue
            val startSec = row.itemId.substringAfterLast(':', "").toLongOrNull() ?: continue
            val rating = runSuspendCatching {
                store.epgGuide.savedCatchupRating(channel, startSec, row.durationMs / 1_000L)
            }.getOrNull() ?: continue
            if (rating.isEmpty()) unratedCatchupKeys.add(row.itemKey) else ratings[row.itemKey] = rating
        }
        if (ratings.isEmpty()) return
        runSuspendCatching {
            withContext(store.ioDispatcher) {
                store.db.runInWriteTransaction {
                    for ((key, rating) in ratings) store.db.playbackProgressDao().fillContentRating(key, rating)
                }
            }
        }
    }

    suspend fun reloadProfileScopedState(profileId: String) {
        data class ProfileDbRows(
            val favs: List<FavoriteChannelEntity>,
            val recents: List<RecentChannelEntity>,
            val progress: List<PlaybackProgressEntity>,
            val downloads: List<VodDownloadEntity>,
        )
        val cleanPid = profileId.trim().ifEmpty { UserProfileEntity.DEFAULT_ID }
        val (typedFavs, typedRecents, typedProgress, typedDownloads) = withContext(store.ioDispatcher) {
            ProfileDbRows(
                favs = store.db.favoriteDao().getAll(cleanPid),
                recents = store.db.recentChannelDao().getRecents(40, cleanPid),
                progress = store.db.playbackProgressDao().getAll(cleanPid),
                downloads = store.db.vodDownloadDao().getForProfile(cleanPid),
            )
        }

        // Capture this before IO. A later snapshot can already include an intervening edit.
        val watchlistBeforeRead = store.uiStateHolder.value.vodWatchlist
        val followedBeforeRead = store.uiStateHolder.value.followedProgrammes
        val watchlistForProfile = withContext(store.ioDispatcher) {
            UxPreferencesStore.readVodWatchlist(store.prefs, profileId = cleanPid)
        }
        val followedForProfile = withContext(store.ioDispatcher) {
            UxPreferencesStore.readFollowedProgrammes(store.prefs, profileId = cleanPid)
        }
        val trashedForProfile = withContext(store.ioDispatcher) {
            store.dvr.trashedIds(store.prefs, cleanPid)
        }
        val snap = store.uiStateHolder.value
        if (snap.activeProfile.id != cleanPid) return
        val favOrder = typedFavs.map { it.channelId }
        val favSet = favOrder.toSet()
        val recentIds = typedRecents.map { it.channelId }
        val (finalDls, finalWl, cwSnap) = withContext(store.defaultDispatcher) {
            val dls = typedDownloads.filter { store.parentalSession.canAccessOfflineDownload(it, snap) }
            val wl = store.parentalSession.filterVodWatchlistForState(watchlistForProfile, snap)
            val preview = snap.copy(
                favoriteChannelIds = favSet,
                favoriteOrderIds = favOrder,
                recentChannelIds = recentIds,
                vodDownloads = dls,
                vodWatchlist = wl,
                followedProgrammes = followedForProfile,
                trashedRecordingIds = trashedForProfile,
            )
            Triple(
                dls,
                wl,
                computeContinueWatchingSnapshot(
                    snap = snap,
                    progress = typedProgress,
                    rawDownloads = typedDownloads,
                    previewState = preview,
                ),
            )
        }
        withContext(store.mainImmediate) {
            if (store.uiStateHolder.value.activeProfile != snap.activeProfile) return@withContext
            allProgressByKey = typedProgress.associateBy { it.itemKey }
            allProgressRows = typedProgress
            rawVodDownloads = typedDownloads
            hasLoadedFavoritesFromRoom = true
            hasLoadedRecentsFromRoom = true
            publishContinueWatchingSnapshot(
                snap = snap,
                snapshot = cwSnap,
                fallbackProgress = { typedProgress },
                abortIf = { it.activeProfile != snap.activeProfile },
                guardMatch = { sameProjectionSessionGuard(it, snap) && it.vodWatchlist === watchlistBeforeRead },
                onGuardMatch = { cur ->
                    cur.copy(
                        favoriteChannelIds = favSet,
                        favoriteOrderIds = favOrder,
                        recentChannelIds = recentIds,
                        vodDownloads = finalDls,
                        vodWatchlist = finalWl,
                        followedProgrammes = if (cur.followedProgrammes === followedBeforeRead) followedForProfile else cur.followedProgrammes,
                        trashedRecordingIds = trashedForProfile,
                    )
                },
                onGuardMismatch = { cur ->
                    cur.copy(
                        favoriteChannelIds = favSet,
                        favoriteOrderIds = favOrder,
                        recentChannelIds = recentIds,
                        vodDownloads = typedDownloads.filter { store.parentalSession.canAccessOfflineDownload(it, cur) },
                        vodWatchlist = latestVisibleWatchlist(cur),
                        followedProgrammes = if (cur.followedProgrammes === followedBeforeRead) followedForProfile else cur.followedProgrammes,
                        trashedRecordingIds = trashedForProfile,
                    )
                },
            )
            if (store.uiStateHolder.value.activeProfile == snap.activeProfile) {
                hasLoadedVodDownloads = true
                store.deepLinks.maybeExecutePendingDeepLink()
            }
        }
    }

    fun reclassifyLocalChannelsAsync() {
        if (!store.uiStateHolder.value.enabledModules.iptvLive || store.uiStateHolder.value.sources.isEmpty()) return
        store.jobs.launchKeyed(store.parentScope, SettingsCoordinator.JOB_RECLASSIFY) {
            delay(300L)
            store.syncRepository.reclassifyLocalChannelsForMarkets(store.buildUserMarketPrefs())
            reloadCatalogFromDb(force = true)
            store.sports.refreshSportsData(force = false)
        }
    }

    fun toggleFavorite(channelId: String, channelTitle: String = "") {
        if (!store.parentalSession.allowsChannelIdWithPrefs(channelId)) return
        val owner = store.uiStateHolder.value
        val profileId = owner.activeProfile.id
        val wasRestricted = owner.isMutationRestricted
        store.jobs.launchTracked(store.parentScope, store.ioDispatcher) {
            val removedExisting = favoriteMutex.withLock {
                val removed = store.db.runInWriteTransaction {
                    val all = store.db.favoriteDao().getAll(profileId)
                    val existing = all.firstOrNull { it.channelId == channelId }
                    if (existing != null) {
                        store.db.favoriteDao().deleteById(channelId, profileId)
                        existing
                    } else {
                        val nextSortOrder = (all.maxOfOrNull { it.sortOrder } ?: -1) + 1
                        store.db.favoriteDao().upsert(
                            FavoriteChannelEntity(
                                profileId = profileId,
                                channelId = channelId,
                                addedEpochSec = store.storePlatform.currentTimeMs() / 1000L,
                                sortOrder = nextSortOrder,
                            ),
                        )
                        null
                    }
                }
                store.userSync.recordFavoriteChange(profileId, channelId, deleted = removed != null)
                removed
            }
            if (channelTitle.isNotEmpty()) {
                withContext(store.mainImmediate) {
                    if (removedExisting != null) {
                        store.showToast(
                            store.str(VmStringKey.ERR_FAV_REMOVED, channelTitle),
                            action = ToastAction(store.str(VmStringKey.COMMON_UNDO)) {
                                // P0-03: Never mutate a previous profile or locked session via a stale Undo toast.
                                val cur = store.uiStateHolder.value
                                if (cur.activeProfile.id != profileId ||
                                    (cur.isMutationRestricted && !wasRestricted) ||
                                    cur.isProfileSelectionRequired ||
                                    !store.parentalSession.allowsChannelIdWithPrefs(channelId)
                                ) {
                                    return@ToastAction
                                }
                                store.jobs.launchTracked(store.parentScope, store.ioDispatcher) {
                                    favoriteMutex.withLock {
                                        store.db.favoriteDao().upsert(removedExisting)
                                        store.userSync.recordFavoriteChange(profileId, channelId, deleted = false)
                                    }
                                }
                                store.showToast(store.str(VmStringKey.ERR_FAV_RESTORED, channelTitle))
                            },
                        )
                    } else {
                        store.showToast(store.str(VmStringKey.ERR_FAV_ADDED, channelTitle))
                    }
                }
            }
        }
    }

    fun moveFavoriteOrder(channelId: String, delta: Int) {
        if (store.uiStateHolder.value.isMutationRestricted || !store.parentalSession.allowsChannelIdWithPrefs(channelId)) return
        val profileId = store.uiStateHolder.value.activeProfile.id
        val state = store.uiStateHolder.value
        store.jobs.launchTracked(store.parentScope, store.ioDispatcher) {
            val positions = visiblePositions(state.visibleChannels)
            val visibleIds = state.favoriteChannelIds.filterTo(HashSet()) {
                it in positions && (state.showUnhealthyFeeds || it !in state.unhealthyChannelIds)
            }
            favoriteMutex.withLock {
                var changedIds: List<String> = emptyList()
                store.db.runInWriteTransaction {
                    val all = store.db.favoriteDao().getAll(profileId)
                    val visibleFavs = all.filter { it.channelId in visibleIds }.toMutableList()
                    // Preserve the slots belonging to hidden favorites during reordering.
                    val idx = visibleFavs.indexOfFirst { it.channelId == channelId }
                    val targetIdx = idx + delta
                    if (idx < 0 || targetIdx !in visibleFavs.indices) return@runInWriteTransaction
                    val item = visibleFavs.removeAt(idx)
                    visibleFavs.add(targetIdx, item)
                    val reordered = visibleFavs.iterator()
                    val renumbered = all.mapIndexed { i, fav ->
                        val next = if (fav.channelId in visibleIds) reordered.next() else fav
                        next.copy(sortOrder = i)
                    }
                    val beforeOrderById = all.associate { it.channelId to it.sortOrder }
                    val changed = renumbered.filter { beforeOrderById[it.channelId] != it.sortOrder }
                    if (changed.isNotEmpty()) store.db.favoriteDao().upsertAll(changed)
                    changedIds = changed.map { it.channelId }
                }
                if (changedIds.isNotEmpty()) {
                    // M30: Record sync timestamps for every displaced row so moving a favorite up survives sync.
                    store.userSync.recordFavoritesChanged(profileId, changedIds, deleted = false)
                }
            }
        }
    }

    fun toggleGroupHidden(groupKey: String) {
        if (store.uiStateHolder.value.isMutationRestricted) return
        store.jobs.launchTracked(store.parentScope, store.ioDispatcher) {
            val foldedTarget = CatalogSortPolicy.foldGroupKey(groupKey)
            val nextHidden = store.groupPrefMutex.withLock {
                val all = store.db.groupPrefDao().getAll()
                val matches = all.filter { it.groupKey == groupKey || CatalogSortPolicy.foldGroupKey(it.groupKey) == foldedTarget }
                val existing = matches.firstOrNull { it.groupKey == groupKey } ?: matches.firstOrNull()
                val toggled = !(existing?.hidden ?: false)
                val sortOrder = existing?.sortOrder ?: CatalogSortPolicy.DEFAULT_GROUP_SORT_ORDER
                val duplicateKeys = matches.map { it.groupKey }.filter { it != groupKey }
                store.db.runInWriteTransaction {
                    if (duplicateKeys.isNotEmpty()) store.db.groupPrefDao().deleteByKeys(duplicateKeys)
                    store.db.groupPrefDao().upsert(
                        GroupPrefEntity(groupKey = groupKey, hidden = toggled, sortOrder = sortOrder),
                    )
                }
                if (duplicateKeys.isNotEmpty()) store.userSync.recordGroupPrefsDeleted(duplicateKeys)
                store.userSync.recordGroupPrefsUpdated(listOf(groupKey))
                toggled
            }
            if (nextHidden && store.uiStateHolder.value.selectedBucket == groupKey) {
                store.uiStateHolder.update { it.copy(selectedBucket = null) }
            }
        }
    }

    /** A1: Bulk hide/show groups in one transaction, folded key, removing empty default rows. */
    fun setGroupsHidden(groupKeys: Set<String>, hidden: Boolean) {
        if (store.uiStateHolder.value.isMutationRestricted || groupKeys.isEmpty()) return
        store.jobs.launchTracked(store.parentScope, store.ioDispatcher) {
            val foldedTargets = groupKeys.mapTo(HashSet(groupKeys.size)) { CatalogSortPolicy.foldGroupKey(it) }
            store.groupPrefMutex.withLock {
                val existingAll = store.db.groupPrefDao().getAll()
                val existingByFolded = HashMap<String, MutableList<GroupPrefEntity>>(existingAll.size)
                for (row in existingAll) {
                    existingByFolded.getOrPut(CatalogSortPolicy.foldGroupKey(row.groupKey)) { ArrayList(1) }.add(row)
                }
                val toDelete = ArrayList<String>()
                val toUpsert = ArrayList<GroupPrefEntity>()
                val touchedKeys = LinkedHashSet<String>()
                for (rawKey in groupKeys) {
                    val folded = CatalogSortPolicy.foldGroupKey(rawKey)
                    val matches = existingByFolded[folded].orEmpty()
                    val canonical = matches.firstOrNull { it.groupKey == rawKey } ?: matches.firstOrNull()
                    val sortOrder = canonical?.sortOrder ?: CatalogSortPolicy.DEFAULT_GROUP_SORT_ORDER
                    for (m in matches) {
                        if (m.groupKey != rawKey) {
                            toDelete.add(m.groupKey)
                            touchedKeys.add(m.groupKey)
                        }
                    }
                    if (!hidden && sortOrder == CatalogSortPolicy.DEFAULT_GROUP_SORT_ORDER) {
                        if (canonical != null) {
                            toDelete.add(rawKey)
                            touchedKeys.add(rawKey)
                        }
                    } else if (canonical == null || canonical.hidden != hidden || canonical.groupKey != rawKey) {
                        toUpsert.add(GroupPrefEntity(groupKey = rawKey, hidden = hidden, sortOrder = sortOrder))
                        touchedKeys.add(rawKey)
                    }
                }
                if (toDelete.isEmpty() && toUpsert.isEmpty()) return@withLock
                store.db.runInWriteTransaction {
                    if (toDelete.isNotEmpty()) store.db.groupPrefDao().deleteByKeys(toDelete)
                    if (toUpsert.isNotEmpty()) store.db.groupPrefDao().upsertAll(toUpsert)
                }
                val upsertedKeys = toUpsert.map { it.groupKey }
                val upsertedSet = upsertedKeys.toHashSet()
                val deletedKeys = toDelete.filterNot { it in upsertedSet }.distinct()
                if (deletedKeys.isNotEmpty()) store.userSync.recordGroupPrefsDeleted(deletedKeys)
                if (upsertedKeys.isNotEmpty()) store.userSync.recordGroupPrefsUpdated(upsertedKeys)
            }
            val sel = store.uiStateHolder.value.selectedBucket
            if (hidden && sel != null && CatalogSortPolicy.foldGroupKey(sel) in foldedTargets) {
                store.uiStateHolder.update { it.copy(selectedBucket = null) }
            }
        }
    }

    /** A1: Restore an exact earlier group_prefs snapshot for Undo in BrowseGroupsDialog / Apple sheet. */
    fun restoreGroupPrefsSnapshot(snapshot: Map<String, GroupPrefEntity>) {
        if (store.uiStateHolder.value.isMutationRestricted) return
        store.jobs.launchTracked(store.parentScope, store.ioDispatcher) {
            store.groupPrefMutex.withLock {
                val existingAll = store.db.groupPrefDao().getAll()
                val existingKeys = existingAll.mapTo(HashSet(existingAll.size)) { it.groupKey }
                val toDelete = existingKeys.filterNot { it in snapshot }
                val toUpsert = snapshot.values.toList()
                val upsertedKeys = snapshot.keys.toList()
                store.db.runInWriteTransaction {
                    store.db.groupPrefDao().deleteAll()
                    if (toUpsert.isNotEmpty()) store.db.groupPrefDao().upsertAll(toUpsert)
                }
                if (toDelete.isNotEmpty()) store.userSync.recordGroupPrefsDeleted(toDelete)
                if (upsertedKeys.isNotEmpty()) store.userSync.recordGroupPrefsUpdated(upsertedKeys)
            }
        }
    }

    fun moveGroupOrder(groupKey: String, delta: Int) {
        if (store.uiStateHolder.value.isMutationRestricted) return
        store.jobs.launchTracked(store.parentScope, store.ioDispatcher) {
            // P1-20: Serialize concurrent group reorders under groupPrefMutex + write transaction.
            store.groupPrefMutex.withLock {
                val existingByKey = store.db.groupPrefDao().getAll().associateBy { it.groupKey }
                val defaultOrder = Int.MAX_VALUE / 2
                val ordered = store.uiStateHolder.value.buckets
                    .sortedWith(compareBy { existingByKey[it]?.sortOrder ?: defaultOrder })
                    .toMutableList()
                val idx = ordered.indexOf(groupKey)
                val targetIdx = idx + delta
                if (idx < 0 || targetIdx !in ordered.indices) return@withLock
                val moved = ordered.removeAt(idx)
                ordered.add(targetIdx, moved)
                val orderedSet = ordered.toHashSet()
                val updated = ordered.mapIndexed { i, key ->
                    val cur = existingByKey[key]
                    GroupPrefEntity(groupKey = key, hidden = cur?.hidden ?: false, sortOrder = i)
                } + existingByKey.values.filter { it.groupKey !in orderedSet }.mapIndexed { offset, hiddenPref ->
                    hiddenPref.copy(sortOrder = ordered.size + offset)
                }
                val changed = updated.filter { existingByKey[it.groupKey] != it }
                if (changed.isNotEmpty()) {
                    store.db.runInWriteTransaction {
                        store.db.groupPrefDao().upsertAll(changed)
                    }
                    store.userSync.recordGroupPrefsUpdated(changed.map { it.groupKey })
                }
            }
        }
    }

    fun updateChannelPrefAsync(
        channelId: String,
        transform: (ChannelPrefEntity) -> ChannelPrefEntity,
    ) {
        store.jobs.launchTracked(store.parentScope, store.ioDispatcher) {
            store.channelPrefMutex.withLock {
                val existing = store.db.channelPrefDao().getById(channelId) ?: ChannelPrefEntity(channelId = channelId)
                store.db.channelPrefDao().upsert(transform(existing))
                store.userSync.recordChannelPrefUpdated(channelId)
            }
        }
    }

    suspend fun showHiddenChannels(profileId: String, channelIds: List<String>): List<String> =
        withContext(store.ioDispatcher) {
            store.channelPrefMutex.withLock {
                fun authorized(): Boolean = store.uiStateHolder.value.let {
                    it.activeProfile.id == profileId && !it.isMutationRestricted && !it.isProfileSelectionRequired
                }
                if (!authorized()) return@withLock emptyList()
                val dao = store.db.channelPrefDao()
                val requested = channelIds.distinct()
                val restored = runSuspendCatching {
                    store.db.runInWriteTransaction {
                        val changed = requested.chunked(500).flatMap { dao.getByIds(it) }
                            .filter { it.hidden && store.parentalSession.allowsChannelIdWithPrefs(it.channelId) }
                            .map { it.copy(hidden = false) }
                        if (!authorized()) return@runInWriteTransaction emptyList<String>()
                        if (changed.isNotEmpty()) dao.upsertAll(changed)
                        changed.map { it.channelId }
                    }
                }.getOrElse { emptyList() }
                if (restored.isNotEmpty()) store.userSync.recordChannelPrefsUpdated(restored)
                restored
            }
        }

    fun setChannelHidden(channelId: String, hidden: Boolean, title: String = "") {
        if (store.uiStateHolder.value.isMutationRestricted || !store.parentalSession.allowsChannelIdWithPrefs(channelId)) return
        updateChannelPrefAsync(channelId) { it.copy(hidden = hidden) }
        if (title.isNotEmpty()) {
            if (hidden) {
                store.showToast(
                    store.str(VmStringKey.ERR_CHANNEL_HID, title),
                    action = ToastAction(store.str(VmStringKey.COMMON_UNDO)) {
                        setChannelHidden(channelId, hidden = false, title = title)
                    },
                )
            } else {
                store.showToast(store.str(VmStringKey.ERR_CHANNEL_RESTORED, title))
            }
        }
    }

    fun setChannelDecoderOverride(channelId: String, mode: VideoDecoderMode?) {
        if (store.uiStateHolder.value.isMutationRestricted || !store.parentalSession.allowsChannelIdWithPrefs(channelId)) return
        updateChannelPrefAsync(channelId) { it.copy(preferredVideoDecoder = mode?.name ?: "AUTO") }
        store.showToast(
            store.str(
                VmStringKey.ERR_CHANNEL_DECODER_SET,
                mode?.let { store.strings.decoderLabel(it) } ?: store.str(VmStringKey.COMMON_AUTO_GLOBAL),
            ),
        )
    }

    fun setChannelEpgOffset(channelId: String, offsetMinutes: Int) {
        if (store.uiStateHolder.value.isMutationRestricted || !store.parentalSession.allowsChannelIdWithPrefs(channelId)) return
        val clamped = offsetMinutes.coerceIn(-720, 720)
        updateChannelPrefAsync(channelId) { it.copy(epgOffsetMinutes = clamped) }
        store.sports.invalidateMatchCache()
        store.uiStateHolder.update { it.copy(guideMappingRevision = it.guideMappingRevision + 1) }
        store.showToast(store.str(VmStringKey.ERR_CHANNEL_EPG_OFFSET_SET, clamped))
    }

    fun setChannelAudioModeOverride(channelId: String, mode: AudioOutputMode?) {
        if (store.uiStateHolder.value.isMutationRestricted || !store.parentalSession.allowsChannelIdWithPrefs(channelId)) return
        updateChannelPrefAsync(channelId) { it.copy(preferredAudioMode = mode?.name ?: "AUTO") }
        store.showToast(
            store.str(
                VmStringKey.ERR_CHANNEL_AUDIO_SET,
                mode?.let { store.strings.audioOutputLabel(it) } ?: store.str(VmStringKey.COMMON_AUTO_GLOBAL),
            ),
        )
    }

    fun setChannelAudioOffsetMs(channelId: String, offsetMs: Int) {
        if (store.uiStateHolder.value.isMutationRestricted || !store.parentalSession.allowsChannelIdWithPrefs(channelId)) return
        val clamped = offsetMs.coerceIn(-1000, 1000)
        updateChannelPrefAsync(channelId) { it.copy(audioOffsetMs = clamped) }
        val st = store.uiStateHolder.value
        val activeSlot0 = (st.singlePlayer.isSinglePlayerOpen && st.singlePlayer.activeChannelId == channelId) ||
            (!st.singlePlayer.isSinglePlayerOpen && st.guidePreviewChannelId == channelId)
        if (activeSlot0) {
            val effective = if (clamped != 0) clamped else st.audioSyncOffsetMs
            store.playbackEngine.updateAudioSyncOffsetMs(effective)
        }
        store.showToast(
            if (clamped == 0) {
                store.str(VmStringKey.ERR_CHANNEL_AUDIO_OFFSET_GLOBAL)
            } else {
                store.str(VmStringKey.ERR_CHANNEL_AUDIO_OFFSET_MS, clamped)
            },
        )
    }

    fun setChannelCustomEpgTvgId(channelId: String, customTvgId: String) {
        if (store.uiStateHolder.value.isMutationRestricted || !store.parentalSession.allowsChannelIdWithPrefs(channelId)) return
        val clean = customTvgId.trim()
        updateChannelPrefAsync(channelId) { it.copy(customEpgTvgId = clean) }
        val editedSourceId = (rawEnabledChannelsById[channelId]
            ?: enabledChannelsById[channelId]
            ?: store.uiStateHolder.value.allEnabledChannels.firstOrNull { it.channelId == channelId })
            ?.sourceId
        if (!editedSourceId.isNullOrBlank()) {
            store.sync.resetGuideBaselinesForSource(editedSourceId)
        }
        store.sports.invalidateMatchCache()
        store.uiStateHolder.update { it.copy(guideMappingRevision = it.guideMappingRevision + 1) }
        store.showToast(
            if (clean.isEmpty()) {
                store.str(VmStringKey.ERR_CHANNEL_EPG_ID_RESET)
            } else {
                store.str(VmStringKey.ERR_CHANNEL_EPG_ID_ASSIGNED, clean)
            },
        )
    }

    fun resolveDisplayChannelTitle(
        channel: ChannelEntity,
        state: MainUiState = store.uiStateHolder.value,
    ): String {
        state.channelPrefs[channel.channelId]?.customTitle?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        visibleChannel(channel.channelId, state)?.title?.takeIf { it.isNotBlank() }?.let { return it }
        return if (state.titleOptimizerEnabled && !SmartChannelMapper.isDispatcharrRow(channel)) {
            TitleOptimizer.cleanSingle(
                rawTitle = channel.title,
                config = TitleOptimizerConfig(
                    enabled = true,
                    stripCountryPrefixes = state.titleOptimizerStripCountryPrefixes,
                    words = state.titleOptimizerWords,
                ),
            )
        } else {
            channel.title
        }
    }

    fun renameChannel(channelId: String, customTitle: String?) {
        if (store.uiStateHolder.value.isMutationRestricted || !store.parentalSession.allowsChannelIdWithPrefs(channelId)) return
        val clean = customTitle?.trim()?.take(ChannelPrefEntity.MAX_CUSTOM_TITLE_LENGTH)?.takeIf { it.isNotEmpty() }
        updateChannelPrefAsync(channelId) { it.copy(customTitle = clean) }
        if (store.uiStateHolder.value.singlePlayer.isSinglePlayerOpen &&
            store.uiStateHolder.value.singlePlayer.isLiveStream &&
            store.uiStateHolder.value.singlePlayer.activeChannelId == channelId
        ) {
            val st = store.uiStateHolder.value
            val rawCh = rawEnabledChannelsById[channelId]
                ?: st.allEnabledChannels.firstOrNull { it.channelId == channelId }
            val fallbackTitle = if (rawCh != null && st.titleOptimizerEnabled && !SmartChannelMapper.isDispatcharrRow(rawCh)) {
                TitleOptimizer.cleanSingle(
                    rawTitle = rawCh.title,
                    config = TitleOptimizerConfig(
                        enabled = true,
                        stripCountryPrefixes = st.titleOptimizerStripCountryPrefixes,
                        words = st.titleOptimizerWords,
                    ),
                )
            } else {
                rawCh?.title.orEmpty()
            }
            store.uiStateHolder.update { cur ->
                cur.copy(singlePlayer = cur.singlePlayer.copy(title = clean ?: fallbackTitle))
            }
        }
        store.showToast(
            if (clean == null) {
                store.str(VmStringKey.ERR_CHANNEL_NAME_RESET)
            } else {
                store.str(VmStringKey.ERR_CHANNEL_RENAMED, clean)
            },
        )
    }

    fun assignChannelCustomGroup(channelId: String, customGroup: String?) {
        if (store.uiStateHolder.value.isMutationRestricted || !store.parentalSession.allowsChannelIdWithPrefs(channelId)) return
        val clean = customGroup?.trim()?.take(ChannelPrefEntity.MAX_CUSTOM_GROUP_LENGTH)?.takeIf { it.isNotEmpty() }
        if (clean != null &&
            store.uiStateHolder.value.effectiveParentRules.restricted &&
            clean in store.uiStateHolder.value.effectiveParentRules.groups
        ) {
            return
        }
        updateChannelPrefAsync(channelId) { it.copy(customGroup = clean) }
        store.showToast(
            if (clean == null) {
                store.str(VmStringKey.ERR_CHANNEL_GROUP_RESET)
            } else {
                store.str(VmStringKey.ERR_CHANNEL_GROUP_ASSIGNED, clean)
            },
        )
    }

    fun editChannelGrouping(profileId: String, edit: ChannelGrouping.Edit) {
        if (!store.parentalSession.requireUnlockedMutation()) return
        store.jobs.launchTracked(store.parentScope) {
            channelGroupingMutex.withLock {
                val state = store.uiStateHolder.value
                if (state.activeProfile.id != profileId || state.channelGroupingProfileId != profileId ||
                    state.isMutationRestricted || state.isProfileSelectionRequired ||
                    !state.enabledModules.iptvLive || catalogIndex.channels.isEmpty()
                ) return@withLock
                val changed = state.channelGrouping.edited(
                    edit,
                    enabledChannelsById,
                    ChannelGrouping.eligibleSources(state.sources),
                ) ?: return@withLock
                val saved = withContext(store.ioDispatcher) {
                    val latest = store.uiStateHolder.value
                    if (latest.activeProfile.id != profileId || latest.isMutationRestricted ||
                        ChannelGrouping.read(store.prefs, profileId) != state.channelGrouping
                    ) return@withContext false
                    try {
                        changed.save(store.prefs, profileId)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        false
                    }
                }
                val current = store.uiStateHolder.value
                if (current.activeProfile.id != profileId) return@withLock
                if (!saved) {
                    store.showToast(store.str(VmStringKey.ERR_SOURCE_CHANGE_FAILED))
                    return@withLock
                }
                projectCatalogOffMain(
                    sources = current.sources,
                    rawAllEnabled = catalogIndex.channels,
                    rebuildEpgAndSports = true,
                )
            }
        }
    }

    fun setChannelBackupSlot(channelId: String, slot: Int, backupId: String?) {
        val profile = store.uiStateHolder.value.activeProfile.id
        if (slot !in 0 until ChannelPrefEntity.MAX_BACKUP_SLOTS) return
        fun authorized(): Boolean {
            val state = store.uiStateHolder.value
            if (state.isMutationRestricted || state.isProfileSelectionRequired || state.activeProfile.id != profile ||
                !store.parentalSession.allowsChannelIdWithPrefs(channelId)
            ) return false
            return backupId == null || (backupId != channelId && state.channelPrefs[backupId]?.hidden != true &&
                enabledChannel(backupId, state) != null && store.parentalSession.allowsChannelIdWithPrefs(backupId))
        }
        if (!authorized()) return
        store.jobs.launchTracked(store.parentScope, store.ioDispatcher) {
            store.channelPrefMutex.withLock {
                val dao = store.db.channelPrefDao()
                val existing = dao.getById(channelId) ?: ChannelPrefEntity(channelId = channelId)
                val next = existing.withBackupSlot(slot, backupId)
                if (next == existing || !authorized()) return@withLock
                dao.upsert(next)
                store.userSync.recordChannelPrefUpdated(channelId)
            }
        }
    }

    fun setChannelBackupChannelId(channelId: String, backupChannelId: String?) {
        if (store.uiStateHolder.value.isMutationRestricted || !store.parentalSession.allowsChannelIdWithPrefs(channelId)) return
        val clean = backupChannelId?.trim()?.takeIf { it.isNotEmpty() && it != channelId }
        if (clean != null && !store.parentalSession.allowsChannelIdWithPrefs(clean)) return
        updateChannelPrefAsync(channelId) { it.withPrimaryBackup(clean) }
        if (clean == null) {
            store.showToast(store.str(VmStringKey.GUIDE_CTX_BACKUP_CLEARED))
        } else {
            val backupTitle = store.uiStateHolder.value.allEnabledChannels.firstOrNull { it.channelId == clean }?.title ?: clean
            store.showToast(store.str(VmStringKey.GUIDE_CTX_BACKUP_SAVED, backupTitle))
        }
    }

    fun moveChannelOrder(channelId: String, delta: Int) {
        if (store.uiStateHolder.value.isMutationRestricted) return
        store.jobs.launchTracked(store.parentScope, store.ioDispatcher) {
            // P1-20: Snapshot bucket order and apply DB-backed customSortOrder INSIDE channelPrefMutex so
            // back-to-back moves never compute against stale pre-lock snapshots.
            store.channelPrefMutex.withLock {
                if (store.uiStateHolder.value.isMutationRestricted) return@withLock
                val visible = store.uiStateHolder.value.visibleChannels
                val target = visible.firstOrNull { it.channelId == channelId } ?: return@withLock
                val existingById = store.db.channelPrefDao().getAll().associateBy { it.channelId }
                val defaultOrder = Int.MAX_VALUE / 2
                val inBucket = visible
                    .filter { it.bucket == target.bucket }
                    .sortedWith(
                        compareBy { ch ->
                            existingById[ch.channelId]?.customSortOrder?.takeIf { it != 0 } ?: defaultOrder
                        },
                    )
                    .toMutableList()
                val idx = inBucket.indexOfFirst { it.channelId == channelId }
                val targetIdx = idx + delta
                if (idx < 0 || targetIdx !in inBucket.indices) return@withLock
                val moved = inBucket.removeAt(idx)
                inBucket.add(targetIdx, moved)
                val maxExistingOrderedIdx = inBucket.indexOfLast {
                    (existingById[it.channelId]?.customSortOrder ?: 0) != 0
                }
                val writeLimit = maxOf(idx, targetIdx, maxExistingOrderedIdx).coerceAtMost(inBucket.lastIndex)
                val updated = ArrayList<ChannelPrefEntity>(writeLimit + 1)
                for (i in 0..writeLimit) {
                    val ch = inBucket[i]
                    val cur = existingById[ch.channelId] ?: ChannelPrefEntity(channelId = ch.channelId)
                    val nextOrder = i + 1
                    if (cur.customSortOrder != nextOrder) {
                        updated.add(cur.copy(customSortOrder = nextOrder))
                    }
                }
                if (updated.isNotEmpty()) {
                    store.db.runInWriteTransaction {
                        store.db.channelPrefDao().upsertAll(updated)
                    }
                    store.userSync.recordChannelPrefsUpdated(updated.map { it.channelId })
                }
            }
        }
    }

    fun computeUnifiedContinueWatching(state: MainUiState = store.uiStateHolder.value): List<UnifiedContinueWatchingItem> {
        val raw = store.uxPersonalization.computeUnifiedContinueWatching(state)
        if (raw.isEmpty()) return raw
        val effRules = ParentalGate.effectiveRules(state.parent, state.activeProfile)
        val downloadsById = (rawVodDownloads.ifEmpty { state.vodDownloads }).associateBy { it.downloadId }
        var needsResyncSort = false
        val filteredAndEnriched = raw.mapNotNull { item ->
            when (item.source) {
                ContinueWatchingSource.OFFLINE_VOD -> {
                    val dlId = item.progressEntity?.itemId ?: return@mapNotNull null
                    val dl = downloadsById[dlId]
                    val allowed = dl != null && store.parentalSession.canAccessOfflineDownload(dl, state)
                    if (!allowed) return@mapNotNull null
                    item
                }
                ContinueWatchingSource.PLEX -> {
                    if (state.plex.homeSessionLocked || (effRules.restricted && effRules.lockReplays)) return@mapNotNull null
                    val px = item.plexItem
                    if (px != null && (
                            !ParentalGate.allowsVodCategory(px.librarySectionTitle, effRules) ||
                                !ParentalGate.allowsRating(store.singlePlayback.plexParentalRating(px, state), effRules) ||
                                !ProfileController.allowsVodCategory(px.librarySectionTitle, state.activeProfile)
                            )
                    ) {
                        return@mapNotNull null
                    }
                    item
                }
                ContinueWatchingSource.JELLYFIN -> {
                    if (effRules.restricted && effRules.lockReplays) return@mapNotNull null
                    val jf = item.jellyfinItem
                    if (jf != null) {
                        val vn = store.resolveJellyfinViewName(jf, state)
                        if (!ParentalGate.allowsVodCategory(vn, effRules) ||
                            !ParentalGate.allowsRating(store.singlePlayback.jellyfinParentalRating(jf, state), effRules) ||
                            !ProfileController.allowsVodCategory(vn, state.activeProfile)
                        ) {
                            return@mapNotNull null
                        }
                    }
                    val enrichedPoster = item.posterUrl.ifBlank {
                        if (jf != null && state.jellyfin.serverUrl.isNotBlank()) {
                            JellyfinClient.buildItemImageUrl(
                                serverUrl = state.jellyfin.serverUrl,
                                itemId = jf.primaryImageItemId.ifBlank { jf.id },
                                imageType = jf.primaryImageType.ifBlank { "Primary" },
                                tag = jf.primaryImageTag,
                            )
                        } else {
                            ""
                        }
                    }
                    val enrichedUpdated = if (item.updatedAtEpochMs > 0L) {
                        item.updatedAtEpochMs
                    } else {
                        state.progressByKey[item.key]?.updatedAtEpochMs ?: 0L
                    }
                    if (enrichedUpdated != item.updatedAtEpochMs) needsResyncSort = true
                    if (enrichedPoster != item.posterUrl || enrichedUpdated != item.updatedAtEpochMs) {
                        item.copy(posterUrl = enrichedPoster, updatedAtEpochMs = enrichedUpdated)
                    } else {
                        item
                    }
                }
                ContinueWatchingSource.IPTV_VOD -> {
                    if (effRules.restricted && effRules.lockReplays) return@mapNotNull null
                    if (effRules.hasRatingCeiling) {
                        val prog = item.progressEntity ?: return@mapNotNull null
                        val isLegacySportsReplay = prog.itemType.equals("vod", ignoreCase = true) &&
                            state.sportsReplays.any { it.replayId == prog.itemId }
                        if (!isLegacySportsReplay) {
                            val vodMatch = store.findResidentIptvVodMatch(state, prog.itemId) ?: return@mapNotNull null
                            if (!ParentalGate.allowsRating(store.singlePlayback.iptvVodParentalRating(vodMatch.first, state), effRules)) {
                                return@mapNotNull null
                            }
                        }
                    }
                    val cat = item.progressEntity?.channelId?.trim().orEmpty()
                    if (!ParentalGate.allowsVodCategory(cat, effRules) ||
                        !ProfileController.allowsVodCategory(cat, state.activeProfile)
                    ) {
                        return@mapNotNull null
                    }
                    item
                }
                ContinueWatchingSource.REPLAY,
                ContinueWatchingSource.CATCHUP -> {
                    if (effRules.restricted && effRules.lockReplays) return@mapNotNull null
                    val chId = item.progressEntity?.channelId
                    if (chId != null && !store.parentalSession.allowsChannelIdWithPrefs(chId, effRules, state.channelPrefs, state.activeProfile)) {
                        return@mapNotNull null
                    }
                    item
                }
                ContinueWatchingSource.DVR_RECORDING -> {
                    // P0-06: Fail closed when recording metadata is missing rather than exposing an unverified item.
                    val rec = item.recording ?: return@mapNotNull null
                    if (!store.dvr.canAccessRecording(rec)) return@mapNotNull null
                    item
                }
            }
        }
        if (!needsResyncSort) return filteredAndEnriched
        val threshold = state.watchedThresholdPercent.coerceIn(75, 98)
        return filteredAndEnriched.sortedWith(
            compareByDescending<UnifiedContinueWatchingItem> { it.updatedAtEpochMs }
                .thenByDescending { it.completionPercent in 1 until threshold }
                .thenByDescending { it.completionPercent },
        )
    }

    fun refreshUnifiedContinueWatching(): List<UnifiedContinueWatchingItem> =
        store.uiStateHolder.updateAndGet { cur ->
            val computed = computeUnifiedContinueWatching(cur)
            if (computed == cur.unifiedContinueWatching) cur else cur.copy(unifiedContinueWatching = computed)
        }.unifiedContinueWatching

    companion object {
        internal const val WATCH_NEXT_ACTIVE_PLAYBACK_THROTTLE_MS = 180_000L
        internal const val JOB_CATALOG_INDEX_PREWARM = "catalog_index_prewarm"
        internal const val JOB_FAILOVER_INDEX_PREWARM = "failover_index_prewarm"
    }
}
