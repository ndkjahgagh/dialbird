package com.dialbird.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.ReminderBannerState
import com.dialbird.app.ToastState
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdCardSurface
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdShapeCard
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalVideoOverlaySurface
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun CustomSeedBootstrapOverlay(
    pending: Boolean,
    error: String?,
    recoveryRequired: Boolean,
    isTvDevice: Boolean,
    onRetry: () -> Unit,
    onContinue: () -> Unit,
) {
    val retryFocus = remember { FocusRequester() }
    LaunchedEffect(pending, error, isTvDevice) {
        if (!pending && error != null && isTvDevice) {
            withFrameNanos { }
            retryFocus.requestFocusSafely()
        }
    }
    BoxWithConstraints(
        modifier = Modifier.fillMaxSize().safeDrawingPadding(),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .padding(
                    horizontal = if (isTvDevice) maxOf(24.dp, maxWidth * .05f) else 16.dp,
                    vertical = if (isTvDevice) maxOf(16.dp, maxHeight * .05f) else 12.dp,
                )
                .widthIn(max = 460.dp)
                .fillMaxWidth()
                .clip(DialbirdShapeCard)
                .background(DialbirdCardSurface)
                .border(1.dp, DialbirdBorderSubtle, DialbirdShapeCard)
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (pending) {
                CircularProgressIndicator(color = DialbirdAccentText)
                Text(
                    text = stringResource(Res.string.common_loading),
                    color = DialbirdWhite,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            } else {
                Text(
                    text = stringResource(Res.string.common_error_prefix, error.orEmpty()),
                    color = DialbirdRose,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.common_retry),
                        selected = true,
                        accentTint = DialbirdGold,
                        focusRequester = retryFocus,
                        onClick = onRetry,
                    )
                    if (!recoveryRequired) {
                        DialbirdActionPill(
                            label = stringResource(Res.string.common_continue),
                            onClick = onContinue,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun GlobalReminderBanner(
    banner: ReminderBannerState,
    countdownFlow: StateFlow<Int?>,
    isTvDevice: Boolean,
    allowAutoFocusOnTv: Boolean,
    onVideo: Boolean,
    onTuneNow: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val dismissFocus = remember(banner.reminder.reminderId) { FocusRequester() }
    val windowInfo = LocalWindowInfo.current
    val density = LocalDensity.current
    val imeInsets = WindowInsets.ime
    val imeVisible by remember(density, imeInsets) {
        derivedStateOf { imeInsets.getBottom(density) > 0 }
    }
    val currentWindowFocused by rememberUpdatedState(windowInfo.isWindowFocused)
    val currentImeVisible by rememberUpdatedState(imeVisible)
    var autoFocusEvaluated by remember(banner.reminder.reminderId) { mutableStateOf(false) }
    LaunchedEffect(banner.reminder.reminderId, isTvDevice, allowAutoFocusOnTv) {
        if (!isTvDevice || !allowAutoFocusOnTv || autoFocusEvaluated) return@LaunchedEffect
        delay(40L)
        autoFocusEvaluated = true
        if (currentWindowFocused && !currentImeVisible) {
            dismissFocus.requestFocusSafely()
        }
    }
    val currentPalette = LocalDialbirdColors.current
    val palette = if (onVideo && !currentPalette.isDark) CinemaGlassDarkPalette else currentPalette
    CompositionLocalProvider(LocalVideoOverlaySurface provides onVideo, LocalDialbirdColors provides palette) {
        val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
        Column(
            modifier = modifier
                .safeDrawingPadding()
                .padding(horizontal = if (isTvDevice) 48.dp else 12.dp)
                .padding(top = if (isTvDevice) 32.dp else 12.dp)
                .semantics { liveRegion = LiveRegionMode.Polite }
                .widthIn(max = 360.dp)
                .clip(DialbirdShapeCard)
                .drawWithCache {
                    val sw = 1.5.dp.toPx()
                    val half = sw / 2f
                    val r = 12.dp.toPx()
                    val cr = CornerRadius(r, r)
                    val insetCr = CornerRadius((r - half).coerceAtLeast(0f))
                    val insetSize = Size((size.width - sw).coerceAtLeast(0f), (size.height - sw).coerceAtLeast(0f))
                    val stroke = Stroke(width = sw)
                    val stripeW = 3.dp.toPx()
                    val stripeX = if (isRtl) size.width - stripeW else 0f
                    val fill = palette.cardFocused
                    val border = palette.accentText.copy(alpha = 0.80f)
                    val stripe = palette.liveGreen
                    onDrawBehind {
                        drawRoundRect(fill, cornerRadius = cr)
                        drawRect(stripe, topLeft = Offset(stripeX, 0f), size = Size(stripeW, size.height))
                        drawRoundRect(border, Offset(half, half), insetSize, insetCr, style = stroke)
                    }
                }
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 14.dp, top = 14.dp, bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ReminderBannerHeadline(
                missed = banner.missed,
                countdownFlow = countdownFlow,
            )
            Text(
                text = banner.reminder.title,
                color = DialbirdWhite,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (banner.channelTitle.isNotBlank()) {
                Text(
                    text = banner.channelTitle,
                    color = DialbirdTextMuted,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DialbirdActionPill(
                    label = stringResource(Res.string.nav_reminder_tune_now),
                    selected = true,
                    accentTint = DialbirdLiveGreen,
                    onClick = onTuneNow,
                )
                DialbirdActionPill(
                    label = stringResource(Res.string.common_dismiss),
                    focusRequester = dismissFocus,
                    onClick = onDismiss,
                )
            }
        }
    }
}

@Composable
private fun ReminderBannerHeadline(
    missed: Boolean,
    countdownFlow: StateFlow<Int?>,
) {
    val seconds by countdownFlow.collectAsStateMultiplatform()
    Text(
        text = seconds?.takeUnless { missed }?.let { stringResource(Res.string.nav_reminder_tuning_in, it) }
            ?: stringResource(Res.string.nav_reminder_missed),
        color = DialbirdAccentText,
        style = TabularTextStyle,
        fontSize = 11.sp,
        fontWeight = FontWeight.Bold,
    )
}

@Composable
internal fun DialbirdToastOverlay(
    toastStateFlow: StateFlow<ToastState?>,
    isTvDevice: Boolean,
    onVideo: Boolean,
    showMiniCastBar: Boolean,
    showPhoneBottomBarGlobal: Boolean,
    onSetDismissPaused: (Boolean) -> Unit,
    onInvokeAction: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val activeToast by toastStateFlow.collectAsStateMultiplatform()
    val toast = activeToast ?: return
    val msg = toast.message
    val action = toast.action
    val palette = LocalDialbirdColors.current
    val effectivePalette = if (onVideo && !palette.isDark) CinemaGlassDarkPalette else palette
    val effectiveBottomBar = showPhoneBottomBarGlobal && !onVideo
    val toastDensity = LocalDensity.current
    val toastIme = WindowInsets.ime
    val imeVisibleNow by remember(effectiveBottomBar, isTvDevice, toastDensity, toastIme) {
        derivedStateOf {
            !isTvDevice && effectiveBottomBar && toastIme.getBottom(toastDensity) > 0
        }
    }
    var undoFocused by remember(msg, action) { mutableStateOf(false) }
    var dismissFocused by remember(msg, action) { mutableStateOf(false) }
    val toastAnyFocused = undoFocused || dismissFocused
    val currentSetDismissPaused = rememberUpdatedState(onSetDismissPaused)
    DisposableEffect(toastAnyFocused) {
        currentSetDismissPaused.value(toastAnyFocused)
        onDispose {
            if (toastAnyFocused) currentSetDismissPaused.value(false)
        }
    }
    PlatformBackHandler(enabled = action != null && toastAnyFocused) {
        onDismiss()
    }
    val toastBottomPad = when {
        isTvDevice -> 28.dp
        showMiniCastBar && effectiveBottomBar -> 136.dp
        showMiniCastBar -> 84.dp
        effectiveBottomBar && !imeVisibleNow -> 72.dp
        else -> 16.dp
    }
    val toastHorizontalPad = if (isTvDevice) 48.dp else 20.dp
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    FlowRow(
        modifier = modifier
            .safeDrawingPadding()
            .imePadding()
            .semantics { liveRegion = LiveRegionMode.Polite }
            .padding(
                bottom = toastBottomPad,
                start = toastHorizontalPad,
                end = toastHorizontalPad,
            )
            .clip(DialbirdShapeCard)
            .drawWithCache {
                val sw = 1.dp.toPx()
                val half = sw / 2f
                val r = 12.dp.toPx()
                val cr = CornerRadius(r, r)
                val insetCr = CornerRadius((r - half).coerceAtLeast(0f))
                val insetSize = Size((size.width - sw).coerceAtLeast(0f), (size.height - sw).coerceAtLeast(0f))
                val stroke = Stroke(width = sw)
                val stripeW = 3.dp.toPx()
                val stripeX = if (isRtl) size.width - stripeW else 0f
                val fill = if (onVideo) effectivePalette.overlayCard else palette.cardFocused
                val border = if (onVideo) effectivePalette.overlayBorder else palette.borderSubtle
                val stripe = effectivePalette.accentText
                onDrawBehind {
                    drawRoundRect(fill, cornerRadius = cr)
                    drawRect(stripe, topLeft = Offset(stripeX, 0f), size = Size(stripeW, size.height))
                    drawRoundRect(border, Offset(half, half), insetSize, insetCr, style = stroke)
                }
            }
            .verticalScroll(rememberScrollState())
            .padding(start = 18.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            // Report the measured text width to accessibility even when FlowRow has spare space.
            text = remember(msg) { AnnotatedString(msg) },
            color = if (onVideo) effectivePalette.overlayText else palette.textPrimary,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.align(Alignment.CenterVertically),
        )
        action?.let { act ->
            CompositionLocalProvider(LocalVideoOverlaySurface provides onVideo) {
                val actionLabel = if (isTvDevice) {
                    stringResource(Res.string.a11y_tv_menu_action_hint, act.label)
                } else {
                    act.label
                }
                DialbirdActionPill(
                    label = actionLabel,
                    selected = true,
                    accentTint = effectivePalette.accent,
                    maxLines = 1,
                    onPillFocusChanged = { focused -> undoFocused = focused },
                ) {
                    onInvokeAction()
                }
                DialbirdActionPill(
                    label = stringResource(Res.string.common_dismiss),
                    selected = false,
                    maxLines = 1,
                    onPillFocusChanged = { focused -> dismissFocused = focused },
                ) {
                    onDismiss()
                }
            }
        }
    }
}
