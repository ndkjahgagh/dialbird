package com.dialbird.app.ui.guide

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.sports.ChannelDirectoryPolicy
import com.dialbird.app.store.channelPositions
import com.dialbird.app.ui.SnapshotKey
import com.dialbird.app.ui.theme.DialbirdShimmerBox
import com.dialbird.app.ui.theme.rememberShimmerProgress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class GuideChannelProjection(
    val offlineCount: Int,
    val favoriteChannels: List<ChannelEntity>,
    val baseDisplayedChannels: List<ChannelEntity>,
    val replayFilterResult: ReplayFilterResult?,
    val displayedChannels: List<ChannelEntity>,
    /** Each displayed channel's row, always built from [displayedChannels]. */
    val rowIndexById: Map<String, Int>,
) {
    companion object {
        val EMPTY = GuideChannelProjection(
            offlineCount = 0,
            favoriteChannels = emptyList(),
            baseDisplayedChannels = emptyList(),
            replayFilterResult = null,
            displayedChannels = emptyList(),
            rowIndexById = emptyMap(),
        )
    }
}

internal fun guideFavoriteOrder(order: List<String>, ids: Set<String>): List<String> =
    if (order.isEmpty()) ids.toList() else buildSet {
        order.filterTo(this) { it in ids }
        addAll(ids)
    }.toList()

private class GuideBaseProjectionKey(
    val allChannels: List<ChannelEntity>,
    val selectedBucket: String?,
    val unhealthyChannelIds: Set<String>,
    val showUnhealthyFeeds: Boolean,
    val favoriteOrderIds: List<String>,
    val showFavoritesOnly: Boolean,
)

private class GuideReplayProjectionKey(
    val baseKey: GuideBaseProjectionKey,
    val showReplaysOnly: Boolean,
    val replayEpgInput: Map<String, List<EpgProgramEntity>>?,
    val replayWindowInput: Map<String, List<EpgProgramEntity>>?,
    val replayNowSec: Long,
)

private class GuideBaseProjectionState(
    val projection: GuideChannelProjection,
    val key: GuideBaseProjectionKey?,
)

private class GuideProjectionState(
    val projection: GuideChannelProjection,
    val key: GuideReplayProjectionKey?,
)

internal data class GuideResolvedProjection(
    val projection: GuideChannelProjection,
    val isProjectionReady: Boolean,
    val hasResolvedKey: Boolean,
)

/**
 * Losslessly merges two EPG program lists for the same channel, keeping all distinct time slots
 * (preferring entries from [primary] when `(startEpochSec, endEpochSec)` match).
 */
internal fun mergeGuideProgramLists(
    primary: List<EpgProgramEntity>,
    secondary: List<EpgProgramEntity>,
): List<EpgProgramEntity> {
    if (primary.isEmpty()) return secondary
    if (secondary.isEmpty()) return primary
    val merged = LinkedHashMap<Pair<Long, Long>, EpgProgramEntity>(primary.size + secondary.size)
    for (prog in primary) {
        merged.putIfAbsent(prog.startEpochSec to prog.endEpochSec, prog)
    }
    for (prog in secondary) {
        merged.putIfAbsent(prog.startEpochSec to prog.endEpochSec, prog)
    }
    return merged.values.toList()
}

/**
 * Merges [epgByChannelId] and [replayWindowProgramsByChannelId] per channel instead of overwriting
 * entries via `putAll`. When [channelIds] is non-null, only those channel IDs are materialized.
 */
internal fun mergeChannelEpgPrograms(
    epgByChannelId: Map<String, List<EpgProgramEntity>>,
    replayWindowProgramsByChannelId: Map<String, List<EpgProgramEntity>>,
    channelIds: Set<String>? = null,
): Map<String, List<EpgProgramEntity>> {
    if (epgByChannelId.isEmpty() && replayWindowProgramsByChannelId.isEmpty()) return emptyMap()
    val merged = LinkedHashMap<String, List<EpgProgramEntity>>(
        channelIds?.size ?: (epgByChannelId.size + replayWindowProgramsByChannelId.size),
    )
    if (channelIds != null) {
        for (id in channelIds) {
            val combined = mergeGuideProgramLists(
                epgByChannelId[id].orEmpty(),
                replayWindowProgramsByChannelId[id].orEmpty(),
            )
            if (combined.isNotEmpty()) merged[id] = combined
        }
    } else {
        for ((id, progs) in epgByChannelId) {
            val replayProgs = replayWindowProgramsByChannelId[id]
            merged[id] = if (replayProgs.isNullOrEmpty()) {
                progs
            } else {
                mergeGuideProgramLists(progs, replayProgs)
            }
        }
        for ((id, replayProgs) in replayWindowProgramsByChannelId) {
            if (id !in merged) {
                merged[id] = replayProgs
            }
        }
    }
    return merged
}

internal enum class GuideFocusBand {
    FILTER_BAR,
    HEALTH_BANNER,
    SPOTLIGHT,
    GRID,
}

/**
 * Canonical top-to-bottom TV D-pad focus band order on [TvGuideScreen] (`AND-BUG-3`).
 */
internal fun resolveGuideVerticalFocusBands(
    hasFocusableHealthBanner: Boolean,
    isSpotlightVisible: Boolean,
): List<GuideFocusBand> = buildList(4) {
    add(GuideFocusBand.FILTER_BAR)
    if (hasFocusableHealthBanner) add(GuideFocusBand.HEALTH_BANNER)
    if (isSpotlightVisible) add(GuideFocusBand.SPOTLIGHT)
    add(GuideFocusBand.GRID)
}

internal inline fun focusAdjacentGuideBand(
    bands: List<GuideFocusBand>,
    fromBand: GuideFocusBand,
    delta: Int,
    focusBand: (GuideFocusBand) -> Boolean,
): Boolean {
    val startIdx = bands.indexOf(fromBand)
    if (startIdx < 0) return false
    var idx = startIdx + delta
    while (idx in bands.indices) {
        if (focusBand(bands[idx])) return true
        idx += delta
    }
    return false
}

/**
 * Synchronous O(|favorites| + |unhealthy|) fast-path for default unfiltered Live Guide entry
 * (`AND-PERF-1`), eliminating the 2–3 frame shimmer flash and `sliceCache` drop on tab/player return.
 */
internal fun computeGuideUnfilteredProjectionOrNull(
    allChannels: List<ChannelEntity>,
    selectedBucket: String?,
    unhealthyChannelIds: Set<String>,
    showUnhealthyFeeds: Boolean,
    favoriteChannelIds: Set<String>,
    showFavoritesOnly: Boolean,
    showReplaysOnly: Boolean,
    positions: Map<String, Int>,
): GuideChannelProjection? {
    if (showReplaysOnly || showFavoritesOnly || selectedBucket != null) return null
    if (!showUnhealthyFeeds && unhealthyChannelIds.isNotEmpty()) return null
    if (allChannels.isEmpty()) return GuideChannelProjection.EMPTY
    if (positions.size != allChannels.size) return null
    val offlineCount = if (unhealthyChannelIds.isEmpty()) {
        0
    } else {
        unhealthyChannelIds.count { it in positions }
    }
    val favoriteChannels = if (favoriteChannelIds.isEmpty()) {
        emptyList()
    } else {
        buildList(favoriteChannelIds.size) {
            for (favId in favoriteChannelIds) {
                val idx = positions[favId] ?: continue
                allChannels.getOrNull(idx)?.let(::add)
            }
        }
    }
    return GuideChannelProjection(
        offlineCount = offlineCount,
        favoriteChannels = favoriteChannels,
        baseDisplayedChannels = allChannels,
        replayFilterResult = null,
        displayedChannels = allChannels,
        rowIndexById = positions,
    )
}

/**
 * Opt #7: Time/EPG-independent base channel projection (dedup, bucket, unhealthy, favorites).
 * Does not re-run on 60s clock ticks or EPG summary refreshes when Replays-Only is active.
 */
internal fun computeGuideBaseChannelProjection(
    allChannels: List<ChannelEntity>,
    selectedBucket: String?,
    unhealthyChannelIds: Set<String>,
    showUnhealthyFeeds: Boolean,
    favoriteChannelIds: Set<String>,
    showFavoritesOnly: Boolean,
    positions: Map<String, Int> = channelPositions(allChannels),
): GuideChannelProjection {
    if (allChannels.isEmpty()) return GuideChannelProjection.EMPTY
    val uniqueChannels = if (positions.size == allChannels.size) allChannels else allChannels.distinctBy { it.channelId }
    val offlineCount = if (unhealthyChannelIds.isEmpty()) {
        0
    } else {
        uniqueChannels.count { it.channelId in unhealthyChannelIds }
    }
    val bucketChannels = if (selectedBucket != null) {
        uniqueChannels.filter { it.bucket == selectedBucket }
    } else {
        uniqueChannels
    }
    val healthyBucketChannels = if (showUnhealthyFeeds || unhealthyChannelIds.isEmpty()) {
        bucketChannels
    } else {
        bucketChannels.filterNot { it.channelId in unhealthyChannelIds }
    }
    val favs = ChannelDirectoryPolicy.resolveFavoriteChannels(uniqueChannels, favoriteChannelIds)
    val favoriteChannels = if (showUnhealthyFeeds || unhealthyChannelIds.isEmpty()) {
        favs
    } else {
        favs.filterNot { it.channelId in unhealthyChannelIds }
    }
    val baseDisplayedChannels = if (showFavoritesOnly) favoriteChannels else healthyBucketChannels
    return GuideChannelProjection(
        offlineCount = offlineCount,
        favoriteChannels = favoriteChannels,
        baseDisplayedChannels = baseDisplayedChannels,
        replayFilterResult = null,
        displayedChannels = baseDisplayedChannels,
        rowIndexById = if (baseDisplayedChannels === allChannels) positions else channelPositions(baseDisplayedChannels),
    )
}

/**
 * Opt #7: Replay-only filter step applied on top of [base] only when [showReplaysOnly] is true.
 */
internal fun applyGuideReplayFilter(
    base: GuideChannelProjection,
    showReplaysOnly: Boolean,
    epgByChannelId: Map<String, List<EpgProgramEntity>>,
    replayWindowProgramsByChannelId: Map<String, List<EpgProgramEntity>>,
    nowEpochSec: Long,
    isCatchupAvailable: (ChannelEntity, EpgProgramEntity, Long) -> Boolean = StreamUrlResolver::isCatchupAvailable,
): GuideChannelProjection {
    if (!showReplaysOnly || base.baseDisplayedChannels.isEmpty()) return base
    val catchupIds = HashSet<String>()
    for (ch in base.baseDisplayedChannels) {
        if (ch.hasCatchup) catchupIds.add(ch.channelId)
    }
    val mergedPrograms = mergeChannelEpgPrograms(
        epgByChannelId = epgByChannelId,
        replayWindowProgramsByChannelId = replayWindowProgramsByChannelId,
        channelIds = catchupIds,
    )
    val replayFilterResult = ReplayGuideFilterPolicy.filterCatchupChannelsAndPrograms(
        channels = base.baseDisplayedChannels,
        programsByChannelId = mergedPrograms,
        nowEpochSec = nowEpochSec,
        isCatchupAvailable = isCatchupAvailable,
    )
    return base.copy(
        replayFilterResult = replayFilterResult,
        displayedChannels = replayFilterResult.channels,
        rowIndexById = channelPositions(replayFilterResult.channels),
    )
}

@Composable
internal fun rememberGuideChannelProjection(
    allChannels: List<ChannelEntity>,
    selectedBucket: String?,
    unhealthyChannelIds: Set<String>,
    showUnhealthyFeeds: Boolean,
    favoriteOrderIds: List<String>,
    showFavoritesOnly: Boolean,
    showReplaysOnly: Boolean,
    nowSecState: State<Long>,
    epgByChannelId: Map<String, List<EpgProgramEntity>>,
    replayWindowProgramsByChannelId: Map<String, List<EpgProgramEntity>>,
    viewModel: DialbirdStore,
): GuideResolvedProjection {
    // UI-PB-P2-1: Offload O(20k) playlist/channel filtering & replay-window EPG merging off the main thread.
    val replayNowSec by remember(nowSecState, showReplaysOnly) {
        derivedStateOf { if (showReplaysOnly) (nowSecState.value / 300L) * 300L else 0L }
    }
    val replayEpgInput = if (showReplaysOnly) epgByChannelId else null
    val replayWindowInput = if (showReplaysOnly) replayWindowProgramsByChannelId else null
    // Opt #7: Split base channel projection (time/EPG-independent) from replay-only filtering.
    val baseProjectionKey = remember(
        SnapshotKey(allChannels),
        selectedBucket,
        SnapshotKey(unhealthyChannelIds),
        showUnhealthyFeeds,
        SnapshotKey(favoriteOrderIds),
        showFavoritesOnly,
    ) {
        GuideBaseProjectionKey(
            allChannels = allChannels,
            selectedBucket = selectedBucket,
            unhealthyChannelIds = unhealthyChannelIds,
            showUnhealthyFeeds = showUnhealthyFeeds,
            favoriteOrderIds = favoriteOrderIds,
            showFavoritesOnly = showFavoritesOnly,
        )
    }
    val fastUnfilteredProjection = remember(baseProjectionKey, showReplaysOnly, viewModel) {
        computeGuideUnfilteredProjectionOrNull(
            allChannels = baseProjectionKey.allChannels,
            selectedBucket = baseProjectionKey.selectedBucket,
            unhealthyChannelIds = baseProjectionKey.unhealthyChannelIds,
            showUnhealthyFeeds = baseProjectionKey.showUnhealthyFeeds,
            favoriteChannelIds = baseProjectionKey.favoriteOrderIds.toSet(),
            showFavoritesOnly = baseProjectionKey.showFavoritesOnly,
            showReplaysOnly = showReplaysOnly,
            positions = viewModel.visiblePositions(baseProjectionKey.allChannels),
        )
    }
    val baseProjectionState by produceState(
        initialValue = GuideBaseProjectionState(
            projection = fastUnfilteredProjection ?: GuideChannelProjection.EMPTY,
            key = if (fastUnfilteredProjection != null || allChannels.isEmpty()) baseProjectionKey else null,
        ),
        key1 = baseProjectionKey,
        key2 = SnapshotKey(fastUnfilteredProjection),
    ) {
        if (fastUnfilteredProjection != null) {
            value = GuideBaseProjectionState(fastUnfilteredProjection, key = baseProjectionKey)
            return@produceState
        }
        if (baseProjectionKey.allChannels.isEmpty()) {
            value = GuideBaseProjectionState(GuideChannelProjection.EMPTY, key = baseProjectionKey)
            return@produceState
        }
        if (value.key == baseProjectionKey) {
            return@produceState
        }
        val computedBase = withContext(Dispatchers.Default) {
            computeGuideBaseChannelProjection(
                allChannels = baseProjectionKey.allChannels,
                selectedBucket = baseProjectionKey.selectedBucket,
                unhealthyChannelIds = baseProjectionKey.unhealthyChannelIds,
                showUnhealthyFeeds = baseProjectionKey.showUnhealthyFeeds,
                favoriteChannelIds = baseProjectionKey.favoriteOrderIds.toSet(),
                showFavoritesOnly = baseProjectionKey.showFavoritesOnly,
                positions = viewModel.visiblePositions(baseProjectionKey.allChannels),
            )
        }
        value = GuideBaseProjectionState(computedBase, key = baseProjectionKey)
    }
    val replayProjectionKey = remember(
        baseProjectionKey,
        showReplaysOnly,
        SnapshotKey(replayEpgInput),
        SnapshotKey(replayWindowInput),
        replayNowSec,
    ) {
        GuideReplayProjectionKey(
            baseKey = baseProjectionKey,
            showReplaysOnly = showReplaysOnly,
            replayEpgInput = replayEpgInput,
            replayWindowInput = replayWindowInput,
            replayNowSec = replayNowSec,
        )
    }
    val asyncProjectionState by produceState(
        initialValue = GuideProjectionState(
            projection = fastUnfilteredProjection ?: GuideChannelProjection.EMPTY,
            key = if (fastUnfilteredProjection != null || allChannels.isEmpty()) replayProjectionKey else null,
        ),
        key1 = baseProjectionState,
        key2 = replayProjectionKey,
        key3 = SnapshotKey(fastUnfilteredProjection),
    ) {
        if (fastUnfilteredProjection != null) {
            value = GuideProjectionState(fastUnfilteredProjection, key = replayProjectionKey)
            return@produceState
        }
        if (baseProjectionState.key != replayProjectionKey.baseKey) {
            return@produceState
        }
        if (!replayProjectionKey.showReplaysOnly) {
            value = GuideProjectionState(baseProjectionState.projection, key = replayProjectionKey)
            return@produceState
        }
        if (value.key == replayProjectionKey) {
            return@produceState
        }
        val computed = withContext(Dispatchers.Default) {
            applyGuideReplayFilter(
                base = baseProjectionState.projection,
                showReplaysOnly = true,
                epgByChannelId = replayProjectionKey.replayEpgInput.orEmpty(),
                replayWindowProgramsByChannelId = replayProjectionKey.replayWindowInput.orEmpty(),
                nowEpochSec = replayProjectionKey.replayNowSec,
            )
        }
        value = GuideProjectionState(computed, key = replayProjectionKey)
    }
    val projectionState = if (fastUnfilteredProjection != null) {
        GuideProjectionState(fastUnfilteredProjection, key = replayProjectionKey)
    } else {
        asyncProjectionState
    }
    return GuideResolvedProjection(
        projection = projectionState.projection,
        isProjectionReady = projectionState.key == replayProjectionKey,
        hasResolvedKey = projectionState.key != null,
    )
}

@Composable
internal fun GuideLoadingRows(
    rows: Int,
    includeHeader: Boolean = false,
    progress: State<Float>? = rememberShimmerProgress(),
) {
    if (includeHeader) {
        DialbirdShimmerBox(Modifier.fillMaxWidth().height(48.dp), cornerRadius = 10.dp, progress = progress)
    }
    repeat(rows) {
        DialbirdShimmerBox(Modifier.fillMaxWidth().height(64.dp), cornerRadius = 10.dp, progress = progress)
    }
}
