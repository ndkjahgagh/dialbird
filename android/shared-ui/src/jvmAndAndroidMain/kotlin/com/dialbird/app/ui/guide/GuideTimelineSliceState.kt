package com.dialbird.app.ui.guide

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.focus.FocusRequester
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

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
    private val slots = mutableStateMapOf<String, LoadedGuideSlice>()
    private val statusSlots = mutableStateMapOf<String, GuideSliceLoadStatus>()
    private val statusOrder = LinkedHashSet<String>()
    private var nextRevision: Int = 0
    private val lru = LinkedHashMap<String, LoadedGuideSlice>(256, 0.75f, true)

    // Readers must continue observing the same key across eviction and refetch.
    // Reads during composition never allocate entries or reorder the load cache.
    fun slot(channelId: String): State<LoadedGuideSlice?> =
        derivedStateOf(structuralEqualityPolicy()) { slots[channelId] }

    fun loadStatusSlot(channelId: String): State<GuideSliceLoadStatus> =
        derivedStateOf(structuralEqualityPolicy()) { statusSlots[channelId] ?: GuideSliceLoadStatus.IDLE }

    private fun setStatus(id: String, next: GuideSliceLoadStatus) {
        statusOrder.remove(id)
        if (next == GuideSliceLoadStatus.IDLE) {
            statusSlots.remove(id)
        } else {
            statusSlots[id] = next
            statusOrder.add(id)
        }
        if (statusOrder.size <= maxSlotEntries) return
        val iter = statusOrder.iterator()
        while (statusOrder.size > maxSlotEntries && iter.hasNext()) {
            val key = iter.next()
            if (key != id && key !in lru && statusSlots[key]?.pendingWindowStart == Long.MIN_VALUE) {
                iter.remove()
                statusSlots.remove(key)
            }
        }
    }

    fun markPending(channelIds: Set<String>, windowStartSec: Long, windowEndSec: Long, pending: Boolean) {
        for (id in channelIds) {
            val cur = statusSlots[id] ?: GuideSliceLoadStatus.IDLE
            val next = if (pending) {
                cur.copy(pendingWindowStart = windowStartSec, pendingWindowEnd = windowEndSec)
            } else if (cur.isPendingFor(windowStartSec, windowEndSec)) {
                cur.copy(pendingWindowStart = Long.MIN_VALUE, pendingWindowEnd = Long.MIN_VALUE)
            } else {
                cur
            }
            if (next != cur) setStatus(id, next)
        }
    }

    fun markFailed(channelIds: Set<String>, windowStartSec: Long, windowEndSec: Long, failed: Boolean) {
        for (id in channelIds) {
            val cur = statusSlots[id] ?: GuideSliceLoadStatus.IDLE
            val next = if (failed) {
                cur.copy(failedWindowStart = windowStartSec, failedWindowEnd = windowEndSec)
            } else if (cur.isFailedFor(windowStartSec, windowEndSec)) {
                cur.copy(failedWindowStart = Long.MIN_VALUE, failedWindowEnd = Long.MIN_VALUE)
            } else {
                cur
            }
            if (next != cur) setStatus(id, next)
        }
    }

    internal fun statusCountForTesting(): Int = statusSlots.size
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
        slots[channelId] = slice
        if (lru.size > maxEntries) {
            val oldest = lru.keys.first()
            lru.remove(oldest)
            slots.remove(oldest)
            // A replacement page may still be in flight for the evicted channel.
            if (statusSlots[oldest]?.pendingWindowStart == Long.MIN_VALUE) {
                setStatus(oldest, GuideSliceLoadStatus.IDLE)
            }
        }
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

@Composable
internal fun BindGuideTimelineFocusEffects(
    isProjectionReady: Boolean,
    state: MainUiState,
    viewModel: DialbirdStore,
    channels: List<ChannelEntity>,
    rowIndexById: Map<String, Int>,
    listState: LazyListState,
    spotlightState: GuideSpotlightFocusState,
    sliceCache: GuideWindowSliceCache,
    windowStep: MutableIntState,
    slotFloorSec: Long,
    slotCount: Int,
    windowStartSec: Long,
    windowEndSec: Long,
    activeProgramRestoreStart: Long?,
    modalRestoreTarget: GuideFocusRestoreTarget?,
    modalRestoreSeq: Int,
    activeModalRestoreState: MutableState<GuideFocusRestoreTarget?>,
    restoreChannelId: String?,
    fallbackFocusRequester: FocusRequester,
    channelRestoreRequester: FocusRequester,
    cellRestoreRequester: FocusRequester,
    edgeRestoreState: GuideEdgeRestoreState,
    edgeRestoreRequester: FocusRequester,
    rowJumpState: GuideRowJumpFocusState,
    rowJumpFocusRequester: FocusRequester,
    onTimeJump: (Int) -> Unit = { windowStep.intValue = it },
    onModalRestoreConsumed: () -> Unit,
) {
    // The target is set when opening a dialog. Only the dismissal sequence triggers a return.
    LaunchedEffect(modalRestoreSeq) {
        if (modalRestoreSeq > 0 && modalRestoreTarget != null) {
            activeModalRestoreState.value = modalRestoreTarget
        }
    }

    fun resolveReturnedProgramEndSec(channelId: String?, startSec: Long): Long? {
        if (channelId == null) return null
        return sliceCache.slot(channelId).value?.programs?.firstOrNull { it.startEpochSec == startSec }?.endEpochSec
            ?: state.epgByChannelId[channelId]?.firstOrNull { it.startEpochSec == startSec }?.endEpochSec
            ?: state.replayWindowProgramsByChannelId[channelId]?.firstOrNull { it.startEpochSec == startSec }?.endEpochSec
    }

    val activeModalRestore = activeModalRestoreState.value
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
                    activeModalRestoreState.value = null
                    onModalRestoreConsumed()
                } else {
                    viewModel.consumePendingDirectoryFocusRestore()
                }
            }
            return@LaunchedEffect
        }
        val restoreTime = retStart ?: retGapStart
        val currentStepOffset = windowStep.intValue
        val step = if (restoreTime != null) {
            val end = retStart?.let { resolveReturnedProgramEndSec(retChId, it) }
            guideRestoreStep(restoreTime, end, slotFloorSec, currentStepOffset, slotCount)
        } else currentStepOffset
        if (step != null && step != currentStepOffset) {
            onTimeJump(step)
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
                activeModalRestoreState.value = null
                onModalRestoreConsumed()
            } else {
                viewModel.consumePendingDirectoryFocusRestore()
            }
        } else {
            val filterFallback = runCatching { fallbackFocusRequester.requestFocus() }.getOrDefault(false)
            if (filterFallback) {
                if (modalTarget != null) {
                    activeModalRestoreState.value = null
                    onModalRestoreConsumed()
                } else {
                    viewModel.consumePendingDirectoryFocusRestore()
                }
            }
        }
    }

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
}
