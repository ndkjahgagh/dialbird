package com.dialbird.app.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.view.WindowManager
import androidx.core.view.WindowCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.BoxWithConstraintsScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TimePickerDefaults
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.window.layout.WindowMetricsCalculator
import com.dialbird.app.R
import com.dialbird.app.ui.theme.DialbirdShapeDialog
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.LocalVideoOverlaySurface
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdCardSurface
import com.dialbird.app.ui.theme.DialbirdCardSurfaceFocused
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

private tailrec fun Context.findActivityForDialog(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivityForDialog()
    else -> null
}

@Composable
internal fun AdaptiveDialog(
    onDismissRequest: () -> Unit,
    maxWidth: Dp = 640.dp,
    alignEnd: Boolean = false,
    content: @Composable BoxWithConstraintsScope.() -> Unit,
) {
    // UI-P0-02: Measure the activity window (never LocalView.rootView, which shrinks inside nested dialogs)
    // and subtract only static systemBars + displayCutout so inner .imePadding() never double-subtracts IME.
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val windowBoundsPx = remember(context, configuration) {
        val activity = context.findActivityForDialog()
        if (activity != null) {
            val bounds = WindowMetricsCalculator.getOrCreate().computeCurrentWindowMetrics(activity).bounds
            bounds.width() to bounds.height()
        } else {
            with(density) {
                configuration.screenWidthDp.dp.roundToPx() to configuration.screenHeightDp.dp.roundToPx()
            }
        }
    }
    val staticInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout)
    val width = with(density) {
        (windowBoundsPx.first - staticInsets.getLeft(this, direction) - staticInsets.getRight(this, direction))
            .coerceAtLeast(1)
            .toDp()
    }
    val height = with(density) {
        (windowBoundsPx.second - staticInsets.getTop(this) - staticInsets.getBottom(this))
            .coerceAtLeast(1)
            .toDp()
    }

    val isTv = LocalIsTvDevice.current
    val horizontalMargin = if (isTv) {
        (PlayQualityPolicies.tvOverscanHorizontalDp(width.value, immersive = false) * 2f).dp.coerceAtLeast(24.dp)
    } else {
        24.dp
    }
    val verticalMargin = if (isTv) {
        (PlayQualityPolicies.tvOverscanVerticalDp(height.value, immersive = false) * 2f).dp.coerceAtLeast(16.dp)
    } else {
        16.dp
    }

    Dialog(onDismissRequest = onDismissRequest, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        DisposableEffect(window) {
            if (window != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    WindowCompat.setDecorFitsSystemWindows(window, false)
                } else {
                    @Suppress("DEPRECATION")
                    window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
                }
            }
            onDispose { }
        }
        val panelWidth = (width - horizontalMargin).coerceIn(1.dp, maxWidth)
        val panelHeight = (height - verticalMargin).coerceAtLeast(1.dp)
        if (alignEnd && isTv) {
            Box(
                Modifier.fillMaxSize().imePadding().padding(horizontal = horizontalMargin / 2, vertical = verticalMargin / 2),
                contentAlignment = Alignment.CenterEnd,
            ) {
                BoxWithConstraints(
                    Modifier.widthIn(max = panelWidth).heightIn(max = panelHeight).fillMaxHeight(),
                    contentAlignment = Alignment.TopCenter,
                    content = content,
                )
            }
        } else {
            BoxWithConstraints(
                Modifier.imePadding().widthIn(max = panelWidth).heightIn(max = panelHeight),
                contentAlignment = Alignment.Center,
                content = content,
            )
        }
    }
}

/**
 * Standard 3-zone dialog scaffold (pinned header, weight(1f, fill = false) flexible body, pinned footer)
 * so action footers stay reachable when the soft keyboard opens or lists grow tall (U-H3, UI-P0-13, UI-P1-19).
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun AdaptiveDialogScaffold(
    title: String,
    onDismissRequest: () -> Unit,
    maxWidth: Dp = 600.dp,
    dismissEnabled: Boolean = true,
    closeFocusRequester: FocusRequester? = null,
    initialFocusRequester: FocusRequester? = null,
    autoFocusCloseOnTv: Boolean = false,
    alignEnd: Boolean = false,
    headerAction: (@Composable () -> Unit)? = null,
    footer: (@Composable () -> Unit)? = null,
    body: @Composable ColumnScope.() -> Unit,
) {
    val isTv = LocalIsTvDevice.current
    val isKeyboardMode = LocalInputModeManager.current.inputMode == InputMode.Keyboard
    val resolvedCloseFocus = closeFocusRequester ?: remember { FocusRequester() }
    val targetInitialFocus = initialFocusRequester ?: if (autoFocusCloseOnTv) resolvedCloseFocus else null
    AdaptiveDialog(onDismissRequest = { if (dismissEnabled) onDismissRequest() }, maxWidth = maxWidth, alignEnd = alignEnd) {
        val windowInfo = LocalWindowInfo.current
        var initialFocusApplied by remember(targetInitialFocus) { mutableStateOf(false) }
        LaunchedEffect(targetInitialFocus, isTv, isKeyboardMode, windowInfo.isWindowFocused) {
            if ((isTv || isKeyboardMode) && targetInitialFocus != null && !initialFocusApplied) {
                withFrameNanos { }
                val ok = runCatching { targetInitialFocus.requestFocus() }.getOrDefault(false)
                if (ok && windowInfo.isWindowFocused) {
                    initialFocusApplied = true
                }
            }
        }
        CompositionLocalProvider(LocalVideoOverlaySurface provides false) {
            val palette = LocalDialbirdColors.current
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(if (alignEnd && isTv) Modifier.fillMaxHeight() else Modifier)
                    .clip(DialbirdShapeDialog)
                    .drawWithCache {
                        val sw = 1.dp.toPx()
                        val half = sw / 2f
                        val r = 16.dp.toPx()
                        val cr = CornerRadius(r, r)
                        val insetCr = CornerRadius((r - half).coerceAtLeast(0f))
                        val insetSize = Size((size.width - sw).coerceAtLeast(0f), (size.height - sw).coerceAtLeast(0f))
                        val stroke = Stroke(width = sw)
                        val fill = palette.card
                        val border = palette.borderSubtle.copy(alpha = 0.78f)
                        val topAccent = palette.accentText.copy(alpha = 0.30f)
                        val accentHeight = 2.dp.toPx()
                        onDrawBehind {
                            drawRoundRect(fill, cornerRadius = cr)
                            drawRect(topAccent, topLeft = Offset.Zero, size = Size(size.width, accentHeight))
                            drawRoundRect(border, Offset(half, half), insetSize, insetCr, style = stroke)
                        }
                    }
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = title,
                        color = DialbirdWhite,
                        fontSize = 19.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = (-0.2).sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 8.dp)
                            .semantics { heading() },
                    )
                    if (headerAction != null) {
                        headerAction()
                    } else {
                        DialbirdActionPill(
                            label = stringResource(R.string.common_close),
                            focusRequester = resolvedCloseFocus,
                            enabled = dismissEnabled,
                            modifier = Modifier.focusProperties {
                                start = FocusRequester.Cancel
                                end = FocusRequester.Cancel
                                up = FocusRequester.Cancel
                            },
                            onClick = onDismissRequest,
                        )
                    }
                }
                Spacer(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))
                Column(
                    modifier = Modifier.weight(1f, fill = false).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    content = body,
                )
                if (footer != null) {
                    Spacer(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))
                    footer()
                }
            }
        }
    }
}

/**
 * Restores TV D-pad focus to [restoreTarget] (or [restoreTargetProvider]) whenever a transient overlay/dialog closes.
 */
@Composable
internal fun RestoreFocusOnOverlayDismiss(
    overlayOpen: Boolean,
    restoreTarget: FocusRequester? = null,
    enabled: Boolean = true,
    restoreTargetProvider: (() -> FocusRequester?)? = null,
) {
    val windowInfo = LocalWindowInfo.current
    val hostView = LocalView.current
    var wasOpen by remember { mutableStateOf(overlayOpen) }
    var pendingRestore by remember { mutableStateOf(false) }
    LaunchedEffect(overlayOpen, enabled) {
        if (wasOpen && !overlayOpen && enabled) {
            pendingRestore = true
        } else if (overlayOpen) {
            pendingRestore = false
        }
        wasOpen = overlayOpen
    }
    LaunchedEffect(pendingRestore, enabled, windowInfo.isWindowFocused) {
        if (pendingRestore && enabled && windowInfo.isWindowFocused) {
            withFrameNanos { }
            val target = restoreTargetProvider?.invoke() ?: restoreTarget
            if (target != null) {
                if (!hostView.hasFocus()) {
                    hostView.requestFocus()
                }
                runCatching { target.requestFocus() }
            }
            pendingRestore = false
        }
    }
}

/**
 * Tracks the last focused [FocusRequester] on a screen without snapshot-state churn so dismissing
 * any modal dialog cleanly returns TV 5-way D-pad focus to the triggering item (UI-P0-13).
 */
@Stable
internal class TvFocusRestoreScope {
    var lastFocused: FocusRequester? = null
        private set

    private val keyedRequesters = HashMap<String, FocusRequester>()

    fun record(requester: FocusRequester) {
        lastFocused = requester
    }

    fun rememberRequester(key: String): FocusRequester =
        keyedRequesters.getOrPut(key) { FocusRequester() }

    fun mark(key: String) {
        lastFocused = rememberRequester(key)
    }

    fun restoreTarget(): FocusRequester? = lastFocused
}

@Composable
internal fun rememberTvFocusRestoreScope(): TvFocusRestoreScope = remember { TvFocusRestoreScope() }

/**
 * Styled confirmation dialog replacing raw Material 3 AlertDialogs (UI-P2-05, UI-P1-14).
 * Always places initial TV focus on the safe Cancel/Keep button; destructive actions are
 * never pre-selected as primary fill.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DialbirdConfirmDialog(
    title: String,
    body: String,
    confirmLabel: String,
    cancelLabel: String = stringResource(R.string.common_cancel),
    destructive: Boolean = false,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val cancelFocus = remember { FocusRequester() }
    AdaptiveDialogScaffold(
        title = title,
        onDismissRequest = onDismiss,
        maxWidth = 460.dp,
        initialFocusRequester = cancelFocus,
        footer = {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DialbirdActionPill(
                    label = cancelLabel,
                    selected = false,
                    focusRequester = cancelFocus,
                    onClick = onDismiss,
                )
                DialbirdActionPill(
                    label = confirmLabel,
                    selected = !destructive,
                    accentTint = if (destructive) DialbirdRose else DialbirdGold,
                    onClick = onConfirm,
                )
            }
        },
    ) {
        Text(
            text = body,
            color = DialbirdTextMuted,
            fontSize = 13.sp,
            lineHeight = 19.sp,
            modifier = Modifier.verticalScroll(rememberScrollState()),
        )
    }
}

/**
 * Dialbird-themed Compose DatePicker dialog replacing legacy Holo android.app.DatePickerDialog (UI-P2-05).
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun DialbirdDatePickerDialog(
    initialDate: LocalDate,
    title: String = stringResource(R.string.common_select_date),
    onDateSelected: (LocalDate) -> Unit,
    onDismiss: () -> Unit,
) {
    val initialUtcMs = remember(initialDate) {
        initialDate.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
    }
    val pickerState = rememberDatePickerState(initialSelectedDateMillis = initialUtcMs)
    val palette = LocalDialbirdColors.current
    val cancelFocus = remember { FocusRequester() }
    AdaptiveDialogScaffold(
        title = title,
        onDismissRequest = onDismiss,
        maxWidth = 420.dp,
        initialFocusRequester = cancelFocus,
        footer = {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DialbirdActionPill(
                    label = stringResource(R.string.common_cancel),
                    focusRequester = cancelFocus,
                    onClick = onDismiss,
                )
                DialbirdActionPill(
                    label = stringResource(R.string.common_confirm),
                    selected = true,
                    accentTint = DialbirdGold,
                    enabled = pickerState.selectedDateMillis != null,
                    onClick = {
                        val ms = pickerState.selectedDateMillis ?: return@DialbirdActionPill
                        val chosen = Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC).toLocalDate()
                        onDateSelected(chosen)
                    },
                )
            }
        },
    ) {
        Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
            DatePicker(
                state = pickerState,
                title = null,
                headline = null,
                showModeToggle = true,
                colors = DatePickerDefaults.colors(
                    containerColor = palette.card,
                    titleContentColor = palette.textPrimary,
                    headlineContentColor = palette.textPrimary,
                    weekdayContentColor = palette.textMuted,
                    subheadContentColor = palette.textMuted,
                    navigationContentColor = palette.textPrimary,
                    yearContentColor = palette.textPrimary,
                    currentYearContentColor = palette.accentText,
                    selectedYearContentColor = if (palette.isDark) Color(0xFF0A110E) else palette.onAccent,
                    selectedYearContainerColor = palette.accent,
                    dayContentColor = palette.textPrimary,
                    disabledDayContentColor = palette.textSubtle,
                    selectedDayContentColor = if (palette.isDark) Color(0xFF0A110E) else palette.onAccent,
                    selectedDayContainerColor = palette.accent,
                    todayContentColor = palette.accentText,
                    todayDateBorderColor = palette.accentText,
                    dividerColor = palette.cardDivider,
                ),
            )
        }
    }
}

/**
 * Dialbird-themed Compose TimePicker dialog replacing legacy Holo android.app.TimePickerDialog (UI-P2-05).
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun DialbirdTimePickerDialog(
    initialHour: Int,
    initialMinute: Int,
    is24Hour: Boolean,
    title: String = stringResource(R.string.common_select_time),
    onTimeSelected: (hour: Int, minute: Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val pickerState = rememberTimePickerState(
        initialHour = initialHour.coerceIn(0, 23),
        initialMinute = initialMinute.coerceIn(0, 59),
        is24Hour = is24Hour,
    )
    val palette = LocalDialbirdColors.current
    val cancelFocus = remember { FocusRequester() }
    AdaptiveDialogScaffold(
        title = title,
        onDismissRequest = onDismiss,
        maxWidth = 380.dp,
        initialFocusRequester = cancelFocus,
        footer = {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DialbirdActionPill(
                    label = stringResource(R.string.common_cancel),
                    focusRequester = cancelFocus,
                    onClick = onDismiss,
                )
                DialbirdActionPill(
                    label = stringResource(R.string.common_confirm),
                    selected = true,
                    accentTint = DialbirdGold,
                    onClick = { onTimeSelected(pickerState.hour, pickerState.minute) },
                )
            }
        },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            TimePicker(
                state = pickerState,
                colors = TimePickerDefaults.colors(
                    clockDialColor = DialbirdCardSurfaceFocused,
                    clockDialSelectedContentColor = if (palette.isDark) Color(0xFF0A110E) else palette.onAccent,
                    clockDialUnselectedContentColor = palette.textPrimary,
                    selectorColor = palette.accent,
                    containerColor = palette.card,
                    periodSelectorBorderColor = palette.borderSubtle,
                    periodSelectorSelectedContainerColor = palette.accent,
                    periodSelectorUnselectedContainerColor = palette.pillIdle,
                    periodSelectorSelectedContentColor = if (palette.isDark) Color(0xFF0A110E) else palette.onAccent,
                    periodSelectorUnselectedContentColor = palette.textMuted,
                    timeSelectorSelectedContainerColor = palette.cardFocused,
                    timeSelectorUnselectedContainerColor = palette.pillIdle,
                    timeSelectorSelectedContentColor = palette.accentText,
                    timeSelectorUnselectedContentColor = palette.textPrimary,
                ),
            )
        }
    }
}
