package com.dialbird.app.ui.guide

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.ingest.GuideHealthStatus
import com.dialbird.app.data.ingest.GuideHealthSummary
import com.dialbird.app.data.mapping.CatalogSortPolicy
import com.dialbird.app.ui.browse.BrowseGroupsAndOrderDialog
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.store.channelPositions
import com.dialbird.app.player.VerifiedStreamStatsFormatter
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.sports.ChannelDirectoryPolicy
import com.dialbird.app.ui.LocalDesktopDirectorySearch
import com.dialbird.app.ui.PlatformBackHandler
import com.dialbird.app.ui.PlatformVideoSurface
import com.dialbird.app.ui.RestoreFocusOnOverlayDismiss
import com.dialbird.app.ui.browse.BindLazyListScrollPreviewEffect
import com.dialbird.app.ui.browse.BrowseChannelContextMenuHost
import com.dialbird.app.ui.browse.ChannelListPreviewController
import com.dialbird.app.ui.browse.ChannelListPreviewSection
import com.dialbird.app.ui.browse.DialbirdPullToRefreshBox
import com.dialbird.app.ui.browse.rememberIsCompactKeyboardOpen
import com.dialbird.app.ui.collectAsStateMultiplatform
import com.dialbird.app.ui.isDesktopRefreshShortcut
import com.dialbird.app.ui.isDpadDownKey
import com.dialbird.app.ui.isDpadUpKey
import com.dialbird.app.ui.recording.RecordDialog
import com.dialbird.app.ui.rememberChannelNumberInput
import com.dialbird.app.ui.rememberPlatformNotificationPermissionRequester
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.CinemaTokens
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdCardSurface
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdInfoCard
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdShapeCard
import com.dialbird.app.ui.theme.DialbirdShimmerBox
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdTextSubtle
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalVideoOverlaySurface
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.app.ui.theme.rememberEpgNowBucketSecState
import com.dialbird.app.ui.theme.rememberShimmerProgress
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource
import java.util.TimeZone

internal val GUIDE_TALL_SCRIPT_LANGS = setOf("hi", "ar")
internal const val MIN_GUIDE_STEP_OFFSET = -144
internal const val MAX_GUIDE_STEP_OFFSET = 336

internal val GuideBarShape = RoundedCornerShape(CinemaTokens.RadiusControl)
internal val GuideTimeHeaderShape = RoundedCornerShape(CinemaTokens.RadiusGuideCell)
internal val GuideSpotlightShape = RoundedCornerShape(CinemaTokens.RadiusControl)
internal val GuidePreviewShape = RoundedCornerShape(CinemaTokens.RadiusGuideCell)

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

private data class GuideBaseProjectionKey(
    val allChannels: List<ChannelEntity>,
    val selectedBucket: String?,
    val unhealthyChannelIds: Set<String>,
    val showUnhealthyFeeds: Boolean,
    val favoriteChannelIds: Set<String>,
    val showFavoritesOnly: Boolean,
)

private data class GuideReplayProjectionKey(
    val baseKey: GuideBaseProjectionKey,
    val showReplaysOnly: Boolean,
    val replayEpgInput: Map<String, List<EpgProgramEntity>>?,
    val replayWindowInput: Map<String, List<EpgProgramEntity>>?,
    val replayNowSec: Long,
)

private data class GuideBaseProjectionState(
    val projection: GuideChannelProjection,
    val key: GuideBaseProjectionKey?,
)

private data class GuideProjectionState(
    val projection: GuideChannelProjection,
    val key: GuideReplayProjectionKey?,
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

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun TvGuideScreen(
    state: MainUiState,
    viewModel: DialbirdStore,
    activeTimeZone: TimeZone = TimeZone.getDefault(),
    isPhoneCompact: Boolean = false,
) {
    val haptic = LocalHapticFeedback.current
    val canChooseDensity = state.tvGuideGridMode && !isPhoneCompact
    var compactSelected by rememberSaveable(state.activeProfile.id) { mutableStateOf(false) }
    val compactGuide = canChooseDensity && compactSelected
    val isCompactKeyboardOpen = rememberIsCompactKeyboardOpen(isPhoneCompact)
    val previewSurfaceMode = if (state.tvGuideGridMode) {
        GuideAutoPreviewPolicy.PreviewSurfaceMode.GUIDE_TIME_GRID
    } else {
        GuideAutoPreviewPolicy.PreviewSurfaceMode.CHANNEL_LIST
    }
    val previewVisible = GuideAutoPreviewPolicy.canShowInlinePreview(
        previewInGuideEnabled = state.previewInGuide && !compactGuide,
        surfaceMode = previewSurfaceMode,
        isPhoneCompact = isPhoneCompact,
        isCompactKeyboardOpen = isCompactKeyboardOpen,
        isCastActive = state.cast.isConnectingOrConnected,
    )
    // Also stop a late preview completion after the compact switch cancelled dwell.
    LaunchedEffect(previewVisible, if (compactGuide) state.guidePreviewChannelId else null) {
        if (!previewVisible) viewModel.stopGuidePreview()
    }
    LaunchedEffect(state.visibleChannels, state.guidePreviewChannelId) {
        val prevId = state.guidePreviewChannelId
        if (prevId != null && prevId !in viewModel.visiblePositions(state.visibleChannels)) {
            viewModel.stopGuidePreview()
        }
    }
    if (!state.hasLoadedCatalog && state.visibleChannels.isEmpty()) {
        Column(
            modifier = Modifier.fillMaxSize().padding(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            GuideLoadingRows(rows = 6, includeHeader = true)
        }
        return
    }
    if (state.sources.isNotEmpty() && state.sources.none { it.enabled } && state.visibleChannels.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Box(modifier = Modifier.widthIn(max = 640.dp)) {
                DialbirdInfoCard(
                    title = stringResource(Res.string.guide_all_sources_disabled_title),
                    body = stringResource(Res.string.guide_all_sources_disabled_body),
                    actionLabel = stringResource(Res.string.common_open_settings),
                    onAction = { viewModel.openSourcesInSettings() },
                )
            }
        }
        return
    }
    if (state.sources.isEmpty() && state.visibleChannels.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Box(modifier = Modifier.widthIn(max = 640.dp)) {
                DialbirdInfoCard(
                    title = stringResource(Res.string.guide_connect_title),
                    body = stringResource(Res.string.guide_connect_body),
                    actionLabel = stringResource(if (state.isTvDevice) Res.string.guide_setup_from_phone_qr else Res.string.guide_add_source),
                    onAction = {
                        if (state.isTvDevice) {
                            viewModel.selectSection(NavSection.SETTINGS)
                            viewModel.startLanOnboarding()
                        } else {
                            viewModel.openSourcesInSettings()
                        }
                    },
                    secondaryActionLabel = if (state.isTvDevice) stringResource(Res.string.guide_add_source_settings) else null,
                    onSecondaryAction = { viewModel.openSourcesInSettings() },
                )
            }
        }
        return
    }

    val showFavoritesOnly = state.tvGuideFavoritesOnly
    val showReplaysOnly = state.tvGuideReplaysOnly
    val nowSecState = rememberEpgNowBucketSecState(state.epgSummaryEpochSec)
    val allChannels = state.visibleChannels
    // UI-PB-P2-1: Offload O(20k) playlist/channel filtering & replay-window EPG merging off the main thread.
    val replayNowSec by remember(nowSecState, showReplaysOnly) {
        androidx.compose.runtime.derivedStateOf { if (showReplaysOnly) (nowSecState.value / 300L) * 300L else 0L }
    }
    val replayEpgInput = if (showReplaysOnly) state.epgByChannelId else null
    val replayWindowInput = if (showReplaysOnly) state.replayWindowProgramsByChannelId else null
    // Opt #7: Split base channel projection (time/EPG-independent) from replay-only filtering.
    val baseProjectionKey = remember(
        allChannels,
        state.selectedBucket,
        state.unhealthyChannelIds,
        state.showUnhealthyFeeds,
        state.favoriteChannelIds,
        showFavoritesOnly,
    ) {
        GuideBaseProjectionKey(
            allChannels = allChannels,
            selectedBucket = state.selectedBucket,
            unhealthyChannelIds = state.unhealthyChannelIds,
            showUnhealthyFeeds = state.showUnhealthyFeeds,
            favoriteChannelIds = state.favoriteChannelIds,
            showFavoritesOnly = showFavoritesOnly,
        )
    }
    val fastUnfilteredProjection = remember(baseProjectionKey, showReplaysOnly, viewModel) {
        computeGuideUnfilteredProjectionOrNull(
            allChannels = baseProjectionKey.allChannels,
            selectedBucket = baseProjectionKey.selectedBucket,
            unhealthyChannelIds = baseProjectionKey.unhealthyChannelIds,
            showUnhealthyFeeds = baseProjectionKey.showUnhealthyFeeds,
            favoriteChannelIds = baseProjectionKey.favoriteChannelIds,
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
        key2 = fastUnfilteredProjection,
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
                favoriteChannelIds = baseProjectionKey.favoriteChannelIds,
                showFavoritesOnly = baseProjectionKey.showFavoritesOnly,
                positions = viewModel.visiblePositions(baseProjectionKey.allChannels),
            )
        }
        value = GuideBaseProjectionState(computedBase, key = baseProjectionKey)
    }
    val replayProjectionKey = remember(
        baseProjectionKey,
        showReplaysOnly,
        replayEpgInput,
        replayWindowInput,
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
        key3 = fastUnfilteredProjection,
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
    val isProjectionReady = projectionState.key == replayProjectionKey
    val offlineCount = projectionState.projection.offlineCount
    val favoriteChannels = projectionState.projection.favoriteChannels
    val replayFilterResult = projectionState.projection.replayFilterResult
    val displayedChannels = projectionState.projection.displayedChannels
    val rowIndexById = projectionState.projection.rowIndexById
    val distinctBuckets = remember(state.buckets) { state.buckets.distinct() }

    LaunchedEffect(isProjectionReady, rowIndexById, state.guidePreviewChannelId) {
        if (!isProjectionReady) return@LaunchedEffect
        val prevId = state.guidePreviewChannelId
        if (prevId != null && prevId !in rowIndexById) {
            viewModel.stopGuidePreview()
        }
    }

    val listState = rememberLazyListState()
    val requestNotifyPermission = rememberPlatformNotificationPermissionRequester()
    val targetChannelId = state.lastReturnedChannelId?.takeIf { it in rowIndexById } ?: displayedChannels.firstOrNull()?.channelId
    val targetFocusRequester = remember { FocusRequester() }
    val favFilterFocusRequester = remember { FocusRequester() }
    val filterBarEntryFocusRequester = remember { FocusRequester() }
    val healthBannerFocusRequester = remember { FocusRequester() }
    val spotlightActionFocusRequester = remember { FocusRequester() }
    val searchBtnFocusRequester = remember { FocusRequester() }
    val retryZeroChannelFocus = remember { FocusRequester() }

    var contextChannel by remember(state.activeProfile.id) { mutableStateOf<ChannelEntity?>(null) }
    var hasOpenedChannelOptions by rememberSaveable(state.activeProfile.id) { mutableStateOf(false) }
    var detailTarget by remember { mutableStateOf<Pair<ChannelEntity, EpgProgramEntity>?>(null) }
    var detailReturnFocus by remember { mutableStateOf<FocusRequester?>(null) }
    var recordingTarget by remember { mutableStateOf<Pair<ChannelEntity, EpgProgramEntity>?>(null) }
    var modalRestoreTarget by remember { mutableStateOf<GuideFocusRestoreTarget?>(null) }
    var modalRestoreSeq by remember { mutableIntStateOf(0) }
    var showGuideSearch by remember(state.activeProfile.id) { mutableStateOf(false) }
    var showGroupsDialog by remember(state.activeProfile.id) { mutableStateOf(false) }
    var groupsReorderName by remember(state.activeProfile.id) { mutableStateOf<String?>(null) }
    var showDateJump by remember { mutableStateOf(false) }
    val dateJumpFocus = remember { FocusRequester() }
    val windowStep = rememberSaveable { mutableIntStateOf(0) }
    val canQueryPreviewSlot = previewVisible && !state.singlePlayer.isSinglePlayerOpen && state.guidePreviewChannelId != null
    val playingPreviewChannelId = if (canQueryPreviewSlot) {
        remember(viewModel.playbackEngine) {
            viewModel.playbackEngine.slots
                .map { slots -> mapGuidePreviewSlotVisualState(slots[0]).renderedChannelId }
                .distinctUntilChanged()
        }.collectAsStateMultiplatform(initial = null).value
    } else null
    val currentlyPlayingChannelId = when {
        state.singlePlayer.isSinglePlayerOpen && state.singlePlayer.activeChannelId.isNotBlank() -> state.singlePlayer.activeChannelId
        playingPreviewChannelId != null -> playingPreviewChannelId
        else -> null
    }
    val hasFullscreenLiveVideo = state.singlePlayer.isSinglePlayerOpen && state.singlePlayer.isLiveStream
    val hasAnyGuideModal = contextChannel != null || detailTarget != null || recordingTarget != null || showGuideSearch || showGroupsDialog || showDateJump
    var prevModalOpen by remember { mutableStateOf(false) }
    LaunchedEffect(hasAnyGuideModal) {
        if (prevModalOpen && !hasAnyGuideModal && modalRestoreTarget != null) {
            modalRestoreSeq++
        }
        prevModalOpen = hasAnyGuideModal
    }

    val keypad = rememberChannelNumberInput(viewModel, state.activeProfile.id, !hasAnyGuideModal)
    val keypadBuffer = keypad.display
    PlatformBackHandler(
        enabled = keypad.active && !hasAnyGuideModal && !state.singlePlayer.isSinglePlayerOpen,
    ) { keypad.cancel() }

    RestoreFocusOnOverlayDismiss(
        overlayOpen = showDateJump,
        restoreTarget = dateJumpFocus,
        enabled = state.isTvDevice,
    )

    // Restore TV focus after closing Guide Search, Program Detail, Record, or Channel Context modals.
    RestoreFocusOnOverlayDismiss(
        overlayOpen = showGuideSearch,
        restoreTarget = searchBtnFocusRequester,
        enabled = state.isTvDevice && detailTarget == null,
    )
    RestoreFocusOnOverlayDismiss(
        overlayOpen = contextChannel != null || detailTarget != null || recordingTarget != null,
        restoreTargetProvider = { detailReturnFocus ?: if (targetChannelId != null) targetFocusRequester else favFilterFocusRequester },
        enabled = state.isTvDevice && !(state.tvGuideGridMode && modalRestoreTarget != null),
    )

    val replaysLocked = state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays
    var prevGuideRestricted by remember { mutableStateOf(state.effectiveParentRules.restricted) }
    var prevGuideProfileId by remember { mutableStateOf(state.activeProfile.id) }

    LaunchedEffect(replaysLocked, state.tvGuideReplaysOnly) {
        if (replaysLocked && state.tvGuideReplaysOnly) {
            viewModel.setTvGuideReplaysOnly(false)
        }
    }

    LaunchedEffect(state.guideSearchQuery, state.guideSearchRequestSeq, state.guideSearchConsumedSeq) {
        if ((state.guideSearchQuery.isNotBlank() || state.guideSearchRequestSeq > state.guideSearchConsumedSeq) &&
            !state.effectiveParentRules.restricted
        ) {
            showGuideSearch = true
            viewModel.consumeGuideSearchRequest()
        }
    }

    LaunchedEffect(
        state.effectiveParentRules.restricted,
        state.isMutationRestricted,
        state.activeProfile.id,
        state.visibleChannels,
        state.enabledModules.effectiveDvr,
    ) {
        val restrictedNow = state.effectiveParentRules.restricted
        val profileNow = state.activeProfile.id
        if (restrictedNow && showGuideSearch && (!prevGuideRestricted || profileNow != prevGuideProfileId)) {
            detailReturnFocus = null
            showGuideSearch = false
        }
        prevGuideRestricted = restrictedNow
        prevGuideProfileId = profileNow
        if ((!state.enabledModules.effectiveDvr || state.isMutationRestricted) && recordingTarget != null) {
            recordingTarget = null
        }
        val cId = contextChannel?.channelId
        val dId = detailTarget?.first?.channelId
        val rId = recordingTarget?.first?.channelId
        if (cId != null || dId != null || rId != null) {
            val visiblePos = viewModel.visiblePositions(state.visibleChannels)
            if (cId != null && cId !in visiblePos) contextChannel = null
            if (dId != null && dId !in visiblePos) detailTarget = null
            if (rId != null && rId !in visiblePos) recordingTarget = null
        }
    }

    val listItemIndex = remember(targetChannelId, rowIndexById) {
        targetChannelId?.let(rowIndexById::get) ?: -1
    }
    RestoreChannelFocusEffect(
        pendingRestore = state.pendingDirectoryFocusRestore && !(state.tvGuideGridMode && state.lastReturnedProgramStartSec != null),
        focusSeq = state.returnToDirectoryFocusSeq,
        targetChannelId = targetChannelId,
        listItemIndex = listItemIndex,
        scrollToItem = { listState.scrollToItem(it) },
        targetFocusRequester = targetFocusRequester,
        fallbackFocusRequester = favFilterFocusRequester,
        onConsumed = viewModel::consumePendingDirectoryFocusRestore,
        deferRestore = !isProjectionReady,
    )

    val hasEnabledSources = remember(state.sources) { state.sources.any { it.enabled } }
    val desktopSearch = LocalDesktopDirectorySearch.current
    val guideSearchShortcutAvailable = !hasAnyGuideModal &&
        !state.effectiveParentRules.restricted &&
        !state.isProfilePickerVisible &&
        !state.isProfileSelectionRequired
    val guideRefreshShortcutAvailable = !hasAnyGuideModal &&
        hasEnabledSources &&
        !state.isSyncing &&
        !state.isProfilePickerVisible &&
        !state.isProfileSelectionRequired
    if (desktopSearch != null) {
        val openSearchAction = remember(guideSearchShortcutAvailable) {
            if (guideSearchShortcutAvailable) {
                {
                    detailReturnFocus = null
                    showGuideSearch = true
                }
            } else {
                null
            }
        }
        val refreshAction = remember(guideRefreshShortcutAvailable, viewModel) {
            if (guideRefreshShortcutAvailable) {
                { viewModel.syncAllSources() }
            } else {
                null
            }
        }
        DisposableEffect(desktopSearch, openSearchAction, refreshAction) {
            desktopSearch.onOpenSearch = openSearchAction
            desktopSearch.onRefresh = refreshAction
            onDispose {
                if (desktopSearch.onOpenSearch === openSearchAction) desktopSearch.onOpenSearch = null
                if (desktopSearch.onRefresh === refreshAction) desktopSearch.onRefresh = null
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onPreviewKeyEvent { ev ->
                if (!hasAnyGuideModal && ev.isDesktopRefreshShortcut()) {
                    if (guideRefreshShortcutAvailable) {
                        viewModel.syncAllSources()
                    }
                    return@onPreviewKeyEvent guideRefreshShortcutAvailable
                }
                !hasAnyGuideModal && keypad.handle(ev)
            },
    ) {
        val ambientPalette = LocalDialbirdColors.current
        if (hasFullscreenLiveVideo) {
            PlatformVideoSurface(
                slotId = 0,
                aspectMode = VideoAspectMode.FILL,
                useTextureView = false,
                modifier = Modifier.matchParentSize(),
            )
            Box(Modifier.matchParentSize().background(CinemaGlassDarkPalette.overlayScrim))
        }
        val contentPalette = if (hasFullscreenLiveVideo) CinemaGlassDarkPalette else ambientPalette
        val isSpotlightVisible = state.tvGuideGridMode && !compactGuide && !isPhoneCompact
        val hasFocusableHealthBanner = state.guideHealth.shouldShowBanner &&
            state.guideHealth.status != GuideHealthStatus.IMPORTING_GUIDE
        val focusBelowHealthBanner: () -> Boolean = {
            (isSpotlightVisible && runCatching { spotlightActionFocusRequester.requestFocus() }.getOrDefault(false)) ||
                runCatching { targetFocusRequester.requestFocus() }.getOrDefault(false)
        }
        CompositionLocalProvider(
            LocalDialbirdColors provides contentPalette,
            LocalVideoOverlaySurface provides hasFullscreenLiveVideo,
        ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // UI-P1-19 & UI-P2-06: selectableGroup() + stable item keys on filter bar + Desktop mouse-wheel scroll & edge fades.
            val filterBarState = rememberLazyListState()
            val filterScrollScope = rememberCoroutineScope()
            val palette = LocalDialbirdColors.current
            val filterFadeBg = palette.canvas
            val filterIsRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(GuideBarShape),
            ) {
                LazyRow(
                    state = filterBarState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusGroup()
                        .selectableGroup()
                        .onPreviewKeyEvent { ev ->
                            if (!state.isTvDevice || ev.type != KeyEventType.KeyDown || !ev.isDpadDownKey()) {
                                return@onPreviewKeyEvent false
                            }
                            if (hasFocusableHealthBanner && runCatching { healthBannerFocusRequester.requestFocus() }.getOrDefault(false)) {
                                return@onPreviewKeyEvent true
                            }
                            focusBelowHealthBanner()
                        }
                        .pointerInput(filterIsRtl) {
                            awaitPointerEventScope {
                                while (true) {
                                    val event = awaitPointerEvent()
                                    if (event.type == PointerEventType.Scroll) {
                                        val delta = event.changes.firstOrNull()?.scrollDelta ?: Offset.Zero
                                        val raw = when {
                                            kotlin.math.abs(delta.x) > 0.01f -> delta.x
                                            kotlin.math.abs(delta.y) > 0.01f -> delta.y
                                            else -> 0f
                                        }
                                        if (raw != 0f) {
                                            event.changes.forEach { it.consume() }
                                            val px = raw * 48.dp.toPx() * (if (filterIsRtl) -1f else 1f)
                                            filterScrollScope.launch { filterBarState.scrollBy(px) }
                                        }
                                    }
                                }
                            }
                        },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (state.isTvDevice && state.tvGuideGridMode) {
                        item(key = "act_now") {
                            DialbirdActionPill(
                                label = stringResource(Res.string.common_now),
                                onClick = {
                                    if (showReplaysOnly) viewModel.setTvGuideReplaysOnly(false)
                                    windowStep.intValue = 0
                                },
                            )
                        }
                        item(key = "act_date_jump") {
                            DialbirdActionPill(
                                label = stringResource(Res.string.guide_date_time),
                                focusRequester = dateJumpFocus,
                                onClick = { showDateJump = true },
                            )
                        }
                    }
                    if (canChooseDensity) {
                        item(key = "act_guide_density") {
                            DialbirdActionPill(
                                label = stringResource(if (compactGuide) Res.string.guide_show_preview else Res.string.guide_hide_preview),
                                selected = !compactGuide,
                                selectable = true,
                                role = Role.Switch,
                                maxLines = 1,
                                onClick = { compactSelected = !compactSelected },
                            )
                        }
                    }
                    item(key = "act_view_mode") {
                        DialbirdActionPill(
                            label = stringResource(if (state.tvGuideGridMode) Res.string.guide_list_view else Res.string.guide_timeline_view),
                            maxLines = 1,
                            onClick = {
                                // The Now and Date actions enter or leave the start of this row.
                                // Re-anchor on the next measure so the focused mode label stays visible.
                                if (state.isTvDevice) filterBarState.requestScrollToItem(0)
                                modalRestoreTarget = null
                                viewModel.setTvGuideGridMode(!state.tvGuideGridMode)
                            },
                        )
                    }
                    item(key = "act_search") {
                        DialbirdActionPill(
                            label = stringResource(Res.string.common_search),
                            selected = showGuideSearch,
                            focusRequester = searchBtnFocusRequester,
                            maxLines = 1,
                            onClick = {
                                detailReturnFocus = null
                                showGuideSearch = true
                            },
                        )
                    }
                    item(key = "div_guide_actions") {
                        Spacer(Modifier.width(1.dp).height(22.dp).background(DialbirdCardDivider))
                    }
                    if (!state.isMutationRestricted && state.allEnabledChannels.isNotEmpty()) {
                        item(key = "act_groups") {
                            DialbirdActionPill(
                                label = if (state.hiddenGroups.isEmpty()) {
                                    stringResource(Res.string.browse_groups)
                                } else {
                                    stringResource(Res.string.browse_groups_hidden_count, state.hiddenGroups.size)
                                },
                                selected = showGroupsDialog,
                                maxLines = 1,
                                onClick = {
                                    groupsReorderName = null
                                    showGroupsDialog = true
                                },
                            )
                        }
                    }
                    item(key = "flt_all") {
                        DialbirdActionPill(
                            label = stringResource(Res.string.guide_all_count, allChannels.size),
                            selected = !showFavoritesOnly && !showReplaysOnly && state.selectedBucket == null,
                            selectable = true,
                            focusRequester = filterBarEntryFocusRequester,
                            maxLines = 1,
                            onClick = {
                                viewModel.setTvGuideFavoritesOnly(false)
                                viewModel.setTvGuideReplaysOnly(false)
                                viewModel.selectBucket(null)
                            },
                        )
                    }
                    item(key = "flt_fav") {
                        DialbirdActionPill(
                            label = stringResource(Res.string.guide_favorites_count, favoriteChannels.size),
                            selected = showFavoritesOnly,
                            selectable = true,
                            role = Role.Checkbox,
                            focusRequester = favFilterFocusRequester,
                            maxLines = 1,
                            onClick = { viewModel.setTvGuideFavoritesOnly(!showFavoritesOnly) },
                        )
                    }
                    if (!replaysLocked) {
                        item(key = "flt_replays") {
                            DialbirdActionPill(
                                label = stringResource(Res.string.guide_replays_filter),
                                selected = showReplaysOnly,
                                selectable = true,
                                role = Role.Checkbox,
                                maxLines = 1,
                                onClick = { viewModel.setTvGuideReplaysOnly(!showReplaysOnly) },
                            )
                        }
                    }
                    // VP2-10: Only render the red Offline filter chip when offline channels actually exist.
                    if (offlineCount > 0) {
                        item(key = "flt_offline") {
                            DialbirdActionPill(
                                label = stringResource(
                                    if (state.showUnhealthyFeeds) Res.string.guide_offline_shown else Res.string.guide_offline_hidden,
                                    offlineCount,
                                ),
                                selected = state.showUnhealthyFeeds,
                                selectable = true,
                                role = Role.Checkbox,
                                accentTint = DialbirdRose,
                                maxLines = 1,
                                onClick = { viewModel.setShowUnhealthyFeeds(!state.showUnhealthyFeeds) },
                            )
                        }
                    }
                    items(distinctBuckets, key = { "bkt_$it" }) { bucket ->
                        DialbirdActionPill(
                            label = DialbirdStringMappers.localizedBucketLabel(bucket),
                            selected = !showFavoritesOnly && !showReplaysOnly && state.selectedBucket == bucket,
                            selectable = true,
                            maxLines = 1,
                            onClick = {
                                viewModel.setTvGuideFavoritesOnly(false)
                                viewModel.setTvGuideReplaysOnly(false)
                                viewModel.selectBucket(bucket)
                            },
                        )
                    }
                }
                if (filterBarState.canScrollBackward) {
                    val startFadeColors = if (filterIsRtl) listOf(Color.Transparent, filterFadeBg) else listOf(filterFadeBg, Color.Transparent)
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .width(20.dp)
                            .height(48.dp)
                            .background(Brush.horizontalGradient(startFadeColors)),
                    )
                }
                if (filterBarState.canScrollForward) {
                    val endFadeColors = if (filterIsRtl) listOf(filterFadeBg, Color.Transparent) else listOf(Color.Transparent, filterFadeBg)
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .width(20.dp)
                            .height(48.dp)
                            .background(Brush.horizontalGradient(endFadeColors)),
                    )
                }
            }
            if (state.guideHealth.shouldShowBanner) {
                Spacer(modifier = Modifier.height(8.dp))
                GuideHealthBanner(
                    health = state.guideHealth,
                    isSyncing = state.isSyncing,
                    isTvDevice = state.isTvDevice,
                    activeTimeZone = activeTimeZone,
                    use24HourTime = state.use24HourTime,
                    primaryActionFocusRequester = if (hasFocusableHealthBanner) healthBannerFocusRequester else null,
                    onNavigateUp = {
                        runCatching { filterBarEntryFocusRequester.requestFocus() }.getOrDefault(false)
                    },
                    onNavigateDown = focusBelowHealthBanner,
                    onSyncAll = { viewModel.syncAllSources() },
                    onRetryGuide = { viewModel.syncEpgOnlyNow() },
                    onOpenSettings = { viewModel.selectSection(NavSection.SETTINGS) },
                )
            }
            Spacer(modifier = Modifier.height(if (state.isTvDevice && canChooseDensity) 2.dp else 10.dp))

            if (displayedChannels.isEmpty()) {
                if (!isProjectionReady) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        GuideLoadingRows(rows = 5)
                    }
                    return@Column
                }
                val resetFilter = showFavoritesOnly || showReplaysOnly || state.selectedBucket != null
                if (state.isSyncing && !resetFilter) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(Res.string.guide_syncing_tv_guide), color = DialbirdTextMuted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        GuideLoadingRows(rows = 5)
                    }
                    return@Column
                }
                val hiddenCausesEmpty = CatalogSortPolicy.hiddenCausesEmpty(state.hiddenGroups, state.allEnabledChannels)
                val failingSources = state.sources.filter { it.enabled && it.lastSyncError.isNotBlank() }
                val hasZeroChannelErrors = !resetFilter && !state.isSyncing && !hiddenCausesEmpty && failingSources.isNotEmpty()
                if (hasZeroChannelErrors) {
                    val primaryCause = failingSources.first().lastSyncError.lineSequence().firstOrNull()?.trim().orEmpty()
                    val summaryText = if (failingSources.size > 1) {
                        stringResource(Res.string.a11y_sync_status_error, "${failingSources.size} · $primaryCause")
                    } else {
                        stringResource(Res.string.a11y_sync_status_error, primaryCause)
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(DialbirdShapeCard)
                            .background(DialbirdCardSurface)
                            .border(CinemaTokens.BorderWidthHairline, DialbirdCardDivider, DialbirdShapeCard)
                            .padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = stringResource(Res.string.guide_no_channels_title),
                            color = DialbirdWhite,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = summaryText,
                            color = DialbirdRose,
                            fontSize = 13.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 180.dp)
                                .clip(GuideTimeHeaderShape)
                                .background(palette.canvas)
                                .border(CinemaTokens.BorderWidthHairline, palette.cardDivider, GuideTimeHeaderShape)
                                .verticalScroll(rememberScrollState())
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            failingSources.forEach { src ->
                                Text(
                                    text = "${src.name}: ${src.lastSyncError}",
                                    color = DialbirdTextMuted,
                                    fontSize = 12.sp,
                                )
                            }
                        }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            DialbirdActionPill(
                                label = stringResource(Res.string.common_retry),
                                selected = true,
                                accentTint = DialbirdGold,
                                focusRequester = retryZeroChannelFocus,
                                onClick = { viewModel.syncAllSources() },
                            )
                            DialbirdActionPill(
                                label = stringResource(Res.string.guide_health_settings_btn),
                                onClick = { viewModel.selectSection(NavSection.SETTINGS) },
                            )
                        }
                    }
                    return@Column
                }
                val cardBody = stringResource(
                    when {
                        state.isSyncing -> Res.string.guide_loading_channels_title
                        showReplaysOnly -> Res.string.guide_no_replays_body
                        showFavoritesOnly -> Res.string.guide_no_favorites_body
                        resetFilter -> Res.string.guide_no_group_channels_body
                        hiddenCausesEmpty -> Res.string.browse_choose_groups_body
                        else -> Res.string.guide_no_channels_body
                    },
                )
                DialbirdInfoCard(
                    title = stringResource(
                        when {
                            state.isSyncing -> Res.string.guide_loading_channels_title
                            showReplaysOnly -> Res.string.guide_no_replays_title
                            showFavoritesOnly -> Res.string.guide_no_favorites_title
                            resetFilter -> Res.string.guide_no_group_channels_title
                            hiddenCausesEmpty -> Res.string.browse_no_visible_groups
                            else -> Res.string.guide_no_channels_title
                        },
                    ),
                    body = cardBody,
                    actionLabel = when {
                        resetFilter -> stringResource(Res.string.guide_show_all_channels)
                        state.isSyncing -> null
                        hiddenCausesEmpty && !state.isMutationRestricted -> stringResource(Res.string.browse_choose_groups)
                        else -> stringResource(Res.string.common_sync_now_lower)
                    },
                    onAction = {
                        when {
                            resetFilter -> {
                                viewModel.setTvGuideFavoritesOnly(false)
                                viewModel.setTvGuideReplaysOnly(false)
                                viewModel.selectBucket(null)
                            }
                            hiddenCausesEmpty && !state.isMutationRestricted -> {
                                groupsReorderName = null
                                showGroupsDialog = true
                            }
                            else -> viewModel.syncAllSources()
                        }
                    },
                )
                return@Column
            }

            if (state.tvGuideGridMode) {
                VirtualizedTimelineEpgView(
                    isProjectionReady = isProjectionReady,
                    state = state,
                    viewModel = viewModel,
                    channels = displayedChannels,
                    rowIndexById = rowIndexById,
                    nowSecState = nowSecState,
                    activeTimeZone = activeTimeZone,
                    isPhoneCompact = isPhoneCompact,
                    previewVisible = previewVisible,
                    compactGuide = compactGuide,
                    onRecordProgram = if (state.enabledModules.effectiveDvr && !state.isMutationRestricted) {
                        { channel, program ->
                            modalRestoreTarget = GuideFocusRestoreTarget(
                                channelId = channel.channelId,
                                programStartSec = program.startEpochSec,
                                originType = GuideFocusOriginType.PROGRAM,
                            )
                            recordingTarget = channel to program
                        }
                    } else null,
                    onToggleReminder = if (!state.isMutationRestricted) {
                        { ch, prog, rem ->
                            if (rem != null) {
                                viewModel.cancelReminder(rem.reminderId)
                            } else {
                                requestNotifyPermission()
                                viewModel.scheduleReminder(
                                    title = prog.title,
                                    subtitle = ch.title,
                                    channelId = ch.channelId,
                                    gameId = "",
                                    triggerEpochSec = prog.startEpochSec,
                                )
                            }
                        }
                    } else null,
                    listState = listState,
                    targetChannelId = targetChannelId,
                    currentlyPlayingChannelId = currentlyPlayingChannelId,
                    playingPreviewChannelId = playingPreviewChannelId,
                    targetFocusRequester = targetFocusRequester,
                    fallbackFocusRequester = favFilterFocusRequester,
                    filterBarFocusRequester = filterBarEntryFocusRequester,
                    healthBannerFocusRequester = if (hasFocusableHealthBanner) healthBannerFocusRequester else null,
                    spotlightActionFocusRequester = spotlightActionFocusRequester,
                    modalRestoreTarget = modalRestoreTarget,
                    modalRestoreSeq = modalRestoreSeq,
                    onModalRestoreConsumed = { modalRestoreTarget = null },
                    showTvOptionsHint = state.isTvDevice && !hasOpenedChannelOptions,
                    windowStep = windowStep,
                    showDateJump = showDateJump,
                    onCloseDateJump = { showDateJump = false },
                    onOpenLive = remember(viewModel, isPhoneCompact, compactGuide) {
                        { ch ->
                            val cur = viewModel.uiState.value
                            if (!isPhoneCompact && !compactGuide &&
                                cur.previewInGuide &&
                                !cur.autoPreviewInGuide &&
                                !cur.cast.isConnectingOrConnected &&
                                cur.guidePreviewChannelId != ch.channelId
                            ) {
                                viewModel.previewChannelInGuide(ch)
                            } else {
                                viewModel.openChannelInSinglePlayer(ch)
                            }
                        }
                    },
                    onOpenProgramDetail = { ch, prog, focus ->
                        detailReturnFocus = focus
                        modalRestoreTarget = GuideFocusRestoreTarget(
                            channelId = ch.channelId,
                            programStartSec = prog.startEpochSec,
                            originType = GuideFocusOriginType.PROGRAM,
                        )
                        detailTarget = ch to prog
                    },
                    onChannelLongClick = { ch, originType, progStart, gapStart ->
                        hasOpenedChannelOptions = true
                        detailReturnFocus = null
                        modalRestoreTarget = GuideFocusRestoreTarget(
                            channelId = ch.channelId,
                            programStartSec = progStart,
                            gapStartSec = gapStart,
                            originType = originType,
                        )
                        contextChannel = ch
                    },
                    onToggleFavorite = { ch ->
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        viewModel.toggleFavorite(ch.channelId, ch.title)
                    },
                )
            } else {
                val listPreviewController = remember { ChannelListPreviewController() }
                val canShowListPreview = GuideAutoPreviewPolicy.canShowInlinePreview(
                    previewInGuideEnabled = state.previewInGuide,
                    surfaceMode = GuideAutoPreviewPolicy.PreviewSurfaceMode.CHANNEL_LIST,
                    isPhoneCompact = isPhoneCompact,
                    isCompactKeyboardOpen = isCompactKeyboardOpen,
                    isCastActive = state.cast.isConnectingOrConnected,
                )
                BindLazyListScrollPreviewEffect(
                    listState = listState,
                    channels = displayedChannels,
                    canShowPreview = canShowListPreview,
                    autoPreviewEnabled = state.autoPreviewInGuide,
                    isTvDevice = state.isTvDevice,
                    controller = listPreviewController,
                )
                // Until the first list is ready, a running preview would look like a channel that is not listed.
                if (projectionState.key != null) ChannelListPreviewSection(
                    state = state,
                    viewModel = viewModel,
                    previewableChannels = displayedChannels,
                    targetChannelId = targetChannelId,
                    nowSecState = nowSecState,
                    activeTimeZone = activeTimeZone,
                    isPhoneCompact = isPhoneCompact,
                    controller = listPreviewController,
                    onToggleFavorite = { ch ->
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        viewModel.toggleFavorite(ch.channelId, ch.title)
                    },
                    onRestoreFocusAfterStop = {
                        restoreChannelOrFallbackFocus(targetFocusRequester, favFilterFocusRequester)
                    },
                    modifier = Modifier.padding(bottom = 8.dp),
                )
                val rowLabels = rememberChannelGuideRowLabels()
                val listContent: @Composable () -> Unit = {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize().focusRestorer(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        contentPadding = PaddingValues(bottom = 24.dp),
                    ) {
                        items(displayedChannels, key = { it.channelId }, contentType = { "channel_guide_row" }) { ch ->
                            val progs = if (showReplaysOnly) {
                                replayFilterResult?.programsByChannelId?.get(ch.channelId).orEmpty()
                            } else {
                                state.epgByChannelId[ch.channelId].orEmpty()
                            }
                            val verifiedBadge = state.verifiedStreamStats[ch.channelId]
                                ?.let(VerifiedStreamStatsFormatter::formatBadge)
                            ChannelGuideRow(
                                channel = ch,
                                // UI-P1-16: Consistent TV options pattern (Hold OK / MENU) across Grid and List.
                                showOptions = !state.isTvDevice,
                                programs = progs,
                                nowSecState = nowSecState,
                                activeTimeZone = activeTimeZone,
                                use24Hour = state.use24HourTime,
                                isPhoneCompact = isPhoneCompact,
                                isFavorite = ch.channelId in state.favoriteChannelIds,
                                isUnhealthy = ch.channelId in state.unhealthyChannelIds,
                                isPreviewing = playingPreviewChannelId == ch.channelId,
                                isNowPlaying = ch.channelId == currentlyPlayingChannelId,
                                verifiedBadge = verifiedBadge,
                                labels = rowLabels,
                                cardFocusRequester = if (ch.channelId == targetChannelId) targetFocusRequester else null,
                                onFocused = { listPreviewController.onChannelFocused(ch.channelId) },
                                onPointerEnter = {
                                    listPreviewController.onChannelPointerEnter(
                                        channelId = ch.channelId,
                                        autoPreviewEnabled = state.autoPreviewInGuide,
                                        isTvDevice = state.isTvDevice,
                                        isScrollInProgress = listState.isScrollInProgress,
                                    )
                                },
                                onToggleFavorite = {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    viewModel.toggleFavorite(ch.channelId, ch.title)
                                },
                                onLongClick = {
                                    detailReturnFocus = null
                                    hasOpenedChannelOptions = true
                                    contextChannel = ch
                                },
                                onClick = {
                                    listPreviewController.activateChannel(
                                        channel = ch,
                                        canShowPreview = canShowListPreview,
                                        autoPreviewEnabled = state.autoPreviewInGuide,
                                        currentPreviewChannelId = state.guidePreviewChannelId,
                                        viewModel = viewModel,
                                    )
                                },
                            )
                        }
                    }
                }
                DialbirdPullToRefreshBox(
                    isTvDevice = state.isTvDevice,
                    sources = state.sources,
                    isRefreshing = state.isSyncing,
                    onRefresh = { viewModel.syncAllSources() },
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                ) { listContent() }
                if (state.isTvDevice && !hasOpenedChannelOptions) {
                    Text(
                        text = stringResource(Res.string.guide_tv_options_hint),
                        color = DialbirdTextSubtle,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
        }
        }
        if (keypadBuffer.isNotEmpty()) {
            val overlayColors = CinemaGlassDarkPalette
            Column(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(18.dp)
                    .clip(GuideBarShape)
                    .background(overlayColors.overlayPanel)
                    .border(CinemaTokens.BorderWidthSemantic, overlayColors.focusRing, GuideBarShape)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = keypadBuffer,
                    color = if (keypad.isOverflow) overlayColors.overlayWarningText else overlayColors.overlayText,
                    style = TabularTextStyle,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = stringResource(Res.string.guide_keypad_hint),
                    color = overlayColors.overlayTextMuted,
                    fontSize = 11.sp,
                )
            }
        }
    }

    if (state.enabledModules.effectiveDvr && !state.isMutationRestricted) {
        recordingTarget?.let { (ch, prog) ->
            RecordDialog(
                ch, prog.title, prog.startEpochSec, prog.endEpochSec,
                activeTimeZone, viewModel,
            ) { recordingTarget = null }
        }
    }
    detailTarget?.let { (ch, prog) ->
        val canDirectArchive = StreamUrlResolver.isCatchupAvailable(ch, prog, nowSecState.value)
        val allowCatchup = !(state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays)
        val canMutate = !state.isMutationRestricted
        val archiveCandidate = canDirectArchive && allowCatchup && canMutate && prog.endEpochSec <= nowSecState.value
        val hasMatchingDownload = remember(state.vodDownloads, state.activeProfile.id, ch.sourceId, ch.channelId, prog.startEpochSec) {
            state.vodDownloads.any {
                it.profileId == state.activeProfile.id &&
                    it.sourceId == ch.sourceId &&
                    it.itemKind == com.dialbird.app.vod.VodDownloadManager.CATCHUP &&
                    it.itemId.startsWith("${ch.channelId}:") &&
                    it.itemId.endsWith(":${prog.startEpochSec}")
            }
        }
        var canSaveArchive by remember(ch, prog, state.activeProfile.id, archiveCandidate) { mutableStateOf(false) }
        LaunchedEffect(ch, prog, state.activeProfile.id, archiveCandidate, state.isMutationRestricted, hasMatchingDownload) {
            canSaveArchive = archiveCandidate && viewModel.canSaveCatchup(ch, prog)
        }
        val syntheticCatchupEligible = allowCatchup &&
            !canDirectArchive &&
            prog.endEpochSec <= nowSecState.value &&
            isProgramSyntheticCatchupEligible(ch, prog, nowSecState.value, state.catchupCapableSourceIds)
        ProgramDetailHost(
            channel = ch,
            program = prog,
            state = state,
            viewModel = viewModel,
            nowSec = nowSecState.value,
            activeTimeZone = activeTimeZone,
            allowCatchup = allowCatchup,
            requestNotifyPermission = requestNotifyPermission,
            onRecord = { recordingTarget = ch to prog },
            onWatchLive = {
                viewModel.openChannelInSinglePlayer(ch, guideProgramStartSec = if (state.tvGuideGridMode) prog.startEpochSec else null)
            },
            onOpenChannelOptions = { contextChannel = ch },
            onDismiss = { detailTarget = null },
            showAsInspector = state.isTvDevice,
            isSyntheticCatchupEligible = syntheticCatchupEligible,
            canSaveCatchup = canSaveArchive,
        )
    }

    if (showGroupsDialog) {
        BrowseGroupsAndOrderDialog(
            state = state,
            viewModel = viewModel,
            reorderGroupName = groupsReorderName,
            onChangeReorderGroup = { groupsReorderName = it },
            onDismiss = {
                groupsReorderName = null
                showGroupsDialog = false
            },
        )
    }

    if (showGuideSearch) {
        val searchNowSec = nowSecState.value
        GuideProgramSearchDialog(
            catalog = state,
            guideStore = viewModel,
            onLibraryHit = { hit ->
                showGuideSearch = false
                viewModel.clearGuideSearchQuery()
                val current = viewModel.uiState.value
                if (canOpenGuideLibraryHit(snapshot = state, current = current, hit = hit)) {
                    hit.open(viewModel)
                }
            },
            initialQuery = state.guideSearchQuery,
            nowSec = searchNowSec,
            activeTimeZone = activeTimeZone,
            use24Hour = state.use24HourTime,
            channelPrefs = state.channelPrefs,
            epgByChannelId = state.epgByChannelId,
            onSearchChannels = { q -> viewModel.searchGuideChannels(q) },
            onSelectChannel = { ch ->
                detailReturnFocus = null
                showGuideSearch = false
                viewModel.clearGuideSearchQuery()
                viewModel.openChannelInSinglePlayer(ch)
            },
            onJumpToGuideChannel = { ch ->
                detailReturnFocus = null
                showGuideSearch = false
                viewModel.clearGuideSearchQuery()
                windowStep.intValue = 0
                viewModel.focusChannelInGuide(ch.channelId)
            },
            onSelectHit = { hit ->
                showGuideSearch = false
                viewModel.clearGuideSearchQuery()
                val prog = hit.program
                val isLive = searchNowSec in prog.startEpochSec until prog.endEpochSec
                val allowCatchup = !replaysLocked
                val syntheticEligible = isProgramSyntheticCatchupEligible(
                    channel = hit.channel,
                    program = prog,
                    nowSec = searchNowSec,
                    catchupCapableSourceIds = state.catchupCapableSourceIds,
                )
                val replayEligibility = resolveGuideProgramReplayEligibility(
                    channel = hit.channel,
                    program = prog,
                    nowSec = searchNowSec,
                    allowCatchup = allowCatchup,
                    isSyntheticCatchupEligible = syntheticEligible,
                )
                when {
                    isLive -> {
                        detailReturnFocus = null
                        modalRestoreTarget = null
                        viewModel.openChannelInSinglePlayer(hit.channel, guideProgramStartSec = prog.startEpochSec.takeIf { state.tvGuideGridMode })
                    }
                    replayEligibility == GuideProgramReplayEligibility.DIRECT -> {
                        detailReturnFocus = null
                        modalRestoreTarget = null
                        viewModel.openCatchupProgram(hit.channel, prog)
                    }
                    replayEligibility == GuideProgramReplayEligibility.SYNTHETIC -> {
                        detailReturnFocus = null
                        modalRestoreTarget = null
                        viewModel.playSyntheticCatchup(hit.channel, prog)
                    }
                    else -> {
                        detailReturnFocus = searchBtnFocusRequester
                        modalRestoreTarget = null
                        detailTarget = hit.channel to prog
                    }
                }
            },
            onDismiss = {
                detailReturnFocus = null
                showGuideSearch = false
                viewModel.clearGuideSearchQuery()
            },
        )
    }

    contextChannel?.let { ch ->
        BrowseChannelContextMenuHost(
            channel = ch,
            state = state,
            viewModel = viewModel,
            onDismiss = { contextChannel = null },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GuideHealthBanner(
    health: GuideHealthSummary,
    isSyncing: Boolean,
    isTvDevice: Boolean,
    activeTimeZone: TimeZone,
    use24HourTime: Boolean,
    primaryActionFocusRequester: FocusRequester?,
    onNavigateUp: () -> Boolean,
    onNavigateDown: () -> Boolean,
    onSyncAll: () -> Unit,
    onRetryGuide: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val activeLocale = rememberActiveDialbirdLocale()
    val borderColor = when (health.status) {
        GuideHealthStatus.GUIDE_STALE -> DialbirdRose.copy(alpha = 0.7f)
        GuideHealthStatus.NO_CHANNELS_MATCHED,
        GuideHealthStatus.NO_GUIDE_CONFIGURED -> DialbirdAccentText.copy(alpha = 0.7f)
        else -> DialbirdBorderSubtle
    }
    val titleColor = when (health.status) {
        GuideHealthStatus.GUIDE_STALE -> DialbirdRose
        GuideHealthStatus.NO_CHANNELS_MATCHED,
        GuideHealthStatus.NO_GUIDE_CONFIGURED -> DialbirdAccentText
        else -> DialbirdAccentText
    }
    val sourcesText = health.affectedSourceNames.joinToString(", ").ifBlank { "-" }
    val titleText = stringResource(
        when (health.status) {
            GuideHealthStatus.IMPORTING_GUIDE -> Res.string.guide_health_importing_title
            GuideHealthStatus.NO_GUIDE_CONFIGURED -> Res.string.guide_health_none_title
            GuideHealthStatus.GUIDE_STALE -> Res.string.guide_health_stale_title
            GuideHealthStatus.NO_CHANNELS_MATCHED -> Res.string.guide_health_unmatched_title
            GuideHealthStatus.HEALTHY -> Res.string.guide_health_importing_title
        },
    )
    val displayErrorText = when {
        health.sourceErrorLines.isNotEmpty() -> health.sourceErrorLines.joinToString("\n")
        health.errorSummary.isNotBlank() -> health.errorSummary
        else -> ""
    }
    val bodyText = when (health.status) {
        GuideHealthStatus.IMPORTING_GUIDE ->
            stringResource(Res.string.guide_health_importing_body)
        GuideHealthStatus.NO_GUIDE_CONFIGURED ->
            stringResource(Res.string.guide_health_none_body)
        GuideHealthStatus.GUIDE_STALE ->
            when {
                health.horizonFrozen -> stringResource(Res.string.guide_health_frozen_body, sourcesText)
                health.hasPlaylistSyncError && displayErrorText.isNotEmpty() -> displayErrorText
                health.totalGuideProgramsKept == 0 && displayErrorText.isNotEmpty() -> displayErrorText
                health.totalGuideProgramsKept == 0 -> stringResource(Res.string.guide_health_none_body)
                displayErrorText.isNotEmpty() -> stringResource(Res.string.guide_health_stale_body, displayErrorText)
                else -> stringResource(Res.string.guide_health_stale_body_generic)
            }
        GuideHealthStatus.NO_CHANNELS_MATCHED ->
            stringResource(Res.string.guide_health_unmatched_body, sourcesText)
        GuideHealthStatus.HEALTHY -> ""
    }
    val neverLabel = stringResource(Res.string.guide_health_never)
    val zoneId = remember(activeTimeZone) { activeTimeZone.toZoneId() }
    val playlistTimeLabel = if (health.latestPlaylistSyncEpochSec > 0L) {
        LocaleFormatters.formatDateTimeWithZone(
            health.latestPlaylistSyncEpochSec * 1000L,
            zoneId,
            use24HourTime,
            activeLocale,
        )
    } else {
        neverLabel
    }
    val guideTimeLabel = if (health.latestGuideSyncEpochSec > 0L) {
        LocaleFormatters.formatDateTimeWithZone(
            health.latestGuideSyncEpochSec * 1000L,
            zoneId,
            use24HourTime,
            activeLocale,
        )
    } else {
        neverLabel
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(GuideBarShape)
            .background(DialbirdCardSurface)
            .border(1.dp, borderColor, GuideBarShape)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(titleText, color = titleColor, fontSize = 13.sp, fontWeight = FontWeight.Bold)
            if (bodyText.isNotEmpty()) {
                Text(
                    text = bodyText,
                    color = if (health.hasPlaylistSyncError) DialbirdRose else DialbirdTextMuted,
                    fontSize = 12.sp,
                    maxLines = if (health.sourceErrorLines.isNotEmpty() || health.hasPlaylistSyncError) 4 else 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (health.latestPlaylistSyncEpochSec > 0L || health.latestGuideSyncEpochSec > 0L) {
                Text(
                    text = stringResource(Res.string.guide_health_times, playlistTimeLabel, guideTimeLabel),
                    color = DialbirdTextSubtle,
                    style = TabularTextStyle,
                    fontSize = 11.sp,
                )
            }
        }
        FlowRow(
            modifier = Modifier
                .focusGroup()
                .onPreviewKeyEvent { ev ->
                    if (!isTvDevice || ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when {
                        ev.isDpadUpKey() -> onNavigateUp()
                        ev.isDpadDownKey() -> onNavigateDown()
                        else -> false
                    }
                },
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (health.status == GuideHealthStatus.NO_GUIDE_CONFIGURED) {
                DialbirdActionPill(
                    label = stringResource(Res.string.guide_health_settings_btn),
                    accentTint = DialbirdGold,
                    focusRequester = primaryActionFocusRequester,
                    onClick = onOpenSettings,
                )
            } else if (health.status != GuideHealthStatus.IMPORTING_GUIDE) {
                if (health.hasPlaylistSyncError) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.settings_user_sync_now_btn),
                        selected = true,
                        accentTint = DialbirdGold,
                        enabled = !isSyncing,
                        focusRequester = if (!isSyncing) primaryActionFocusRequester else null,
                        onClick = onSyncAll,
                    )
                    DialbirdActionPill(
                        label = stringResource(Res.string.guide_health_settings_btn),
                        focusRequester = if (isSyncing) primaryActionFocusRequester else null,
                        onClick = onOpenSettings,
                    )
                } else {
                    DialbirdActionPill(
                        label = stringResource(Res.string.guide_health_retry_btn),
                        selected = true,
                        accentTint = DialbirdGold,
                        enabled = !isSyncing,
                        focusRequester = primaryActionFocusRequester,
                        onClick = onRetryGuide,
                    )
                }
            }
        }
    }
}
