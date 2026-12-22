package com.dialbird.app.ui

import androidx.compose.foundation.background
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDefaults
import androidx.compose.material3.DisplayMode
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TimePickerDefaults
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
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
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource
import com.dialbird.app.ui.theme.CinemaTokens
import com.dialbird.app.ui.theme.DialbirdShapeDialog
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.LocalVideoOverlaySurface
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdCardSurfaceFocused
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

@Composable
fun AdaptiveDialog(
    onDismissRequest: () -> Unit,
    maxWidth: Dp = 640.dp,
    alignEnd: Boolean = false,
    content: @Composable BoxWithConstraintsScope.() -> Unit,
) {
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val windowBoundsPx = rememberPlatformDialogBoundsPx()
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
        ProvidePlatformBackHost {
            // Desktop scenes can receive Escape without a window navigation dispatcher.
            // Register dismissal first so nested back handlers still take precedence.
            if (PlatformSystemInfo.sdkInt == 0) {
                PlatformBackHandler(onBack = onDismissRequest)
            }
            PlatformDialogDecorEffect()
            val panelWidth = (width - horizontalMargin).coerceIn(1.dp, maxWidth)
            val panelHeight = (height - verticalMargin).coerceAtLeast(1.dp)
            if (alignEnd && isTv) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .dialbirdPlatformBackDispatch()
                        .imePadding()
                        .padding(horizontal = horizontalMargin / 2, vertical = verticalMargin / 2),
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
                    Modifier
                        .dialbirdPlatformBackDispatch()
                        .imePadding()
                        .widthIn(max = panelWidth)
                        .heightIn(max = panelHeight),
                    contentAlignment = Alignment.Center,
                    content = content,
                )
            }
        }
    }
}

/**
 * Standard 3-zone dialog scaffold (pinned header, weight(1f, fill = false) flexible body, pinned footer)
 * so action footers stay reachable when the soft keyboard opens or lists grow tall (U-H3, UI-P0-13, UI-P1-19).
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun AdaptiveDialogScaffold(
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
    val fallbackCloseFocus = remember { FocusRequester() }
    val resolvedCloseFocus = closeFocusRequester ?: fallbackCloseFocus
    val targetInitialFocus = initialFocusRequester ?: if (autoFocusCloseOnTv) resolvedCloseFocus else null
    AdaptiveDialog(onDismissRequest = { if (dismissEnabled) onDismissRequest() }, maxWidth = maxWidth, alignEnd = alignEnd) {
        val windowInfo = LocalWindowInfo.current
        var initialFocusApplied by remember(targetInitialFocus) { mutableStateOf(false) }
        LaunchedEffect(targetInitialFocus, isTv, isKeyboardMode, windowInfo.isWindowFocused) {
            if ((isTv || isKeyboardMode) && targetInitialFocus != null && !initialFocusApplied) {
                val maxAttempts = if (windowInfo.isWindowFocused) 5 else 1
                repeat(maxAttempts) {
                    if (initialFocusApplied) return@repeat
                    withFrameNanos { }
                    val ok = runCatching { targetInitialFocus.requestFocus() }.getOrDefault(false)
                    if (ok && windowInfo.isWindowFocused) {
                        initialFocusApplied = true
                        return@repeat
                    }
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
                        val sw = CinemaTokens.BorderWidthHairline.toPx()
                        val half = sw / 2f
                        val r = CinemaTokens.RadiusDialog.toPx()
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
                            label = stringResource(Res.string.common_close),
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
 * Restores TV D-pad focus to [restoreTarget] (or [restoreTargetProvider]), falling back to
 * [fallbackTarget] (or [fallbackTargetProvider]) whenever a transient overlay/dialog closes and
 * the primary requester is absent or detached.
 */
@Composable
fun RestoreFocusOnOverlayDismiss(
    overlayOpen: Boolean,
    restoreTarget: FocusRequester? = null,
    enabled: Boolean = true,
    restoreTargetProvider: (() -> FocusRequester?)? = null,
    fallbackTarget: FocusRequester? = null,
    fallbackTargetProvider: (() -> FocusRequester?)? = null,
) {
    val windowInfo = LocalWindowInfo.current
    val ensureHostFocus = rememberEnsureHostFocus()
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
            val fallback = fallbackTargetProvider?.invoke() ?: fallbackTarget
            if (target != null || fallback != null) {
                ensureHostFocus()
                val restored = if (target != null) {
                    runCatching { target.requestFocus() }.getOrDefault(false)
                } else {
                    false
                }
                if (!restored && fallback != null && fallback !== target) {
                    runCatching { fallback.requestFocus() }
                }
            }
            pendingRestore = false
        }
    }
}

/**
 * Tracks the last focused [FocusRequester] on a screen without snapshot-state churn so dismissing
 * any modal dialog cleanly returns TV 5-way D-pad focus to the triggering item (UI-P0-13).
 *
 * Uses a bounded access-ordered LRU cache so long TV browsing sessions never leak focus keys
 * or restore stale/evicted entries.
 */
@Stable
class TvFocusRestoreScope(
    private val savedKeyState: MutableState<String?>? = null,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) {
    init {
        require(maxEntries >= 1) { "maxEntries must be >= 1" }
    }

    var lastFocused: FocusRequester? = null
        private set

    private var lastFocusedKey: String? = null

    private val keyedRequesters = LinkedHashMap<String, FocusRequester>(32, 0.75f, true)

    val cachedKeyCount: Int
        get() = keyedRequesters.size

    fun containsKey(key: String): Boolean = key in keyedRequesters

    fun record(requester: FocusRequester) {
        lastFocused = requester
        lastFocusedKey = keyedRequesters.entries.firstOrNull { it.value === requester }?.key
    }

    fun rememberRequester(key: String): FocusRequester {
        val requester = keyedRequesters.getOrPut(key) { FocusRequester() }
        trimToMaxEntries()
        return requester
    }

    fun mark(key: String) {
        savedKeyState?.value = key
        lastFocusedKey = key
        lastFocused = rememberRequester(key)
    }

    fun evict(key: String) {
        val removed = keyedRequesters.remove(key)
        if (savedKeyState?.value == key) {
            savedKeyState.value = null
        }
        if (lastFocusedKey == key || (removed != null && lastFocused === removed)) {
            lastFocused = null
            lastFocusedKey = null
        }
    }

    fun retainKeys(activeKeys: Set<String>) {
        if (keyedRequesters.isEmpty()) return
        val iter = keyedRequesters.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (entry.key !in activeKeys) {
                iter.remove()
                onEntryEvicted(entry.key, entry.value)
            }
        }
    }

    fun clear() {
        keyedRequesters.clear()
        lastFocused = null
        lastFocusedKey = null
        savedKeyState?.value = null
    }

    fun restoreTarget(): FocusRequester? {
        val staleKey = lastFocusedKey
        if (staleKey != null && staleKey !in keyedRequesters) {
            lastFocused = null
            lastFocusedKey = null
        }
        val savedKey = savedKeyState?.value
        if (savedKey != null && savedKey !in keyedRequesters) {
            savedKeyState.value = null
        }
        return lastFocused ?: savedKeyState?.value?.let { keyedRequesters[it] }
    }

    private fun trimToMaxEntries() {
        if (keyedRequesters.size <= maxEntries) return
        val iter = keyedRequesters.entries.iterator()
        while (keyedRequesters.size > maxEntries && iter.hasNext()) {
            val eldest = iter.next()
            iter.remove()
            onEntryEvicted(eldest.key, eldest.value)
        }
    }

    private fun onEntryEvicted(key: String, requester: FocusRequester) {
        if (savedKeyState?.value == key) {
            savedKeyState.value = null
        }
        if (lastFocusedKey == key || lastFocused === requester) {
            lastFocused = null
            lastFocusedKey = null
        }
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 128
    }
}

@Composable
fun rememberTvFocusRestoreScope(): TvFocusRestoreScope = remember { TvFocusRestoreScope() }

/**
 * Persists the marked focus key across transient unmounts (e.g. player overlay opening) inside a
 * [androidx.compose.runtime.saveable.SaveableStateHolder] section.
 */
@Composable
fun rememberSaveableTvFocusRestoreScope(): TvFocusRestoreScope {
    val savedKey = rememberSaveable { mutableStateOf<String?>(null) }
    return remember { TvFocusRestoreScope(savedKey) }
}

/**
 * Styled confirmation dialog replacing raw Material 3 AlertDialogs (UI-P2-05, UI-P1-14).
 * Always places initial TV focus on the safe Cancel/Keep button; destructive actions are
 * never pre-selected as primary fill.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DialbirdConfirmDialog(
    title: String,
    body: String,
    confirmLabel: String,
    cancelLabel: String = stringResource(Res.string.common_cancel),
    destructive: Boolean = false,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val cancelFocus = remember { FocusRequester() }
    val palette = LocalDialbirdColors.current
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
                    accentTint = if (destructive) palette.error else palette.accent,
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
fun DialbirdDatePickerDialog(
    initialDate: LocalDate,
    title: String = stringResource(Res.string.common_select_date),
    onDateSelected: (LocalDate) -> Unit,
    onDismiss: () -> Unit,
) {
    val isTv = LocalIsTvDevice.current
    val isKeyboardMode = LocalInputModeManager.current.inputMode == InputMode.Keyboard
    val initialUtcMs = remember(initialDate) {
        initialDate.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
    }
    val pickerState = rememberDatePickerState(
        initialSelectedDateMillis = initialUtcMs,
        initialDisplayMode = if (isTv || isKeyboardMode) DisplayMode.Input else DisplayMode.Picker,
    )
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
                    label = stringResource(Res.string.common_cancel),
                    focusRequester = cancelFocus,
                    onClick = onDismiss,
                )
                DialbirdActionPill(
                    label = stringResource(Res.string.common_confirm),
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
                    selectedYearContentColor = palette.onAccent,
                    selectedYearContainerColor = palette.accent,
                    dayContentColor = palette.textPrimary,
                    disabledDayContentColor = palette.textSubtle,
                    selectedDayContentColor = palette.onAccent,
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
fun DialbirdTimePickerDialog(
    initialHour: Int,
    initialMinute: Int,
    is24Hour: Boolean,
    title: String = stringResource(Res.string.common_select_time),
    onTimeSelected: (hour: Int, minute: Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val isTv = LocalIsTvDevice.current
    val isKeyboardMode = LocalInputModeManager.current.inputMode == InputMode.Keyboard
    val useStepperPicker = isTv || isKeyboardMode
    var stepHour by remember(initialHour) { mutableStateOf(initialHour.coerceIn(0, 23)) }
    var stepMinute by remember(initialMinute) { mutableStateOf(initialMinute.coerceIn(0, 59)) }
    val pickerState = rememberTimePickerState(
        initialHour = initialHour.coerceIn(0, 23),
        initialMinute = initialMinute.coerceIn(0, 59),
        is24Hour = is24Hour,
    )
    val palette = LocalDialbirdColors.current
    val initialFocus = remember { FocusRequester() }
    val hourLabel = stringResource(Res.string.settings_picker_hour_label)
    val minuteLabel = stringResource(Res.string.settings_picker_minute_label)
    AdaptiveDialogScaffold(
        title = title,
        onDismissRequest = onDismiss,
        maxWidth = 380.dp,
        initialFocusRequester = initialFocus,
        footer = {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DialbirdActionPill(
                    label = stringResource(Res.string.common_cancel),
                    focusRequester = if (useStepperPicker) null else initialFocus,
                    onClick = onDismiss,
                )
                DialbirdActionPill(
                    label = stringResource(Res.string.common_confirm),
                    selected = true,
                    accentTint = DialbirdGold,
                    onClick = {
                        if (useStepperPicker) {
                            onTimeSelected(stepHour, stepMinute)
                        } else {
                            onTimeSelected(pickerState.hour, pickerState.minute)
                        }
                    },
                )
            }
        },
    ) {
        if (useStepperPicker) {
            val (am, pm) = java.text.DateFormatSymbols.getInstance().amPmStrings
            val isPm = stepHour >= 12
            val displayHour = if (is24Hour) {
                stepHour.toString().padStart(2, '0')
            } else {
                val h12 = stepHour % 12
                (if (h12 == 0) 12 else h12).toString().padStart(2, '0')
            }
            val displayMinute = stepMinute.toString().padStart(2, '0')
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = if (is24Hour) "$displayHour:$displayMinute" else "$displayHour:$displayMinute ${if (isPm) pm else am}",
                    color = DialbirdWhite,
                    fontSize = 28.sp,
                    fontWeight = FontWeight.Bold,
                    style = com.dialbird.app.ui.theme.TabularTextStyle,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(hourLabel, color = DialbirdTextMuted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        DialbirdActionPill(
                            label = "+",
                            contentDescription = stringResource(Res.string.settings_picker_increase_a11y, hourLabel),
                            focusRequester = initialFocus,
                        ) {
                            stepHour = (stepHour + 1) % 24
                        }
                        Text(
                            text = displayHour,
                            color = DialbirdWhite,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                            style = com.dialbird.app.ui.theme.TabularTextStyle,
                        )
                        DialbirdActionPill(
                            label = "−",
                            contentDescription = stringResource(Res.string.settings_picker_decrease_a11y, hourLabel),
                        ) {
                            stepHour = (stepHour + 23) % 24
                        }
                    }
                    Text(":", color = DialbirdTextMuted, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(minuteLabel, color = DialbirdTextMuted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        DialbirdActionPill(
                            label = "+",
                            contentDescription = stringResource(Res.string.settings_picker_increase_a11y, minuteLabel),
                        ) {
                            stepMinute = (stepMinute + 1) % 60
                        }
                        Text(
                            text = displayMinute,
                            color = DialbirdWhite,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                            style = com.dialbird.app.ui.theme.TabularTextStyle,
                        )
                        DialbirdActionPill(
                            label = "−",
                            contentDescription = stringResource(Res.string.settings_picker_decrease_a11y, minuteLabel),
                        ) {
                            stepMinute = (stepMinute + 59) % 60
                        }
                    }
                    if (!is24Hour) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            DialbirdActionPill(
                                label = am,
                                selected = !isPm,
                            ) {
                                if (isPm) stepHour -= 12
                            }
                            DialbirdActionPill(
                                label = pm,
                                selected = isPm,
                            ) {
                                if (!isPm) stepHour += 12
                            }
                        }
                    }
                }
            }
        } else {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                TimePicker(
                    state = pickerState,
                    colors = TimePickerDefaults.colors(
                        clockDialColor = DialbirdCardSurfaceFocused,
                        clockDialSelectedContentColor = palette.onAccent,
                        clockDialContentColor = palette.textPrimary,
                        selectorColor = palette.accent,
                        containerColor = palette.card,
                        periodSelectorBorderColor = palette.borderSubtle,
                        periodSelectorSelectedContainerColor = palette.accent,
                        periodSelectorContainerColor = palette.pillIdle,
                        periodSelectorSelectedContentColor = palette.onAccent,
                        periodSelectorContentColor = palette.textMuted,
                        timeSelectorSelectedContainerColor = palette.cardFocused,
                        timeSelectorContainerColor = palette.pillIdle,
                        timeSelectorSelectedContentColor = palette.accentText,
                        timeSelectorContentColor = palette.textPrimary,
                    ),
                )
            }
        }
    }
}
