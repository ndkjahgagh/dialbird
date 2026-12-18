package com.dialbird.app.ui.guide

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.player.VerifiedStreamStatsFormatter
import com.dialbird.app.sports.ChannelDirectoryPolicy
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.DialbirdFavoriteStarGlyph
import com.dialbird.app.ui.DialbirdReplayGlyph
import com.dialbird.app.ui.dialbirdIsCanceled
import com.dialbird.app.ui.dialbirdIsLongPress
import com.dialbird.app.ui.dialbirdRepeatCount
import com.dialbird.app.ui.dialbirdSecondaryClick
import com.dialbird.app.ui.isChannelDownKey
import com.dialbird.app.ui.isChannelUpKey
import com.dialbird.app.ui.isConfirmKeyPress
import com.dialbird.app.ui.isDpadDownKey
import com.dialbird.app.ui.isDpadLeftKey
import com.dialbird.app.ui.isDpadRightKey
import com.dialbird.app.ui.isDpadUpKey
import com.dialbird.app.ui.isInfoKey
import com.dialbird.app.ui.isMediaFastForwardKey
import com.dialbird.app.ui.isMediaRewindKey
import com.dialbird.app.ui.isMenuKey
import com.dialbird.app.ui.isPageDownKey
import com.dialbird.app.ui.isPageUpKey
import com.dialbird.app.ui.theme.ChannelBadgeOrLogo
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdDoubleRingCard
import com.dialbird.app.ui.theme.DialbirdDrawerBlack
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdObsidian
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdTextSubtle
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalReimagined
import com.dialbird.app.ui.theme.LocalReimaginedColors
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.ui.theme.formatEpochClock
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.stringResource
import java.util.Locale
import java.util.TimeZone
import kotlin.math.roundToInt

/**
 * Snapshot-backed lazy EPG window slice for a single channel. Pairing [range], [programs], and a
 * monotonic [revision] ensures every completed Room window fetch triggers Compose Snapshot
 * invalidation even when [programs] is empty or structurally identical to the prior slice.
 */
internal data class LoadedGuideSlice(
    val range: LongRange,
    val programs: List<EpgProgramEntity>,
    val revision: Int,
) {
    fun covers(windowStartSec: Long, windowEndSec: Long): Boolean =
        windowStartSec >= range.first && windowEndSec <= range.last
}

/**
 * Bounded 180-channel LRU cache storing per-channel snapshot-backed [LoadedGuideSlice] state.
 */
internal class GuideWindowSliceCache(
    private val maxEntries: Int = 180,
) {
    private val maxSlotEntries: Int = maxEntries.coerceAtLeast(1) * 2
    private val slots = LinkedHashMap<String, MutableState<LoadedGuideSlice?>>(256, 0.75f, true)
    private var nextRevision: Int = 0
    private val lru = object : LinkedHashMap<String, LoadedGuideSlice>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, LoadedGuideSlice>?): Boolean {
            val evict = size > maxEntries
            if (evict && eldest != null) {
                slots.remove(eldest.key)?.value = null
            }
            return evict
        }
    }

    fun slot(channelId: String): MutableState<LoadedGuideSlice?> {
        slots[channelId]?.let { return it }
        val created = mutableStateOf<LoadedGuideSlice?>(null)
        slots[channelId] = created
        if (slots.size > maxSlotEntries) {
            pruneUnloadedSlots(preserveKey = channelId)
        }
        return created
    }

    private fun pruneUnloadedSlots(preserveKey: String) {
        val iter = slots.entries.iterator()
        while (slots.size > maxSlotEntries && iter.hasNext()) {
            val entry = iter.next()
            if (entry.key != preserveKey && entry.value.value == null && entry.key !in lru) {
                iter.remove()
            }
        }
    }

    internal fun slotCountForTesting(): Int = slots.size

    fun isCovered(channelId: String, windowStartSec: Long, windowEndSec: Long): Boolean {
        val slice = lru[channelId] ?: return false
        return slice.covers(windowStartSec, windowEndSec)
    }

    fun putFetched(channelId: String, range: LongRange, programs: List<EpgProgramEntity>): LoadedGuideSlice {
        val slice = LoadedGuideSlice(
            range = range,
            programs = programs,
            revision = ++nextRevision,
        )
        lru[channelId] = slice
        slot(channelId).value = slice
        return slice
    }
}

/**
 * Selects raw candidate programs for a guide row covering `[windowStartSec, windowEndSec]`.
 *
 * When a lazily fetched [lazySlice] covers the active window, its programs always take precedence
 * in BOTH normal and replays-only modes (fixing Yesterday / -2d / Tomorrow / >18h blank rows when
 * summary EPG is non-empty). Outside covered lazy slices, summary and replay-window EPG lists are
 * merged cleanly without overwriting each other.
 */
internal fun resolveGuideRowPrograms(
    lazySlice: LoadedGuideSlice?,
    epgPrograms: List<EpgProgramEntity>?,
    replayWindowPrograms: List<EpgProgramEntity>?,
    windowStartSec: Long,
    windowEndSec: Long,
    replaysOnly: Boolean,
): List<EpgProgramEntity> {
    if (lazySlice != null && lazySlice.covers(windowStartSec, windowEndSec)) {
        return lazySlice.programs
    }
    val primaryFallback = if (replaysOnly) replayWindowPrograms.orEmpty() else epgPrograms.orEmpty()
    val secondaryFallback = if (replaysOnly) epgPrograms.orEmpty() else replayWindowPrograms.orEmpty()
    val fallback = mergeGuideProgramLists(primaryFallback, secondaryFallback)
    if (lazySlice == null) {
        return fallback
    }
    val outsideSlice = fallback.filter { prog ->
        prog.startEpochSec < lazySlice.range.first || prog.endEpochSec > lazySlice.range.last
    }
    return mergeGuideProgramLists(lazySlice.programs, outsideSlice)
}

// M244: Overlap check so returning from a currently airing programme that started before the
// current half-hour slot keeps the Now window instead of paging backward into the past.
internal fun guideProgramOverlapsWindow(
    programStartSec: Long,
    programEndSec: Long?,
    windowStartSec: Long,
    windowEndSec: Long,
): Boolean {
    val effectiveEnd = programEndSec?.takeIf { it > programStartSec } ?: (programStartSec + 1L)
    return effectiveEnd > windowStartSec && programStartSec < windowEndSec
}

/**
 * Computes the next row index for a rapid vertical D-pad step relative to any in-flight
 * [pendingRowFocusIdx], falling back to [currentRowIdx] when no jump is pending.
 * Returns `null` when stepping past the top or bottom boundary so focus can escape out of the grid.
 */
internal fun computeVerticalStepTarget(
    pendingRowFocusIdx: Int?,
    currentRowIdx: Int,
    deltaRow: Int,
    channelCount: Int,
): Int? {
    if (channelCount <= 0) return null
    val baseIdx = (pendingRowFocusIdx ?: currentRowIdx).coerceIn(0, channelCount - 1)
    val target = baseIdx + deltaRow
    return target.takeIf { it in 0 until channelCount }
}

private data class GuideDayJumpOption(
    val dayDelta: Int,
    val step: Int,
    val label: String,
)

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun VirtualizedTimelineEpgView(
    state: MainUiState,
    viewModel: DialbirdStore,
    channels: List<ChannelEntity>,
    nowSecState: State<Long>,
    activeTimeZone: TimeZone,
    isPhoneCompact: Boolean,
    previewVisible: Boolean,
    compactGuide: Boolean,
    onRecordProgram: ((ChannelEntity, EpgProgramEntity) -> Unit)?,
    listState: LazyListState,
    targetChannelId: String?,
    currentlyPlayingChannelId: String? = null,
    targetFocusRequester: FocusRequester,
    fallbackFocusRequester: FocusRequester,
    windowStep: MutableIntState,
    showDateJump: Boolean,
    onCloseDateJump: () -> Unit,
    onOpenLive: (ChannelEntity) -> Unit,
    onOpenProgramDetail: (ChannelEntity, EpgProgramEntity, FocusRequester?) -> Unit,
    onChannelLongClick: (ChannelEntity) -> Unit,
    onToggleFavorite: (ChannelEntity) -> Unit,
) = BoxWithConstraints(Modifier.fillMaxSize()) {
    // Keep time labels readable as the navigation rail and window width change.
    var windowStepOffset by windowStep
    val design = if (LocalReimagined.current) LocalReimaginedColors.current else null
    val previewEnabled = state.previewInGuide && !compactGuide
    // D-58: slots align to local :00/:30 in the guide's active zone (not UTC half-hours).
    val guideZoneId = remember(activeTimeZone) { activeTimeZone.toZoneId() }
    val slotFloorSec by remember(nowSecState, guideZoneId) {
        derivedStateOf { GuideTimeGrid.localSlotFloorSec(nowSecState.value, guideZoneId) }
    }
    // D-58: a paged (non-"Now") window keeps its absolute start when the clock crosses a slot boundary.
    val lastSlotFloor = remember { LongArray(1) { slotFloorSec } }
    LaunchedEffect(slotFloorSec) {
        val previous = lastSlotFloor[0]
        lastSlotFloor[0] = slotFloorSec
        val rebased = GuideTimeGrid.rebaseStepOffset(
            stepOffset = windowStepOffset,
            previousFloorSec = previous,
            newFloorSec = slotFloorSec,
            minStep = MIN_GUIDE_STEP_OFFSET,
            maxStep = MAX_GUIDE_STEP_OFFSET,
        )
        if (rebased != windowStepOffset) windowStepOffset = rebased
    }
    val windowStartSec = slotFloorSec + (windowStepOffset * 1800L)
    val channelColWidth = if (isPhoneCompact) {
        (maxWidth * 0.4f).coerceIn(144.dp, 160.dp)
    } else {
        (maxWidth * 0.26f).coerceIn(148.dp, 208.dp)
    }
    val slotCount = if (isPhoneCompact) 6 else ((maxWidth - channelColWidth) / 96.dp).toInt().coerceIn(2, 6)
    val pan = rememberScrollState()
    val gridWidth = 104.dp * slotCount
    val windowEndSec = windowStartSec + (slotCount * 1800L)

    // Opt #10: Memoize O(1) channelId -> (index, ChannelEntity) map once per channels snapshot.
    val channelEntriesById = remember(channels) {
        HashMap<String, Pair<Int, ChannelEntity>>(channels.size).apply {
            channels.forEachIndexed { idx, ch -> put(ch.channelId, idx to ch) }
        }
    }

    // Isolate spotlight focus state so D-pad navigation recomposes ONLY GuideSpotlightBanner, not the grid rows.
    val spotlightState = remember {
        val initialEntry = state.guidePreviewChannelId?.let { channelEntriesById[it] }
            ?: targetChannelId?.let { channelEntriesById[it] }
            ?: channels.firstOrNull()?.let { 0 to it }
        val initialId = initialEntry?.second?.channelId
        val initialRow = initialEntry?.first ?: 0
        GuideSpotlightFocusState(
            initialChannelId = initialId,
            initialAnchorEpoch = slotFloorSec,
        ).apply { focusedRowIndex = initialRow }
    }
    LaunchedEffect(channels, channelEntriesById, targetChannelId, state.guidePreviewChannelId) {
        val currentId = spotlightState.focusedChannelId
        if (currentId == null || currentId !in channelEntriesById) {
            val seededEntry = state.guidePreviewChannelId?.let { channelEntriesById[it] }
                ?: targetChannelId?.let { channelEntriesById[it] }
                ?: channels.firstOrNull()?.let { 0 to it }
            spotlightState.focusedChannelId = seededEntry?.second?.channelId
            spotlightState.focusedRowIndex = seededEntry?.first ?: 0
        }
    }
    val eligibleForGridScrollSettle = !state.isTvDevice && !isPhoneCompact && previewVisible && state.autoPreviewInGuide && channels.isNotEmpty()
    val gridScrollEntriesById = if (eligibleForGridScrollSettle) channelEntriesById else emptyMap()
    LaunchedEffect(listState, channels, eligibleForGridScrollSettle) {
        if (!eligibleForGridScrollSettle) return@LaunchedEffect
        var wasScrolling = listState.isScrollInProgress
        snapshotFlow { listState.isScrollInProgress }.collect { scrolling ->
            if (wasScrolling && !scrolling) {
                val info = listState.layoutInfo
                val minBottom = info.viewportStartOffset
                var fallbackEntry: Pair<Int, ChannelEntity>? = null
                var settledEntry: Pair<Int, ChannelEntity>? = null
                for (item in info.visibleItemsInfo) {
                    val keyStr = item.key?.toString()
                    if (keyStr == null || keyStr == "guide_spotlight_header") continue
                    val entry = gridScrollEntriesById[keyStr] ?: continue
                    if (fallbackEntry == null) fallbackEntry = entry
                    if (item.offset + item.size / 2 >= minBottom) {
                        settledEntry = entry
                        break
                    }
                }
                val chosen = settledEntry ?: fallbackEntry
                if (chosen != null) {
                    spotlightState.focusedRowIndex = chosen.first
                    spotlightState.focusedChannelId = chosen.second.channelId
                    spotlightState.focusedProgramStart = null
                }
            }
            wasScrolling = scrolling
        }
    }
    var activeProgramRestoreStart by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(windowStepOffset) {
        if (spotlightState.anchorTimeEpoch < windowStartSec || spotlightState.anchorTimeEpoch >= windowEndSec) {
            spotlightState.anchorTimeEpoch = windowStartSec + 900L
        }
    }
    LaunchedEffect(state.tvGuideReplaysOnly) {
        if (state.tvGuideReplaysOnly && windowStepOffset >= 0 && state.lastReturnedProgramStartSec == null) {
            windowStepOffset = (-2).coerceIn(MIN_GUIDE_STEP_OFFSET, MAX_GUIDE_STEP_OFFSET)
        }
    }
    val guideSources = remember(state.sources) {
        state.sources.filter { it.enabled }.map { Triple(it.id, it.priority, it.epgOffsetMinutes) }
    }
    val sliceCache = remember(state.epgRevision, guideSources, state.channelPrefs) {
        GuideWindowSliceCache(maxEntries = 180)
    }
    fun resolveReturnedProgramEndSec(channelId: String?, startSec: Long): Long? {
        if (channelId == null) return null
        return sliceCache.slot(channelId).value?.programs?.firstOrNull { it.startEpochSec == startSec }?.endEpochSec
            ?: state.epgByChannelId[channelId]?.firstOrNull { it.startEpochSec == startSec }?.endEpochSec
            ?: state.replayWindowProgramsByChannelId[channelId]?.firstOrNull { it.startEpochSec == startSec }?.endEpochSec
    }
    LaunchedEffect(state.pendingDirectoryFocusRestore, state.returnToDirectoryFocusSeq, state.lastReturnedProgramStartSec) {
        val retStart = state.lastReturnedProgramStartSec
        if (state.pendingDirectoryFocusRestore && retStart != null) {
            activeProgramRestoreStart = retStart
            val wStart = slotFloorSec + (windowStepOffset * 1800L)
            val wEnd = wStart + (slotCount * 1800L)
            val retEnd = resolveReturnedProgramEndSec(state.lastReturnedChannelId, retStart)
            val overlapsCurrentWindow = guideProgramOverlapsWindow(retStart, retEnd, wStart, wEnd)
            if (!overlapsCurrentWindow) {
                windowStepOffset = ReplayGuideFilterPolicy.computeRestoreStepOffset(
                    programStartSec = retStart,
                    slotFloorSec = slotFloorSec,
                    minStep = MIN_GUIDE_STEP_OFFSET,
                    maxStep = MAX_GUIDE_STEP_OFFSET,
                )
            }
            if (state.lastReturnedChannelId != null) {
                spotlightState.focusedChannelId = state.lastReturnedChannelId
            }
            spotlightState.focusedProgramStart = retStart
            spotlightState.anchorTimeEpoch = if (overlapsCurrentWindow) {
                retStart.coerceIn(wStart, (wEnd - 1L).coerceAtLeast(wStart))
            } else {
                retStart
            }
        }
    }
    val lazySliceSlot: (String) -> MutableState<LoadedGuideSlice?> = remember(sliceCache) {
        { channelId -> sliceCache.slot(channelId) }
    }

    // Fetch past (< -2h) or future (> +18h) programs lazily into bounded 180-channel snapshot-backed
    // LRU cache without clearing existing entries at :00/:30 ticks or time paging (P1-GUIDE-01 / UI-PB-P1-9).
    LaunchedEffect(windowStartSec, windowEndSec, channels, sliceCache) {
        snapshotFlow {
            val visible = listState.layoutInfo.visibleItemsInfo
            val first = (visible.firstOrNull()?.index ?: listState.firstVisibleItemIndex) - 5
            val last = (visible.lastOrNull()?.index ?: (listState.firstVisibleItemIndex + 12)) + 5
            Triple(
                first.coerceAtLeast(0),
                last.coerceAtMost(channels.lastIndex),
                spotlightState.focusedChannelId,
            )
        }
            .distinctUntilChanged()
            .collectLatest { (firstIdx, lastIdx, focusedId) ->
                val slice = if (channels.isNotEmpty() && firstIdx <= lastIdx) {
                    channels.subList(firstIdx, lastIdx + 1)
                } else {
                    emptyList()
                }
                val fChTarget = if (focusedId != null && slice.none { it.channelId == focusedId }) {
                    channels.getOrNull(spotlightState.focusedRowIndex)?.takeIf { it.channelId == focusedId }
                        ?: channelEntriesById[focusedId]?.second
                } else {
                    null
                }
                val targetChannels = if (fChTarget != null) {
                    slice + fChTarget
                } else {
                    slice
                }
                val missing = ArrayList<ChannelEntity>()
                for (ch in targetChannels) {
                    if (!sliceCache.isCovered(ch.channelId, windowStartSec, windowEndSec)) {
                        missing.add(ch)
                    }
                }
                if (missing.isNotEmpty()) {
                    val fetchFrom = windowStartSec - 1800L
                    val fetchTo = windowEndSec + 1800L
                    val loaded = try {
                        viewModel.loadProgramsForWindow(missing, fetchFrom, fetchTo)
                    } catch (c: CancellationException) {
                        throw c
                    } catch (_: Throwable) {
                        null
                    }
                    if (loaded != null) {
                        val range = fetchFrom..fetchTo
                        for (ch in missing) {
                            sliceCache.putFetched(ch.channelId, range, loaded[ch.channelId].orEmpty())
                        }
                    }
                }
            }
    }

    val tightTvGrid = design != null && state.isTvDevice
    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(if (tightTvGrid) 3.dp else 8.dp)) {
        // Spotlight Banner + Preview-in-Guide (slot 0 state isolated inside GuideSpotlightBanner leaf)
        val activePreview = remember(state.guidePreviewChannelId, channelEntriesById) {
            state.guidePreviewChannelId?.let { id -> channelEntriesById[id]?.second }
        }
        LaunchedEffect(state.guidePreviewChannelId, activePreview?.channelId) {
            if (state.guidePreviewChannelId != null && activePreview == null) viewModel.stopGuidePreview()
        }
        val previewAllowed = !isPhoneCompact && previewEnabled && !state.cast.isConnectingOrConnected
        // Debounced scroll-dwell auto-preview (avoids connection storms during rapid D-pad scrolling).
        // Read spotlightState.focusedChannelId inside snapshotFlow so D-pad focus changes never recompose VirtualizedTimelineEpgView.
        LaunchedEffect(
            spotlightState,
            channels,
            state.guidePreviewChannelId,
            previewEnabled,
            state.autoPreviewInGuide,
            state.tvGuideGridMode,
            isPhoneCompact,
            state.cast.isConnectingOrConnected,
            state.singlePlayer.isSinglePlayerOpen,
            state.isHostForeground,
        ) {
            snapshotFlow {
                GuideAutoPreviewPolicy.dwellTargetChannelId(
                    focusedChannelId = spotlightState.focusedChannelId,
                    currentPreviewChannelId = state.guidePreviewChannelId,
                    previewInGuideEnabled = previewEnabled,
                    autoPreviewOnScrollEnabled = state.autoPreviewInGuide,
                    isGridMode = state.tvGuideGridMode,
                    isPhoneCompact = isPhoneCompact,
                    isCastActive = state.cast.isConnectingOrConnected,
                    isSinglePlayerOpen = state.singlePlayer.isSinglePlayerOpen,
                    isHostForeground = state.isHostForeground,
                )
            }
                .distinctUntilChanged()
                .collectLatest { id ->
                    if (id == null) return@collectLatest
                    delay(GuideAutoPreviewPolicy.DWELL_DELAY_MS)
                    val ch = channelEntriesById[id]?.second ?: return@collectLatest
                    viewModel.previewChannelInGuide(ch)
                }
        }
        // UI-P1-16: Never auto-collapse a sibling above LazyColumn mid-scroll (causes 90dp jump!).
        // Keep the banner pinned while live preview plays OR while auto-preview on scroll is enabled.
        val activeLocale = rememberActiveDialbirdLocale()
        val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
        val reservePreviewFrame = GuideAutoPreviewPolicy.shouldPinSpotlightHeaderPermanently(
            isPhoneCompact = isPhoneCompact,
            previewInGuideEnabled = previewEnabled,
            autoPreviewOnScrollEnabled = state.autoPreviewInGuide,
            isCastActive = state.cast.isConnectingOrConnected,
        ) || (previewAllowed && state.guidePreviewChannelId != null)
        // Keep the focused program above the list when returning from compact mode.
        // A lazy header would remain above the retained first visible channel.
        val showPinnedSpotlight = (design != null && !isPhoneCompact && !compactGuide) ||
            shouldShowPinnedGuideSpotlight(
                isPhoneCompact = isPhoneCompact,
                previewInGuide = previewEnabled,
                autoPreviewInGuide = state.autoPreviewInGuide,
                isCastActive = state.cast.isConnectingOrConnected,
                guidePreviewChannelId = state.guidePreviewChannelId,
            )
        val showScrollableSpotlight = !compactGuide && !isPhoneCompact && !showPinnedSpotlight

        if (showPinnedSpotlight) {
            GuideSpotlightBanner(
                onRecordProgram = onRecordProgram,
                spotlightState = spotlightState,
                channels = channels,
                activePreview = activePreview,
                previewAllowed = previewAllowed,
                guidePreviewChannelId = state.guidePreviewChannelId,
                autoPreviewEnabled = state.autoPreviewInGuide,
                reservePreviewFrame = reservePreviewFrame,
                lazySliceSlot = lazySliceSlot,
                epgByChannelId = state.epgByChannelId,
                favoriteChannelIds = state.favoriteChannelIds,
                nowSecState = nowSecState,
                activeTimeZone = activeTimeZone,
                use24HourTime = state.use24HourTime,
                isPhoneCompact = isPhoneCompact,
                viewModel = viewModel,
                onToggleFavorite = onToggleFavorite,
            )
        }

        // Date Jump & 3-hour Time Window Paging Strip
        val jumpMinus2dLabel = stringResource(Res.string.guide_day_jump_minus_2d)
        val yesterdayLabel = stringResource(Res.string.common_yesterday)
        val nowLabel = stringResource(Res.string.common_now)
        val tomorrowLabel = stringResource(Res.string.common_tomorrow)
        // D-58: day pills jump by local calendar days (same local time of day; 23 h / 25 h across DST).
        val dayJumps = remember(jumpMinus2dLabel, yesterdayLabel, nowLabel, tomorrowLabel, slotFloorSec, guideZoneId) {
            listOf(
                GuideDayJumpOption(-2, GuideTimeGrid.dayJumpStep(slotFloorSec, guideZoneId, -2).coerceIn(MIN_GUIDE_STEP_OFFSET, MAX_GUIDE_STEP_OFFSET), jumpMinus2dLabel),
                GuideDayJumpOption(-1, GuideTimeGrid.dayJumpStep(slotFloorSec, guideZoneId, -1).coerceIn(MIN_GUIDE_STEP_OFFSET, MAX_GUIDE_STEP_OFFSET), yesterdayLabel),
                GuideDayJumpOption(0, 0, nowLabel),
                GuideDayJumpOption(1, GuideTimeGrid.dayJumpStep(slotFloorSec, guideZoneId, 1).coerceIn(MIN_GUIDE_STEP_OFFSET, MAX_GUIDE_STEP_OFFSET), tomorrowLabel),
            )
        }
        val earlier2hDesc = stringResource(Res.string.a11y_earlier_2h)
        val later2hDesc = stringResource(Res.string.a11y_later_2h)
        val currentSlotDesc = stringResource(Res.string.a11y_current_time_slot)
        val isTallScript = activeLocale.language.lowercase(Locale.ROOT) in GUIDE_TALL_SCRIPT_LANGS
        val noScheduleLabel = stringResource(Res.string.guide_no_schedule_info)
        val schedulePendingLabel = stringResource(Res.string.guide_schedule_pending)
        val channelOptionsActionLabel = stringResource(Res.string.guide_channel_options)
        val gridLongPressScope = rememberCoroutineScope()
        val activeDayDateLabel = remember(windowStepOffset, windowStartSec, guideZoneId, activeLocale) {
            if (windowStepOffset == 0) {
                ""
            } else {
                LocaleFormatters.formatDayDate(windowStartSec * 1000L, guideZoneId, activeLocale)
            }
        }
        val dateControls: @Composable () -> Unit = {
            LazyRow(
                modifier = Modifier.fillMaxWidth().focusGroup().selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                items(dayJumps, key = { "day_${it.dayDelta}" }) { jump ->
                    DialbirdActionPill(
                        label = jump.label,
                        selected = GuideTimeGrid.isDayJumpSelected(
                            dayDelta = jump.dayDelta,
                            windowStepOffset = windowStepOffset,
                            slotFloorSec = slotFloorSec,
                            windowStartSec = windowStartSec,
                            zone = guideZoneId,
                        ),
                        selectable = true,
                        accentTint = DialbirdGold,
                        maxLines = 1,
                        onClick = { windowStepOffset = jump.step; if (state.isTvDevice) onCloseDateJump() },
                    )
                }
                item(key = "div_time_step") {
                    Spacer(Modifier.width(1.dp).height(22.dp).background(DialbirdCardDivider))
                }
                item(key = "time_minus_2h") {
                    DialbirdActionPill(
                        label = stringResource(Res.string.guide_time_jump_minus_2h),
                        contentDescription = earlier2hDesc,
                        maxLines = 1,
                    ) { windowStepOffset = (windowStepOffset - 4).coerceAtLeast(MIN_GUIDE_STEP_OFFSET); if (state.isTvDevice) onCloseDateJump() }
                }
                item(key = "time_plus_2h") {
                    DialbirdActionPill(
                        label = stringResource(Res.string.guide_time_jump_plus_2h),
                        contentDescription = later2hDesc,
                        maxLines = 1,
                    ) { windowStepOffset = (windowStepOffset + 4).coerceAtMost(MAX_GUIDE_STEP_OFFSET); if (state.isTvDevice) onCloseDateJump() }
                }
                if (activeDayDateLabel.isNotEmpty()) {
                    item(key = "active_day_label") {
                        Text(
                            text = activeDayDateLabel,
                            color = DialbirdAccentText,
                            style = TabularTextStyle,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 6.dp),
                        )
                    }
                }
            }
        }
        if (!state.isTvDevice) {
            dateControls()
        } else if (showDateJump) {
            AdaptiveDialogScaffold(
                title = stringResource(Res.string.guide_date_time),
                onDismissRequest = onCloseDateJump,
                maxWidth = 620.dp,
                autoFocusCloseOnTv = true,
            ) {
                dateControls()
            }
        }

        // Virtualized Time Header Row
        val headerDividerColor = if (design != null) Color.Transparent else DialbirdCardDivider
        val headerNowAccent = design?.action ?: DialbirdGold
        val headerPlayheadColor = design?.focus ?: DialbirdRose
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(GuideTimeHeaderShape)
                .background(design?.canvas ?: DialbirdDrawerBlack)
                .border(1.dp, headerDividerColor, GuideTimeHeaderShape),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier.width(channelColWidth).padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text(stringResource(Res.string.guide_column_channel), color = DialbirdTextMuted, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            }
            Row(
                modifier = Modifier
                    .weight(1f)
                    .then(if (isPhoneCompact) Modifier.horizontalScroll(pan).width(gridWidth) else Modifier)
                    .drawBehind {
                        if (slotFloorSec in windowStartSec until windowEndSec) {
                            val curNow = nowSecState.value
                            val frac = ((curNow - windowStartSec).toFloat() / (windowEndSec - windowStartSec).toFloat()).coerceIn(0f, 1f)
                            val tickX = if (isRtl) size.width * (1f - frac) else size.width * frac
                            val tickH = 5.dp.toPx()
                            drawLine(
                                color = headerPlayheadColor,
                                start = Offset(tickX, size.height - tickH),
                                end = Offset(tickX, size.height),
                                strokeWidth = 2.dp.toPx(),
                            )
                        }
                    },
            ) {
                for (i in 0 until slotCount) {
                    val slotSec = windowStartSec + i * 1800L
                    val isNowSlot = slotSec == slotFloorSec
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .drawBehind {
                                val sw = 1.dp.toPx()
                                val edgeX = if (isRtl) size.width - sw / 2f else sw / 2f
                                drawLine(headerDividerColor, Offset(edgeX, 0f), Offset(edgeX, size.height), strokeWidth = sw)
                                if (isNowSlot) {
                                    val barH = 2.5.dp.toPx()
                                    drawRect(headerNowAccent, Offset(0f, size.height - barH), Size(size.width, barH))
                                }
                            }
                            .padding(horizontal = 8.dp, vertical = if (state.isTvDevice) 5.dp else 8.dp),
                    ) {
                        Text(
                            text = formatEpochClock(slotSec, activeTimeZone, state.use24HourTime, activeLocale),
                            modifier = Modifier.semantics { if (isNowSlot) stateDescription = currentSlotDesc },
                            color = if (isNowSlot) DialbirdAccentText else DialbirdTextMuted,
                            style = TabularTextStyle,
                            fontSize = if (design != null) 13.sp else 11.sp,
                            fontWeight = if (isNowSlot) FontWeight.Bold else FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }

        // Virtualized Channel + Program Grid with isolated Now Line overlay
        val headerItemOffset = if (showScrollableSpotlight) 1 else 0
        LaunchedEffect(activeProgramRestoreStart, windowStartSec, windowEndSec, targetChannelId, channels.size, sliceCache) {
            val retStart = activeProgramRestoreStart ?: return@LaunchedEffect
            val retEnd = resolveReturnedProgramEndSec(targetChannelId, retStart)
            if (!guideProgramOverlapsWindow(retStart, retEnd, windowStartSec, windowEndSec)) return@LaunchedEffect
            val rowIdx = targetChannelId?.let { channelEntriesById[it]?.first } ?: -1
            if (rowIdx >= 0 && listState.layoutInfo.visibleItemsInfo.none { it.key == targetChannelId }) {
                listState.scrollToItem(rowIdx + headerItemOffset)
            }
            if (targetChannelId != null) {
                val targetSlot = sliceCache.slot(targetChannelId)
                val currentSlice = targetSlot.value
                val alreadyHasTargetProgram = if (currentSlice != null && currentSlice.covers(windowStartSec, windowEndSec)) {
                    currentSlice.programs.any { it.startEpochSec == retStart }
                } else {
                    state.epgByChannelId[targetChannelId]?.any { it.startEpochSec == retStart } == true ||
                        state.replayWindowProgramsByChannelId[targetChannelId]?.any { it.startEpochSec == retStart } == true ||
                        currentSlice?.programs?.any { it.startEpochSec == retStart } == true
                }
                if (!alreadyHasTargetProgram) {
                    withTimeoutOrNull(1_500L) {
                        snapshotFlow {
                            val slice = targetSlot.value
                            slice != null && slice.covers(windowStartSec, windowEndSec)
                        }.first { it }
                    }
                }
            }
            withFrameNanos { }
            val focused = runCatching { targetFocusRequester.requestFocus() }.getOrDefault(false)
            if (!focused) {
                withFrameNanos { }
                runCatching { targetFocusRequester.requestFocus() }
            }
            activeProgramRestoreStart = null
            viewModel.consumePendingDirectoryFocusRestore()
        }
        var pendingEdgeRestore by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
        var pendingRowFocusIdx by remember { mutableStateOf<Int?>(null) }
        val edgeRestoreRequester = remember { FocusRequester() }
        val rowJumpFocusRequester = remember { FocusRequester() }
        LaunchedEffect(pendingEdgeRestore, windowStartSec, windowEndSec, sliceCache) {
            val pending = pendingEdgeRestore ?: return@LaunchedEffect
            val pendingSlot = sliceCache.slot(pending.first)
            withTimeoutOrNull(600L) {
                snapshotFlow {
                    val slice = pendingSlot.value
                    slice != null && slice.covers(windowStartSec, windowEndSec)
                }.first { it }
            }
            delay(16L)
            runCatching { edgeRestoreRequester.requestFocus() }
            pendingEdgeRestore = null
        }
        // UI-P0-04 / UI-PB-P1-9: Transfer TV focus reliably on CH±/PG± and anchored Up/Down row hops.
        LaunchedEffect(pendingRowFocusIdx, channels.size) {
            val targetIdx = pendingRowFocusIdx ?: return@LaunchedEffect
            if (targetIdx !in channels.indices) {
                pendingRowFocusIdx = null
                return@LaunchedEffect
            }
            val listTarget = targetIdx + headerItemOffset
            val jumpChannelId = channels[targetIdx].channelId
            val needsScroll = listState.layoutInfo.visibleItemsInfo.none { it.key == jumpChannelId }
            if (needsScroll) {
                listState.scrollToItem(listTarget)
                delay(32L)
            }
            spotlightState.isVerticalJumping = true
            try {
                runCatching { rowJumpFocusRequester.requestFocus() }
                if (needsScroll) delay(16L)
            } finally {
                spotlightState.isVerticalJumping = false
            }
            pendingRowFocusIdx = null
        }
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .pointerInput(isRtl) {
                    var horizontalWheelAccum = 0f
                    val rtlSign = if (isRtl) -1f else 1f
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent()
                            if (event.type == PointerEventType.Scroll) {
                                val delta = event.changes.firstOrNull()?.scrollDelta ?: Offset.Zero
                                val rawHorizontal = when {
                                    kotlin.math.abs(delta.x) > 0.01f -> delta.x * rtlSign
                                    event.keyboardModifiers.isShiftPressed && kotlin.math.abs(delta.y) > 0.01f -> delta.y * rtlSign
                                    else -> 0f
                                }
                                if (rawHorizontal != 0f) {
                                    event.changes.forEach { it.consume() }
                                    horizontalWheelAccum += rawHorizontal
                                    val steps = horizontalWheelAccum.toInt()
                                    if (steps != 0) {
                                        horizontalWheelAccum -= steps
                                        val next = (windowStep.intValue + steps).coerceIn(MIN_GUIDE_STEP_OFFSET, MAX_GUIDE_STEP_OFFSET)
                                        if (next != windowStep.intValue) {
                                            windowStep.intValue = next
                                        }
                                    }
                                }
                            }
                        }
                    }
                },
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .focusRestorer()
                    .onPreviewKeyEvent { ev ->
                        if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when {
                            ev.isChannelUpKey() || ev.isPageUpKey() -> {
                                val baseIdx = pendingRowFocusIdx ?: spotlightState.focusedRowIndex
                                val target = (baseIdx - 6).coerceAtLeast(0)
                                spotlightState.focusedRowIndex = target
                                channels.getOrNull(target)?.let { spotlightState.focusedChannelId = it.channelId }
                                pendingRowFocusIdx = target
                                true
                            }
                            ev.isChannelDownKey() || ev.isPageDownKey() -> {
                                val baseIdx = pendingRowFocusIdx ?: spotlightState.focusedRowIndex
                                val target = (baseIdx + 6).coerceAtMost(channels.lastIndex.coerceAtLeast(0))
                                spotlightState.focusedRowIndex = target
                                channels.getOrNull(target)?.let { spotlightState.focusedChannelId = it.channelId }
                                pendingRowFocusIdx = target
                                true
                            }
                            ev.isMediaFastForwardKey() -> {
                                windowStepOffset = (windowStepOffset + 2).coerceAtMost(MAX_GUIDE_STEP_OFFSET)
                                spotlightState.focusedChannelId?.let { pendingEdgeRestore = it to true }
                                true
                            }
                            ev.isMediaRewindKey() -> {
                                windowStepOffset = (windowStepOffset - 2).coerceAtLeast(MIN_GUIDE_STEP_OFFSET)
                                spotlightState.focusedChannelId?.let { pendingEdgeRestore = it to false }
                                true
                            }
                            else -> false
                        }
                    },
                verticalArrangement = Arrangement.spacedBy(if (tightTvGrid) 0.dp else if (state.isTvDevice) 2.dp else 6.dp),
                contentPadding = PaddingValues(bottom = 24.dp),
            ) {
                if (showScrollableSpotlight) {
                    item(key = "guide_spotlight_header", contentType = "guide_spotlight_header") {
                        GuideSpotlightBanner(
                            onRecordProgram = onRecordProgram,
                            spotlightState = spotlightState,
                            channels = channels,
                            activePreview = activePreview,
                            previewAllowed = previewAllowed,
                            guidePreviewChannelId = state.guidePreviewChannelId,
                            autoPreviewEnabled = state.autoPreviewInGuide,
                            reservePreviewFrame = false,
                            lazySliceSlot = lazySliceSlot,
                            epgByChannelId = state.epgByChannelId,
                            favoriteChannelIds = state.favoriteChannelIds,
                            nowSecState = nowSecState,
                            activeTimeZone = activeTimeZone,
                            use24HourTime = state.use24HourTime,
                            isPhoneCompact = isPhoneCompact,
                            viewModel = viewModel,
                            onToggleFavorite = onToggleFavorite,
                        )
                    }
                }
                items(channels.size, key = { channels[it].channelId }, contentType = { "guide_channel_row" }) { rowIdx ->
                    val ch = channels[rowIdx]
                    val rowLazySlice = lazySliceSlot(ch.channelId).value
                    val epgPrograms = state.epgByChannelId[ch.channelId]
                    val replayPrograms = state.replayWindowProgramsByChannelId[ch.channelId]
                    val rawProgs = remember(
                        rowLazySlice,
                        epgPrograms,
                        replayPrograms,
                        windowStartSec,
                        windowEndSec,
                        state.tvGuideReplaysOnly,
                    ) {
                        resolveGuideRowPrograms(
                            lazySlice = rowLazySlice,
                            epgPrograms = epgPrograms,
                            replayWindowPrograms = replayPrograms,
                            windowStartSec = windowStartSec,
                            windowEndSec = windowEndSec,
                            replaysOnly = state.tvGuideReplaysOnly,
                        )
                    }
                    val progs by remember(rawProgs, windowStartSec, windowEndSec, state.tvGuideReplaysOnly, ch.channelId, nowSecState) {
                        derivedStateOf {
                            val curNow = if (state.tvGuideReplaysOnly) nowSecState.value else 0L
                            rawProgs.filter { prog ->
                                prog.endEpochSec > windowStartSec &&
                                    prog.startEpochSec < windowEndSec &&
                                    (!state.tvGuideReplaysOnly || StreamUrlResolver.isCatchupAvailable(ch, prog, curNow))
                            }.sortedBy { it.startEpochSec }
                        }
                    }
                    val edgeRestoreForRow = pendingEdgeRestore?.takeIf { it.first == ch.channelId }?.second
                    val isRowJumpTarget by remember(rowIdx) {
                        derivedStateOf { pendingRowFocusIdx == rowIdx }
                    }
                    val isTargetRow = ch.channelId == targetChannelId
                    val desiredRestoreStart = when {
                        isTargetRow && (activeProgramRestoreStart != null || (state.pendingDirectoryFocusRestore && state.lastReturnedProgramStartSec != null)) ->
                            activeProgramRestoreStart ?: state.lastReturnedProgramStartSec
                        isTargetRow && state.pendingDirectoryFocusRestore && ch.channelId == spotlightState.focusedChannelId ->
                            spotlightState.focusedProgramStart
                        else -> null
                    }
                    TimelineChannelRowVirtualized(
                        channel = ch,
                        compactGuide = compactGuide,
                        rowIndex = rowIdx,
                        totalRows = channels.size,
                        programs = progs,
                        windowStartSec = windowStartSec,
                        windowEndSec = windowEndSec,
                        nowSecState = nowSecState,
                        anchorTimeEpoch = if (isRowJumpTarget) spotlightState.anchorTimeEpoch else windowStartSec,
                        channelColWidth = channelColWidth,
                        pan = if (isPhoneCompact) pan else null,
                        gridWidth = gridWidth,
                        // UI-P1-06: On narrow phones (<160dp channel col), omit inline "⋮" so titles don't crush (use long-press + a11y action).
                        showOptions = !state.isTvDevice && (!isPhoneCompact || channelColWidth >= 160.dp),
                        isFavorite = ch.channelId in state.favoriteChannelIds,
                        isOffline = ch.channelId in state.unhealthyChannelIds,
                        isPreviewing = state.guidePreviewChannelId == ch.channelId,
                        isNowPlaying = ch.channelId == currentlyPlayingChannelId,
                        verifiedBadge = state.verifiedStreamStats[ch.channelId]
                            ?.let(VerifiedStreamStatsFormatter::formatBadge),
                        focusRequester = if (isTargetRow) targetFocusRequester else null,
                        rowJumpFocusRequester = if (isRowJumpTarget) rowJumpFocusRequester else null,
                        restoreStart = desiredRestoreStart?.takeIf { st -> progs.any { it.startEpochSec == st } },
                        isTallScript = isTallScript,
                        noScheduleLabel = noScheduleLabel,
                        schedulePendingLabel = schedulePendingLabel,
                        channelOptionsActionLabel = channelOptionsActionLabel,
                        longPressScope = gridLongPressScope,
                        edgeRestoreFocusRequester = if (edgeRestoreForRow != null) edgeRestoreRequester else null,
                        edgeRestoreAtEnd = edgeRestoreForRow == true,
                        // UI-P0-04: Allow Left catch-up paging all the way down to MIN_GUIDE_STEP_OFFSET (-144).
                        canPageEarlier = windowStepOffset > MIN_GUIDE_STEP_OFFSET,
                        canPageLater = windowStepOffset < MAX_GUIDE_STEP_OFFSET,
                        onPageTimeWindow = { delta ->
                            val next = (windowStepOffset + delta).coerceIn(MIN_GUIDE_STEP_OFFSET, MAX_GUIDE_STEP_OFFSET)
                            if (next != windowStepOffset) {
                                windowStepOffset = next
                                pendingEdgeRestore = ch.channelId to (delta > 0)
                            }
                        },
                        onVerticalStepRow = { deltaRow ->
                            val target = computeVerticalStepTarget(
                                pendingRowFocusIdx = pendingRowFocusIdx,
                                currentRowIdx = rowIdx,
                                deltaRow = deltaRow,
                                channelCount = channels.size,
                            )
                            if (target != null) {
                                spotlightState.focusedRowIndex = target
                                spotlightState.focusedChannelId = channels[target].channelId
                                pendingRowFocusIdx = target
                                true
                            } else {
                                false
                            }
                        },
                        onFocusItem = { prog, cellMidSec ->
                            val sameRow = spotlightState.focusedChannelId == ch.channelId
                            spotlightState.focusedRowIndex = rowIdx
                            spotlightState.focusedChannelId = ch.channelId
                            spotlightState.focusedProgramStart = prog?.startEpochSec
                            if (!spotlightState.isVerticalJumping && cellMidSec != null && (sameRow || prog != null)) {
                                spotlightState.anchorTimeEpoch = cellMidSec
                            }
                        },
                        onOpenLive = {
                            spotlightState.focusedRowIndex = rowIdx
                            spotlightState.focusedChannelId = ch.channelId
                            spotlightState.focusedProgramStart = null
                            onOpenLive(ch)
                        },
                        onOpenProgramDetail = { prog, focus -> onOpenProgramDetail(ch, prog, focus) },
                        onLongClickChannel = { onChannelLongClick(ch) },
                    )
                }
            }

            // Isolated Current-Time Red Line Canvas (no grid recompose on time tick!)
            if (slotFloorSec in windowStartSec until windowEndSec) {
                val colOffset = channelColWidth
                val nowDotColor = design?.focus ?: DialbirdRose
                val nowLineColor = nowDotColor.copy(alpha = 0.85f)
                val canvasBg = DialbirdObsidian
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val currentNowSec = nowSecState.value
                    val frac = (currentNowSec - windowStartSec).toFloat() / (windowEndSec - windowStartSec).toFloat()
                    val colPx = colOffset.toPx()
                    val timelinePx = if (isPhoneCompact) gridWidth.toPx() else (size.width - colPx).coerceAtLeast(1f)
                    val panPx = if (isPhoneCompact) pan.value else 0
                    val x = if (isRtl) {
                        (size.width - colPx) - timelinePx * frac + panPx
                    } else {
                        colPx + timelinePx * frac - panPx
                    }
                    val visibleInTimeline = if (isRtl) {
                        x >= 0f && x <= (size.width - colPx)
                    } else {
                        x >= colPx && x <= size.width
                    }
                    if (!visibleInTimeline) return@Canvas
                    val visibleItems = listState.layoutInfo.visibleItemsInfo
                    val firstChannelRow = visibleItems.firstOrNull { it.key != "guide_spotlight_header" } ?: return@Canvas
                    val startY = firstChannelRow.offset.toFloat().coerceIn(0f, size.height)
                    val endY = (visibleItems.lastOrNull()?.let { it.offset + it.size } ?: 0)
                        .toFloat()
                        .coerceIn(startY, size.height)
                    if (endY <= startY) return@Canvas
                    drawLine(
                        color = nowLineColor,
                        start = Offset(x, startY),
                        end = Offset(x, endY),
                        strokeWidth = 1.75.dp.toPx(),
                    )
                    val capCenter = Offset(x, (startY + 2.5.dp.toPx()).coerceAtMost(endY))
                    drawCircle(color = canvasBg, radius = 4.5.dp.toPx(), center = capCenter)
                    drawCircle(color = nowDotColor, radius = 3.dp.toPx(), center = capCenter)
                }
            }
        }
        if (state.isTvDevice) {
            Text(
                text = stringResource(Res.string.guide_tv_options_hint),
                color = DialbirdTextSubtle,
                fontSize = 11.sp,
            )
        }
    }
}

data class TimelineCellSpec(
    val key: String,
    val startSec: Long,
    val endSec: Long,
    val title: String,
    val isLive: Boolean,
    val isPastCatchup: Boolean,
    val isPastUnplayable: Boolean = false,
    val program: EpgProgramEntity?,
)

/**
 * P1-GUIDE-01: Window-independent cell builder so focused program and filler keys survive
 * `:00/:30` boundary ticks and window shifts without dropping TV D-pad focus.
 */
fun buildTimelineCells(
    channel: ChannelEntity,
    programs: List<EpgProgramEntity>,
    windowStartSec: Long,
    windowEndSec: Long,
    nowSec: Long,
    liveBroadcastFallback: String,
    noScheduleLabel: String,
    schedulePendingLabel: String,
): List<TimelineCellSpec> = buildList {
    if (programs.isEmpty()) {
        val isLive = nowSec in windowStartSec until windowEndSec
        add(
            TimelineCellSpec(
                key = "empty_${channel.channelId}",
                startSec = windowStartSec,
                endSec = windowEndSec,
                title = liveBroadcastFallback,
                isLive = isLive,
                isPastCatchup = false,
                isPastUnplayable = !isLive && windowEndSec <= nowSec,
                program = null,
            ),
        )
    } else {
        var cursorSec = windowStartSec
        var firstAdded = true
        for (prog in programs) {
            val segStart = maxOf(prog.startEpochSec, cursorSec)
            val segEnd = minOf(prog.endEpochSec, windowEndSec)
            if (segEnd <= segStart) continue
            // Drop < 60s sub-minute program edge slivers without erasing preceding schedule gaps.
            if (segEnd - segStart < 60L) {
                if (segStart - cursorSec >= 60L) {
                    val gapLive = nowSec in cursorSec until segEnd
                    add(
                        TimelineCellSpec(
                            key = if (firstAdded && cursorSec == windowStartSec) "lead_$segStart" else "gap_before_$segStart",
                            startSec = cursorSec,
                            endSec = segEnd,
                            title = noScheduleLabel,
                            isLive = gapLive,
                            isPastCatchup = false,
                            isPastUnplayable = !gapLive && segEnd <= nowSec,
                            program = null,
                        ),
                    )
                    firstAdded = false
                    cursorSec = segEnd
                } else if (isNotEmpty()) {
                    val last = removeAt(lastIndex)
                    add(last.copy(endSec = segEnd, isPastUnplayable = !last.isLive && !last.isPastCatchup && segEnd <= nowSec))
                    cursorSec = segEnd
                }
                continue
            }
            if (segStart - cursorSec >= 60L) {
                val gapLive = nowSec in cursorSec until segStart
                add(
                    TimelineCellSpec(
                        key = if (firstAdded && cursorSec == windowStartSec) "lead_$segStart" else "gap_before_$segStart",
                        startSec = cursorSec,
                        endSec = segStart,
                        title = noScheduleLabel,
                        isLive = gapLive,
                        isPastCatchup = false,
                        isPastUnplayable = !gapLive && segStart <= nowSec,
                        program = null,
                    ),
                )
            }
            firstAdded = false
            val actualStart = if (segStart - cursorSec in 1L..59L) cursorSec else segStart
            val isLive = nowSec in prog.startEpochSec until prog.endEpochSec
            val isPast = prog.endEpochSec <= nowSec
            val canCatchup = isPast && StreamUrlResolver.isCatchupAvailable(channel, prog, nowSec)
            add(
                TimelineCellSpec(
                    key = "p_${prog.startEpochSec}_${prog.endEpochSec}",
                    startSec = actualStart,
                    endSec = segEnd,
                    title = prog.title,
                    isLive = isLive,
                    isPastCatchup = canCatchup,
                    isPastUnplayable = !isLive && !canCatchup && segEnd <= nowSec,
                    program = prog,
                ),
            )
            cursorSec = segEnd
        }
        if (windowEndSec - cursorSec >= 60L) {
            val tailLive = nowSec in cursorSec until windowEndSec
            add(
                TimelineCellSpec(
                    key = if (isEmpty()) "empty_${channel.channelId}" else "tail_$cursorSec",
                    startSec = cursorSec,
                    endSec = windowEndSec,
                    title = if (isEmpty()) liveBroadcastFallback else schedulePendingLabel,
                    isLive = tailLive,
                    isPastCatchup = false,
                    isPastUnplayable = !tailLive && windowEndSec <= nowSec,
                    program = null,
                ),
            )
        } else if (isNotEmpty() && cursorSec < windowEndSec) {
            val last = removeAt(lastIndex)
            add(last.copy(endSec = windowEndSec, isPastUnplayable = !last.isLive && !last.isPastCatchup && windowEndSec <= nowSec))
        }
    }
}

internal fun findTimelineFocusTransferIndex(
    cells: List<TimelineCellSpec>,
    lostCellKey: String?,
    lostCellMidSec: Long?,
    anchorCellIndex: Int,
    channelId: String,
): Int? {
    if (lostCellKey == null || cells.isEmpty()) return null
    if (cells.any { it.key == lostCellKey }) return null
    if (lostCellKey == "empty_$channelId") {
        return anchorCellIndex.coerceIn(0, cells.lastIndex)
    }
    val targetSec = lostCellMidSec ?: return anchorCellIndex.coerceIn(0, cells.lastIndex)
    val exact = cells.indexOfFirst { targetSec in it.startSec until it.endSec }
    if (exact >= 0) return exact
    return cells.indices.minByOrNull { idx ->
        kotlin.math.abs((cells[idx].startSec + cells[idx].endSec) / 2L - targetSec)
    }
}

@Composable
private fun TimelineChannelRowVirtualized(
    channel: ChannelEntity,
    compactGuide: Boolean,
    rowIndex: Int,
    totalRows: Int,
    programs: List<EpgProgramEntity>,
    windowStartSec: Long,
    windowEndSec: Long,
    nowSecState: State<Long>,
    anchorTimeEpoch: Long,
    channelColWidth: Dp,
    pan: ScrollState?,
    gridWidth: Dp,
    showOptions: Boolean,
    isFavorite: Boolean,
    isOffline: Boolean,
    isPreviewing: Boolean,
    isNowPlaying: Boolean = false,
    verifiedBadge: String? = null,
    focusRequester: FocusRequester?,
    rowJumpFocusRequester: FocusRequester? = null,
    restoreStart: Long?,
    isTallScript: Boolean = false,
    noScheduleLabel: String = "",
    schedulePendingLabel: String = "",
    channelOptionsActionLabel: String = "",
    longPressScope: CoroutineScope,
    edgeRestoreFocusRequester: FocusRequester? = null,
    edgeRestoreAtEnd: Boolean = false,
    canPageEarlier: Boolean = false,
    canPageLater: Boolean = true,
    onPageTimeWindow: (Int) -> Unit = {},
    onVerticalStepRow: (Int) -> Boolean = { false },
    onFocusItem: (EpgProgramEntity?, Long?) -> Unit,
    onOpenLive: () -> Unit,
    onOpenProgramDetail: (EpgProgramEntity, FocusRequester) -> Unit,
    onLongClickChannel: () -> Unit,
) {
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val isTv = LocalIsTvDevice.current
    val titleLineHeight = if (isTallScript) 18.sp else 16.sp
    val designedGrid = LocalReimagined.current && pan == null
    // UI-P1-07: Scale EPG row height proportionally with fontScale so 1.5x-2.0x text never clips.
    val fontScale = LocalDensity.current.fontScale.coerceIn(1f, 1.55f)
    val rowHeight = if (pan != null) {
        with(LocalDensity.current) {
            (titleLineHeight.toDp() * 2 + 14.sp.toDp() + 22.dp).coerceAtLeast(((if (isTallScript) 72 else 66) * fontScale).dp)
        }
    } else {
        val baseHeight = if (designedGrid && isTv) {
            (if (compactGuide) 38 else 40) + (if (isTallScript) 8 else 0)
        } else if (designedGrid) {
            (if (compactGuide) 48 else 56) + (if (isTallScript) 8 else 0)
        } else if (isTv) {
            if (isTallScript) 58 else 44
        } else if (isTallScript) {
            64
        } else {
            58
        }
        (baseHeight * fontScale).dp
    }
    val liveBroadcastFallback = stringResource(Res.string.guide_live_broadcast_channel, channel.title)
    val resolvedNoScheduleLabel = noScheduleLabel.ifEmpty { stringResource(Res.string.guide_no_schedule_info) }
    val resolvedSchedulePendingLabel = schedulePendingLabel.ifEmpty { stringResource(Res.string.guide_schedule_pending) }
    val resolvedOptionsLabel = channelOptionsActionLabel.ifEmpty { stringResource(Res.string.guide_channel_options) }

    val bucketToken by remember(programs, windowStartSec, windowEndSec, nowSecState, channel.hasCatchup, channel.catchupDays) {
        derivedStateOf {
            val cur = nowSecState.value
            var acc = when {
                cur < windowStartSec -> 0L
                cur < windowEndSec -> 1L
                else -> 2L
            }
            for (prog in programs) {
                val isLive = cur in prog.startEpochSec until prog.endEpochSec
                val isPast = prog.endEpochSec <= cur
                val canCatchup = isPast && StreamUrlResolver.isCatchupAvailable(channel, prog, cur)
                val bits = (if (isLive) 1L else 0L) or (if (isPast) 2L else 0L) or (if (canCatchup) 4L else 0L)
                acc = acc * 31L + bits + 1L
            }
            acc
        }
    }

    val cells = remember(programs, windowStartSec, windowEndSec, bucketToken, channel.channelId, channel.hasCatchup, liveBroadcastFallback, resolvedNoScheduleLabel, resolvedSchedulePendingLabel) {
        buildTimelineCells(
            channel = channel,
            programs = programs,
            windowStartSec = windowStartSec,
            windowEndSec = windowEndSec,
            nowSec = nowSecState.value,
            liveBroadcastFallback = liveBroadcastFallback,
            noScheduleLabel = resolvedNoScheduleLabel,
            schedulePendingLabel = resolvedSchedulePendingLabel,
        )
    }

    val anchorCellIndex = remember(cells, anchorTimeEpoch) {
        val exact = cells.indexOfFirst { anchorTimeEpoch in it.startSec until it.endSec }
        if (exact >= 0) {
            exact
        } else {
            cells.indices.minByOrNull { idx ->
                kotlin.math.abs((cells[idx].startSec + cells[idx].endSec) / 2L - anchorTimeEpoch)
            } ?: 0
        }
    }

    val previewRailColor = DialbirdLiveGreen
    Row(
        modifier = Modifier.fillMaxWidth().height(rowHeight),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // UI-P1-06: Keep "⋮" as a SIBLING to the clickable channel card (never nested inside mergeDescendants=true!).
        Row(
            modifier = Modifier.width(channelColWidth).fillMaxHeight(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DialbirdDoubleRingCard(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .semantics(mergeDescendants = true) {}
                    .then(if (focusRequester != null && restoreStart == null) Modifier.focusRequester(focusRequester) else Modifier),
                onFocused = { onFocusItem(null, null) },
                onLongClick = onLongClickChannel,
                onClick = onOpenLive,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .drawBehind {
                            if (isPreviewing) {
                                val rw = 3.dp.toPx()
                                val rx = if (isRtl) size.width - rw else 0f
                                drawRect(previewRailColor, Offset(rx, 0f), Size(rw, size.height))
                            }
                        }
                        .padding(horizontal = 8.dp, vertical = if (designedGrid && isTv) 1.dp else 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (pan == null) ChannelBadgeOrLogo(channel = channel, size = if (isTv) 30.dp else 34.dp)
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                            channel.channelNumber?.let { num ->
                                Text(
                                    text = num.toString(),
                                    color = if (isPreviewing) DialbirdAccentText else DialbirdTextSubtle,
                                    style = TabularTextStyle,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                )
                            }
                            Text(
                                text = channel.title,
                                color = when {
                                    isOffline -> DialbirdRose
                                    isPreviewing -> DialbirdAccentText
                                    else -> DialbirdWhite
                                },
                                fontSize = if (designedGrid) 13.sp else 12.sp,
                                lineHeight = titleLineHeight,
                                fontWeight = FontWeight.Bold,
                                maxLines = if (pan != null) 2 else 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            if (isFavorite) {
                                DialbirdFavoriteStarGlyph(filled = true, tint = DialbirdAccentText, size = 11.dp)
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                            // UI-P1-08: Explicit OFFLINE tag in Grid mode (never rely on red title color alone!).
                            if (isOffline) {
                                DialbirdMetadataTag(stringResource(Res.string.common_offline), DialbirdRose)
                            }
                            if (isNowPlaying) {
                                DialbirdMetadataTag(stringResource(Res.string.guide_now_playing_badge), DialbirdLiveGreen)
                            }
                            if (isPreviewing) {
                                Box(Modifier.width(6.dp).height(6.dp).clip(CircleShape).background(DialbirdLiveGreen))
                            }
                            if (verifiedBadge != null) {
                                Text(
                                    text = verifiedBadge,
                                    color = DialbirdLiveGreen,
                                    style = TabularTextStyle,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            } else if (channel.heightPx > 0) {
                                Text(
                                    text = ChannelDirectoryPolicy.formatQualityBadge(channel.heightPx, channel.fpsTier),
                                    color = DialbirdAccentText,
                                    style = TabularTextStyle,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                            if (channel.hasCatchup) {
                                Text(stringResource(Res.string.guide_catchup_badge), color = DialbirdLiveGreen, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }
            if (showOptions) {
                val optionsDesc = stringResource(Res.string.a11y_channel_options_for, channel.title)
                DialbirdActionPill(
                    label = "⋮",
                    maxLines = 1,
                    contentDescription = optionsDesc,
                    modifier = Modifier.width(48.dp),
                    onClick = onLongClickChannel,
                )
            }
        }

        // Exact absolute-positioned timeline Layout aligned strictly to header columns & now-line (U-G1)
        val spanSec = (windowEndSec - windowStartSec).coerceAtLeast(1L).toDouble()
        var lastFocusedCellKey by remember { mutableStateOf<String?>(null) }
        var lastFocusedCellMidSec by remember { mutableStateOf<Long?>(null) }
        val cellReplacementRequester = remember { FocusRequester() }
        val latestCells by rememberUpdatedState(cells)
        val transferCellIdx = remember(
            cells,
            lastFocusedCellKey,
            lastFocusedCellMidSec,
            anchorCellIndex,
            channel.channelId,
            rowJumpFocusRequester,
            edgeRestoreFocusRequester,
        ) {
            if (rowJumpFocusRequester != null || edgeRestoreFocusRequester != null) {
                null
            } else {
                findTimelineFocusTransferIndex(
                    cells = cells,
                    lostCellKey = lastFocusedCellKey,
                    lostCellMidSec = lastFocusedCellMidSec,
                    anchorCellIndex = anchorCellIndex,
                    channelId = channel.channelId,
                )
            }
        }
        LaunchedEffect(cells, transferCellIdx) {
            if (transferCellIdx != null) {
                withFrameNanos { }
                runCatching { cellReplacementRequester.requestFocus() }
                lastFocusedCellKey = cells.getOrNull(transferCellIdx)?.key
                lastFocusedCellMidSec = cells.getOrNull(transferCellIdx)?.let { (it.startSec + it.endSec) / 2L }
            }
        }
        Layout(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .then(if (pan != null) Modifier.horizontalScroll(pan).width(gridWidth) else Modifier)
                .onFocusChanged { focusState ->
                    if (!focusState.hasFocus) {
                        val activeKey = lastFocusedCellKey
                        if (activeKey != null && latestCells.any { it.key == activeKey }) {
                            lastFocusedCellKey = null
                            lastFocusedCellMidSec = null
                        }
                    }
                },
            content = {
                cells.forEachIndexed { idx, cell ->
                    key(cell.key) {
                        val isFirst = idx == 0
                        val isLast = idx == cells.lastIndex
                        val requester = when {
                            rowJumpFocusRequester != null && idx == anchorCellIndex -> rowJumpFocusRequester
                            edgeRestoreFocusRequester != null && ((edgeRestoreAtEnd && isLast) || (!edgeRestoreAtEnd && isFirst)) -> edgeRestoreFocusRequester
                            cell.program != null && restoreStart == cell.program.startEpochSec -> focusRequester
                            transferCellIdx == idx -> cellReplacementRequester
                            else -> null
                        }
                        val cellMidSec = (cell.startSec + cell.endSec) / 2L
                        val isContinuedFromEarlier = cell.program != null && cell.program.startEpochSec < windowStartSec
                        val inspectorFocus = remember { FocusRequester() }
                        TimelineProgramCell(
                            showTimeLeft = designedGrid && !compactGuide,
                            inspectorFocus = inspectorFocus,
                            title = if (isContinuedFromEarlier) {
                                (if (isRtl) "▸ " else "◂ ") + cell.title
                            } else {
                                cell.title
                            },
                            cellRequester = requester,
                            isLive = cell.isLive,
                            isPastCatchup = cell.isPastCatchup,
                            isPastUnplayable = cell.isPastUnplayable,
                            programStartSec = cell.program?.startEpochSec ?: 0L,
                            programEndSec = cell.program?.endEpochSec ?: 0L,
                            nowSecState = nowSecState,
                            isTallScript = isTallScript,
                            channelOptionsActionLabel = resolvedOptionsLabel,
                            longPressScope = longPressScope,
                            isFirstInRow = isFirst,
                            isLastInRow = isLast,
                            canStepUp = rowIndex > 0,
                            canStepDown = rowIndex < totalRows - 1,
                            isRtl = isRtl,
                            canPageEarlier = canPageEarlier,
                            canPageLater = canPageLater,
                            onPageTimeWindow = onPageTimeWindow,
                            onVerticalStepRow = onVerticalStepRow,
                            onFocused = {
                                lastFocusedCellKey = cell.key
                                lastFocusedCellMidSec = cellMidSec
                                onFocusItem(cell.program, cellMidSec)
                            },
                            onLongClick = onLongClickChannel,
                            onClick = {
                                val p = cell.program
                                if (p != null) onOpenProgramDetail(p, inspectorFocus) else onOpenLive()
                            },
                        )
                    }
                }
            },
        ) { measurables, constraints ->
            val totalW = constraints.maxWidth.coerceAtLeast(1)
            val totalH = constraints.maxHeight.coerceAtLeast(1)
            val placements = ArrayList<Pair<Placeable, Int>>(measurables.size)
            for (i in measurables.indices) {
                val cell = cells.getOrNull(i) ?: continue
                val startFrac = ((cell.startSec - windowStartSec).toDouble() / spanSec).coerceIn(0.0, 1.0)
                val endFrac = ((cell.endSec - windowStartSec).toDouble() / spanSec).coerceIn(startFrac, 1.0)
                val xStart = (startFrac * totalW).roundToInt().coerceIn(0, totalW)
                val xEnd = (endFrac * totalW).roundToInt().coerceIn(xStart, totalW)
                val cellW = (xEnd - xStart).coerceAtLeast(1)
                val placeable = measurables[i].measure(Constraints.fixed(cellW, totalH))
                placements.add(placeable to xStart)
            }
            layout(totalW, totalH) {
                for ((placeable, xStart) in placements) {
                    placeable.placeRelative(xStart, 0)
                }
            }
        }
    }
}

private class TimelineCellKeyHoldState {
    var okDownArmed: Boolean = false
    var longConsumed: Boolean = false
    var menuKeyArmed: Boolean = false
    var longPressJob: Job? = null

    fun reset() {
        longPressJob?.cancel()
        longPressJob = null
        okDownArmed = false
        longConsumed = false
        menuKeyArmed = false
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TimelineProgramCell(
    title: String,
    showTimeLeft: Boolean,
    inspectorFocus: FocusRequester,
    cellRequester: FocusRequester? = null,
    isLive: Boolean,
    isPastCatchup: Boolean,
    isPastUnplayable: Boolean = false,
    programStartSec: Long = 0L,
    programEndSec: Long = 0L,
    nowSecState: State<Long>? = null,
    isTallScript: Boolean = false,
    channelOptionsActionLabel: String,
    longPressScope: CoroutineScope,
    isFirstInRow: Boolean = false,
    isLastInRow: Boolean = false,
    canStepUp: Boolean = false,
    canStepDown: Boolean = false,
    isRtl: Boolean = false,
    canPageEarlier: Boolean = false,
    canPageLater: Boolean = false,
    onPageTimeWindow: (Int) -> Unit = {},
    onVerticalStepRow: (Int) -> Boolean = { false },
    onFocused: () -> Unit,
    onLongClick: () -> Unit,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val keyHold = remember { TimelineCellKeyHoldState() }
    DisposableEffect(keyHold) {
        onDispose { keyHold.reset() }
    }
    val currentOnClick by rememberUpdatedState(onClick)
    val currentOnLongClick by rememberUpdatedState(onLongClick)
    val interactionSource = remember { MutableInteractionSource() }
    val indication = LocalIndication.current
    val palette = LocalDialbirdColors.current
    val isTv = LocalIsTvDevice.current
    val design = if (LocalReimagined.current) LocalReimaginedColors.current else null

    val bg = when {
        design != null && focused -> design.action.copy(alpha = 0.16f).compositeOver(design.card)
        design != null && isLive -> design.text.copy(alpha = 0.10f).compositeOver(design.card)
        design != null -> if (isPastUnplayable) design.card.copy(alpha = 0.62f) else design.card
        focused -> palette.cardFocused
        isLive -> palette.cardFocused
        isPastCatchup -> palette.card
        isPastUnplayable -> palette.card.copy(alpha = 0.62f)
        else -> palette.card
    }
    val catchupWash = if (!focused && isPastCatchup) palette.liveGreen.copy(alpha = 0.09f) else Color.Transparent
    val borderColor = when {
        focused -> design?.focus ?: palette.focusRing
        design != null && !isPastCatchup -> Color.Transparent
        isLive -> palette.accent.copy(alpha = 0.55f)
        isPastCatchup -> palette.liveGreen.copy(alpha = 0.40f)
        else -> palette.cardDivider
    }
    val liveRailColor = design?.action ?: palette.accent
    val liveTrackColor = palette.cardDivider.copy(alpha = 0.7f)
    val liveNowState = if (isLive && programEndSec > programStartSec) nowSecState else null
    Box(
        modifier = Modifier
            .then(if (cellRequester != null) Modifier.focusRequester(cellRequester) else Modifier)
            .focusRequester(inspectorFocus)
            .fillMaxSize()
            .semantics(mergeDescendants = true) {
                customActions = listOf(
                    CustomAccessibilityAction(channelOptionsActionLabel) {
                        currentOnLongClick()
                        true
                    },
                )
            }
            .padding(horizontal = 2.dp, vertical = 2.5.dp)
            .drawWithCache {
                val sw = if (focused) 2.5.dp.toPx() else 1.dp.toPx()
                val half = sw / 2f
                val r = 6.dp.toPx()
                val cr = CornerRadius(r, r)
                val insetCr = CornerRadius((r - half).coerceAtLeast(0f))
                val insetSize = Size((size.width - sw).coerceAtLeast(0f), (size.height - sw).coerceAtLeast(0f))
                val stroke = Stroke(width = sw)
                val railW = 3.dp.toPx()
                val railCr = CornerRadius(railW / 2f)
                val railX = if (isRtl) size.width - railW else 0f
                val barH = 2.dp.toPx()
                val barStart = sw + 4.dp.toPx()
                val barY = size.height - barH - sw
                val barW = (size.width - barStart * 2f).coerceAtLeast(0f)
                onDrawBehind {
                    drawRoundRect(bg, cornerRadius = cr)
                    if (catchupWash != Color.Transparent) {
                        drawRoundRect(catchupWash, cornerRadius = cr)
                    }
                    if (isLive && !focused) {
                        drawRoundRect(liveRailColor, Offset(railX, 0f), Size(railW, size.height), railCr)
                    }
                    if (liveNowState != null && barW > 8f) {
                        val dur = (programEndSec - programStartSec).coerceAtLeast(1L).toFloat()
                        val frac = ((liveNowState.value - programStartSec).toFloat() / dur).coerceIn(0f, 1f)
                        drawRect(liveTrackColor, Offset(barStart, barY), Size(barW, barH))
                        val fw = barW * frac
                        val fillX = if (isRtl) barStart + (barW - fw) else barStart
                        drawRect(liveRailColor, Offset(fillX, barY), Size(fw, barH))
                    }
                    drawRoundRect(borderColor, Offset(half, half), insetSize, insetCr, style = stroke)
                }
            }
            .onFocusChanged {
                focused = it.hasFocus
                if (!it.hasFocus) keyHold.reset()
                if (it.hasFocus) onFocused()
            }
            .onPreviewKeyEvent { ev ->
                if (ev.type == KeyEventType.KeyDown) {
                    val isForward = if (isRtl) ev.isDpadLeftKey() else ev.isDpadRightKey()
                    val isBackward = if (isRtl) ev.isDpadRightKey() else ev.isDpadLeftKey()
                    if (ev.isDpadUpKey() && canStepUp) {
                        if (onVerticalStepRow(-1)) return@onPreviewKeyEvent true
                    }
                    if (ev.isDpadDownKey() && canStepDown) {
                        if (onVerticalStepRow(1)) return@onPreviewKeyEvent true
                    }
                    if (isForward && isLastInRow && canPageLater) {
                        onPageTimeWindow(1)
                        return@onPreviewKeyEvent true
                    }
                    if (isBackward && isFirstInRow && canPageEarlier) {
                        onPageTimeWindow(-1)
                        return@onPreviewKeyEvent true
                    }
                }
                if (ev.isMenuKey() || ev.isInfoKey()) {
                    val repeatCount = ev.dialbirdRepeatCount
                    return@onPreviewKeyEvent when (ev.type) {
                        KeyEventType.KeyDown -> {
                            if (repeatCount == 0) keyHold.menuKeyArmed = true
                            true
                        }
                        KeyEventType.KeyUp -> {
                            val fire = keyHold.menuKeyArmed && !ev.dialbirdIsCanceled
                            keyHold.menuKeyArmed = false
                            if (fire) currentOnLongClick()
                            true
                        }
                        else -> false
                    }
                }
                if (!ev.isConfirmKeyPress()) return@onPreviewKeyEvent false
                val repeatCount = ev.dialbirdRepeatCount
                when (ev.type) {
                    KeyEventType.KeyDown -> {
                        if (repeatCount == 0) {
                            keyHold.okDownArmed = true
                            keyHold.longConsumed = false
                            keyHold.longPressJob?.cancel()
                            keyHold.longPressJob = longPressScope.launch {
                                delay(560L)
                                if (keyHold.okDownArmed && !keyHold.longConsumed) {
                                    keyHold.longConsumed = true
                                    keyHold.okDownArmed = false
                                    currentOnLongClick()
                                }
                            }
                        } else if (keyHold.okDownArmed && !keyHold.longConsumed &&
                            (ev.dialbirdIsLongPress || repeatCount >= 4)
                        ) {
                            keyHold.longPressJob?.cancel()
                            keyHold.longPressJob = null
                            keyHold.longConsumed = true
                            keyHold.okDownArmed = false
                            currentOnLongClick()
                        }
                        true
                    }
                    KeyEventType.KeyUp -> {
                        keyHold.longPressJob?.cancel()
                        keyHold.longPressJob = null
                        val shouldClick = keyHold.okDownArmed && !keyHold.longConsumed && !ev.dialbirdIsCanceled
                        keyHold.okDownArmed = false
                        keyHold.longConsumed = false
                        if (shouldClick) currentOnClick()
                        true
                    }
                    else -> false
                }
            }
            .dialbirdSecondaryClick { currentOnLongClick() }
            .combinedClickable(
                interactionSource = interactionSource,
                indication = indication,
                onClick = onClick,
                onLongClick = onLongClick,
            )
            .padding(
                start = if (isLive) 9.dp else 7.dp,
                end = 7.dp,
                top = if (isTv && design != null) 1.dp else if (isTv) 3.dp else 5.dp,
                bottom = if (isTv && design != null) 2.dp else if (isTv) 4.dp else if (liveNowState != null) 7.dp else 5.dp,
            ),
        contentAlignment = Alignment.CenterStart,
    ) {
        // UI-P2-07: Crisp Compose replay vector instead of raw Unicode "↺" prefix.
        Row(
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isPastCatchup) {
                DialbirdReplayGlyph(
                    tint = if (focused) DialbirdWhite else DialbirdLiveGreen,
                    size = 13.dp,
                )
            }
            val remaining = if (showTimeLeft && liveNowState != null) {
                remember(liveNowState, programEndSec) {
                    derivedStateOf { ((programEndSec - liveNowState.value + 59L) / 60L).coerceAtLeast(0L) }
                }.value
            } else 0L
            Column {
                Text(
                    text = title,
                    color = when {
                        design != null -> if (!focused && isPastUnplayable) design.secondary else design.text
                        focused || isLive -> DialbirdWhite
                        isPastUnplayable -> DialbirdTextSubtle
                        else -> DialbirdTextMuted
                    },
                    fontSize = if (design != null) 13.sp else 12.sp,
                    lineHeight = if (isTallScript) 17.sp else if (isTv && design == null) 14.sp else 15.sp,
                    fontWeight = if (isLive || focused) FontWeight.Bold else FontWeight.Medium,
                    maxLines = if (remaining > 0) 1 else 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (design != null && remaining > 0L) {
                    Text(
                        text = stringResource(Res.string.library_minutes_left, remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()),
                        color = design.secondary,
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
