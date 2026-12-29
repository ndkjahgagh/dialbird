package com.dialbird.app.ui.guide

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.data.ingest.GuideHealthStore
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.DialbirdReplayGlyph
import com.dialbird.app.ui.collectAsStateMultiplatform
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdDoubleRingCard
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.ui.theme.formatEpochClock
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import org.jetbrains.compose.resources.stringResource
import java.time.ZoneId
import java.util.Locale
import java.util.TimeZone

private data class GuideDayJumpOption(
    val dayDelta: Int,
    val step: Int,
    val label: String,
)

@Composable
internal fun GuideTimelineSpotlightSection(
    state: MainUiState,
    viewModel: DialbirdStore,
    channels: List<ChannelEntity>,
    rowIndexById: Map<String, Int>,
    spotlightState: GuideSpotlightFocusState,
    lazySliceSlot: (String) -> State<LoadedGuideSlice?>,
    nowSecState: State<Long>,
    activeTimeZone: TimeZone,
    activeLocale: Locale,
    isRtl: Boolean,
    isPhoneCompact: Boolean,
    compactGuide: Boolean,
    previewEnabled: Boolean,
    showPinnedSpotlight: Boolean,
    allowCatchup: Boolean,
    canMutate: Boolean,
    spotlightActionFocusRequester: FocusRequester?,
    onNavigateUp: () -> Boolean,
    onNavigateDown: () -> Boolean,
    onRecordProgram: ((ChannelEntity, EpgProgramEntity) -> Unit)?,
    onToggleReminder: ((ChannelEntity, EpgProgramEntity, ReminderEntity?) -> Unit)?,
    onToggleFavorite: (ChannelEntity) -> Unit,
    onOpenProgramDetail: (ChannelEntity, EpgProgramEntity) -> Unit,
) {
    var failedPreviewChannelId by remember { mutableStateOf<String?>(null) }
    var userStoppedPreviewChannelId by remember { mutableStateOf<String?>(null) }
    var lastObservedPreviewChannelId by remember { mutableStateOf(state.guidePreviewChannelId) }

    fun channelById(id: String) = rowIndexById[id]?.let(channels::get)

    // Spotlight Banner + Preview-in-Guide (slot 0 state isolated inside GuideSpotlightBanner leaf).
    // Stale-preview cleanup lives in TvGuideScreen gated on isProjectionReady so transient empty
    // or stale projections during catalog refreshes never kill an active preview (NEW-013).
    val activePreview = state.guidePreviewChannelId?.let(::channelById)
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
            flowOf(null)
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
    val reservePreviewFrame = GuideAutoPreviewPolicy.shouldPinSpotlightHeaderPermanently(
        isPhoneCompact = isPhoneCompact,
        previewInGuideEnabled = previewEnabled,
        autoPreviewOnScrollEnabled = state.autoPreviewInGuide,
        isCastActive = state.cast.isConnectingOrConnected,
    ) || (previewAllowed && state.guidePreviewChannelId != null)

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
            onOpenProgramDetail = onOpenProgramDetail,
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
            onNavigateUp = onNavigateUp,
            onNavigateDown = onNavigateDown,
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
}

@Composable
internal fun GuideDateJumpControls(
    state: MainUiState,
    windowStepOffset: Int,
    slotFloorSec: Long,
    windowStartSec: Long,
    guideZoneId: ZoneId,
    activeLocale: Locale,
    activeDayDateLabel: String,
    showDateJump: Boolean,
    useDialog: Boolean,
    atTimelineStart: State<Boolean>,
    onSetWindowStepOffset: (Int) -> Unit,
    onCloseDateJump: () -> Unit,
) {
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
    val nowFocus = remember { FocusRequester() }
    val dateControls: @Composable () -> Unit = {
        // Compose Now even if earlier days fill the first viewport at large text.
        val days = remember { LazyListState(if (useDialog) dayJumps.indexOfFirst { it.dayDelta == 0 } else 0) }
        LazyRow(
            state = days,
            modifier = Modifier.fillMaxWidth().focusGroup().selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            items(dayJumps, key = { "day_${it.dayDelta}" }, contentType = { "day" }) { jump ->
                DialbirdActionPill(
                    label = jump.label,
                    focusRequester = if (jump.dayDelta == 0) nowFocus else null,
                    selected = (jump.dayDelta != 0 || atTimelineStart.value) && GuideTimeGrid.isDayJumpSelected(
                        dayDelta = jump.dayDelta,
                        windowStepOffset = windowStepOffset,
                        slotFloorSec = slotFloorSec,
                        windowStartSec = windowStartSec,
                        zone = guideZoneId,
                    ),
                    selectable = true,
                    accentTint = DialbirdGold,
                    maxLines = 1,
                    onClick = { onSetWindowStepOffset(jump.step); if (useDialog) onCloseDateJump() },
                )
            }
            item(key = "div_time_step", contentType = "div_time_step") {
                Spacer(Modifier.width(1.dp).height(22.dp).background(DialbirdCardDivider))
            }
            item(key = "time_minus_2h", contentType = "step") {
                DialbirdActionPill(
                    label = stringResource(Res.string.guide_time_jump_minus_2h),
                    contentDescription = earlier2hDesc,
                    maxLines = 1,
                ) { onSetWindowStepOffset((windowStepOffset - 4).coerceAtLeast(MIN_GUIDE_STEP_OFFSET)); if (useDialog) onCloseDateJump() }
            }
            item(key = "time_plus_2h", contentType = "step") {
                DialbirdActionPill(
                    label = stringResource(Res.string.guide_time_jump_plus_2h),
                    contentDescription = later2hDesc,
                    maxLines = 1,
                ) { onSetWindowStepOffset((windowStepOffset + 4).coerceAtMost(MAX_GUIDE_STEP_OFFSET)); if (useDialog) onCloseDateJump() }
            }
            if (activeDayDateLabel.isNotEmpty()) {
                item(key = "active_day_label", contentType = "active_day_label") {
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
    if (!useDialog) {
        dateControls()
    } else if (showDateJump) {
        AdaptiveDialogScaffold(
            title = stringResource(Res.string.guide_date_time),
            onDismissRequest = onCloseDateJump,
            maxWidth = 620.dp,
            initialFocusRequester = nowFocus,
        ) {
            dateControls()
        }
    }
}

// A horizontally scrolling child is still measured at least as wide as its viewport.
// Use that same width for programme bounds, header ticks and the canvas playhead.
internal fun guideTimelineWidth(available: Dp, channelColumn: Dp, slots: Int, labelScale: Float = 1f): Dp =
    maxOf((104.dp + 48.dp * (labelScale - 1f)) * slots, available - channelColumn)

// Round each elapsed-time boundary once. A Row distributes spare pixels in a different
// order, which puts the time scale and its programme cells on different boundaries.
internal fun timelinePixel(fraction: Double, width: Int): Int =
    (fraction.coerceIn(0.0, 1.0) * width).roundToInt()

internal fun timelineCellStart(fraction: Double, width: Int): Int =
    timelinePixel(fraction, width).coerceAtMost((width - 1).coerceAtLeast(0))

@Composable
internal fun TimelineHeaderSlots(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Layout(modifier = modifier, content = content) { children, constraints ->
        val width = constraints.maxWidth
        fun edge(i: Int) = timelinePixel(i.toDouble() / children.size, width)
        val slots = children.mapIndexed { index, child ->
            val slotWidth = edge(index + 1) - edge(index)
            child.measure(constraints.copy(minWidth = slotWidth, maxWidth = slotWidth))
        }
        val height = slots.maxOfOrNull { it.height } ?: constraints.minHeight
        layout(width, height) {
            slots.forEachIndexed { index, slot -> slot.placeRelative(edge(index), 0) }
        }
    }
}

@Composable
internal fun GuideTimeHeaderRow(
    channelColWidth: Dp,
    slotCount: Int,
    windowStartSec: Long,
    windowEndSec: Long,
    slotFloorSec: Long,
    nowSecState: State<Long>,
    activeTimeZone: TimeZone,
    use24HourTime: Boolean,
    activeLocale: Locale,
    isTvDevice: Boolean,
    isPhoneCompact: Boolean,
    isRtl: Boolean,
    pan: ScrollState,
    gridWidth: Dp,
    activeDayDateLabel: String,
) {
    // Virtualized Time Header Row with dedicated playhead cap track below time labels (P1-G08)
    val palette = LocalDialbirdColors.current
    val currentSlotDesc = stringResource(Res.string.a11y_current_time_slot)
    val headerNowAccent = palette.accent
    val headerPlayheadColor = palette.focusRing
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(GuideTimeHeaderShape)
            .background(palette.canvas),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier.width(channelColWidth).padding(horizontal = 12.dp, vertical = if (isTvDevice || isPhoneCompact) 2.dp else 6.dp),
            ) {
                // On TV the date controls close after a jump, so the header has to say which day is shown.
                val shownDay = activeDayDateLabel.takeIf { isTvDevice && it.isNotEmpty() }
                Text(
                    text = shownDay ?: stringResource(Res.string.guide_column_channel),
                    color = if (shownDay != null) DialbirdAccentText else DialbirdTextMuted,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            TimelineHeaderSlots(
                modifier = Modifier
                    .weight(1f)
                    .then(if (isPhoneCompact) Modifier.horizontalScroll(pan).width(gridWidth) else Modifier),
            ) {
                for (i in 0 until slotCount) {
                    val slotSec = windowStartSec + i * 1800L
                    val isNowSlot = slotSec == slotFloorSec
                    Box(
                        modifier = Modifier
                            .padding(horizontal = 8.dp, vertical = if (isTvDevice || isPhoneCompact) 2.dp else 6.dp),
                    ) {
                        Text(
                            text = formatEpochClock(slotSec, activeTimeZone, use24HourTime, activeLocale),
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
                    .then(if (isPhoneCompact) Modifier.followTimeline(pan, gridWidth) else Modifier)
                    .drawBehind {
                        if (slotFloorSec in windowStartSec until windowEndSec) {
                            val count = slotCount.coerceAtLeast(1)
                            val nowSlotIdx = ((slotFloorSec - windowStartSec) / 1800L).toInt().coerceIn(0, count - 1)
                            val left = timelinePixel(nowSlotIdx.toDouble() / count, size.width.toInt())
                            val right = timelinePixel((nowSlotIdx + 1).toDouble() / count, size.width.toInt())
                            val barLeft = if (isRtl) size.width - right else left.toFloat()
                            val barH = 2.5.dp.toPx()
                            drawRect(headerNowAccent, Offset(barLeft, size.height - barH), Size((right - left).toFloat(), barH))

                            val frac = (nowSecState.value - windowStartSec).toDouble() / (windowEndSec - windowStartSec)
                            val tick = timelinePixel(frac, size.width.toInt())
                            val tickX = if (isRtl) size.width - tick else tick.toFloat()
                            val capRadius = minOf(3.5.dp.toPx(), size.width / 2f)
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
                                center = Offset(tickX.coerceIn(capRadius, size.width - capRadius), capCenterY.coerceAtLeast(capRadius)),
                            )
                        }
                    },
            )
        }
    }
}

@Composable
internal fun GuideNowPlayheadOverlay(
    slotFloorSec: Long,
    windowStartSec: Long,
    windowEndSec: Long,
    nowSecState: State<Long>,
    channelColWidth: Dp,
    isPhoneCompact: Boolean,
    gridWidth: Dp,
    pan: ScrollState,
    isRtl: Boolean,
    listState: LazyListState,
) {
    // Isolated Current-Time Playhead Canvas rendered BEHIND opaque program cells
    // so it guides the eye through row gutters without cutting through program titles.
    if (slotFloorSec !in windowStartSec until windowEndSec) return
    val palette = LocalDialbirdColors.current
    val nowLineColor = palette.focusRing.copy(alpha = 0.72f)
    Canvas(modifier = Modifier.fillMaxSize()) {
        val frac = (nowSecState.value - windowStartSec).toDouble() / (windowEndSec - windowStartSec)
        val colPx = channelColWidth.roundToPx().toFloat()
        val viewport = (size.width - colPx).toInt().coerceAtLeast(1)
        val timelinePx = if (isPhoneCompact) maxOf(gridWidth.roundToPx(), viewport) else viewport
        val offset = timelinePixel(frac, timelinePx) - if (isPhoneCompact) pan.value else 0
        val x = if (isRtl) size.width - colPx - offset else colPx + offset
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

@Composable
internal fun GuideGroupedProgramsDialog(
    channel: ChannelEntity,
    programs: List<EpgProgramEntity>,
    nowSecState: State<Long>,
    activeTimeZone: TimeZone,
    use24HourTime: Boolean,
    activeLocale: Locale,
    isRtl: Boolean,
    allowCatchup: Boolean,
    catchupCapableSourceIds: Set<String>,
    onDismiss: () -> Unit,
    onOpenProgramDetail: (ChannelEntity, EpgProgramEntity, FocusRequester?) -> Unit,
) {
    val palette = LocalDialbirdColors.current
    val first = remember { FocusRequester() }
    AdaptiveDialogScaffold(
        title = channel.title,
        onDismissRequest = onDismiss,
        maxWidth = 500.dp,
        initialFocusRequester = first.takeIf { programs.isNotEmpty() },
        autoFocusCloseOnTv = programs.isEmpty(),
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(
                count = programs.size,
                key = { index ->
                    val p = programs[index]
                    "${channel.channelId}:${p.startEpochSec}:${p.endEpochSec}:$index"
                },
                contentType = { "grouped_program" },
            ) { index ->
                val prog = programs[index]
                val curNow = nowSecState.value
                val isLive = curNow in prog.startEpochSec until prog.endEpochSec
                val syntheticEligible = isProgramSyntheticCatchupEligible(channel, prog, curNow, catchupCapableSourceIds)
                val eligibility = resolveGuideProgramReplayEligibility(channel, prog, curNow, allowCatchup, syntheticEligible)
                val canReplay = eligibility == GuideProgramReplayEligibility.DIRECT || eligibility == GuideProgramReplayEligibility.SYNTHETIC
                val range = remember(prog.startEpochSec, prog.endEpochSec, activeTimeZone, use24HourTime, activeLocale, isRtl) {
                    LocaleFormatters.bidiWrap(
                        "${formatEpochClock(prog.startEpochSec, activeTimeZone, use24HourTime, activeLocale)} – ${formatEpochClock(prog.endEpochSec, activeTimeZone, use24HourTime, activeLocale)}",
                        isRtl,
                    )
                }
                DialbirdDoubleRingCard(
                    modifier = Modifier.fillMaxWidth().then(if (index == 0) Modifier.focusRequester(first) else Modifier),
                    onClick = {
                        onDismiss()
                        onOpenProgramDetail(channel, prog, null)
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
                                text = prog.title.ifBlank { channel.title },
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

@Composable
internal fun GuideInspectedGapDialog(
    channel: ChannelEntity,
    gapStartSec: Long,
    gapEndSec: Long,
    gapState: GuideGapState,
    activeTimeZone: TimeZone,
    use24HourTime: Boolean,
    activeLocale: Locale,
    isRtl: Boolean,
    onDismiss: () -> Unit,
    onOpenLive: (ChannelEntity) -> Unit,
) {
    val palette = LocalDialbirdColors.current
    val stateLabel = when (gapState) {
        GuideGapState.LOADING -> stringResource(Res.string.common_loading)
        GuideGapState.UNAVAILABLE -> stringResource(Res.string.guide_schedule_unavailable)
        else -> stringResource(Res.string.guide_no_schedule_info)
    }
    val range = LocaleFormatters.bidiWrap(
        "${formatEpochClock(gapStartSec, activeTimeZone, use24HourTime, activeLocale)} – ${formatEpochClock(gapEndSec, activeTimeZone, use24HourTime, activeLocale)}",
        isRtl,
    )
    val tune = remember { FocusRequester() }
    AdaptiveDialogScaffold(
        title = stateLabel,
        onDismissRequest = onDismiss,
        maxWidth = 440.dp,
        initialFocusRequester = tune,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(channel.title, color = DialbirdAccentText, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            Text(range, color = DialbirdTextMuted, style = TabularTextStyle, fontSize = 13.sp)
            DialbirdActionPill(
                label = stringResource(Res.string.guide_tune_live),
                focusRequester = tune,
                selected = true,
                accentTint = palette.accent,
                onClick = {
                    onDismiss()
                    onOpenLive(channel)
                },
            )
        }
    }
}
