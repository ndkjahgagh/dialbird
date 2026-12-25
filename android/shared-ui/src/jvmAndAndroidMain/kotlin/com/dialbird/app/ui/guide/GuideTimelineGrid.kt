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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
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
import androidx.compose.ui.semantics.contentDescription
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
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.data.ingest.GuideHealthStore
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.player.VerifiedStreamStatsFormatter
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.sports.ChannelDirectoryPolicy
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.DialbirdFavoriteStarGlyph
import com.dialbird.app.ui.DialbirdReplayGlyph
import com.dialbird.app.ui.collectAsStateMultiplatform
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
import com.dialbird.app.ui.theme.CinemaTokens
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdDoubleRingCard
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdTextSubtle
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.ui.theme.formatEpochClock
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.pluralStringResource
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

@Immutable
internal data class GuideSliceLoadStatus(
    val pendingWindowStart: Long = Long.MIN_VALUE,
    val pendingWindowEnd: Long = Long.MIN_VALUE,
    val failedWindowStart: Long = Long.MIN_VALUE,
    val failedWindowEnd: Long = Long.MIN_VALUE,
) {
    fun isPendingFor(windowStartSec: Long, windowEndSec: Long): Boolean =
        pendingWindowStart == windowStartSec && pendingWindowEnd == windowEndSec

    fun isFailedFor(windowStartSec: Long, windowEndSec: Long): Boolean =
        failedWindowStart == windowStartSec && failedWindowEnd == windowEndSec

    companion object {
        val IDLE = GuideSliceLoadStatus()
    }
}

@Immutable
internal data class PendingRowFocus(
    val rowIdx: Int,
    val inChannelColumn: Boolean,
)

@Stable
internal class GuideRowJumpFocusState {
    var pending by mutableStateOf<PendingRowFocus?>(null)
}

internal enum class GuideEdgeRestoreTarget {
    FIRST_CELL,
    LAST_CELL,
    CHANNEL_COLUMN,
}

@Immutable
internal data class PendingEdgeRestore(
    val channelId: String,
    val target: GuideEdgeRestoreTarget,
)

@Stable
internal class GuideEdgeRestoreState {
    var pending by mutableStateOf<PendingEdgeRestore?>(null)
}

internal fun resolveEdgeRestoreTarget(
    delta: Int,
    fromChannelColumn: Boolean,
): GuideEdgeRestoreTarget = when {
    fromChannelColumn -> GuideEdgeRestoreTarget.CHANNEL_COLUMN
    delta > 0 -> GuideEdgeRestoreTarget.LAST_CELL
    else -> GuideEdgeRestoreTarget.FIRST_CELL
}

/**
 * Bounded 180-channel LRU cache storing per-channel snapshot-backed [LoadedGuideSlice] state
 * and per-channel loading/failure flags (`AND-PERF-2`).
 */
internal class GuideWindowSliceCache(
    private val maxEntries: Int = 180,
) {
    private val maxSlotEntries: Int = maxEntries.coerceAtLeast(1) * 2
    private val slots = LinkedHashMap<String, MutableState<LoadedGuideSlice?>>(256, 0.75f, true)
    private val statusSlots = LinkedHashMap<String, MutableState<GuideSliceLoadStatus>>(256, 0.75f, true)
    private var nextRevision: Int = 0
    private val lru = object : LinkedHashMap<String, LoadedGuideSlice>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, LoadedGuideSlice>?): Boolean {
            val evict = size > maxEntries
            if (evict && eldest != null) {
                slots.remove(eldest.key)?.value = null
                statusSlots.remove(eldest.key)?.value = GuideSliceLoadStatus.IDLE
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

    fun loadStatusSlot(channelId: String): MutableState<GuideSliceLoadStatus> {
        statusSlots[channelId]?.let { return it }
        val created = mutableStateOf(GuideSliceLoadStatus.IDLE)
        statusSlots[channelId] = created
        if (statusSlots.size > maxSlotEntries) {
            pruneUnloadedSlots(preserveKey = channelId)
        }
        return created
    }

    fun markPending(channelIds: Set<String>, windowStartSec: Long, windowEndSec: Long, pending: Boolean) {
        for (id in channelIds) {
            val st = loadStatusSlot(id)
            val cur = st.value
            val next = if (pending) {
                cur.copy(pendingWindowStart = windowStartSec, pendingWindowEnd = windowEndSec)
            } else if (cur.isPendingFor(windowStartSec, windowEndSec)) {
                cur.copy(pendingWindowStart = Long.MIN_VALUE, pendingWindowEnd = Long.MIN_VALUE)
            } else {
                cur
            }
            if (next != cur) st.value = next
        }
    }

    fun markFailed(channelIds: Set<String>, windowStartSec: Long, windowEndSec: Long, failed: Boolean) {
        for (id in channelIds) {
            val st = loadStatusSlot(id)
            val cur = st.value
            val next = if (failed) {
                cur.copy(failedWindowStart = windowStartSec, failedWindowEnd = windowEndSec)
            } else if (cur.isFailedFor(windowStartSec, windowEndSec)) {
                cur.copy(failedWindowStart = Long.MIN_VALUE, failedWindowEnd = Long.MIN_VALUE)
            } else {
                cur
            }
            if (next != cur) st.value = next
        }
    }

    private fun pruneUnloadedSlots(preserveKey: String) {
        val iter = slots.entries.iterator()
        while (slots.size > maxSlotEntries && iter.hasNext()) {
            val entry = iter.next()
            if (entry.key != preserveKey && entry.value.value == null && entry.key !in lru) {
                iter.remove()
            }
        }
        val statusIter = statusSlots.entries.iterator()
        while (statusSlots.size > maxSlotEntries && statusIter.hasNext()) {
            val entry = statusIter.next()
            if (entry.key != preserveKey && entry.key !in lru && entry.value.value == GuideSliceLoadStatus.IDLE) {
                statusIter.remove()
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

private const val GUIDE_SLICE_OVERSCAN_ROWS = 5
private const val GUIDE_SLICE_PAGE_ROWS = 8

/** Waits before each retry of a failed programme load; the rows stay unavailable once these are used up. */
private val GUIDE_SLICE_RETRY_DELAYS_MS = longArrayOf(2_000L, 5_000L, 15_000L)

/** Rows [firstIdx]..[lastIdx] to keep loaded, plus the focused channel when its row lies outside them. */
internal data class GuideSliceLoadRange(
    val firstIdx: Int,
    val lastIdx: Int,
    val offRangeFocusedId: String?,
)

/**
 * Widens the visible rows to whole pages, so stepping row by row changes the range once per page
 * instead of restarting the programme load on every step.
 */
internal fun guideSliceLoadRange(
    firstVisibleIdx: Int,
    lastVisibleIdx: Int,
    lastChannelIdx: Int,
    focusedChannelId: String?,
    focusedRowIdx: Int?,
): GuideSliceLoadRange {
    val first = (firstVisibleIdx - GUIDE_SLICE_OVERSCAN_ROWS).coerceAtLeast(0)
    val last = lastVisibleIdx + GUIDE_SLICE_OVERSCAN_ROWS
    val pageFirst = first / GUIDE_SLICE_PAGE_ROWS * GUIDE_SLICE_PAGE_ROWS
    val pageLast = (last / GUIDE_SLICE_PAGE_ROWS * GUIDE_SLICE_PAGE_ROWS + GUIDE_SLICE_PAGE_ROWS - 1)
        .coerceAtMost(lastChannelIdx)
    return GuideSliceLoadRange(
        firstIdx = pageFirst,
        lastIdx = pageLast,
        offRangeFocusedId = focusedChannelId.takeIf { focusedRowIdx != null && focusedRowIdx !in pageFirst..pageLast },
    )
}

/**
 * Loads the uncovered rows of each new range into [sliceCache] and retries a failed load a few times, because moving
 * between rows of the same page does not produce a new range. A newer range cancels an unfinished load or retry.
 */
internal suspend fun collectGuideSliceLoads(
    ranges: Flow<GuideSliceLoadRange>,
    channels: List<ChannelEntity>,
    channelById: (String) -> ChannelEntity?,
    sliceCache: GuideWindowSliceCache,
    windowStartSec: Long,
    windowEndSec: Long,
    onPendingChanged: (channelIds: Set<String>, pending: Boolean) -> Unit,
    onLoadFinished: (channelIds: Set<String>, failed: Boolean) -> Unit,
    load: suspend (channels: List<ChannelEntity>, fromSec: Long, toSec: Long) -> Map<String, List<EpgProgramEntity>>,
) {
    ranges.distinctUntilChanged().collectLatest { (firstIdx, lastIdx, offRangeFocusedId) ->
        val slice = if (channels.isNotEmpty() && firstIdx <= lastIdx) {
            channels.subList(firstIdx, lastIdx + 1)
        } else {
            emptyList()
        }
        val focusedChannel = offRangeFocusedId?.let(channelById)
        val targetChannels = if (focusedChannel != null) slice + focusedChannel else slice
        val missing = targetChannels.filterNot { sliceCache.isCovered(it.channelId, windowStartSec, windowEndSec) }
        if (missing.isEmpty()) return@collectLatest
        val missingIds = missing.mapTo(HashSet()) { it.channelId }
        val fetchFrom = windowStartSec - 1800L
        val fetchTo = windowEndSec + 1800L
        var retries = 0
        while (true) {
            onPendingChanged(missingIds, true)
            val loaded = try {
                load(missing, fetchFrom, fetchTo)
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                null
            } finally {
                onPendingChanged(missingIds, false)
            }
            if (loaded != null) {
                val range = fetchFrom..fetchTo
                for (ch in missing) {
                    sliceCache.putFetched(ch.channelId, range, loaded[ch.channelId].orEmpty())
                }
            }
            onLoadFinished(missingIds, loaded == null)
            if (loaded != null || retries == GUIDE_SLICE_RETRY_DELAYS_MS.size) break
            delay(GUIDE_SLICE_RETRY_DELAYS_MS[retries++])
        }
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

/** Null means even the closest allowed window misses the airing. Focus its channel instead. */
internal fun guideRestoreStep(
    startSec: Long,
    endSec: Long?,
    slotFloorSec: Long,
    currentStep: Int,
    slotCount: Int,
): Int? {
    fun visible(step: Int): Boolean {
        val left = slotFloorSec + step * 1800L
        return guideProgramOverlapsWindow(startSec, endSec, left, left + slotCount * 1800L)
    }
    if (visible(currentStep)) return currentStep
    return ReplayGuideFilterPolicy.computeRestoreStepOffset(
        startSec, slotFloorSec, MIN_GUIDE_STEP_OFFSET, MAX_GUIDE_STEP_OFFSET,
    ).takeIf { visible(it) }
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

/** P1-G07: Page CH±/PG± by actual visible full rows with 1-row overlap. */
internal fun computePageJumpTargetRow(
    baseRowIdx: Int,
    direction: Int,
    visibleFullRows: Int,
    totalRows: Int,
): Int {
    if (totalRows <= 0) return 0
    val stride = (visibleFullRows - 1).coerceAtLeast(1)
    val safeBase = baseRowIdx.coerceIn(0, totalRows - 1)
    return (safeBase + direction * stride).coerceIn(0, totalRows - 1)
}

/**
 * P1-G08: Computes the progress fraction strictly for unclipped live cells so multi-hour clipped
 * shows never display a misleading progress ratio; whole-event progress remains in the spotlight.
 */
internal fun computeVisibleCellProgressFraction(
    programStartSec: Long,
    programEndSec: Long,
    cellStartSec: Long,
    cellEndSec: Long,
    nowSec: Long,
): Float? {
    if (programEndSec <= programStartSec || cellEndSec <= cellStartSec) return null
    if (nowSec !in programStartSec until programEndSec) return null
    val isClipped = programStartSec < cellStartSec || programEndSec > cellEndSec
    if (isClipped) return null
    val dur = (cellEndSec - cellStartSec).coerceAtLeast(1L).toFloat()
    return ((nowSec - cellStartSec).toFloat() / dur).coerceIn(0f, 1f)
}

internal enum class GuideChannelLine2Badge {
    NONE,
    OFFLINE,
    NOW_PLAYING,
    VERIFIED,
    QUALITY,
    CATCHUP,
}

/** P1-G10: Select exactly one prioritized state badge for channel column line 2. */
internal fun resolvePrioritizedChannelBadge(
    isOffline: Boolean,
    isNowPlaying: Boolean,
    verifiedBadge: String?,
    qualityBadge: String?,
    hasCatchup: Boolean,
): GuideChannelLine2Badge = when {
    isOffline -> GuideChannelLine2Badge.OFFLINE
    isNowPlaying -> GuideChannelLine2Badge.NOW_PLAYING
    verifiedBadge != null -> GuideChannelLine2Badge.VERIFIED
    !qualityBadge.isNullOrBlank() && qualityBadge != "HD" -> GuideChannelLine2Badge.QUALITY
    hasCatchup -> GuideChannelLine2Badge.CATCHUP
    else -> GuideChannelLine2Badge.NONE
}

private data class GuideHoverCandidate(
    val channelId: String,
    val programStartSec: Long? = null,
    val gapStartSec: Long? = null,
    val gapEndSec: Long? = null,
    val gapState: GuideGapState = GuideGapState.NONE,
)

private const val GUIDE_HOVER_DWELL_MS: Long = 250L
private const val GUIDE_MIN_TOUCH_CELL_WIDTH_DP: Float = 48f

private data class GuideDayJumpOption(
    val dayDelta: Int,
    val step: Int,
    val label: String,
)

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun VirtualizedTimelineEpgView(
    isProjectionReady: Boolean,
    state: MainUiState,
    viewModel: DialbirdStore,
    channels: List<ChannelEntity>,
    rowIndexById: Map<String, Int>,
    nowSecState: State<Long>,
    activeTimeZone: TimeZone,
    isPhoneCompact: Boolean,
    previewVisible: Boolean,
    compactGuide: Boolean,
    onRecordProgram: ((ChannelEntity, EpgProgramEntity) -> Unit)?,
    onToggleReminder: ((ChannelEntity, EpgProgramEntity, ReminderEntity?) -> Unit)? = null,
    listState: LazyListState,
    targetChannelId: String?,
    currentlyPlayingChannelId: String? = null,
    playingPreviewChannelId: String? = null,
    targetFocusRequester: FocusRequester,
    fallbackFocusRequester: FocusRequester,
    filterBarFocusRequester: FocusRequester? = null,
    healthBannerFocusRequester: FocusRequester? = null,
    spotlightActionFocusRequester: FocusRequester? = null,
    modalRestoreTarget: GuideFocusRestoreTarget? = null,
    modalRestoreSeq: Int = 0,
    onModalRestoreConsumed: () -> Unit = {},
    showTvOptionsHint: Boolean = state.isTvDevice,
    windowStep: MutableIntState,
    showDateJump: Boolean,
    onCloseDateJump: () -> Unit,
    onOpenLive: (ChannelEntity) -> Unit,
    onOpenProgramDetail: (ChannelEntity, EpgProgramEntity, FocusRequester?) -> Unit,
    onChannelLongClick: (ChannelEntity, GuideFocusOriginType, Long?, Long?) -> Unit,
    onToggleFavorite: (ChannelEntity) -> Unit,
) = BoxWithConstraints(Modifier.fillMaxSize()) {
    // Keep time labels readable as the navigation rail and window width change.
    var windowStepOffset by windowStep
    val palette = LocalDialbirdColors.current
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

    fun channelById(id: String) = rowIndexById[id]?.let(channels::get)
    fun seedRow() = state.guidePreviewChannelId?.let(rowIndexById::get) ?: targetChannelId?.let(rowIndexById::get) ?: 0

    // Isolate spotlight focus state so D-pad navigation recomposes ONLY GuideSpotlightBanner, not the grid rows.
    val spotlightState = remember {
        val initialRow = seedRow()
        GuideSpotlightFocusState(
            initialChannelId = channels.getOrNull(initialRow)?.channelId,
            initialAnchorEpoch = slotFloorSec,
        ).apply { focusedRowIndex = initialRow }
    }
    LaunchedEffect(channels, targetChannelId, state.guidePreviewChannelId) {
        val currentId = spotlightState.focusedChannelId
        if (currentId == null || currentId !in rowIndexById) {
            val row = seedRow()
            spotlightState.focusedChannelId = channels.getOrNull(row)?.channelId
            spotlightState.focusedRowIndex = row
        }
    }
    val eligibleForGridScrollSettle = !state.isTvDevice && !isPhoneCompact && previewVisible && state.autoPreviewInGuide && channels.isNotEmpty()
    LaunchedEffect(listState, channels, eligibleForGridScrollSettle) {
        if (!eligibleForGridScrollSettle) return@LaunchedEffect
        var wasScrolling = listState.isScrollInProgress
        snapshotFlow { listState.isScrollInProgress }.collect { scrolling ->
            if (wasScrolling && !scrolling) {
                val info = listState.layoutInfo
                val minBottom = info.viewportStartOffset
                var fallbackRow: Int? = null
                var settledRow: Int? = null
                for (item in info.visibleItemsInfo) {
                    val keyStr = item.key?.toString() ?: continue
                    val row = rowIndexById[keyStr] ?: continue
                    if (fallbackRow == null) fallbackRow = row
                    if (item.offset + item.size / 2 >= minBottom) {
                        settledRow = row
                        break
                    }
                }
                val chosen = settledRow ?: fallbackRow
                if (chosen != null) {
                    spotlightState.focusedRowIndex = chosen
                    spotlightState.focusedChannelId = channels[chosen].channelId
                    spotlightState.focusedProgramStart = null
                }
            }
            wasScrolling = scrolling
        }
    }
    val activeProgramRestoreStart = state.lastReturnedProgramStartSec.takeIf { state.pendingDirectoryFocusRestore }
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
    val sliceCache = remember(
        state.epgRevision,
        state.guideMappingRevision,
        state.effectiveGuideIds,
        guideSources,
        state.effectiveParentRules,
        state.activeProfile.id,
    ) {
        GuideWindowSliceCache(maxEntries = 180)
    }
    var failedPreviewChannelId by remember { mutableStateOf<String?>(null) }
    var userStoppedPreviewChannelId by remember { mutableStateOf<String?>(null) }
    var lastObservedPreviewChannelId by remember { mutableStateOf(state.guidePreviewChannelId) }
    var pendingHover by remember { mutableStateOf<GuideHoverCandidate?>(null) }
    var groupedProgramDialog by remember { mutableStateOf<Pair<ChannelEntity, List<EpgProgramEntity>>?>(null) }
    var inspectedGapDialog by remember { mutableStateOf<Triple<ChannelEntity, Long, Pair<Long, GuideGapState>>?>(null) }
    val channelRestoreRequester = remember { FocusRequester() }
    val allowCatchup = !(state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays)
    val canMutate = !state.isMutationRestricted
    val timelineWidthDp = if (isPhoneCompact) gridWidth.value else (maxWidth - channelColWidth).value.coerceAtLeast(1f)
    val compactFontScale = LocalDensity.current.fontScale.coerceIn(1f, 2.5f)
    LaunchedEffect(pendingHover) {
        val candidate = pendingHover ?: return@LaunchedEffect
        delay(GUIDE_HOVER_DWELL_MS)
        spotlightState.hoverChannelId = candidate.channelId
        spotlightState.hoverProgramStart = candidate.programStartSec
        spotlightState.hoverGapStartSec = candidate.gapStartSec
        spotlightState.hoverGapEndSec = candidate.gapEndSec
        spotlightState.hoverGapState = candidate.gapState
    }
    fun resolveReturnedProgramEndSec(channelId: String?, startSec: Long): Long? {
        if (channelId == null) return null
        return sliceCache.slot(channelId).value?.programs?.firstOrNull { it.startEpochSec == startSec }?.endEpochSec
            ?: state.epgByChannelId[channelId]?.firstOrNull { it.startEpochSec == startSec }?.endEpochSec
            ?: state.replayWindowProgramsByChannelId[channelId]?.firstOrNull { it.startEpochSec == startSec }?.endEpochSec
    }
    val lazySliceSlot: (String) -> MutableState<LoadedGuideSlice?> = remember(sliceCache) {
        { channelId -> sliceCache.slot(channelId) }
    }

    // Fetch past (< -2h) or future (> +18h) programs lazily into bounded 180-channel snapshot-backed
    // LRU cache without clearing existing entries at :00/:30 ticks or time paging (P1-GUIDE-01 / UI-PB-P1-9).
    LaunchedEffect(windowStartSec, windowEndSec, channels, sliceCache) {
        collectGuideSliceLoads(
            ranges = snapshotFlow {
                val visible = listState.layoutInfo.visibleItemsInfo
                val focusedId = spotlightState.focusedChannelId
                guideSliceLoadRange(
                    firstVisibleIdx = visible.firstOrNull()?.index ?: listState.firstVisibleItemIndex,
                    lastVisibleIdx = visible.lastOrNull()?.index ?: (listState.firstVisibleItemIndex + 12),
                    lastChannelIdx = channels.lastIndex,
                    focusedChannelId = focusedId,
                    focusedRowIdx = focusedId?.let(rowIndexById::get),
                )
            },
            channels = channels,
            channelById = ::channelById,
            sliceCache = sliceCache,
            windowStartSec = windowStartSec,
            windowEndSec = windowEndSec,
            onPendingChanged = { ids, pending ->
                sliceCache.markPending(ids, windowStartSec, windowEndSec, pending)
            },
            onLoadFinished = { ids, failed ->
                sliceCache.markFailed(ids, windowStartSec, windowEndSec, failed)
            },
            load = viewModel::loadProgramsForWindow,
        )
    }

    val tightTvGrid = state.isTvDevice
    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(if (tightTvGrid) 3.dp else 8.dp)) {
        // Spotlight Banner + Preview-in-Guide (slot 0 state isolated inside GuideSpotlightBanner leaf)
        val activePreview = state.guidePreviewChannelId?.let(::channelById)
        LaunchedEffect(state.guidePreviewChannelId, activePreview?.channelId) {
            if (state.guidePreviewChannelId != null && activePreview == null) viewModel.stopGuidePreview()
        }
        val previewAllowed = !isPhoneCompact && previewEnabled && !state.cast.isConnectingOrConnected
        val slot0ErrorChannelId by remember(viewModel.playbackEngine, state.guidePreviewChannelId, previewAllowed) {
            if (previewAllowed && state.guidePreviewChannelId != null) {
                viewModel.playbackEngine.slots
                    .map { slots ->
                        val s0 = slots[0]
                        s0?.channelId?.takeIf { s0.status == SlotPlaybackStatus.ERROR && it == state.guidePreviewChannelId }
                    }
                    .distinctUntilChanged()
            } else {
                kotlinx.coroutines.flow.flowOf(null)
            }
        }.collectAsStateMultiplatform(initial = null)
        LaunchedEffect(slot0ErrorChannelId) {
            if (slot0ErrorChannelId != null) failedPreviewChannelId = slot0ErrorChannelId
        }
        LaunchedEffect(spotlightState) {
            snapshotFlow { spotlightState.focusedChannelId }.collect { fId ->
                if (fId != failedPreviewChannelId) failedPreviewChannelId = null
                if (fId != userStoppedPreviewChannelId) userStoppedPreviewChannelId = null
            }
        }
        LaunchedEffect(
            state.guidePreviewChannelId, previewAllowed,
            state.singlePlayer.isSinglePlayerOpen, state.isHostForeground,
            state.cast.isConnectingOrConnected, channels,
        ) {
            val prev = lastObservedPreviewChannelId
            val curr = state.guidePreviewChannelId
            lastObservedPreviewChannelId = curr
            if (prev != null && curr == null && prev != userStoppedPreviewChannelId &&
                prev == spotlightState.focusedChannelId && previewAllowed &&
                !state.singlePlayer.isSinglePlayerOpen && state.isHostForeground &&
                !state.cast.isConnectingOrConnected && prev in rowIndexById
            ) {
                failedPreviewChannelId = prev
            }
        }
        // Debounced scroll-dwell auto-preview (avoids connection storms during rapid D-pad scrolling).
        // Read spotlightState.focusedChannelId inside snapshotFlow so D-pad focus changes never recompose VirtualizedTimelineEpgView.
        LaunchedEffect(
            spotlightState,
            channels,
            state.guidePreviewChannelId,
            failedPreviewChannelId,
            userStoppedPreviewChannelId,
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
                )?.takeIf { it != failedPreviewChannelId && it != userStoppedPreviewChannelId }
            }
                .distinctUntilChanged()
                .collectLatest { id ->
                    if (id == null) return@collectLatest
                    delay(GuideAutoPreviewPolicy.DWELL_DELAY_MS)
                    val ch = channelById(id) ?: return@collectLatest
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
        val showPinnedSpotlight = (!isPhoneCompact && !compactGuide) ||
            shouldShowPinnedGuideSpotlight(
                isPhoneCompact = isPhoneCompact,
                previewInGuide = previewEnabled,
                autoPreviewInGuide = state.autoPreviewInGuide,
                isCastActive = state.cast.isConnectingOrConnected,
                guidePreviewChannelId = state.guidePreviewChannelId,
            )

        val navigateFromSpotlightUp: () -> Boolean = {
            (healthBannerFocusRequester != null && runCatching { healthBannerFocusRequester.requestFocus() }.getOrDefault(false)) ||
                (filterBarFocusRequester != null && runCatching { filterBarFocusRequester.requestFocus() }.getOrDefault(false))
        }
        val navigateFromSpotlightDown: () -> Boolean = {
            runCatching { targetFocusRequester.requestFocus() }.getOrDefault(false) ||
                runCatching { channelRestoreRequester.requestFocus() }.getOrDefault(false)
        }
        if (showPinnedSpotlight) {
            GuideSpotlightBanner(
                onRecordProgram = onRecordProgram,
                spotlightState = spotlightState,
                channels = channels,
                rowIndexById = rowIndexById,
                activePreview = activePreview,
                previewAllowed = previewAllowed,
                guidePreviewChannelId = state.guidePreviewChannelId,
                failedPreviewChannelId = failedPreviewChannelId,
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
                allowCatchup = allowCatchup,
                catchupCapableSourceIds = state.catchupCapableSourceIds,
                reminders = state.reminders,
                recordings = state.recordings,
                dispatcharrRecordings = state.dispatcharrRecordings,
                canManageReminders = canMutate,
                onToggleReminder = onToggleReminder,
                onOpenProgramDetail = { ch, prog -> onOpenProgramDetail(ch, prog, null) },
                onStopPreview = {
                    userStoppedPreviewChannelId = state.guidePreviewChannelId
                    failedPreviewChannelId = null
                    viewModel.stopGuidePreview(restoreDirectoryFocus = state.isTvDevice)
                },
                onRetryPreview = { ch ->
                    failedPreviewChannelId = null
                    userStoppedPreviewChannelId = null
                    viewModel.previewChannelInGuide(ch)
                },
                actionFocusRequester = spotlightActionFocusRequester,
                onNavigateUp = navigateFromSpotlightUp,
                onNavigateDown = navigateFromSpotlightDown,
            )
        } else if (compactGuide && !isPhoneCompact) {
            // P1-G10: Surface full compact title & remaining minutes on focus without requiring live preview.
            CompactGuideFocusedSummaryBar(
                spotlightState = spotlightState,
                channels = channels,
                rowIndexById = rowIndexById,
                lazySliceSlot = lazySliceSlot,
                epgByChannelId = state.epgByChannelId,
                nowSecState = nowSecState,
                activeTimeZone = activeTimeZone,
                use24HourTime = state.use24HourTime,
                activeLocale = activeLocale,
                isRtl = isRtl,
            )
        }

        // Date Jump & 3-hour Time Window Paging Strip
        val jumpMinus2dLabel = stringResource(Res.string.guide_day_jump_minus_2d)
        val yesterdayLabel = stringResource(Res.string.common_yesterday)
        val nowLabel = stringResource(Res.string.common_now)
        val tomorrowLabel = stringResource(Res.string.common_tomorrow)
        // D-58: day pills jump by local calendar days (same local time of day; 23 h / 25 h across DST).
        val guideEndSec = remember(state.guideHealthBySource, state.sources, state.extraEpgSources) {
            val guides = state.sources.filter { it.enabled }.map { it.id } +
                state.extraEpgSources.filter { it.enabled }.mapNotNull { GuideHealthStore.extraEpgKey(it.id) }
            guides.maxOfOrNull { state.guideHealthBySource[it]?.maxProgramEndEpochSec ?: 0L } ?: 0L
        }
        val dayJumps = remember(
            jumpMinus2dLabel, yesterdayLabel, nowLabel, tomorrowLabel, slotFloorSec, guideZoneId, guideEndSec, activeLocale,
        ) {
            listOf(
                GuideDayJumpOption(-2, GuideTimeGrid.dayJumpStep(slotFloorSec, guideZoneId, -2).coerceIn(MIN_GUIDE_STEP_OFFSET, MAX_GUIDE_STEP_OFFSET), jumpMinus2dLabel),
                GuideDayJumpOption(-1, GuideTimeGrid.dayJumpStep(slotFloorSec, guideZoneId, -1).coerceIn(MIN_GUIDE_STEP_OFFSET, MAX_GUIDE_STEP_OFFSET), yesterdayLabel),
                GuideDayJumpOption(0, 0, nowLabel),
                GuideDayJumpOption(1, GuideTimeGrid.dayJumpStep(slotFloorSec, guideZoneId, 1).coerceIn(MIN_GUIDE_STEP_OFFSET, MAX_GUIDE_STEP_OFFSET), tomorrowLabel),
            ) + GuideTimeGrid.laterDays(slotFloorSec, guideZoneId, guideEndSec).map { day ->
                val step = GuideTimeGrid.dayJumpStep(slotFloorSec, guideZoneId, day)
                val dayMs = (slotFloorSec + step * GuideTimeGrid.SLOT_SEC) * 1000L
                GuideDayJumpOption(day, step, LocaleFormatters.formatDayDate(dayMs, guideZoneId, activeLocale))
            }
        }
        val earlier2hDesc = stringResource(Res.string.a11y_earlier_2h)
        val later2hDesc = stringResource(Res.string.a11y_later_2h)
        val currentSlotDesc = stringResource(Res.string.a11y_current_time_slot)
        val isTallScript = activeLocale.language.lowercase(Locale.ROOT) in GUIDE_TALL_SCRIPT_LANGS
        val noScheduleLabel = stringResource(Res.string.guide_no_schedule_info)
        val schedulePendingLabel = stringResource(Res.string.guide_schedule_pending)
        val loadingScheduleLabel = stringResource(Res.string.common_loading)
        val unavailableScheduleLabel = stringResource(Res.string.guide_schedule_unavailable)
        val channelOptionsActionLabel = stringResource(Res.string.guide_channel_options)
        val liveBadgeLabel = stringResource(Res.string.common_live)
        val catchupBadgeLabel = stringResource(Res.string.common_catchup)
        val offlineBadgeLabel = stringResource(Res.string.common_offline)
        val nowPlayingBadgeLabel = stringResource(Res.string.guide_now_playing_badge)
        val guideCatchupBadgeLabel = stringResource(Res.string.guide_catchup_badge)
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

        // Virtualized Time Header Row with dedicated playhead cap track below time labels (P1-G08)
        val headerDividerColor = Color.Transparent
        val headerNowAccent = palette.accent
        val headerPlayheadColor = palette.focusRing
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(GuideTimeHeaderShape)
                .background(palette.canvas)
                .border(CinemaTokens.BorderWidthHairline, headerDividerColor, GuideTimeHeaderShape),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier.width(channelColWidth).padding(horizontal = 12.dp, vertical = if (state.isTvDevice) 2.dp else 6.dp),
                ) {
                    // On TV the date controls close after a jump, so the header has to say which day is shown.
                    val shownDay = activeDayDateLabel.takeIf { state.isTvDevice && it.isNotEmpty() }
                    Text(
                        text = shownDay ?: stringResource(Res.string.guide_column_channel),
                        color = if (shownDay != null) DialbirdAccentText else DialbirdTextMuted,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                    )
                }
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .then(if (isPhoneCompact) Modifier.horizontalScroll(pan).width(gridWidth) else Modifier),
                ) {
                    for (i in 0 until slotCount) {
                        val slotSec = windowStartSec + i * 1800L
                        val isNowSlot = slotSec == slotFloorSec
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .padding(horizontal = 8.dp, vertical = if (state.isTvDevice) 2.dp else 6.dp),
                        ) {
                            Text(
                                text = formatEpochClock(slotSec, activeTimeZone, state.use24HourTime, activeLocale),
                                modifier = Modifier.semantics { if (isNowSlot) stateDescription = currentSlotDesc },
                                color = if (isNowSlot) palette.accentText else palette.textMuted,
                                style = TabularTextStyle,
                                fontSize = 13.sp,
                                fontWeight = if (isNowSlot) FontWeight.Bold else FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
            // Dedicated 10dp track strictly below time text so the playhead cap never touches "9:30 PM".
            Row(
                modifier = Modifier.fillMaxWidth().height(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Spacer(modifier = Modifier.width(channelColWidth))
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .then(if (isPhoneCompact) Modifier.horizontalScroll(pan).width(gridWidth) else Modifier)
                        .drawBehind {
                            if (slotFloorSec in windowStartSec until windowEndSec) {
                                val slotW = size.width / slotCount.coerceAtLeast(1).toFloat()
                                val nowSlotIdx = ((slotFloorSec - windowStartSec) / 1800L).toInt().coerceIn(0, slotCount - 1)
                                val barLeft = if (isRtl) size.width - (nowSlotIdx + 1) * slotW else nowSlotIdx * slotW
                                val barH = 2.5.dp.toPx()
                                drawRect(headerNowAccent, Offset(barLeft, size.height - barH), Size(slotW, barH))

                                val curNow = nowSecState.value
                                val frac = ((curNow - windowStartSec).toFloat() / (windowEndSec - windowStartSec).toFloat()).coerceIn(0f, 1f)
                                val tickX = if (isRtl) size.width * (1f - frac) else size.width * frac
                                val capRadius = 3.5.dp.toPx()
                                val capCenterY = (size.height - barH) / 2f
                                drawLine(
                                    color = headerPlayheadColor,
                                    start = Offset(tickX, capCenterY),
                                    end = Offset(tickX, size.height),
                                    strokeWidth = 2.dp.toPx(),
                                )
                                drawCircle(
                                    color = headerPlayheadColor,
                                    radius = capRadius,
                                    center = Offset(tickX, capCenterY.coerceAtLeast(capRadius)),
                                )
                            }
                        },
                )
            }
        }

        // Virtualized Channel + Program Grid with isolated Now Line overlay
        var activeModalRestore by remember { mutableStateOf<GuideFocusRestoreTarget?>(null) }
        // The target is set when opening a dialog. Only the dismissal sequence triggers a return.
        LaunchedEffect(modalRestoreSeq) {
            if (modalRestoreSeq > 0 && modalRestoreTarget != null) {
                activeModalRestore = modalRestoreTarget
            }
        }
        // targetChannelId may already have fallen back to the first visible channel. Never
        // attach a returned airing to that unrelated row when its original channel disappeared.
        val restoreChannelId = when {
            activeModalRestore != null -> activeModalRestore?.channelId
            activeProgramRestoreStart != null -> state.lastReturnedChannelId
            else -> targetChannelId
        }
        // The normal requester can still be attached to the channel card while the lazy
        // row is being recomposed. Only the requested airing or gap gets this requester.
        val cellRestoreRequester = remember(restoreChannelId, activeProgramRestoreStart, activeModalRestore) {
            FocusRequester()
        }
        // P1-G06: Restore exact (channelId, programStartSec / gapStartSec, originType) after player or modal return,
        // consuming only on confirmed focus success or deliberate fallback.
        LaunchedEffect(
            activeProgramRestoreStart, state.returnToDirectoryFocusSeq, activeModalRestore,
            windowStartSec, windowEndSec, restoreChannelId, channels, sliceCache, isProjectionReady,
        ) {
            if (!isProjectionReady) return@LaunchedEffect
            val modalTarget = activeModalRestore
            val retChId = restoreChannelId
            val retStart = if (modalTarget != null) modalTarget.programStartSec else activeProgramRestoreStart
            val retGapStart = modalTarget?.gapStartSec
            if (modalTarget == null && activeProgramRestoreStart == null) return@LaunchedEffect
            val rowIdx = retChId?.let(rowIndexById::get) ?: -1
            if (rowIdx < 0) {
                // Channel absent from active filter -> deliberate fallback to filter pill.
                val fallbackFocused = runCatching { fallbackFocusRequester.requestFocus() }.getOrDefault(false)
                if (fallbackFocused || channels.isEmpty()) {
                    if (modalTarget != null) {
                        activeModalRestore = null
                        onModalRestoreConsumed()
                    } else {
                        viewModel.consumePendingDirectoryFocusRestore()
                    }
                }
                return@LaunchedEffect
            }
            val restoreTime = retStart ?: retGapStart
            val step = if (restoreTime != null) {
                val end = retStart?.let { resolveReturnedProgramEndSec(retChId, it) }
                guideRestoreStep(restoreTime, end, slotFloorSec, windowStepOffset, slotCount)
            } else windowStepOffset
            if (step != null && step != windowStepOffset) {
                windowStepOffset = step
                return@LaunchedEffect // Restart after the new window is composed.
            }
            val channelOnly = step == null || modalTarget?.originType == GuideFocusOriginType.CHANNEL
            if (!channelOnly && modalTarget == null && retStart != null) {
                spotlightState.focusedChannelId = retChId
                spotlightState.focusedProgramStart = retStart
                spotlightState.anchorTimeEpoch = retStart.coerceIn(windowStartSec, windowEndSec - 1L)
            }
            if (listState.layoutInfo.visibleItemsInfo.none { it.key == retChId }) {
                listState.scrollToItem(rowIdx)
            }
            if (!channelOnly && retChId != null && restoreTime != null) {
                val targetSlot = sliceCache.slot(retChId)
                val currentSlice = targetSlot.value
                val alreadyHasTargetProgram = if (retStart != null) {
                    if (currentSlice != null && currentSlice.covers(windowStartSec, windowEndSec)) {
                        currentSlice.programs.any { it.startEpochSec == retStart }
                    } else {
                        state.epgByChannelId[retChId]?.any { it.startEpochSec == retStart } == true ||
                            state.replayWindowProgramsByChannelId[retChId]?.any { it.startEpochSec == retStart } == true ||
                            currentSlice?.programs?.any { it.startEpochSec == retStart } == true
                    }
                } else {
                    currentSlice != null && currentSlice.covers(windowStartSec, windowEndSec)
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
            // Guide data can be ready several frames before its lazy cell is attached.
            val requester = if (channelOnly) channelRestoreRequester else cellRestoreRequester
            var focused = withTimeoutOrNull(400L) {
                do {
                    withFrameNanos { }
                } while (!runCatching { requester.requestFocus() }.getOrDefault(false))
                true
            } == true
            if (!focused) {
                // Deliberate fallback: same channel card if the exact program/gap cell is no longer attached.
                focused = runCatching { channelRestoreRequester.requestFocus() }.getOrDefault(false)
            }
            if (focused) {
                if (modalTarget != null) {
                    activeModalRestore = null
                    onModalRestoreConsumed()
                } else {
                    viewModel.consumePendingDirectoryFocusRestore()
                }
            } else {
                val filterFallback = runCatching { fallbackFocusRequester.requestFocus() }.getOrDefault(false)
                if (filterFallback) {
                    if (modalTarget != null) {
                        activeModalRestore = null
                        onModalRestoreConsumed()
                    } else {
                        viewModel.consumePendingDirectoryFocusRestore()
                    }
                }
            }
        }
        val edgeRestoreState = remember { GuideEdgeRestoreState() }
        val rowJumpState = remember { GuideRowJumpFocusState() }
        val edgeRestoreRequester = remember { FocusRequester() }
        val rowJumpFocusRequester = remember { FocusRequester() }
        LaunchedEffect(edgeRestoreState, windowStartSec, windowEndSec, sliceCache) {
            snapshotFlow { edgeRestoreState.pending }.collectLatest { pending ->
                if (pending == null) return@collectLatest
                if (pending.target != GuideEdgeRestoreTarget.CHANNEL_COLUMN) {
                    val pendingSlot = sliceCache.slot(pending.channelId)
                    withTimeoutOrNull(600L) {
                        snapshotFlow {
                            val slice = pendingSlot.value
                            slice != null && slice.covers(windowStartSec, windowEndSec)
                        }.first { it }
                    }
                    delay(16L)
                }
                // Wait for the target row's scoped derivedStateOf to attach edgeRestoreRequester.
                withFrameNanos { }
                // A row change clears the request before this effect is cancelled by recomposition.
                if (edgeRestoreState.pending != pending) return@collectLatest
                runCatching { edgeRestoreRequester.requestFocus() }
                edgeRestoreState.pending = null
            }
        }
        // UI-P0-04 / UI-PB-P1-9 / AND-BUG-4 / AND-PERF-2: Scoped TV focus transfer on CH±/PG± and Up/Down row hops.
        LaunchedEffect(rowJumpState, channels) {
            snapshotFlow { rowJumpState.pending }.collectLatest { pending ->
                val targetIdx = pending?.rowIdx ?: return@collectLatest
                if (targetIdx !in channels.indices) {
                    rowJumpState.pending = null
                    return@collectLatest
                }
                val jumpChannelId = channels[targetIdx].channelId
                val needsScroll = listState.layoutInfo.visibleItemsInfo.none { it.key == jumpChannelId }
                if (needsScroll) {
                    listState.scrollToItem(targetIdx)
                    delay(32L)
                }
                // Wait for the target row's scoped derivedStateOf to recompose and attach rowJumpFocusRequester.
                withFrameNanos { }
                if (rowJumpState.pending != pending) return@collectLatest
                spotlightState.isVerticalJumping = true
                try {
                    val focused = runCatching { rowJumpFocusRequester.requestFocus() }.getOrDefault(false)
                    if (!focused) {
                        withFrameNanos { }
                        if (rowJumpState.pending == pending) {
                            runCatching { rowJumpFocusRequester.requestFocus() }
                        }
                    }
                    if (needsScroll) delay(16L)
                } finally {
                    spotlightState.isVerticalJumping = false
                }
                if (rowJumpState.pending == pending) {
                    rowJumpState.pending = null
                }
            }
        }
        BoxWithConstraints(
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
            // Isolated Current-Time Playhead Canvas rendered BEHIND opaque program cells
            // so it guides the eye through row gutters without cutting through program titles.
            if (slotFloorSec in windowStartSec until windowEndSec) {
                val colOffset = channelColWidth
                val nowLineColor = palette.focusRing.copy(alpha = 0.72f)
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
                    val firstChannelRow = visibleItems.firstOrNull() ?: return@Canvas
                    val startY = firstChannelRow.offset.toFloat().coerceIn(0f, size.height)
                    val endY = (visibleItems.lastOrNull()?.let { it.offset + it.size } ?: 0)
                        .toFloat()
                        .coerceIn(startY, size.height)
                    if (endY <= startY) return@Canvas
                    drawLine(
                        color = nowLineColor,
                        start = Offset(x, startY),
                        end = Offset(x, endY),
                        strokeWidth = 2.dp.toPx(),
                    )
                }
            }

            val gridRowSpacingDp = if (tightTvGrid) 0.dp else if (state.isTvDevice) 2.dp else 6.dp
            // P1-G10: Fit whole visible rows cleanly on 10-foot TV at normal font scales (no 14px bottom sliver or giant stretch).
            val fittedTvRowHeightDp: Dp? = if (state.isTvDevice && !isPhoneCompact && compactFontScale <= 1.25f && maxHeight >= 200.dp) {
                val minRowH = (if (compactGuide) 38f else 42f) * compactFontScale
                val gapF = gridRowSpacingDp.value
                val wholeCount = ((maxHeight.value + gapF) / (minRowH + gapF)).toInt().coerceAtLeast(1)
                val rawH = (maxHeight.value - (wholeCount - 1) * gapF) / wholeCount.toFloat()
                if (rawH >= minRowH && rawH <= minRowH * 1.35f) rawH.dp else null
            } else null
            val navigateAboveTopRow: () -> Boolean = {
                edgeRestoreState.pending = null
                val spotShown = showPinnedSpotlight
                when {
                    spotShown && spotlightActionFocusRequester != null &&
                        runCatching { spotlightActionFocusRequester.requestFocus() }.getOrDefault(false) -> true
                    healthBannerFocusRequester != null &&
                        runCatching { healthBannerFocusRequester.requestFocus() }.getOrDefault(false) -> true
                    filterBarFocusRequester != null ->
                        runCatching { filterBarFocusRequester.requestFocus() }.getOrDefault(false)
                    else -> false
                }
            }

            LazyColumn(
                state = listState,
                modifier = Modifier
                    .focusRestorer()
                    .onPreviewKeyEvent { ev ->
                        if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        // P2-N01: Any keyboard navigation clears pointer hover metadata immediately.
                        pendingHover = null
                        spotlightState.clearHover()
                        val visibleFullRows = run {
                            val info = listState.layoutInfo
                            val vpStart = info.viewportStartOffset
                            val vpEnd = info.viewportEndOffset
                            info.visibleItemsInfo.count { item ->
                                item.offset >= vpStart && (item.offset + item.size) <= vpEnd
                            }.coerceAtLeast(1)
                        }
                        val focusedInChannelColumn = rowJumpState.pending?.inChannelColumn
                            ?: (spotlightState.focusedProgramStart == null && spotlightState.focusedGapStartSec == null)
                        when {
                            ev.isChannelUpKey() || ev.isPageUpKey() -> {
                                val baseIdx = rowJumpState.pending?.rowIdx ?: spotlightState.focusedRowIndex
                                val target = computePageJumpTargetRow(baseIdx, -1, visibleFullRows, channels.size)
                                spotlightState.focusedRowIndex = target
                                channels.getOrNull(target)?.let { spotlightState.focusedChannelId = it.channelId }
                                edgeRestoreState.pending = null
                                rowJumpState.pending = PendingRowFocus(target, inChannelColumn = focusedInChannelColumn)
                                true
                            }
                            ev.isChannelDownKey() || ev.isPageDownKey() -> {
                                val baseIdx = rowJumpState.pending?.rowIdx ?: spotlightState.focusedRowIndex
                                val target = computePageJumpTargetRow(baseIdx, 1, visibleFullRows, channels.size)
                                spotlightState.focusedRowIndex = target
                                channels.getOrNull(target)?.let { spotlightState.focusedChannelId = it.channelId }
                                edgeRestoreState.pending = null
                                rowJumpState.pending = PendingRowFocus(target, inChannelColumn = focusedInChannelColumn)
                                true
                            }
                            ev.isMediaFastForwardKey() -> {
                                windowStepOffset = (windowStepOffset + 2).coerceAtMost(MAX_GUIDE_STEP_OFFSET)
                                spotlightState.focusedChannelId?.let {
                                    edgeRestoreState.pending = PendingEdgeRestore(
                                        channelId = it,
                                        target = resolveEdgeRestoreTarget(delta = 2, fromChannelColumn = focusedInChannelColumn),
                                    )
                                }
                                true
                            }
                            ev.isMediaRewindKey() -> {
                                windowStepOffset = (windowStepOffset - 2).coerceAtLeast(MIN_GUIDE_STEP_OFFSET)
                                spotlightState.focusedChannelId?.let {
                                    edgeRestoreState.pending = PendingEdgeRestore(
                                        channelId = it,
                                        target = resolveEdgeRestoreTarget(delta = -2, fromChannelColumn = focusedInChannelColumn),
                                    )
                                }
                                true
                            }
                            else -> false
                        }
                    },
                verticalArrangement = Arrangement.spacedBy(gridRowSpacingDp),
                contentPadding = PaddingValues(bottom = if (state.isTvDevice && fittedTvRowHeightDp != null) 0.dp else 24.dp),
            ) {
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
                    val progs by remember(rawProgs, windowStartSec, windowEndSec, state.tvGuideReplaysOnly, ch.channelId, nowSecState, allowCatchup) {
                        derivedStateOf {
                            val curNow = if (state.tvGuideReplaysOnly) nowSecState.value else 0L
                            var needsSort = false
                            var lastStart = Long.MIN_VALUE
                            val filtered = ArrayList<EpgProgramEntity>(rawProgs.size)
                            for (prog in rawProgs) {
                                if (prog.endEpochSec <= windowStartSec || prog.startEpochSec >= windowEndSec) continue
                                if (state.tvGuideReplaysOnly && (!allowCatchup || !StreamUrlResolver.isCatchupAvailable(ch, prog, curNow))) continue
                                if (prog.startEpochSec < lastStart) needsSort = true
                                lastStart = prog.startEpochSec
                                filtered.add(prog)
                            }
                            if (needsSort) filtered.sortBy { it.startEpochSec }
                            filtered
                        }
                    }
                    val isSliceCovered = rowLazySlice != null && rowLazySlice.covers(windowStartSec, windowEndSec)
                    val rowLoadStatus = sliceCache.loadStatusSlot(ch.channelId).value
                    val isRowSliceLoading = !isSliceCovered && rowLoadStatus.isPendingFor(windowStartSec, windowEndSec)
                    val isRowSliceUnavailable = !isSliceCovered && rowLoadStatus.isFailedFor(windowStartSec, windowEndSec)
                    val edgeRestoreTargetForRow by remember(ch.channelId, edgeRestoreState) {
                        derivedStateOf { edgeRestoreState.pending?.takeIf { it.channelId == ch.channelId }?.target }
                    }
                    val rowJumpTarget by remember(rowIdx, rowJumpState) {
                        derivedStateOf { rowJumpState.pending?.takeIf { it.rowIdx == rowIdx } }
                    }
                    val isRowJumpTarget = rowJumpTarget != null
                    val rowJumpInChannelColumn = rowJumpTarget?.inChannelColumn == true
                    val rowModalRestore = activeModalRestore?.takeIf { it.channelId == ch.channelId }
                    val isTargetRow = ch.channelId == restoreChannelId
                    val desiredRestoreStart = when {
                        rowModalRestore != null -> rowModalRestore.programStartSec
                        isTargetRow && activeProgramRestoreStart != null -> activeProgramRestoreStart
                        isTargetRow && state.pendingDirectoryFocusRestore && ch.channelId == spotlightState.focusedChannelId ->
                            spotlightState.focusedProgramStart
                        else -> null
                    }
                    val desiredRestoreGapStart = rowModalRestore?.gapStartSec
                    val isChannelRestoreRow = isTargetRow && (activeProgramRestoreStart != null || rowModalRestore != null)
                    TimelineChannelRowVirtualized(
                        channel = ch,
                        compactGuide = compactGuide,
                        rowIndex = rowIdx,
                        totalRows = channels.size,
                        programs = progs,
                        windowStartSec = windowStartSec,
                        windowEndSec = windowEndSec,
                        nowSecState = nowSecState,
                        activeTimeZone = activeTimeZone,
                        use24HourTime = state.use24HourTime,
                        activeLocale = activeLocale,
                        allowCatchup = allowCatchup,
                        isSliceLoading = isRowSliceLoading,
                        isSliceUnavailable = isRowSliceUnavailable,
                        timelineWidthDp = timelineWidthDp,
                        fittedRowHeight = fittedTvRowHeightDp,
                        anchorTimeEpoch = if (isRowJumpTarget) spotlightState.anchorTimeEpoch else windowStartSec,
                        channelColWidth = channelColWidth,
                        pan = if (isPhoneCompact) pan else null,
                        gridWidth = gridWidth,
                        // UI-P1-06: On narrow phones (<160dp channel col), omit inline "⋮" so titles don't crush (use long-press + a11y action).
                        showOptions = !state.isTvDevice && (!isPhoneCompact || channelColWidth >= 160.dp),
                        isFavorite = ch.channelId in state.favoriteChannelIds,
                        isOffline = ch.channelId in state.unhealthyChannelIds,
                        isPreviewing = playingPreviewChannelId == ch.channelId,
                        isNowPlaying = ch.channelId == currentlyPlayingChannelId,
                        verifiedBadge = state.verifiedStreamStats[ch.channelId]
                            ?.let(VerifiedStreamStatsFormatter::formatBadge),
                        focusRequester = when {
                            !isTargetRow -> null
                            isChannelRestoreRow && (desiredRestoreStart != null || desiredRestoreGapStart != null) -> cellRestoreRequester
                            else -> targetFocusRequester
                        },
                        channelCardRestoreRequester = if (isChannelRestoreRow) channelRestoreRequester else null,
                        rowJumpFocusRequester = if (isRowJumpTarget) rowJumpFocusRequester else null,
                        rowJumpInChannelColumn = rowJumpInChannelColumn,
                        restoreStart = desiredRestoreStart,
                        restoreGapStart = desiredRestoreGapStart,
                        isTallScript = isTallScript,
                        noScheduleLabel = noScheduleLabel,
                        schedulePendingLabel = schedulePendingLabel,
                        loadingScheduleLabel = loadingScheduleLabel,
                        unavailableScheduleLabel = unavailableScheduleLabel,
                        channelOptionsActionLabel = channelOptionsActionLabel,
                        liveBadgeLabel = liveBadgeLabel,
                        catchupBadgeLabel = catchupBadgeLabel,
                        offlineBadgeLabel = offlineBadgeLabel,
                        nowPlayingBadgeLabel = nowPlayingBadgeLabel,
                        guideCatchupBadgeLabel = guideCatchupBadgeLabel,
                        longPressScope = gridLongPressScope,
                        edgeRestoreFocusRequester = if (edgeRestoreTargetForRow != null) edgeRestoreRequester else null,
                        edgeRestoreTarget = edgeRestoreTargetForRow,
                        // UI-P0-04: Allow Left catch-up paging via channel column / rewind all the way down to MIN_GUIDE_STEP_OFFSET (-144).
                        canPageEarlier = windowStepOffset > MIN_GUIDE_STEP_OFFSET,
                        canPageLater = windowStepOffset < MAX_GUIDE_STEP_OFFSET,
                        onPageTimeWindow = { delta, fromChannelColumn ->
                            val next = (windowStepOffset + delta).coerceIn(MIN_GUIDE_STEP_OFFSET, MAX_GUIDE_STEP_OFFSET)
                            if (next != windowStepOffset) {
                                windowStepOffset = next
                                edgeRestoreState.pending = PendingEdgeRestore(
                                    channelId = ch.channelId,
                                    target = resolveEdgeRestoreTarget(delta = delta, fromChannelColumn = fromChannelColumn),
                                )
                            }
                        },
                        onVerticalStepRow = { deltaRow, fromChannelColumn ->
                            val target = computeVerticalStepTarget(
                                pendingRowFocusIdx = rowJumpState.pending?.rowIdx,
                                currentRowIdx = rowIdx,
                                deltaRow = deltaRow,
                                channelCount = channels.size,
                            )
                            if (target != null) {
                                spotlightState.focusedRowIndex = target
                                spotlightState.focusedChannelId = channels[target].channelId
                                edgeRestoreState.pending = null
                                rowJumpState.pending = PendingRowFocus(target, inChannelColumn = fromChannelColumn)
                                true
                            } else {
                                false
                            }
                        },
                        onNavigateAboveTopRow = navigateAboveTopRow,
                        onFocusItem = { prog, cellMidSec, gapStart, gapEnd, gapState ->
                            pendingHover = null
                            spotlightState.clearHover()
                            val sameRow = spotlightState.focusedChannelId == ch.channelId
                            spotlightState.focusedRowIndex = rowIdx
                            spotlightState.focusedChannelId = ch.channelId
                            spotlightState.focusedProgramStart = prog?.startEpochSec
                            spotlightState.focusedGapStartSec = gapStart
                            spotlightState.focusedGapEndSec = gapEnd
                            spotlightState.focusedGapState = gapState
                            if (!spotlightState.isVerticalJumping && cellMidSec != null && (sameRow || prog != null)) {
                                spotlightState.anchorTimeEpoch = cellMidSec
                            }
                        },
                        onHoverEnter = { prog, gapStart, gapEnd, gapState ->
                            pendingHover = GuideHoverCandidate(
                                channelId = ch.channelId,
                                programStartSec = prog?.startEpochSec,
                                gapStartSec = gapStart,
                                gapEndSec = gapEnd,
                                gapState = gapState,
                            )
                        },
                        onHoverExit = {
                            pendingHover = null
                            spotlightState.clearHover()
                        },
                        onOpenLive = {
                            spotlightState.focusedRowIndex = rowIdx
                            spotlightState.focusedChannelId = ch.channelId
                            spotlightState.focusedProgramStart = null
                            spotlightState.focusedGapStartSec = null
                            spotlightState.focusedGapEndSec = null
                            spotlightState.focusedGapState = GuideGapState.NONE
                            onOpenLive(ch)
                        },
                        onInspectGap = { gStart, gEnd, gState ->
                            spotlightState.focusedRowIndex = rowIdx
                            spotlightState.focusedChannelId = ch.channelId
                            spotlightState.focusedProgramStart = null
                            spotlightState.focusedGapStartSec = gStart
                            spotlightState.focusedGapEndSec = gEnd
                            spotlightState.focusedGapState = gState
                            if (isPhoneCompact || compactGuide) {
                                inspectedGapDialog = Triple(ch, gStart, gEnd to gState)
                            }
                        },
                        onOpenGroupedPrograms = { list ->
                            groupedProgramDialog = ch to list
                        },
                        onOpenProgramDetail = { prog, focus -> onOpenProgramDetail(ch, prog, focus) },
                        onLongClickChannel = { originType, progStart, gapStart ->
                            onChannelLongClick(ch, originType, progStart, gapStart)
                        },
                    )
                }
            }
        }
        if (showTvOptionsHint) {
            Text(
                text = stringResource(Res.string.guide_tv_options_hint),
                color = DialbirdTextSubtle,
                fontSize = 11.sp,
            )
        }
        groupedProgramDialog?.let { (ch, progs) ->
            AdaptiveDialogScaffold(
                title = ch.title,
                onDismissRequest = { groupedProgramDialog = null },
                maxWidth = 500.dp,
                autoFocusCloseOnTv = true,
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    progs.forEach { prog ->
                        val curNow = nowSecState.value
                        val isLive = curNow in prog.startEpochSec until prog.endEpochSec
                        val syntheticEligible = isProgramSyntheticCatchupEligible(ch, prog, curNow, state.catchupCapableSourceIds)
                        val eligibility = resolveGuideProgramReplayEligibility(ch, prog, curNow, allowCatchup, syntheticEligible)
                        val canReplay = eligibility == GuideProgramReplayEligibility.DIRECT || eligibility == GuideProgramReplayEligibility.SYNTHETIC
                        val range = LocaleFormatters.bidiWrap(
                            "${formatEpochClock(prog.startEpochSec, activeTimeZone, state.use24HourTime, activeLocale)} – ${formatEpochClock(prog.endEpochSec, activeTimeZone, state.use24HourTime, activeLocale)}",
                            isRtl,
                        )
                        DialbirdDoubleRingCard(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                groupedProgramDialog = null
                                onOpenProgramDetail(ch, prog, null)
                            },
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (canReplay) {
                                    DialbirdReplayGlyph(tint = palette.liveGreen, size = 14.dp)
                                }
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = prog.title.ifBlank { ch.title },
                                        color = palette.textPrimary,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = range,
                                        color = palette.textMuted,
                                        style = TabularTextStyle,
                                        fontSize = 12.sp,
                                    )
                                }
                                if (isLive) {
                                    DialbirdMetadataTag(stringResource(Res.string.common_live), DialbirdLiveGreen)
                                } else if (canReplay) {
                                    DialbirdMetadataTag(stringResource(Res.string.common_catchup), DialbirdAccentText)
                                }
                            }
                        }
                    }
                }
            }
        }
        inspectedGapDialog?.let { (ch, gStart, endAndState) ->
            val (gEnd, gState) = endAndState
            val stateLabel = when (gState) {
                GuideGapState.LOADING -> stringResource(Res.string.common_loading)
                GuideGapState.UNAVAILABLE -> stringResource(Res.string.guide_schedule_unavailable)
                else -> stringResource(Res.string.guide_no_schedule_info)
            }
            val range = LocaleFormatters.bidiWrap(
                "${formatEpochClock(gStart, activeTimeZone, state.use24HourTime, activeLocale)} – ${formatEpochClock(gEnd, activeTimeZone, state.use24HourTime, activeLocale)}",
                isRtl,
            )
            AdaptiveDialogScaffold(
                title = stateLabel,
                onDismissRequest = { inspectedGapDialog = null },
                maxWidth = 440.dp,
                autoFocusCloseOnTv = true,
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(ch.title, color = DialbirdAccentText, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    Text(range, color = DialbirdTextMuted, style = TabularTextStyle, fontSize = 13.sp)
                    DialbirdActionPill(
                        label = stringResource(Res.string.guide_tune_live),
                        selected = true,
                        accentTint = palette.accent,
                        onClick = {
                            inspectedGapDialog = null
                            onOpenLive(ch)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun CompactGuideFocusedSummaryBar(
    spotlightState: GuideSpotlightFocusState,
    channels: List<ChannelEntity>,
    rowIndexById: Map<String, Int>,
    lazySliceSlot: (String) -> MutableState<LoadedGuideSlice?>,
    epgByChannelId: Map<String, List<EpgProgramEntity>>,
    nowSecState: State<Long>,
    activeTimeZone: TimeZone,
    use24HourTime: Boolean,
    activeLocale: Locale,
    isRtl: Boolean,
) {
    val palette = LocalDialbirdColors.current
    val activeId = spotlightState.hoverChannelId ?: spotlightState.focusedChannelId
    val progStart = if (spotlightState.hoverChannelId != null) spotlightState.hoverProgramStart else spotlightState.focusedProgramStart
    val gapStart = if (spotlightState.hoverChannelId != null) spotlightState.hoverGapStartSec else spotlightState.focusedGapStartSec
    val gapEnd = if (spotlightState.hoverChannelId != null) spotlightState.hoverGapEndSec else spotlightState.focusedGapEndSec
    val gapState = if (spotlightState.hoverChannelId != null) spotlightState.hoverGapState else spotlightState.focusedGapState
    val ch = remember(activeId, channels, rowIndexById) {
        activeId?.let { id -> rowIndexById[id]?.let(channels::getOrNull) }
    } ?: return
    val lazyProgs = lazySliceSlot(ch.channelId).value?.programs
    val prog by remember(ch.channelId, progStart, gapStart, lazyProgs, epgByChannelId[ch.channelId]) {
        derivedStateOf {
            if (gapStart != null && gapEnd != null) return@derivedStateOf null
            val list = epgByChannelId[ch.channelId].orEmpty()
            progStart?.let { st ->
                lazyProgs?.firstOrNull { it.startEpochSec == st } ?: list.firstOrNull { it.startEpochSec == st }
            }
        }
    }
    val title = when {
        prog != null -> prog?.title?.ifBlank { ch.title }.orEmpty()
        gapStart != null -> when (gapState) {
            GuideGapState.LOADING -> stringResource(Res.string.common_loading)
            GuideGapState.UNAVAILABLE -> stringResource(Res.string.guide_schedule_unavailable)
            else -> stringResource(Res.string.guide_no_schedule_info)
        }
        else -> ch.title
    }
    val startSec = prog?.startEpochSec ?: gapStart
    val endSec = prog?.endEpochSec ?: gapEnd
    val range = remember(startSec, endSec, activeTimeZone, use24HourTime, activeLocale, isRtl) {
        if (startSec == null || endSec == null || endSec <= startSec) "" else {
            LocaleFormatters.bidiWrap(
                "${formatEpochClock(startSec, activeTimeZone, use24HourTime, activeLocale)} – ${formatEpochClock(endSec, activeTimeZone, use24HourTime, activeLocale)}",
                isRtl,
            )
        }
    }
    val remaining = if (prog != null && nowSecState.value in prog!!.startEpochSec until prog!!.endEpochSec) {
        ((prog!!.endEpochSec - nowSecState.value + 59L) / 60L).coerceAtLeast(0L).toInt()
    } else 0
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(GuideTimeHeaderShape)
            .background(palette.card)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(ch.title, color = palette.accentText, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        if (title.isNotEmpty() && title != ch.title) {
            Text(title, color = palette.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        } else {
            Spacer(Modifier.weight(1f))
        }
        if (range.isNotEmpty()) {
            Text(range, color = palette.textMuted, style = TabularTextStyle, fontSize = 11.sp, maxLines = 1)
        }
        if (remaining > 0) {
            Text(stringResource(Res.string.library_minutes_left, remaining), color = palette.accentText, style = TabularTextStyle, fontSize = 11.sp, maxLines = 1)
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
    val gapState: GuideGapState = GuideGapState.NONE,
    val groupedPrograms: List<EpgProgramEntity> = emptyList(),
)

/**
 * P1-GUIDE-01 / P1-G04: Window-independent cell builder distinguishing loading, unknown, and
 * unavailable schedule gaps (never labelling past/future gaps as "Live Broadcast").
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
    isSliceLoading: Boolean = false,
    isSliceUnavailable: Boolean = false,
    allowCatchup: Boolean = true,
    loadingLabel: String = "Loading…",
    unavailableLabel: String = "Schedule unavailable",
): List<TimelineCellSpec> = buildList {
    fun addGap(key: String, start: Long, end: Long, fallback: String = noScheduleLabel) {
        val (title, state) = when {
            isSliceLoading -> loadingLabel to GuideGapState.LOADING
            isSliceUnavailable -> unavailableLabel to GuideGapState.UNAVAILABLE
            else -> fallback to GuideGapState.UNKNOWN
        }
        add(
            TimelineCellSpec(
                key = key,
                startSec = start,
                endSec = end,
                title = title,
                isLive = state == GuideGapState.UNKNOWN && nowSec in start until end,
                isPastCatchup = false,
                isPastUnplayable = end <= nowSec,
                program = null,
                gapState = state,
            ),
        )
    }
    if (programs.isEmpty()) {
        val fallback = if (nowSec in windowStartSec until windowEndSec) liveBroadcastFallback else noScheduleLabel
        addGap("empty_${channel.channelId}", windowStartSec, windowEndSec, fallback)
    } else {
        var cursorSec = windowStartSec
        for (prog in programs) {
            val segStart = maxOf(prog.startEpochSec, cursorSec)
            val segEnd = minOf(prog.endEpochSec, windowEndSec)
            if (segEnd <= segStart) continue
            val hasGap = segStart - cursorSec >= 60L
            if (hasGap) {
                val key = if (isEmpty()) "lead_$segStart" else "gap_before_$segStart"
                addGap(key, cursorSec, if (segEnd - segStart < 60L) segEnd else segStart)
            }
            // Drop < 60s sub-minute program edge slivers without erasing preceding schedule gaps.
            if (segEnd - segStart < 60L) {
                if (hasGap) {
                    cursorSec = segEnd
                } else if (isNotEmpty()) {
                    val last = removeAt(lastIndex)
                    add(last.copy(endSec = segEnd, isPastUnplayable = !last.isLive && !last.isPastCatchup && segEnd <= nowSec))
                    cursorSec = segEnd
                }
                continue
            }
            val actualStart = if (segStart - cursorSec in 1L..59L) cursorSec else segStart
            val isLive = nowSec in prog.startEpochSec until prog.endEpochSec
            val isPast = prog.endEpochSec <= nowSec
            val canCatchup = allowCatchup && isPast && StreamUrlResolver.isCatchupAvailable(channel, prog, nowSec)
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
            val fallback = when {
                isEmpty() && nowSec in cursorSec until windowEndSec -> liveBroadcastFallback
                isNotEmpty() && cursorSec > nowSec -> schedulePendingLabel
                else -> noScheduleLabel
            }
            val key = if (isEmpty()) "empty_${channel.channelId}" else "tail_$cursorSec"
            addGap(key, cursorSec, windowEndSec, fallback)
        } else if (isNotEmpty() && cursorSec < windowEndSec) {
            val last = removeAt(lastIndex)
            add(last.copy(endSec = windowEndSec, isPastUnplayable = !last.isLive && !last.isPastCatchup && windowEndSec <= nowSec))
        }
    }
}

/**
 * P1-G05 / P2-F01: Groups adjacent undersized program entries (< [minCellWidthDp]) into a single
 * accurately timed block preserving proportional duration geometry and keeping every item selectable.
 */
internal fun groupShortTimelineCells(
    cells: List<TimelineCellSpec>,
    windowStartSec: Long,
    windowEndSec: Long,
    timelineWidthDp: Float,
    minCellWidthDp: Float = GUIDE_MIN_TOUCH_CELL_WIDTH_DP,
    preferredStartSec: Long? = null,
): List<TimelineCellSpec> {
    if (cells.size <= 1 || timelineWidthDp <= 0f) return cells
    val spanSec = (windowEndSec - windowStartSec).coerceAtLeast(1L).toDouble()
    fun widthDp(c: TimelineCellSpec): Double = ((c.endSec - c.startSec).coerceAtLeast(0L).toDouble() / spanSec) * timelineWidthDp
    val out = ArrayList<TimelineCellSpec>(cells.size)
    var i = 0
    while (i < cells.size) {
        val current = cells[i]
        if (current.program != null && widthDp(current) < minCellWidthDp) {
            var j = i + 1
            val group = mutableListOf(current)
            while (j < cells.size && cells[j].program != null && widthDp(cells[j]) < minCellWidthDp) {
                group.add(cells[j])
                j++
            }
            if (group.size >= 2) {
                val first = group.first()
                val last = group.last()
                val progs = group.mapNotNull { it.program }
                // The block owns its geometry. All displayed metadata and actions belong to
                // one airing, including when the user returns from inspecting another child.
                val selected = preferredStartSec?.let { start ->
                    group.firstOrNull { it.program?.startEpochSec == start }
                } ?: group.firstOrNull { it.isLive }
                    ?: group.firstOrNull { it.isPastCatchup }
                    ?: first
                out.add(
                    selected.copy(
                        key = "grp_${first.startSec}_${last.endSec}",
                        startSec = first.startSec,
                        endSec = last.endSec,
                        title = "${progs.size} · ${selected.title}",
                        groupedPrograms = progs,
                    ),
                )
                i = j
                continue
            }
        }
        out.add(current)
        i++
    }
    return out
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
    activeTimeZone: TimeZone,
    use24HourTime: Boolean,
    activeLocale: Locale,
    allowCatchup: Boolean = true,
    isSliceLoading: Boolean = false,
    isSliceUnavailable: Boolean = false,
    timelineWidthDp: Float = 600f,
    fittedRowHeight: Dp? = null,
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
    channelCardRestoreRequester: FocusRequester? = null,
    rowJumpFocusRequester: FocusRequester? = null,
    rowJumpInChannelColumn: Boolean = false,
    restoreStart: Long?,
    restoreGapStart: Long? = null,
    isTallScript: Boolean = false,
    noScheduleLabel: String = "",
    schedulePendingLabel: String = "",
    loadingScheduleLabel: String = "",
    unavailableScheduleLabel: String = "",
    channelOptionsActionLabel: String = "",
    liveBadgeLabel: String = "",
    catchupBadgeLabel: String = "",
    offlineBadgeLabel: String = "",
    nowPlayingBadgeLabel: String = "",
    guideCatchupBadgeLabel: String = "",
    longPressScope: CoroutineScope,
    edgeRestoreFocusRequester: FocusRequester? = null,
    edgeRestoreTarget: GuideEdgeRestoreTarget? = null,
    canPageEarlier: Boolean = false,
    canPageLater: Boolean = true,
    onPageTimeWindow: (Int, Boolean) -> Unit = { _, _ -> },
    onVerticalStepRow: (Int, Boolean) -> Boolean = { _, _ -> false },
    onNavigateAboveTopRow: () -> Boolean = { false },
    onFocusItem: (EpgProgramEntity?, Long?, Long?, Long?, GuideGapState) -> Unit,
    onHoverEnter: (EpgProgramEntity?, Long?, Long?, GuideGapState) -> Unit = { _, _, _, _ -> },
    onHoverExit: () -> Unit = {},
    onOpenLive: () -> Unit,
    onInspectGap: (Long, Long, GuideGapState) -> Unit = { _, _, _ -> },
    onOpenGroupedPrograms: (List<EpgProgramEntity>) -> Unit = {},
    onOpenProgramDetail: (EpgProgramEntity, FocusRequester) -> Unit,
    onLongClickChannel: (GuideFocusOriginType, Long?, Long?) -> Unit,
) {
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val isTv = LocalIsTvDevice.current
    val titleLineHeight = if (isTallScript) 18.sp else 16.sp
    val designedGrid = pan == null
    // P1-G10: Expand row height gracefully for large font scales (no 1.55x hard clip!).
    val density = LocalDensity.current
    val fontScale = density.fontScale.coerceIn(1f, 2.5f)
    val rowHeight = if (pan != null) {
        with(density) {
            (titleLineHeight.toDp() * 2 + 14.sp.toDp() + 24.dp).coerceAtLeast(((if (isTallScript) 72 else 66) * fontScale).dp)
        }
    } else if (fittedRowHeight != null) {
        fittedRowHeight
    } else {
        with(density) {
            val minBase = if (isTv) {
                if (compactGuide) 38f else 42f
            } else {
                if (compactGuide) 48f else 56f
            }
            val measuredLineDp = titleLineHeight.toDp() + 13.sp.toDp() + (if (isTv) 12.dp else 18.dp)
            maxOf(measuredLineDp, (minBase * fontScale).dp)
        }
    }
    val resolvedNoScheduleLabel = noScheduleLabel.ifEmpty { stringResource(Res.string.guide_no_schedule_info) }
    val liveBroadcastFallback = resolvedNoScheduleLabel
    val resolvedSchedulePendingLabel = schedulePendingLabel.ifEmpty { stringResource(Res.string.guide_schedule_pending) }
    val resolvedLoadingLabel = loadingScheduleLabel.ifEmpty { stringResource(Res.string.common_loading) }
    val resolvedUnavailableLabel = unavailableScheduleLabel.ifEmpty { stringResource(Res.string.guide_schedule_unavailable) }
    val resolvedOptionsLabel = channelOptionsActionLabel.ifEmpty { stringResource(Res.string.guide_channel_options) }
    val liveBadgeText = liveBadgeLabel.ifEmpty { stringResource(Res.string.common_live) }
    val catchupBadgeText = catchupBadgeLabel.ifEmpty { stringResource(Res.string.common_catchup) }
    val resolvedOfflineBadge = offlineBadgeLabel.ifEmpty { stringResource(Res.string.common_offline) }
    val resolvedNowPlayingBadge = nowPlayingBadgeLabel.ifEmpty { stringResource(Res.string.guide_now_playing_badge) }
    val resolvedGuideCatchupBadge = guideCatchupBadgeLabel.ifEmpty { stringResource(Res.string.guide_catchup_badge) }

    val bucketToken by remember(programs, windowStartSec, windowEndSec, nowSecState, channel.hasCatchup, channel.catchupDays, allowCatchup) {
        derivedStateOf {
            val cur = nowSecState.value
            if (cur < windowStartSec) return@derivedStateOf 0L
            if (cur >= windowEndSec && !allowCatchup) return@derivedStateOf 2L
            var acc = if (cur < windowEndSec) 1L else 2L
            for (prog in programs) {
                val isLive = cur in prog.startEpochSec until prog.endEpochSec
                val isPast = prog.endEpochSec <= cur
                val canCatchup = allowCatchup && isPast && StreamUrlResolver.isCatchupAvailable(channel, prog, cur)
                val bits = (if (isLive) 1L else 0L) or (if (isPast) 2L else 0L) or (if (canCatchup) 4L else 0L)
                acc = acc * 31L + bits + 1L
            }
            acc
        }
    }

    // Keep an explicit child selection until focus leaves the group. The parent consumes
    // restoreStart immediately after requestFocus succeeds.
    var restoredChildStart by remember(channel.channelId) { mutableStateOf<Long?>(null) }
    val preferredStart = restoreStart ?: restoredChildStart
    val cells = remember(
        programs, windowStartSec, windowEndSec, bucketToken, channel.channelId, channel.hasCatchup,
        allowCatchup, isSliceLoading, isSliceUnavailable, timelineWidthDp, preferredStart,
        liveBroadcastFallback, resolvedNoScheduleLabel, resolvedSchedulePendingLabel, resolvedLoadingLabel, resolvedUnavailableLabel,
    ) {
        val rawCells = buildTimelineCells(
            channel = channel,
            programs = programs,
            windowStartSec = windowStartSec,
            windowEndSec = windowEndSec,
            nowSec = nowSecState.value,
            liveBroadcastFallback = liveBroadcastFallback,
            noScheduleLabel = resolvedNoScheduleLabel,
            schedulePendingLabel = resolvedSchedulePendingLabel,
            isSliceLoading = isSliceLoading,
            isSliceUnavailable = isSliceUnavailable,
            allowCatchup = allowCatchup,
            loadingLabel = resolvedLoadingLabel,
            unavailableLabel = resolvedUnavailableLabel,
        )
        groupShortTimelineCells(
            cells = rawCells,
            windowStartSec = windowStartSec,
            windowEndSec = windowEndSec,
            timelineWidthDp = timelineWidthDp,
            preferredStartSec = preferredStart,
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
            val currentOnHoverEnter by rememberUpdatedState(onHoverEnter)
            val currentOnHoverExit by rememberUpdatedState(onHoverExit)
            val qualityBadgeLabel = if (channel.heightPx > 0) ChannelDirectoryPolicy.formatQualityBadge(channel.heightPx, channel.fpsTier) else null
            val prioritizedBadge = resolvePrioritizedChannelBadge(
                isOffline = isOffline,
                isNowPlaying = isNowPlaying,
                verifiedBadge = verifiedBadge,
                qualityBadge = qualityBadgeLabel,
                hasCatchup = channel.hasCatchup,
            )
            DialbirdDoubleRingCard(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .semantics(mergeDescendants = true) {}
                    .then(if (focusRequester != null && restoreStart == null && restoreGapStart == null) Modifier.focusRequester(focusRequester) else Modifier)
                    .then(if (channelCardRestoreRequester != null) Modifier.focusRequester(channelCardRestoreRequester) else Modifier)
                    .then(if (rowJumpFocusRequester != null && rowJumpInChannelColumn) Modifier.focusRequester(rowJumpFocusRequester) else Modifier)
                    .then(
                        if (edgeRestoreFocusRequester != null && edgeRestoreTarget == GuideEdgeRestoreTarget.CHANNEL_COLUMN) {
                            Modifier.focusRequester(edgeRestoreFocusRequester)
                        } else {
                            Modifier
                        },
                    )
                    .onPreviewKeyEvent { ev ->
                        if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        val isBackward = if (isRtl) ev.isDpadRightKey() else ev.isDpadLeftKey()
                        if (isBackward && canPageEarlier) {
                            onPageTimeWindow(-1, true)
                            return@onPreviewKeyEvent true
                        }
                        if (ev.isDpadUpKey()) {
                            return@onPreviewKeyEvent if (rowIndex > 0) onVerticalStepRow(-1, true) else onNavigateAboveTopRow()
                        }
                        if (ev.isDpadDownKey() && rowIndex < totalRows - 1) {
                            return@onPreviewKeyEvent onVerticalStepRow(1, true)
                        }
                        false
                    }
                    .then(
                        if (!isTv) {
                            Modifier.pointerInput(channel.channelId) {
                                awaitPointerEventScope {
                                    while (true) {
                                        val ev = awaitPointerEvent()
                                        when (ev.type) {
                                            PointerEventType.Enter -> currentOnHoverEnter(null, null, null, GuideGapState.NONE)
                                            PointerEventType.Exit -> currentOnHoverExit()
                                            else -> Unit
                                        }
                                    }
                                }
                            }
                        } else Modifier,
                    ),
                onFocused = { onFocusItem(null, null, null, null, GuideGapState.NONE) },
                onLongClick = { onLongClickChannel(GuideFocusOriginType.CHANNEL, null, null) },
                longClickLabel = resolvedOptionsLabel,
                onClick = onOpenLive,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .drawBehind {
                            if (isPreviewing) {
                                val rw = CinemaTokens.LiveRailWidth.toPx()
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
                        // P1-G10: Show at most one prioritized state badge on line 2.
                        when (prioritizedBadge) {
                            GuideChannelLine2Badge.OFFLINE ->
                                DialbirdMetadataTag(resolvedOfflineBadge, DialbirdRose)
                            GuideChannelLine2Badge.NOW_PLAYING ->
                                DialbirdMetadataTag(resolvedNowPlayingBadge, DialbirdLiveGreen)
                            GuideChannelLine2Badge.VERIFIED ->
                                Text(
                                    text = verifiedBadge.orEmpty(),
                                    color = DialbirdLiveGreen,
                                    style = TabularTextStyle,
                                    fontSize = if (isTv) 12.sp else 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            GuideChannelLine2Badge.QUALITY ->
                                Text(
                                    text = qualityBadgeLabel.orEmpty(),
                                    color = DialbirdAccentText,
                                    style = TabularTextStyle,
                                    fontSize = if (isTv) 12.sp else 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            GuideChannelLine2Badge.CATCHUP ->
                                Text(
                                    text = resolvedGuideCatchupBadge,
                                    color = DialbirdLiveGreen,
                                    fontSize = if (isTv) 12.sp else 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            GuideChannelLine2Badge.NONE -> Unit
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
                    onClick = { onLongClickChannel(GuideFocusOriginType.CHANNEL, null, null) },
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
                // onFocused records the selected child's anchor on success.
                runCatching { cellReplacementRequester.requestFocus() }
            }
        }
        Layout(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .then(if (pan != null) Modifier.horizontalScroll(pan).width(gridWidth) else Modifier)
                .onFocusChanged { focusState ->
                    if (!focusState.hasFocus) {
                        restoredChildStart = null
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
                        val matchesRestoreProgram = restoreStart != null && (
                            cell.program?.startEpochSec == restoreStart ||
                                cell.groupedPrograms.any { it.startEpochSec == restoreStart }
                            )
                        val matchesRestoreGap = restoreGapStart != null && cell.program == null && cell.startSec == restoreGapStart
                        val requester = when {
                            rowJumpFocusRequester != null && !rowJumpInChannelColumn && idx == anchorCellIndex -> rowJumpFocusRequester
                            edgeRestoreFocusRequester != null &&
                                ((edgeRestoreTarget == GuideEdgeRestoreTarget.LAST_CELL && isLast) ||
                                    (edgeRestoreTarget == GuideEdgeRestoreTarget.FIRST_CELL && isFirst)) -> edgeRestoreFocusRequester
                            matchesRestoreProgram || matchesRestoreGap -> focusRequester
                            transferCellIdx == idx -> cellReplacementRequester
                            else -> null
                        }
                        val isGroup = cell.groupedPrograms.size > 1
                        val child = cell.program?.takeIf { isGroup }
                        val rangeStart = child?.startEpochSec ?: cell.startSec
                        val rangeEnd = child?.endEpochSec ?: cell.endSec
                        val cellMidSec = (maxOf(cell.startSec, rangeStart) + minOf(cell.endSec, rangeEnd)) / 2L
                        val isContinuedFromEarlier = cell.program != null && cell.program.startEpochSec < windowStartSec
                        val inspectorFocus = if (cell.program != null) remember { FocusRequester() } else null
                        val cellTimeRange = remember(rangeStart, rangeEnd, activeTimeZone, use24HourTime, activeLocale, isRtl) {
                            LocaleFormatters.bidiWrap(
                                "${formatEpochClock(rangeStart, activeTimeZone, use24HourTime, activeLocale)} – ${formatEpochClock(rangeEnd, activeTimeZone, use24HourTime, activeLocale)}",
                                isRtl,
                            )
                        }
                        val spokenTitle = if (child != null) {
                            val count = cell.groupedPrograms.size
                            "${pluralStringResource(Res.plurals.epg_programs, count, count)}, ${child.title}"
                        } else cell.title
                        val cellA11yLabel = remember(channel.title, spokenTitle, cellTimeRange, cell.isLive, cell.isPastCatchup, liveBadgeText, catchupBadgeText) {
                            buildString {
                                append(channel.title)
                                append(", ")
                                append(spokenTitle)
                                if (cellTimeRange.isNotEmpty()) append(", ").append(cellTimeRange)
                                if (cell.isLive) append(", ").append(liveBadgeText)
                                else if (cell.isPastCatchup) append(", ").append(catchupBadgeText)
                            }
                        }
                        TimelineProgramCell(
                            showTimeLeft = designedGrid && !compactGuide && rowHeight >= 52.dp,
                            inspectorFocus = inspectorFocus,
                            title = if (isContinuedFromEarlier) {
                                (if (isRtl) "▸ " else "◂ ") + cell.title
                            } else {
                                cell.title
                            },
                            a11yDescription = cellA11yLabel,
                            isGroup = isGroup,
                            cellRequester = requester,
                            isLive = cell.isLive,
                            isPastCatchup = cell.isPastCatchup,
                            isPastUnplayable = cell.isPastUnplayable,
                            programStartSec = cell.program?.startEpochSec ?: 0L,
                            programEndSec = cell.program?.endEpochSec ?: 0L,
                            cellStartSec = cell.startSec,
                            cellEndSec = cell.endSec,
                            nowSecState = nowSecState,
                            isTallScript = isTallScript,
                            channelOptionsActionLabel = resolvedOptionsLabel,
                            longPressScope = longPressScope,
                            isLastInRow = isLast,
                            canStepUp = rowIndex > 0,
                            canStepDown = rowIndex < totalRows - 1,
                            isRtl = isRtl,
                            canPageLater = canPageLater,
                            onPageTimeWindow = { delta -> onPageTimeWindow(delta, false) },
                            onVerticalStepRow = { delta -> onVerticalStepRow(delta, false) },
                            onNavigateAboveTopRow = onNavigateAboveTopRow,
                            onFocused = {
                                restoredChildStart = child?.startEpochSec?.takeIf { it == preferredStart }
                                lastFocusedCellKey = cell.key
                                lastFocusedCellMidSec = cellMidSec
                                if (cell.program != null) {
                                    onFocusItem(cell.program, cellMidSec, null, null, GuideGapState.NONE)
                                } else {
                                    onFocusItem(null, cellMidSec, cell.startSec, cell.endSec, cell.gapState)
                                }
                            },
                            onHoverEnter = {
                                if (cell.program != null) {
                                    onHoverEnter(cell.program, null, null, GuideGapState.NONE)
                                } else {
                                    onHoverEnter(null, cell.startSec, cell.endSec, cell.gapState)
                                }
                            },
                            onHoverExit = onHoverExit,
                            onLongClick = {
                                val origin = if (cell.program != null) GuideFocusOriginType.PROGRAM else GuideFocusOriginType.GAP
                                onLongClickChannel(origin, cell.program?.startEpochSec, if (cell.program == null) cell.startSec else null)
                            },
                            onClick = {
                                when {
                                    isGroup -> onOpenGroupedPrograms(cell.groupedPrograms)
                                    cell.program != null -> {
                                        val req = inspectorFocus ?: FocusRequester()
                                        onOpenProgramDetail(cell.program, req)
                                    }
                                    cell.isLive -> onOpenLive()
                                    else -> onInspectGap(cell.startSec, cell.endSec, cell.gapState)
                                }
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
    isGroup: Boolean,
    title: String,
    a11yDescription: String,
    showTimeLeft: Boolean,
    inspectorFocus: FocusRequester?,
    cellRequester: FocusRequester? = null,
    isLive: Boolean,
    isPastCatchup: Boolean,
    isPastUnplayable: Boolean = false,
    programStartSec: Long = 0L,
    programEndSec: Long = 0L,
    cellStartSec: Long = 0L,
    cellEndSec: Long = 0L,
    nowSecState: State<Long>? = null,
    isTallScript: Boolean = false,
    channelOptionsActionLabel: String,
    longPressScope: CoroutineScope,
    isLastInRow: Boolean = false,
    canStepUp: Boolean = false,
    canStepDown: Boolean = false,
    isRtl: Boolean = false,
    canPageLater: Boolean = false,
    onPageTimeWindow: (Int) -> Unit = {},
    onVerticalStepRow: (Int) -> Boolean = { false },
    onNavigateAboveTopRow: () -> Boolean = { false },
    onFocused: () -> Unit,
    onHoverEnter: () -> Unit = {},
    onHoverExit: () -> Unit = {},
    onLongClick: () -> Unit,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    var hovered by remember { mutableStateOf(false) }
    val keyHold = remember { TimelineCellKeyHoldState() }
    DisposableEffect(keyHold) {
        onDispose { keyHold.reset() }
    }
    val currentOnClick by rememberUpdatedState(onClick)
    val currentOnLongClick by rememberUpdatedState(onLongClick)
    val currentOnHoverEnter by rememberUpdatedState(onHoverEnter)
    val currentOnHoverExit by rememberUpdatedState(onHoverExit)
    if (isGroup) {
        // A live boundary can change the active child without a new focus or pointer event.
        LaunchedEffect(programStartSec) {
            if (focused) onFocused()
            if (hovered) currentOnHoverEnter()
        }
    }
    val interactionSource = remember { MutableInteractionSource() }
    val indication = LocalIndication.current
    val palette = LocalDialbirdColors.current
    val isTv = LocalIsTvDevice.current

    val bg = when {
        focused -> palette.cardFocused
        isLive -> palette.accent.copy(alpha = if (palette.isDark) 0.11f else 0.08f).compositeOver(palette.card)
        isPastUnplayable -> palette.card.copy(alpha = 0.62f).compositeOver(palette.canvas)
        else -> palette.card
    }
    val catchupWash = if (!focused && isPastCatchup) palette.liveGreen.copy(alpha = 0.09f) else Color.Transparent
    val borderColor = when {
        focused -> palette.focusRing
        !isPastCatchup -> Color.Transparent
        else -> palette.liveGreen.copy(alpha = 0.40f)
    }
    val liveRailColor = palette.accent
    val liveTrackColor = palette.cardDivider.copy(alpha = 0.7f)
    val liveNowState = if (isLive && programEndSec > programStartSec) nowSecState else null
    val isClipped = programEndSec > programStartSec && (programStartSec < cellStartSec || programEndSec > cellEndSec)
    val showCellProgressBar = liveNowState != null && !isClipped && !isGroup
    Box(
        modifier = Modifier
            .then(if (cellRequester != null) Modifier.focusRequester(cellRequester) else Modifier)
            .then(if (inspectorFocus != null) Modifier.focusRequester(inspectorFocus) else Modifier)
            .fillMaxSize()
            .semantics(mergeDescendants = true) {
                contentDescription = a11yDescription
                customActions = listOf(
                    CustomAccessibilityAction(channelOptionsActionLabel) {
                        currentOnLongClick()
                        true
                    },
                )
            }
            .padding(horizontal = 2.dp, vertical = 2.5.dp)
            .drawWithCache {
                val sw = if (focused) CinemaTokens.FocusWidthTv.toPx() else CinemaTokens.BorderWidthHairline.toPx()
                val half = sw / 2f
                val r = CinemaTokens.RadiusGuideCell.toPx()
                val cr = CornerRadius(r, r)
                val insetCr = CornerRadius((r - half).coerceAtLeast(0f))
                val insetSize = Size((size.width - sw).coerceAtLeast(0f), (size.height - sw).coerceAtLeast(0f))
                val stroke = Stroke(width = sw)
                val railW = CinemaTokens.LiveRailWidth.toPx()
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
                    if (showCellProgressBar && barW > 8f) {
                        val frac = computeVisibleCellProgressFraction(
                            programStartSec = programStartSec,
                            programEndSec = programEndSec,
                            cellStartSec = cellStartSec,
                            cellEndSec = cellEndSec,
                            nowSec = liveNowState.value,
                        )
                        if (frac != null) {
                            drawRect(liveTrackColor, Offset(barStart, barY), Size(barW, barH))
                            val fw = barW * frac
                            val fillX = if (isRtl) barStart + (barW - fw) else barStart
                            drawRect(liveRailColor, Offset(fillX, barY), Size(fw, barH))
                        }
                    }
                    drawRoundRect(borderColor, Offset(half, half), insetSize, insetCr, style = stroke)
                }
            }
            .onFocusChanged {
                focused = it.hasFocus
                if (!it.hasFocus) keyHold.reset()
                if (it.hasFocus) onFocused()
            }
            .then(
                if (!isTv) {
                    Modifier.pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                val ev = awaitPointerEvent()
                                when (ev.type) {
                                    PointerEventType.Enter -> {
                                        hovered = true
                                        currentOnHoverEnter()
                                    }
                                    PointerEventType.Exit -> {
                                        hovered = false
                                        currentOnHoverExit()
                                    }
                                    else -> Unit
                                }
                            }
                        }
                    }
                } else Modifier,
            )
            .onPreviewKeyEvent { ev ->
                if (ev.type == KeyEventType.KeyDown) {
                    val isForward = if (isRtl) ev.isDpadLeftKey() else ev.isDpadRightKey()
                    if (ev.isDpadUpKey()) {
                        if (canStepUp) {
                            if (onVerticalStepRow(-1)) return@onPreviewKeyEvent true
                        } else if (onNavigateAboveTopRow()) {
                            return@onPreviewKeyEvent true
                        }
                    }
                    if (ev.isDpadDownKey() && canStepDown) {
                        if (onVerticalStepRow(1)) return@onPreviewKeyEvent true
                    }
                    // P1-G07: First backward step at slot 0 enters channel column (do not intercept with earlier page).
                    if (isForward && isLastInRow && canPageLater) {
                        onPageTimeWindow(1)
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
                top = if (isTv) 1.dp else 5.dp,
                bottom = if (isTv) 2.dp else if (showCellProgressBar) 7.dp else 5.dp,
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
            val remaining = if (focused && showTimeLeft && liveNowState != null) {
                remember(liveNowState, programEndSec) {
                    derivedStateOf { ((programEndSec - liveNowState.value + 59L) / 60L).coerceAtLeast(0L) }
                }.value
            } else 0L
            Column {
                Text(
                    text = title,
                    color = if (!focused && isPastUnplayable) palette.textMuted else palette.textPrimary,
                    fontSize = 13.sp,
                    lineHeight = if (isTallScript) 17.sp else 15.sp,
                    fontWeight = if (isLive || focused) FontWeight.Bold else FontWeight.Medium,
                    maxLines = if (isTv || remaining > 0) 1 else 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (remaining > 0L) {
                    Text(
                        text = stringResource(Res.string.library_minutes_left, remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()),
                        color = palette.textMuted,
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
