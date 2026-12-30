package com.dialbird.app.ui.guide

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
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
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.player.VerifiedStreamStatsFormatter
import com.dialbird.app.ui.isChannelDownKey
import com.dialbird.app.ui.isChannelUpKey
import com.dialbird.app.ui.isMediaFastForwardKey
import com.dialbird.app.ui.isMediaRewindKey
import com.dialbird.app.ui.isPageDownKey
import com.dialbird.app.ui.isPageUpKey
import com.dialbird.app.ui.theme.DialbirdTextSubtle
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import org.jetbrains.compose.resources.stringResource
import java.util.Locale
import java.util.TimeZone

private const val GUIDE_HOVER_DWELL_MS: Long = 250L

/** Keep the full schedule and its sort out of the replay clock's update path. */
@Composable
internal fun rememberTimelinePrograms(
    rawPrograms: List<EpgProgramEntity>,
    windowStartSec: Long,
    windowEndSec: Long,
    channel: ChannelEntity,
    replaysOnly: Boolean,
    allowCatchup: Boolean,
    nowSec: State<Long>,
): List<EpgProgramEntity> {
    val inWindow = remember(rawPrograms, windowStartSec, windowEndSec) {
        var needsSort = false
        var lastStart = Long.MIN_VALUE
        val visible = ArrayList<EpgProgramEntity>()
        for (program in rawPrograms) {
            if (program.endEpochSec <= windowStartSec || program.startEpochSec >= windowEndSec) continue
            if (program.startEpochSec < lastStart) needsSort = true
            lastStart = program.startEpochSec
            visible.add(program)
        }
        if (needsSort) visible.sortBy { it.startEpochSec }
        visible
    }
    if (!replaysOnly) return inWindow
    if (!allowCatchup || !channel.hasCatchup || inWindow.isEmpty()) return emptyList()
    // A provider refresh can change the replay window without changing the channel ID.
    return remember(inWindow, channel, nowSec) {
        derivedStateOf(structuralEqualityPolicy()) {
            val now = nowSec.value
            inWindow.filter { StreamUrlResolver.isCatchupAvailable(channel, it, now) }
        }
    }.value
}

@Composable
private fun GuideHoverDwellEffect(spotlightState: GuideSpotlightFocusState) {
    LaunchedEffect(spotlightState) {
        snapshotFlow { spotlightState.pendingHover }.collectLatest { candidate ->
            if (candidate == null) return@collectLatest
            delay(GUIDE_HOVER_DWELL_MS)
            spotlightState.hoverChannelId = candidate.channelId
            spotlightState.hoverProgramStart = candidate.programStartSec
            spotlightState.hoverGapStartSec = candidate.gapStartSec
            spotlightState.hoverGapEndSec = candidate.gapEndSec
            spotlightState.hoverGapState = candidate.gapState
        }
    }
}

internal fun guideVisibleSlots(width: Dp, fontScale: Float): Int {
    // Leave room for the full time, including a localized AM/PM marker.
    val labelWidth = 96.dp + 60.dp * (fontScale.coerceIn(1f, 2.5f) - 1f)
    return (width / labelWidth).toInt().coerceIn(2, 6)
}

internal class GuideGridDialogs {
    var group by mutableStateOf<Pair<ChannelEntity, List<EpgProgramEntity>>?>(null)
    var gap by mutableStateOf<Triple<ChannelEntity, Long, Pair<Long, GuideGapState>>?>(null)
    val isOpen: Boolean get() = group != null || gap != null
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun VirtualizedTimelineEpgView(
    dialogs: GuideGridDialogs,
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
    gridEntryFocusRequester: FocusRequester,
    fallbackFocusRequester: FocusRequester,
    filterBarFocusRequester: FocusRequester? = null,
    healthBannerFocusRequester: FocusRequester? = null,
    spotlightActionFocusRequester: FocusRequester? = null,
    modalRestoreTarget: GuideFocusRestoreTarget? = null,
    modalRestoreSeq: Int = 0,
    onModalRestoreConsumed: () -> Unit = {},
    showTvOptionsHint: Boolean = state.isTvDevice,
    windowStep: MutableIntState,
    pan: ScrollState,
    onTimeJump: (Int) -> Unit,
    shortWindow: Boolean,
    showDateJump: Boolean,
    onCloseDateJump: () -> Unit,
    onOpenLive: (ChannelEntity) -> Unit,
    onOpenProgramDetail: (ChannelEntity, EpgProgramEntity, FocusRequester?) -> Unit,
    onChannelLongClick: (ChannelEntity, GuideFocusOriginType, Long?, Long?) -> Unit,
    onToggleFavorite: (ChannelEntity) -> Unit,
) = BoxWithConstraints(Modifier.fillMaxSize()) {
    // Keep time labels readable as the navigation rail and window width change.
    var windowStepOffset by windowStep
    val currentOnTimeJump by rememberUpdatedState(onTimeJump)
    val previewEnabled = state.previewInGuide && !compactGuide && !state.singlePlayer.isSinglePlayerOpen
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
    val labelScale = if (isPhoneCompact) LocalDensity.current.fontScale.coerceIn(1f, 2f) else 1f
    val channelColWidth = if (isPhoneCompact) {
        val maxChannelWidth = 160.dp + 48.dp * (labelScale - 1f)
        (maxWidth * 0.4f).coerceIn(144.dp, maxChannelWidth)
    } else {
        (maxWidth * 0.26f).coerceIn(148.dp, if (maxWidth >= 1100.dp) 264.dp else 208.dp)
    }
    val slotCount = if (isPhoneCompact) 6 else guideVisibleSlots(maxWidth - channelColWidth, LocalDensity.current.fontScale)
    val gridWidth = guideTimelineWidth(maxWidth, channelColWidth, slotCount, labelScale)
    // Only the Now pill needs to observe the edge. Reading the value here would
    // invalidate the entire lazy grid on both departure and return.
    val atTimelineStart = remember(pan, isPhoneCompact) {
        derivedStateOf { !isPhoneCompact || pan.value == 0 }
    }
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
    var lastSyncedPreviewId by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(channels, targetChannelId, state.guidePreviewChannelId) {
        val currentId = spotlightState.focusedChannelId
        val previewId = state.guidePreviewChannelId
        val previewInRows = previewId != null && previewId in rowIndexById
        val previewChanged = previewInRows && previewId != lastSyncedPreviewId
        if (previewId == null || previewInRows) {
            lastSyncedPreviewId = previewId
        }
        if (previewChanged || currentId == null || currentId !in rowIndexById) {
            val row = if (previewChanged) rowIndexById.getValue(previewId) else seedRow()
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
            currentOnTimeJump((-2).coerceIn(MIN_GUIDE_STEP_OFFSET, MAX_GUIDE_STEP_OFFSET))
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

    val channelRestoreRequester = remember { FocusRequester() }
    val allowCatchup = !(state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays)
    val canMutate = !state.isMutationRestricted
    val timelineWidthDp = if (isPhoneCompact) gridWidth.value else (maxWidth - channelColWidth).value.coerceAtLeast(1f)
    val compactFontScale = LocalDensity.current.fontScale.coerceIn(1f, 2.5f)
    GuideHoverDwellEffect(spotlightState = spotlightState)
    val lazySliceSlot: (String) -> State<LoadedGuideSlice?> = remember(sliceCache) {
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
    val activeLocale = rememberActiveDialbirdLocale()
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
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

    val gridFocusBands = remember(healthBannerFocusRequester != null, showPinnedSpotlight) {
        resolveGuideVerticalFocusBands(
            hasFocusableHealthBanner = healthBannerFocusRequester != null,
            isSpotlightVisible = showPinnedSpotlight,
        )
    }
    val focusGridBand: (GuideFocusBand) -> Boolean = { band ->
        when (band) {
            GuideFocusBand.FILTER_BAR -> filterBarFocusRequester != null &&
                runCatching { filterBarFocusRequester.requestFocus() }.getOrDefault(false)
            GuideFocusBand.HEALTH_BANNER -> healthBannerFocusRequester != null &&
                runCatching { healthBannerFocusRequester.requestFocus() }.getOrDefault(false)
            GuideFocusBand.SPOTLIGHT -> spotlightActionFocusRequester != null &&
                runCatching { spotlightActionFocusRequester.requestFocus() }.getOrDefault(false)
            GuideFocusBand.GRID -> runCatching { gridEntryFocusRequester.requestFocus() }.getOrDefault(false) ||
                runCatching { targetFocusRequester.requestFocus() }.getOrDefault(false) ||
                runCatching { channelRestoreRequester.requestFocus() }.getOrDefault(false)
        }
    }

    // Keep row hit targets fixed when the hovered show's subtitle or description changes.
    val preferredSpotlight = when {
        !showPinnedSpotlight -> 34.dp
        tightTvGrid -> 120.dp
        else -> 158.dp
    } * compactFontScale
    val wideWindow = maxWidth >= 1180.dp
    val gridReserve = if (tightTvGrid) 84.dp + 58.dp * compactFontScale else 216.dp * compactFontScale
    val spotlightLimit = (maxHeight - gridReserve).coerceIn(0.dp, maxHeight * 0.46f)
    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(if (tightTvGrid || shortWindow) 3.dp else 8.dp)) {
        val navigateFromSpotlightUp: () -> Boolean = {
            focusAdjacentGuideBand(gridFocusBands, GuideFocusBand.SPOTLIGHT, -1, focusGridBand)
        }
        val navigateFromSpotlightDown: () -> Boolean = {
            focusAdjacentGuideBand(gridFocusBands, GuideFocusBand.SPOTLIGHT, +1, focusGridBand)
        }
        val activeDayDateLabel = remember(windowStepOffset, windowStartSec, guideZoneId, activeLocale) {
            if (windowStepOffset == 0) {
                ""
            } else {
                LocaleFormatters.formatDayDate(windowStartSec * 1000L, guideZoneId, activeLocale)
            }
        }
        val dates: @Composable () -> Unit = {
            GuideDateJumpControls(
                state = state,
                windowStepOffset = windowStepOffset,
                slotFloorSec = slotFloorSec,
                windowStartSec = windowStartSec,
                guideZoneId = guideZoneId,
                activeLocale = activeLocale,
                activeDayDateLabel = activeDayDateLabel,
                showDateJump = showDateJump,
                useDialog = state.isTvDevice || shortWindow,
                atTimelineStart = atTimelineStart,
                onSetWindowStepOffset = onTimeJump,
                onCloseDateJump = onCloseDateJump,
            )
        }
        val spotlight: @Composable () -> Unit = {
            if (!shortWindow && (showPinnedSpotlight || (compactGuide && !isPhoneCompact))) {
                // Keep the header and a channel row available even with long descriptions or large fonts.
                Box(
                    Modifier.then(
                        if (showPinnedSpotlight) Modifier.height(preferredSpotlight.coerceAtMost(spotlightLimit))
                        else Modifier.heightIn(max = spotlightLimit)
                    ).verticalScroll(rememberScrollState())
                ) {
                    GuideTimelineSpotlightSection(
                        state = state,
                        viewModel = viewModel,
                        channels = channels,
                        rowIndexById = rowIndexById,
                        spotlightState = spotlightState,
                        lazySliceSlot = lazySliceSlot,
                        nowSecState = nowSecState,
                        activeTimeZone = activeTimeZone,
                        activeLocale = activeLocale,
                        isRtl = isRtl,
                        isPhoneCompact = isPhoneCompact,
                        compactGuide = compactGuide,
                        previewEnabled = previewEnabled,
                        showPinnedSpotlight = showPinnedSpotlight,
                        allowCatchup = allowCatchup,
                        canMutate = canMutate,
                        spotlightActionFocusRequester = spotlightActionFocusRequester,
                        onNavigateUp = navigateFromSpotlightUp,
                        onNavigateDown = navigateFromSpotlightDown,
                        onRecordProgram = onRecordProgram,
                        onToggleReminder = onToggleReminder,
                        onToggleFavorite = onToggleFavorite,
                        onOpenProgramDetail = { ch, prog -> onOpenProgramDetail(ch, prog, null) },
                    )
                }
            }

        }
        if (wideWindow && !state.isTvDevice && !shortWindow && showPinnedSpotlight &&
            !previewEnabled && LocalDensity.current.fontScale <= 1.2f
        ) {
            androidx.compose.foundation.layout.Row(
                horizontalArrangement = Arrangement.spacedBy(18.dp),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1.3f)) { spotlight() }
                Box(Modifier.weight(1f)) { dates() }
            }
        } else {
            spotlight()
            dates()
        }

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
        GuideTimeHeaderRow(
            channelColWidth = channelColWidth,
            slotCount = slotCount,
            windowStartSec = windowStartSec,
            windowEndSec = windowEndSec,
            slotFloorSec = slotFloorSec,
            nowSecState = nowSecState,
            activeTimeZone = activeTimeZone,
            use24HourTime = state.use24HourTime,
            activeLocale = activeLocale,
            isTvDevice = state.isTvDevice,
            isPhoneCompact = isPhoneCompact,
            isRtl = isRtl,
            pan = pan,
            gridWidth = gridWidth,
            activeDayDateLabel = activeDayDateLabel,
        )

        // Virtualized Channel + Program Grid with isolated Now Line overlay
        val activeModalRestoreState = remember { mutableStateOf<GuideFocusRestoreTarget?>(null) }
        val activeModalRestore = activeModalRestoreState.value
        // targetChannelId may already have fallen back to the first visible channel. Never
        // attach a returned airing to that unrelated row when its original channel disappeared.
        val restoreChannelId = when {
            activeModalRestore != null -> activeModalRestore.channelId
            activeProgramRestoreStart != null -> state.lastReturnedChannelId
            else -> targetChannelId
        }
        // The normal requester can still be attached to the channel card while the lazy
        // row is being recomposed. Only the requested airing or gap gets this requester.
        val cellRestoreRequester = remember(restoreChannelId, activeProgramRestoreStart, activeModalRestore) {
            FocusRequester()
        }
        val edgeRestoreState = remember { GuideEdgeRestoreState() }
        val rowJumpState = remember { GuideRowJumpFocusState() }
        val edgeRestoreRequester = remember { FocusRequester() }
        val rowJumpFocusRequester = remember { FocusRequester() }
        BindGuideTimelineFocusEffects(
            isProjectionReady = isProjectionReady,
            state = state,
            viewModel = viewModel,
            channels = channels,
            rowIndexById = rowIndexById,
            listState = listState,
            spotlightState = spotlightState,
            sliceCache = sliceCache,
            windowStep = windowStep,
            slotFloorSec = slotFloorSec,
            slotCount = slotCount,
            windowStartSec = windowStartSec,
            windowEndSec = windowEndSec,
            activeProgramRestoreStart = activeProgramRestoreStart,
            modalRestoreTarget = modalRestoreTarget,
            modalRestoreSeq = modalRestoreSeq,
            activeModalRestoreState = activeModalRestoreState,
            restoreChannelId = restoreChannelId,
            fallbackFocusRequester = fallbackFocusRequester,
            channelRestoreRequester = channelRestoreRequester,
            cellRestoreRequester = cellRestoreRequester,
            edgeRestoreState = edgeRestoreState,
            edgeRestoreRequester = edgeRestoreRequester,
            rowJumpState = rowJumpState,
            rowJumpFocusRequester = rowJumpFocusRequester,
            onTimeJump = currentOnTimeJump,
            onModalRestoreConsumed = onModalRestoreConsumed,
        )

        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .then(if (isPhoneCompact) Modifier.dragTimeline(pan, isRtl) else Modifier)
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
                                            currentOnTimeJump(next)
                                        }
                                    }
                                }
                            }
                        }
                    }
                },
        ) {
            GuideNowPlayheadOverlay(
                slotFloorSec = slotFloorSec,
                windowStartSec = windowStartSec,
                windowEndSec = windowEndSec,
                nowSecState = nowSecState,
                channelColWidth = channelColWidth,
                isPhoneCompact = isPhoneCompact,
                gridWidth = gridWidth,
                pan = pan,
                isRtl = isRtl,
                listState = listState,
            )

            val gridRowSpacingDp = if (tightTvGrid) 0.dp else if (state.isTvDevice) 2.dp else 6.dp
            // P1-G10: Fit whole visible rows cleanly on 10-foot TV at normal font scales (no 14px bottom sliver or giant stretch).
            val fittedRowHeightDp: Dp? = if (isPhoneCompact && shortWindow) {
                maxHeight
            } else if (state.isTvDevice && !isPhoneCompact && compactFontScale <= 1.25f && maxHeight >= 200.dp) {
                val minRowH = guideTvRowMinimumHeight(compactFontScale, isTallScript, compactGuide)
                val gapF = gridRowSpacingDp.value
                val wholeCount = ((maxHeight.value + gapF) / (minRowH + gapF)).toInt().coerceAtLeast(1)
                val rawH = (maxHeight.value - (wholeCount - 1) * gapF) / wholeCount.toFloat()
                if (rawH >= minRowH && rawH <= minRowH * 1.35f) rawH.dp else null
            } else null
            val navigateAboveTopRow: () -> Boolean = {
                edgeRestoreState.pending = null
                focusAdjacentGuideBand(gridFocusBands, GuideFocusBand.GRID, -1, focusGridBand)
            }

            // Keep slot transitions out of the lazy item provider. Only the old and new
            // channels need to update their preview or playback indicators.
            val previewId = rememberUpdatedState(playingPreviewChannelId)
            val playingId = rememberUpdatedState(currentlyPlayingChannelId)
            val rowEpgByChannelId = state.epgByChannelId
            val rowReplayWindowProgramsByChannelId = state.replayWindowProgramsByChannelId
            val rowTvGuideReplaysOnly = state.tvGuideReplaysOnly
            val rowPendingDirectoryFocusRestore = state.pendingDirectoryFocusRestore
            val rowUse24HourTime = state.use24HourTime
            val rowIsTvDevice = state.isTvDevice
            val rowFavoriteChannelIds = state.favoriteChannelIds
            val rowUnhealthyChannelIds = state.unhealthyChannelIds
            val rowVerifiedStreamStats = state.verifiedStreamStats
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .focusRequester(gridEntryFocusRequester)
                    .focusRestorer()
                    .onPreviewKeyEvent { ev ->
                        if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        // P2-N01: Any keyboard navigation clears pointer hover metadata immediately.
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
                                onTimeJump((windowStepOffset + 2).coerceAtMost(MAX_GUIDE_STEP_OFFSET))
                                spotlightState.focusedChannelId?.let {
                                    edgeRestoreState.pending = PendingEdgeRestore(
                                        channelId = it,
                                        target = resolveEdgeRestoreTarget(delta = 2, fromChannelColumn = focusedInChannelColumn),
                                    )
                                }
                                true
                            }
                            ev.isMediaRewindKey() -> {
                                onTimeJump((windowStepOffset - 2).coerceAtLeast(MIN_GUIDE_STEP_OFFSET))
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
                contentPadding = PaddingValues(bottom = if (state.isTvDevice && fittedRowHeightDp != null) 0.dp else 24.dp),
            ) {
                items(channels.size, key = { channels[it].channelId }, contentType = { "guide_channel_row" }) { rowIdx ->
                    val ch = channels[rowIdx]
                    val previewing by remember(ch.channelId) { derivedStateOf { previewId.value == ch.channelId } }
                    val playing by remember(ch.channelId) { derivedStateOf { playingId.value == ch.channelId } }
                    val rowLazySlice = remember(sliceCache, ch.channelId) { sliceCache.slot(ch.channelId) }.value
                    val epgPrograms = rowEpgByChannelId[ch.channelId]
                    val replayPrograms = rowReplayWindowProgramsByChannelId[ch.channelId]
                    val rawProgs = remember(
                        rowLazySlice,
                        epgPrograms,
                        replayPrograms,
                        windowStartSec,
                        windowEndSec,
                        rowTvGuideReplaysOnly,
                    ) {
                        resolveGuideRowPrograms(
                            lazySlice = rowLazySlice,
                            epgPrograms = epgPrograms,
                            replayWindowPrograms = replayPrograms,
                            windowStartSec = windowStartSec,
                            windowEndSec = windowEndSec,
                            replaysOnly = rowTvGuideReplaysOnly,
                        )
                    }
                    val progs = rememberTimelinePrograms(
                        rawProgs, windowStartSec, windowEndSec, ch, rowTvGuideReplaysOnly, allowCatchup, nowSecState,
                    )
                    val isSliceCovered = rowLazySlice != null && rowLazySlice.covers(windowStartSec, windowEndSec)
                    val rowLoadStatus = remember(sliceCache, ch.channelId) { sliceCache.loadStatusSlot(ch.channelId) }.value
                    val isRowSliceLoading = !isSliceCovered && rowLoadStatus.isPendingFor(windowStartSec, windowEndSec)
                    val isRowSliceUnavailable = !isSliceCovered && rowLoadStatus.isFailedFor(windowStartSec, windowEndSec)
                    val edgeRestoreTargetForRow by remember(edgeRestoreState, ch.channelId) {
                        derivedStateOf { edgeRestoreState.pending?.takeIf { it.channelId == ch.channelId }?.target }
                    }
                    val rowJumpTarget by remember(rowJumpState, ch.channelId, rowIdx) {
                        derivedStateOf { rowJumpState.pending?.takeIf { it.rowIdx == rowIdx } }
                    }
                    val isRowJumpTarget = rowJumpTarget != null
                    val rowJumpInChannelColumn = rowJumpTarget?.inChannelColumn == true
                    val rowModalRestore = activeModalRestore?.takeIf { it.channelId == ch.channelId }
                    val isTargetRow = ch.channelId == restoreChannelId
                    val desiredRestoreStart = when {
                        rowModalRestore != null -> rowModalRestore.programStartSec
                        isTargetRow && activeProgramRestoreStart != null -> activeProgramRestoreStart
                        isTargetRow && rowPendingDirectoryFocusRestore && ch.channelId == spotlightState.focusedChannelId ->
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
                        use24HourTime = rowUse24HourTime,
                        activeLocale = activeLocale,
                        allowCatchup = allowCatchup,
                        isSliceLoading = isRowSliceLoading,
                        isSliceUnavailable = isRowSliceUnavailable,
                        timelineWidthDp = timelineWidthDp,
                        fittedRowHeight = fittedRowHeightDp,
                        anchorTimeEpoch = if (isRowJumpTarget) spotlightState.anchorTimeEpoch else windowStartSec,
                        channelColWidth = channelColWidth,
                        pan = if (isPhoneCompact) pan else null,
                        gridWidth = gridWidth,
                        // UI-P1-06: On narrow phones (<160dp channel col), omit inline "⋮" so titles don't crush (use long-press + a11y action).
                        showOptions = !rowIsTvDevice && (!isPhoneCompact || channelColWidth >= 160.dp),
                        isFavorite = ch.channelId in rowFavoriteChannelIds,
                        isOffline = ch.channelId in rowUnhealthyChannelIds,
                        isPreviewing = previewing,
                        isNowPlaying = playing,
                        verifiedBadge = rowVerifiedStreamStats[ch.channelId]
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
                                onTimeJump(next)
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
                            spotlightState.pendingHover = GuideHoverCandidate(
                                channelId = ch.channelId,
                                programStartSec = prog?.startEpochSec,
                                gapStartSec = gapStart,
                                gapEndSec = gapEnd,
                                gapState = gapState,
                            )
                        },
                        onHoverExit = {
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
                                dialogs.gap = Triple(ch, gStart, gEnd to gState)
                            }
                        },
                        onOpenGroupedPrograms = { list ->
                            dialogs.group = ch to list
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
        dialogs.group?.let { (ch, progs) ->
            GuideGroupedProgramsDialog(
                channel = ch,
                programs = progs,
                nowSecState = nowSecState,
                activeTimeZone = activeTimeZone,
                use24HourTime = state.use24HourTime,
                activeLocale = activeLocale,
                isRtl = isRtl,
                allowCatchup = allowCatchup,
                catchupCapableSourceIds = state.catchupCapableSourceIds,
                onDismiss = { dialogs.group = null },
                onOpenProgramDetail = onOpenProgramDetail,
            )
        }
        dialogs.gap?.let { (ch, gStart, endAndState) ->
            val (gEnd, gState) = endAndState
            GuideInspectedGapDialog(
                channel = ch,
                gapStartSec = gStart,
                gapEndSec = gEnd,
                gapState = gState,
                activeTimeZone = activeTimeZone,
                use24HourTime = state.use24HourTime,
                activeLocale = activeLocale,
                isRtl = isRtl,
                onDismiss = { dialogs.gap = null },
                onOpenLive = onOpenLive,
            )
        }
    }
}
