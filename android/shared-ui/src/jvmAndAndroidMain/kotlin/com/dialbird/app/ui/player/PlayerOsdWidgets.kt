package com.dialbird.app.ui.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.jellyfin.MediaSegmentType
import com.dialbird.app.sports.EpgSelectionPolicy
import com.dialbird.app.ui.DialbirdPauseGlyph
import com.dialbird.app.ui.DialbirdPlayGlyph
import com.dialbird.app.ui.PlatformRepeatWhileStarted
import com.dialbird.app.ui.PlatformSystemInfo
import com.dialbird.app.ui.collectAsStateMultiplatform
import com.dialbird.app.ui.dialbirdIsCanceled
import com.dialbird.app.ui.dialbirdRepeatCount
import com.dialbird.app.ui.isConfirmKey
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.CinemaTokens
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdShapeControl
import com.dialbird.app.ui.theme.LocalMinuteClockEpoch
import com.dialbird.app.ui.theme.LocalMotionEnabled
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.ui.theme.formatEpochClock
import com.dialbird.app.ui.theme.formatEpochMsInZone
import com.dialbird.app.ui.theme.rememberEpgNowBucketSecState
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.common_pause
import com.dialbird.shared.ui.generated.resources.common_play
import com.dialbird.shared.ui.generated.resources.player_auto_skip_label
import com.dialbird.shared.ui.generated.resources.player_sleep_badge
import com.dialbird.shared.ui.generated.resources.player_sleep_pill_active
import com.dialbird.shared.ui.generated.resources.player_sleep_timer_lower
import com.dialbird.shared.ui.generated.resources.player_start_over
import com.dialbird.shared.ui.generated.resources.player_up_next
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.stringResource
import java.util.Locale
import java.util.TimeZone

@Composable
internal fun PlayPausePill(
    isPaused: Boolean,
    focusRequester: FocusRequester,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val armed = remember { BooleanArray(1) }
    val ink = PlayerInk
    val fill = if (focused) PlayerFocusRing else playerControlAccent
    val outline = if (!focused) playerControlAccent else PlayerWhite
    Row(
        modifier = Modifier
            .focusRequester(focusRequester)
            .heightIn(min = 48.dp)
            .clip(DialbirdShapeControl)
            .drawWithCache {
                val sw = if (focused) 2.5.dp.toPx() else 1.dp.toPx()
                val stroke = Stroke(width = sw)
                val half = sw / 2f
                val origin = Offset(half, half)
                val bounds = Size((size.width - sw).coerceAtLeast(0f), (size.height - sw).coerceAtLeast(0f))
                val radiusPx = CinemaTokens.RadiusControl.toPx()
                val cr = CornerRadius((radiusPx - half).coerceAtLeast(0f))
                val gapSw = 2.dp.toPx()
                val gapInset = sw + gapSw / 2f
                val gapOrigin = Offset(gapInset, gapInset)
                val gapBounds = Size((size.width - gapInset * 2f).coerceAtLeast(0f), (size.height - gapInset * 2f).coerceAtLeast(0f))
                val gapCr = CornerRadius((radiusPx - gapInset).coerceAtLeast(0f))
                val gapStroke = Stroke(width = gapSw)
                val gapColor = CinemaGlassDarkPalette.overlayCard
                onDrawBehind {
                    drawRoundRect(fill, origin, bounds, cr)
                    if (focused) {
                        drawRoundRect(gapColor, gapOrigin, gapBounds, gapCr, style = gapStroke)
                    }
                    drawRoundRect(outline, origin, bounds, cr, style = stroke)
                }
            }
            .onFocusChanged {
                focused = it.hasFocus
                if (!it.hasFocus) armed[0] = false
            }
            .onKeyEvent { ev ->
                if (!isConfirmKey(ev.key)) return@onKeyEvent false
                when (ev.type) {
                    KeyEventType.KeyDown -> {
                        if (ev.dialbirdRepeatCount == 0) armed[0] = true
                        true
                    }
                    KeyEventType.KeyUp -> {
                        val fire = armed[0] && !ev.dialbirdIsCanceled
                        armed[0] = false
                        if (fire) onClick()
                        true
                    }
                    else -> false
                }
            }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = LocalIndication.current,
                role = Role.Button,
            ) { onClick() }
            .padding(horizontal = 14.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (isPaused) {
            DialbirdPlayGlyph(tint = ink, size = 14.dp)
            Text(stringResource(Res.string.common_play), color = ink, fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        } else {
            DialbirdPauseGlyph(tint = ink, size = 14.dp)
            Text(stringResource(Res.string.common_pause), color = ink, fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun PlayerAutoSkipBanner(
    segmentType: MediaSegmentType?,
    visible: Boolean,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = visible && segmentType != null,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier.focusProperties { canFocus = false },
    ) {
        segmentType?.let { segType ->
            val segLabel = stringResource(DialbirdStringMappers.mediaSegmentTypeRes(segType))
            Box(Modifier.clip(PlayerHudCardShape).background(CinemaGlassDarkPalette.overlayCard.copy(alpha = 0.96f))) {
                DialbirdMetadataTag(
                    text = stringResource(Res.string.player_auto_skip_label, segLabel),
                    tint = PlayerAccent,
                )
            }
        }
    }
}

@Composable
internal fun PlayerScoreAlertPill(
    state: MainUiState,
    touchLocked: Boolean,
    showOsd: Boolean,
    isTabletopMode: Boolean,
    hasModalOpen: Boolean,
    channelNumberBuffer: String,
    topOsdHeightPx: Int,
    bottomOsdHeightPx: Int,
    controlsHeightPx: Int,
    modifier: Modifier = Modifier,
) {
    val overlayDensity = LocalDensity.current
    val measuredTopOsdDp = with(overlayDensity) { topOsdHeightPx.toDp() }
    val measuredBottomOsdDp = with(overlayDensity) { bottomOsdHeightPx.toDp() }
    val cornerClockShown = !touchLocked && !showOsd && !hasModalOpen && state.showCornerClock
    val scoreAlertTopPad: Dp = when {
        showOsd && !isTabletopMode -> maxOf(74.dp, measuredTopOsdDp)
        cornerClockShown -> 58.dp
        else -> 18.dp
    }
    val minScoreAlertClearanceDp = (68f * overlayDensity.fontScale.coerceAtLeast(1f) + 12f).dp
    val scoreAlertFitsBetweenOsd = if (showOsd && !isTabletopMode && controlsHeightPx > 0 && bottomOsdHeightPx > 0) {
        val controlsDp = with(overlayDensity) { controlsHeightPx.toDp() }
        (controlsDp - measuredBottomOsdDp - scoreAlertTopPad) >= minScoreAlertClearanceDp
    } else {
        true
    }
    AnimatedVisibility(
        visible = state.activeScoreAlert != null && !state.isInPictureInPictureMode &&
            !touchLocked && !hasModalOpen && channelNumberBuffer.isEmpty() && scoreAlertFitsBetweenOsd,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier
            .padding(top = scoreAlertTopPad, end = 18.dp)
            .focusProperties { canFocus = false },
    ) {
        state.activeScoreAlert?.let { alert ->
            Column(
                modifier = Modifier
                    .focusProperties { canFocus = false }
                    .widthIn(min = 170.dp, max = 280.dp)
                    .clip(PlayerHudCardShape)
                    .background(CinemaGlassDarkPalette.overlayCard.copy(alpha = 0.92f))
                    .border(1.dp, PlayerLiveGreen, PlayerHudCardShape)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (alert.leagueLabel.isNotBlank()) {
                    Text(
                        text = alert.leagueLabel,
                        color = PlayerLiveGreen,
                        style = TabularTextStyle,
                        fontSize = if (state.isTvDevice) 12.sp else 11.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = alert.headline,
                    color = PlayerWhite,
                    style = TabularTextStyle,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (alert.detail.isNotBlank()) {
                    Text(
                        text = alert.detail,
                        color = PlayerTextMuted,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
internal fun PlayerCornerClock(
    activeTimeZone: TimeZone,
    use24Hour: Boolean,
    activeLocale: Locale,
    modifier: Modifier = Modifier,
) {
    val minuteClockSec = LocalMinuteClockEpoch.current / 1000L
    val cornerClock = remember(minuteClockSec, activeTimeZone, use24Hour, activeLocale) {
        formatEpochClock(minuteClockSec, activeTimeZone, use24Hour, activeLocale)
    }
    Box(
        modifier = modifier
            .clip(PlayerClockPillShape)
            .background(CinemaGlassDarkPalette.overlayScrim.copy(alpha = 0.86f))
            .border(1.dp, PlayerBorderSubtle, PlayerClockPillShape)
            .padding(horizontal = 12.dp, vertical = 5.dp),
    ) {
        Text(cornerClock, color = PlayerWhite, style = TabularTextStyle, fontSize = 13.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
internal fun PlayerBufferingArc(
    tint: Color,
    modifier: Modifier = Modifier,
) {
    val motionEnabled = LocalMotionEnabled.current
    val angleState: State<Float>? = if (motionEnabled) {
        val transition = rememberInfiniteTransition(label = "player_buffering_spin")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 900, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "buffering_angle",
        )
    } else {
        null
    }
    Box(
        modifier = modifier
            .size(18.dp)
            .drawWithCache {
                val sw = 2.2.dp.toPx()
                val stroke = Stroke(width = sw, cap = StrokeCap.Round)
                val inset = sw / 2f
                val arcSize = Size((size.width - sw).coerceAtLeast(0f), (size.height - sw).coerceAtLeast(0f))
                val arcTopLeft = Offset(inset, inset)
                val trackColor = tint.copy(alpha = 0.22f)
                onDrawBehind {
                    drawArc(trackColor, startAngle = 0f, sweepAngle = 360f, useCenter = false, topLeft = arcTopLeft, size = arcSize, style = stroke)
                    val startAngle = (angleState?.value ?: -90f)
                    drawArc(tint, startAngle = startAngle, sweepAngle = 220f, useCenter = false, topLeft = arcTopLeft, size = arcSize, style = stroke)
                }
            },
    )
}

@Composable
internal fun PlayerGestureHudOverlay(
    gestureHud: PlayerGestureHudState,
    modifier: Modifier = Modifier,
) {
    val hudText = gestureHud.label ?: return
    val fillColor = PlayerAccent
    Column(
        modifier = modifier
            .width(180.dp)
            .clip(PlayerHudCardShape)
            .background(CinemaGlassDarkPalette.overlayScrim)
            .border(1.dp, fillColor, PlayerHudCardShape)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(hudText, color = PlayerWhite, style = TabularTextStyle, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .drawBehind {
                        val r = size.height / 2f
                        drawRoundRect(Color(0x44FFFFFF), cornerRadius = CornerRadius(r, r))
                        val w = (size.width * gestureHud.fraction.coerceIn(0f, 1f)).coerceAtLeast(0f)
                        if (w > 0f) {
                            drawRoundRect(fillColor, size = Size(w, size.height), cornerRadius = CornerRadius(r, r))
                        }
                    },
            )
        }
    }
}

@Composable
internal fun PlayerOsdClockPill(
    activeTimeZone: TimeZone,
    use24Hour: Boolean,
    activeLocale: Locale,
) {
    val minuteMs = LocalMinuteClockEpoch.current
    val nowClock = remember(minuteMs, activeTimeZone, use24Hour, activeLocale) {
        formatEpochMsInZone(minuteMs, activeTimeZone, use24Hour, activeLocale)
    }
    if (nowClock.isNotBlank()) {
        Box(
            modifier = Modifier
                .clip(PlayerClockPillShape)
                .background(CinemaGlassDarkPalette.overlayScrim.copy(alpha = 0.86f))
                .border(1.dp, PlayerBorderSubtle, PlayerClockPillShape)
                .padding(horizontal = 10.dp, vertical = 5.dp),
        ) {
            Text(nowClock, color = PlayerWhite, style = TabularTextStyle, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
internal fun PlayerTopEpgSection(
    isLiveStream: Boolean,
    fallbackSubtitle: String,
    activeEpgProgs: List<EpgProgramEntity>,
    epgSummaryEpochSec: Long,
    isTvDevice: Boolean,
    activeTimeZone: TimeZone,
    use24Hour: Boolean,
    activeLocale: Locale,
    isRtl: Boolean,
) {
    val nowSecState = if (isLiveStream) rememberEpgNowBucketSecState(epgSummaryEpochSec) else null
    val currentAndNext by remember(isLiveStream, activeEpgProgs, nowSecState) {
        derivedStateOf {
            if (!isLiveStream || nowSecState == null) null to null
            else EpgSelectionPolicy.selectCurrentAndNext(activeEpgProgs, nowSecState.value)
        }
    }
    val liveProg = currentAndNext.first
    val nextProg = currentAndNext.second
    val displaySub = if (isLiveStream) {
        liveProg?.title?.ifBlank { fallbackSubtitle } ?: fallbackSubtitle
    } else {
        fallbackSubtitle
    }
    if (displaySub.isNotBlank()) {
        Text(
            text = displaySub,
            color = PlayerWhite.copy(alpha = 0.88f),
            fontSize = if (isTvDevice) 15.sp else 13.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
    if (isLiveStream && liveProg != null && liveProg.endEpochSec > liveProg.startEpochSec && nowSecState != null) {
        val timeRangeLabel = remember(liveProg.startEpochSec, liveProg.endEpochSec, activeTimeZone, use24Hour, activeLocale, isRtl) {
            LocaleFormatters.bidiWrap(
                "${formatEpochClock(liveProg.startEpochSec, activeTimeZone, use24Hour, activeLocale)} – ${formatEpochClock(liveProg.endEpochSec, activeTimeZone, use24Hour, activeLocale)}",
                isRtl,
            )
        }
        val barFill = playerControlAccent
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = timeRangeLabel,
                modifier = Modifier.weight(2f, fill = false).clip(PlayerClockPillShape)
                    .background(CinemaGlassDarkPalette.overlayScrim.copy(alpha = 0.86f))
                    .padding(horizontal = 5.dp, vertical = 2.dp),
                color = PlayerWhite,
                overflow = TextOverflow.Ellipsis,
                style = TabularTextStyle,
                fontSize = if (isTvDevice) 12.sp else 11.sp,
                maxLines = 1,
            )
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(3.5.dp)
                        .drawBehind {
                            val frac = ((nowSecState.value - liveProg.startEpochSec).toFloat() /
                                (liveProg.endEpochSec - liveProg.startEpochSec).toFloat()).coerceIn(0f, 1f)
                            val r = size.height / 2f
                            drawRoundRect(Color(0x38FFFFFF), cornerRadius = CornerRadius(r, r))
                            val w = (size.width * frac).coerceAtLeast(0f)
                            if (w > 0f) {
                                drawRoundRect(barFill, size = Size(w, size.height), cornerRadius = CornerRadius(r, r))
                            }
                        },
                )
            }
        }
        if (nextProg != null) {
            Text(
                text = stringResource(Res.string.player_up_next, formatEpochClock(nextProg.startEpochSec, activeTimeZone, use24Hour, activeLocale), nextProg.title),
                color = PlayerTextMuted,
                fontSize = if (isTvDevice) 13.sp else 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun PlayerStartOverPill(
    canStartOverFlag: Boolean,
    isLiveStream: Boolean,
    activeChannel: ChannelEntity?,
    activeEpgProgs: List<EpgProgramEntity>,
    epgSummaryEpochSec: Long,
    replaysLocked: Boolean,
    onStartOver: () -> Unit,
) {
    val canStartOver = if (replaysLocked) {
        false
    } else if (canStartOverFlag) {
        true
    } else if (!isLiveStream || activeChannel == null || !activeChannel.hasCatchup) {
        false
    } else {
        val nowSecState = rememberEpgNowBucketSecState(epgSummaryEpochSec)
        val available by remember(activeChannel, activeEpgProgs, nowSecState) {
            derivedStateOf {
                val nowSec = nowSecState.value
                val liveProg = EpgSelectionPolicy.selectCurrentAndNext(activeEpgProgs, nowSec).first
                liveProg != null && StreamUrlResolver.isCatchupAvailable(activeChannel, liveProg, nowSec)
            }
        }
        available
    }
    if (canStartOver) {
        DialbirdActionPill(
            label = stringResource(Res.string.player_start_over),
            accentTint = playerControlAccent,
            onClick = onStartOver,
        )
    }
}

@Composable
internal fun rememberSleepRemainingSec(
    viewModel: DialbirdStore,
    pollIntervalMs: Long,
): Int? {
    val endsAtMs by viewModel.sleepTimerEndsAtMs.collectAsStateMultiplatform()
    var remainingSec by remember(endsAtMs) {
        mutableStateOf(
            endsAtMs?.let { end ->
                val remMs = (end - PlatformSystemInfo.elapsedRealtimeMs()).coerceAtLeast(0L)
                if (remMs > 0L) ((remMs + 999L) / 1000L).toInt() else 0
            },
        )
    }
    PlatformRepeatWhileStarted(key1 = endsAtMs, key2 = pollIntervalMs) {
        val end = endsAtMs ?: run { remainingSec = null; return@PlatformRepeatWhileStarted }
        while (true) {
            val remMs = (end - PlatformSystemInfo.elapsedRealtimeMs()).coerceAtLeast(0L)
            val rem = if (remMs > 0L) ((remMs + 999L) / 1000L).toInt() else 0
            remainingSec = rem
            if (rem <= 0) break
            delay(pollIntervalMs)
        }
    }
    return remainingSec
}

@Composable
internal fun rememberSleepRemainingMinutes(
    viewModel: DialbirdStore,
): Int? {
    val endsAtMs by viewModel.sleepTimerEndsAtMs.collectAsStateMultiplatform()
    var remainingMin by remember(endsAtMs) {
        mutableStateOf(
            endsAtMs?.let { end ->
                val remMs = (end - PlatformSystemInfo.elapsedRealtimeMs()).coerceAtLeast(0L)
                if (remMs > 0L) ((remMs + 59_999L) / 60_000L).toInt() else 0
            },
        )
    }
    PlatformRepeatWhileStarted(key1 = endsAtMs) {
        val end = endsAtMs ?: run { remainingMin = null; return@PlatformRepeatWhileStarted }
        while (true) {
            val remMs = (end - PlatformSystemInfo.elapsedRealtimeMs()).coerceAtLeast(0L)
            val rem = if (remMs > 0L) ((remMs + 59_999L) / 60_000L).toInt() else 0
            remainingMin = rem
            if (rem <= 0) break
            val nextBoundaryRemMs = (rem - 1).toLong() * 60_000L
            val delayMs = (remMs - nextBoundaryRemMs + 50L).coerceAtLeast(250L)
            delay(delayMs)
        }
    }
    return remainingMin
}

@Composable
internal fun SleepTimerBadgeHost(
    viewModel: DialbirdStore,
) {
    val remainingMinutes = rememberSleepRemainingMinutes(viewModel) ?: return
    if (remainingMinutes > 0) {
        DialbirdMetadataTag(stringResource(Res.string.player_sleep_badge, remainingMinutes), PlayerAccent)
    }
}

@Composable
internal fun PlayerOptionsSleepPill(
    viewModel: DialbirdStore,
    onSleep: () -> Unit,
) {
    val sleepMinutes = rememberSleepRemainingMinutes(viewModel)?.takeIf { it > 0 }
    DialbirdActionPill(
        label = sleepMinutes?.let { stringResource(Res.string.player_sleep_pill_active, it) }
            ?: stringResource(Res.string.player_sleep_timer_lower),
        onClick = onSleep,
    )
}
