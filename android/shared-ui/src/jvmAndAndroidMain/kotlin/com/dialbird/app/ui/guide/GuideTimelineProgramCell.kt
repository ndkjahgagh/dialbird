package com.dialbird.app.ui.guide

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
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
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.sports.EpgSelectionPolicy
import com.dialbird.app.ui.DialbirdReplayGlyph
import com.dialbird.app.ui.dialbirdIsCanceled
import com.dialbird.app.ui.dialbirdIsLongPress
import com.dialbird.app.ui.dialbirdRepeatCount
import com.dialbird.app.ui.dialbirdSecondaryClick
import com.dialbird.app.ui.isConfirmKeyPress
import com.dialbird.app.ui.isDpadDownKey
import com.dialbird.app.ui.isDpadLeftKey
import com.dialbird.app.ui.isDpadRightKey
import com.dialbird.app.ui.isDpadUpKey
import com.dialbird.app.ui.isInfoKey
import com.dialbird.app.ui.isMenuKey
import com.dialbird.app.ui.theme.CinemaTokens
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.ui.theme.formatEpochClock
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import java.util.Locale
import java.util.TimeZone

@Composable
internal fun CompactGuideFocusedSummaryBar(
    spotlightState: GuideSpotlightFocusState,
    channels: List<ChannelEntity>,
    rowIndexById: Map<String, Int>,
    lazySliceSlot: (String) -> State<LoadedGuideSlice?>,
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
    val lazyProgs = remember(lazySliceSlot, ch.channelId) { lazySliceSlot(ch.channelId) }.value?.programs
    val prog by remember(ch.channelId, progStart, gapStart, gapEnd, lazyProgs, epgByChannelId[ch.channelId], nowSecState) {
        derivedStateOf {
            if (gapStart != null && gapEnd != null) return@derivedStateOf null
            val list = epgByChannelId[ch.channelId].orEmpty()
            val selected = progStart?.let { st ->
                lazyProgs?.firstOrNull { it.startEpochSec == st } ?: list.firstOrNull { it.startEpochSec == st }
            }
            selected
                ?: EpgSelectionPolicy.selectCurrentAndNext(list, nowSecState.value).first
                ?: lazyProgs?.let { EpgSelectionPolicy.selectCurrentAndNext(it, nowSecState.value).first }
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
        Text(
            ch.title, color = palette.accentText, fontSize = 11.sp, fontWeight = FontWeight.Bold,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(0.7f, fill = false),
        )
        if (title.isNotEmpty() && title != ch.title) {
            Text(title, color = palette.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        } else {
            Spacer(Modifier.weight(1f))
        }
        if (range.isNotEmpty()) {
            Text(
                range, color = palette.textMuted, style = TabularTextStyle, fontSize = 11.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
            )
        }
        if (remaining > 0) {
            Text(
                pluralStringResource(Res.plurals.library_minutes_left, remaining, remaining),
                color = palette.accentText, style = TabularTextStyle, fontSize = 11.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(0.65f, fill = false),
            )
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
internal fun TimelineProgramCell(
    isGroup: Boolean,
    title: String,
    a11yDescription: String,
    wrapTitle: Boolean,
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
    gapState: GuideGapState = GuideGapState.NONE,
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
    labelModifier: Modifier = Modifier,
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
    if (isGroup || gapState != GuideGapState.NONE) {
        // Live group changes and completed gap loads do not move focus or the pointer.
        LaunchedEffect(programStartSec, gapState, cellStartSec, cellEndSec) {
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
        hovered -> palette.accent.copy(alpha = 0.18f).compositeOver(palette.card)
        isLive -> palette.accent.copy(alpha = if (palette.isDark) 0.11f else 0.08f).compositeOver(palette.card)
        isPastUnplayable -> palette.card.copy(alpha = 0.62f).compositeOver(palette.canvas)
        else -> palette.card
    }
    val catchupWash = if (!focused && isPastCatchup) palette.liveGreen.copy(alpha = 0.09f) else Color.Transparent
    val borderColor = when {
        focused -> palette.focusRing
        hovered -> palette.focusRing.copy(alpha = 0.65f)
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
            .clipToBounds()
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
                val railInsetY = minOf(r * 0.55f, size.height * 0.2f)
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
                        drawRoundRect(
                            liveRailColor,
                            Offset(railX, railInsetY),
                            Size(railW, (size.height - railInsetY * 2f).coerceAtLeast(0f)),
                            railCr,
                        )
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
                            // Airing progress fills left-to-right across locales to match PlayerTimeline and preview banners.
                            drawRect(liveRailColor, Offset(barStart, barY), Size(fw, barH))
                        }
                    }
                    if (borderColor != Color.Transparent) {
                        drawRoundRect(borderColor, Offset(half, half), insetSize, insetCr, style = stroke)
                    }
                }
            }
            .onFocusChanged {
                focused = it.hasFocus
                if (!it.hasFocus) keyHold.reset()
                if (it.hasFocus) onFocused()
            }
            .then(
                if (!isTv) {
                    Modifier.pointerHoverIcon(PointerIcon.Hand).pointerInput(Unit) {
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
                bottom = if (showCellProgressBar) 7.dp else if (isTv) 2.dp else 5.dp,
            ),
        contentAlignment = Alignment.CenterStart,
    ) {
        // UI-P2-07: Crisp Compose replay vector instead of raw Unicode "↺" prefix.
        Row(
            modifier = labelModifier,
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
                    maxLines = if (wrapTitle && remaining == 0L) 2 else 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (remaining > 0L) {
                    val minutes = remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                    Text(
                        text = pluralStringResource(Res.plurals.library_minutes_left, minutes, minutes),
                        color = palette.textMuted,
                        fontSize = 11.sp,
                        lineHeight = if (isTallScript) 17.sp else 14.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
