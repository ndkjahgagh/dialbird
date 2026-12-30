package com.dialbird.app.ui.guide

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import com.dialbird.app.ui.theme.DialbirdShapeGuideCell
import com.dialbird.app.ui.theme.LocalDialbirdColors
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.sports.ChannelDirectoryPolicy
import com.dialbird.app.ui.DialbirdFavoriteStarGlyph
import com.dialbird.app.ui.isDpadDownKey
import com.dialbird.app.ui.isDpadLeftKey
import com.dialbird.app.ui.isDpadRightKey
import com.dialbird.app.ui.isDpadUpKey
import com.dialbird.app.ui.theme.ChannelBadgeOrLogo
import com.dialbird.app.ui.theme.CinemaTokens
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdDoubleRingCard
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextSubtle
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.ui.theme.formatEpochClock
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.CoroutineScope
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import java.util.Locale
import java.util.TimeZone

private const val GUIDE_MIN_TOUCH_CELL_WIDTH_DP: Float = 48f

private class CellFocusTracker {
    var lastFocusedCellKey: String? = null
    var lastFocusedCellMidSec: Long? = null

    fun record(key: String, midSec: Long) {
        lastFocusedCellKey = key
        lastFocusedCellMidSec = midSec
    }

    fun clear() {
        lastFocusedCellKey = null
        lastFocusedCellMidSec = null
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

/** Include even sub-minute airings omitted from the timeline's proportional cells. */
internal fun timelineListForSmallTargets(
    programs: List<EpgProgramEntity>, startSec: Long, endSec: Long, widthDp: Float,
): List<EpgProgramEntity> {
    val visible = programs.filter { it.startEpochSec < endSec && it.endEpochSec > startSec && it.endEpochSec > it.startEpochSec }
    val span = (endSec - startSec).coerceAtLeast(1)
    return visible.takeIf { items ->
        items.any {
            val duration = minOf(it.endEpochSec, endSec) - maxOf(it.startEpochSec, startSec)
            duration < 60L || duration * widthDp / span < GUIDE_MIN_TOUCH_CELL_WIDTH_DP
        }
    }.orEmpty()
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
internal fun TimelineChannelRowVirtualized(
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
        val preferred = with(density) {
            (titleLineHeight.toDp() * 2 + (if (isTallScript) 17.sp else 14.sp).toDp() + 24.dp).coerceAtLeast(((if (isTallScript) 72 else 66) * fontScale).dp)
        }
        // Keep the whole first touch target inside the measured viewport.
        fittedRowHeight?.let { preferred.coerceAtMost(it.coerceAtLeast(48.dp)) } ?: preferred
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
    // A standard TV row often fits two full lines, even with the inset and live progress bar.
    val fitsTwoLines = rowHeight >= with(density) { titleLineHeight.toDp() * 2 + 12.dp }
    val wrapProgramTitles = (!isTv || !compactGuide) && fitsTwoLines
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
            val programList = remember(programs, windowStartSec, windowEndSec, timelineWidthDp) {
                timelineListForSmallTargets(programs, windowStartSec, windowEndSec, timelineWidthDp)
            }
            // Short listings need a full touch target. Options also remain available via
            // the card's labeled accessibility action, long press and secondary click.
            val actionWidth = GUIDE_MIN_TOUCH_CELL_WIDTH_DP.dp
            val widthAfterList = channelColWidth - if (programList.isNotEmpty()) actionWidth else 0.dp
            val minCardWidth = 16.dp + with(density) { 80.sp.toDp().coerceAtLeast(80.dp) }
            val inlineOptions = showOptions && widthAfterList >= minCardWidth + actionWidth
            val cardWidth = widthAfterList - if (inlineOptions) actionWidth else 0.dp
            val logoSize = if (isTv) 30.dp else 34.dp
            val showLogo = pan == null && cardWidth >= minCardWidth + logoSize + 8.dp
            val qualityBadgeLabel = if (channel.heightPx > 0) remember(channel.heightPx, channel.title, channel.tvgName) {
                ChannelDirectoryPolicy.formatChannelHint(channel.heightPx, channel.title, channel.tvgName)
            } else null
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
                    .guideChannelState(isFavorite, isPreviewing)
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
                    if (showLogo) ChannelBadgeOrLogo(channel = channel, size = logoSize)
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
                                maxLines = if (pan != null && fitsTwoLines) 2 else 1,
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
            if (programList.isNotEmpty()) {
                val listDescription = stringResource(Res.string.nav_guide_short) + " · " + channel.title
                // The outline is inset, but the entire allocated 48 dp belongs to the action.
                val palette = LocalDialbirdColors.current
                var listFocused by remember { mutableStateOf(false) }
                val ink = if (listFocused) palette.textPrimary else palette.accentText
                Canvas(
                    modifier = Modifier.width(actionWidth).fillMaxHeight()
                        .semantics { contentDescription = listDescription }
                        .onFocusChanged {
                            listFocused = it.isFocused
                            if (it.isFocused) onFocusItem(null, null, null, null, GuideGapState.NONE)
                        }
                        .onPreviewKeyEvent { event ->
                            if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                            when {
                                event.isDpadUpKey() -> if (rowIndex > 0) onVerticalStepRow(-1, true) else onNavigateAboveTopRow()
                                event.isDpadDownKey() && rowIndex < totalRows - 1 -> onVerticalStepRow(1, true)
                                else -> false
                            }
                        }
                        .clip(DialbirdShapeGuideCell)
                        .clickable(role = Role.Button) { onOpenGroupedPrograms(programList) }
                        .padding(CinemaTokens.CardRingPadding)
                        .background(if (listFocused) palette.cardFocused else palette.card, DialbirdShapeGuideCell)
                        .border(
                            if (listFocused) CinemaTokens.FocusWidthTv else CinemaTokens.BorderWidthHairline,
                            if (listFocused) palette.focusRing else palette.cardDivider,
                            DialbirdShapeGuideCell,
                        ),
                ) {
                    val unit = minOf(size.minDimension / 6f, 4.dp.toPx())
                    for (line in -1..1) {
                        val y = center.y + line * unit * 1.5f
                        drawLine(ink, Offset(center.x - unit * 2.5f, y), Offset(center.x + unit * 2.5f, y), unit / 2f)
                    }
                }
            }
            if (inlineOptions) {
                val optionsDesc = stringResource(Res.string.a11y_channel_options_for, channel.title)
                DialbirdActionPill(
                    label = "⋮",
                    maxLines = 1,
                    contentDescription = optionsDesc,
                    modifier = Modifier.width(actionWidth),
                    onClick = { onLongClickChannel(GuideFocusOriginType.CHANNEL, null, null) },
                )
            }
        }

        // Exact absolute-positioned timeline Layout aligned strictly to header columns & now-line (U-G1)
        val spanSec = (windowEndSec - windowStartSec).coerceAtLeast(1L).toDouble()
        val cellFocusTracker = remember { CellFocusTracker() }
        val cellReplacementRequester = remember { FocusRequester() }
        val latestCells by rememberUpdatedState(cells)
        val transferCellIdx = remember(
            cells,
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
                    lostCellKey = cellFocusTracker.lastFocusedCellKey,
                    lostCellMidSec = cellFocusTracker.lastFocusedCellMidSec,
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
                .then(if (pan != null) Modifier.followTimeline(pan, gridWidth) else Modifier)
                .onFocusChanged { focusState ->
                    if (!focusState.hasFocus) {
                        restoredChildStart = null
                        val activeKey = cellFocusTracker.lastFocusedCellKey
                        if (activeKey != null && latestCells.any { it.key == activeKey }) {
                            cellFocusTracker.clear()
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
                        val rangeStart = cell.program?.startEpochSec ?: cell.startSec
                        val rangeEnd = cell.program?.endEpochSec ?: cell.endSec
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
                            labelModifier = if (pan != null) {
                                val fraction = ((cell.startSec - windowStartSec) / spanSec).coerceIn(0.0, 1.0)
                                Modifier.visibleTimelineLabel(pan, gridWidth, fraction)
                            } else Modifier,
                            wrapTitle = wrapProgramTitles && (
                                gridWidth.value * (cell.endSec - cell.startSec) / spanSec >= 126 * fontScale ||
                                    cell.title.split(' ').all { it.length <= 7 }
                                ),
                            showTimeLeft = designedGrid && !compactGuide && rowHeight >= 52.dp,
                            inspectorFocus = inspectorFocus,
                            title = if (isContinuedFromEarlier) {
                                if (isRtl) "\u200F▸\uFE0E\u00A0" + LocaleFormatters.bidiWrap(cell.title, true)
                                else "\u200E◂\uFE0E\u00A0\u2068${cell.title}\u2069"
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
                            gapState = cell.gapState,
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
                                cellFocusTracker.record(cell.key, cellMidSec)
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
            val count = measurables.size
            val placeables = arrayOfNulls<Placeable>(count)
            val xStarts = IntArray(count)
            var placed = 0
            for (i in 0 until count) {
                val cell = cells.getOrNull(i) ?: continue
                val startFrac = ((cell.startSec - windowStartSec).toDouble() / spanSec).coerceIn(0.0, 1.0)
                val endFrac = ((cell.endSec - windowStartSec).toDouble() / spanSec).coerceIn(startFrac, 1.0)
                val xStart = timelineCellStart(startFrac, totalW)
                val xEnd = timelinePixel(endFrac, totalW)
                val cellW = (xEnd - xStart).coerceAtLeast(1)
                placeables[placed] = measurables[i].measure(Constraints.fixed(cellW, totalH))
                xStarts[placed] = xStart
                placed++
            }
            layout(totalW, totalH) {
                for (i in 0 until placed) {
                    placeables[i]?.placeRelative(xStarts[i], 0)
                }
            }
        }
    }
}
