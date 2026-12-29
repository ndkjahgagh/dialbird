package com.dialbird.app.ui.theme

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreInterceptKeyBeforeSoftKeyboard
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.ui.DialbirdKeyCharResult
import com.dialbird.app.ui.PlatformBackHandler
import com.dialbird.app.ui.dialbirdIsCanceled
import com.dialbird.app.ui.dialbirdKeyChar
import com.dialbird.app.ui.dialbirdRepeatCount
import com.dialbird.app.ui.isBackOrEscapeKey
import com.dialbird.app.ui.isConfirmKeyPress
import com.dialbird.app.ui.isDeleteKey
import com.dialbird.app.ui.isDpadDownKey
import com.dialbird.app.ui.isDpadLeftKey
import com.dialbird.app.ui.isDpadRightKey
import com.dialbird.app.ui.isDpadUpKey
import com.dialbird.app.ui.platformImeVisible
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource

@Composable
fun clubhouseFieldColors(): TextFieldColors {
    val palette = LocalDialbirdColors.current
    val idleContainer = if (palette.isDark) palette.drawer else palette.pillIdle
    val focusedContainer = if (palette.isDark) palette.cardFocused else palette.card
    return OutlinedTextFieldDefaults.colors(
        focusedTextColor = palette.textPrimary,
        unfocusedTextColor = palette.textPrimary,
        disabledTextColor = palette.textSubtle,
        errorTextColor = palette.textPrimary,
        focusedLabelColor = palette.accentText,
        unfocusedLabelColor = palette.textMuted,
        errorLabelColor = palette.error,
        focusedPlaceholderColor = palette.textMuted,
        unfocusedPlaceholderColor = palette.textMuted,
        focusedSupportingTextColor = palette.textMuted,
        unfocusedSupportingTextColor = palette.textMuted,
        errorSupportingTextColor = palette.error,
        focusedBorderColor = palette.focusRing,
        unfocusedBorderColor = palette.fieldOutline,
        disabledBorderColor = palette.fieldOutline.copy(alpha = 0.5f),
        errorBorderColor = palette.error,
        cursorColor = palette.accentText,
        errorCursorColor = palette.error,
        focusedContainerColor = focusedContainer,
        unfocusedContainerColor = idleContainer,
        errorContainerColor = idleContainer,
        disabledContainerColor = palette.canvas,
    )
}

/**
 * TV-safe OutlinedTextField with explicit Browse Mode vs. Edit Mode on Android TV (UI-P1-10, UI-P2-06).
 * - On TV, D-pad traversal moves freely Up/Down/Left/Right without popping the IME, and displays a
 *   clear "OK to edit" / "Editing" visual & TalkBack state signifier.
 * - Pressing OK/Enter or typing a printable hardware key enters Edit Mode immediately.
 * - Pressing Back/Escape or IME Done exits Edit Mode back to Browse Mode without dismissing dialogs.
 * - Supports [isError] / [errorMessage] semantics and [editTrigger] (for Ctrl+F hardware shortcut).
 */
internal class PendingEchoQueue(private val maxSize: Int = DEFAULT_MAX_SIZE) {
    private val queue = ArrayDeque<String>()

    fun recordEmit(text: String) {
        while (queue.size >= maxSize) {
            queue.removeFirst()
        }
        queue.addLast(text)
    }

    /**
     * Returns true when [incoming] matches a pending local emit in FIFO order, discarding
     * any earlier coalesced entries so stale echoes cannot later masquerade as external updates.
     */
    fun consumeEcho(incoming: String): Boolean {
        val idx = queue.indexOfFirst { it == incoming }
        if (idx < 0) return false
        repeat(idx + 1) { queue.removeFirst() }
        return true
    }

    fun clear() {
        queue.clear()
    }

    val size: Int get() = queue.size

    companion object {
        const val DEFAULT_MAX_SIZE = 64
    }
}

private class ClubhouseFieldKeyState {
    var imeRequestedThisEdit: Boolean = false
    var imeSeenWhileEditing: Boolean = false
    var confirmArmed: Boolean = false
    var searchArmed: Key? = null
    var backArmed: Boolean = false
    var dpadMoveConsumedDir: FocusDirection? = null

    fun resetIme() {
        searchArmed = null
        imeRequestedThisEdit = false
        imeSeenWhileEditing = false
    }

    fun resetAll() {
        resetIme()
        confirmArmed = false
        backArmed = false
        dpadMoveConsumedDir = null
    }
}

@Composable
fun ClubhouseTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    singleLine: Boolean = true,
    minLines: Int = 1,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    label: @Composable (() -> Unit)? = null,
    placeholder: @Composable (() -> Unit)? = null,
    supportingText: @Composable (() -> Unit)? = null,
    trailingIcon: @Composable (() -> Unit)? = null,
    isError: Boolean = false,
    errorMessage: String? = null,
    editTrigger: Int = 0,
    colors: TextFieldColors = clubhouseFieldColors(),
    keyboardOptions: KeyboardOptions = KeyboardOptions(
        imeAction = if (singleLine) ImeAction.Done else ImeAction.Default,
    ),
    keyboardActions: KeyboardActions? = null,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    forceLtr: Boolean = false,
    onDone: (() -> Unit)? = null,
    onSearch: (() -> Unit)? = null,
) {
    val isTv = LocalIsTvDevice.current

    var editing by remember { mutableStateOf(false) }
    var hasFocus by remember { mutableStateOf(false) }
    val keyState = remember { ClubhouseFieldKeyState() }
    var textFieldValue by remember { mutableStateOf(TextFieldValue(value, TextRange(value.length))) }
    val pendingEchoes = remember { PendingEchoQueue() }
    var lastExternalValue by remember { mutableStateOf(value) }

    // Sync genuine external updates without clobbering newer bursts when our own async echoes arrive late.
    LaunchedEffect(value) {
        val isEchoOfOwnEdit = pendingEchoes.consumeEcho(value)
        val isExternalChange = value != lastExternalValue && !isEchoOfOwnEdit
        lastExternalValue = value
        if (isExternalChange) {
            pendingEchoes.clear()
            if (textFieldValue.text != value) {
                textFieldValue = TextFieldValue(text = value, selection = TextRange(value.length))
            }
        }
    }
    // Re-sync after two idle frames only if the caller genuinely rejected/filtered the edit (no newer keystroke).
    LaunchedEffect(textFieldValue.text, value) {
        val pendingText = textFieldValue.text
        if (pendingText != value) {
            withFrameNanos { }
            withFrameNanos { }
            if (textFieldValue.text == pendingText && value != pendingText && value == lastExternalValue) {
                val selStart = textFieldValue.selection.start.coerceIn(0, value.length)
                val selEnd = textFieldValue.selection.end.coerceIn(0, value.length)
                textFieldValue = TextFieldValue(text = value, selection = TextRange(selStart, selEnd))
                pendingEchoes.clear()
            }
        }
    }
    LaunchedEffect(editTrigger) {
        if (editTrigger > 0 && isTv && enabled) {
            keyState.resetIme()
            editing = true
        }
    }

    // Keep the newest typed buffer visible across frames so fast typing/deleting never drops characters.
    val displayedValue = textFieldValue

    // A floating TV number pad can be visible without intersecting this dialog.
    // Latch its real visibility, independent of the inset height used for layout.
    val imeVisible by rememberUpdatedState(isTv && editing && platformImeVisible())
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current

    // Under targetSdk 36 Predictive Back, ComponentDialog dispatches TV Back via OnBackInvokedDispatcher
    // rather than KeyEvent.KEYCODE_BACK; intercept here so Back exits Edit Mode without dismissing dialogs.
    PlatformBackHandler(enabled = isTv && editing) {
        keyState.backArmed = false
        editing = false
        keyState.resetIme()
        keyboard?.hide()
    }

    LaunchedEffect(editing, isTv, enabled) {
        if (!isTv) return@LaunchedEffect
        if (!enabled) {
            editing = false
            keyState.resetAll()
            return@LaunchedEffect
        }
        if (editing) {
            if (!keyState.imeRequestedThisEdit) {
                // Wait one frame after readOnly flips false before requesting IME so a prior field's
                // closing IME animation cannot prematurely latch imeSeenWhileEditing.
                withFrameNanos { }
                keyboard?.show()
                keyState.imeRequestedThisEdit = true
            }
            // A visibility change can arrive during the frame above. Observe
            // the current value as well as later transitions without cancelling
            // the request when the keyboard appears. Hardware-only edits have
            // no visible -> hidden transition and retain their key handling.
            snapshotFlow { imeVisible }.collect { visible ->
                if (visible) {
                    keyState.imeSeenWhileEditing = true
                } else if (keyState.imeSeenWhileEditing) {
                    editing = false
                    keyState.resetIme()
                }
            }
        } else {
            keyState.resetIme()
        }
    }

    fun handleEditBack(event: KeyEvent): Boolean {
        if (!editing || !event.isBackOrEscapeKey()) return false
        when (event.type) {
            KeyEventType.KeyDown -> if (event.dialbirdRepeatCount == 0) keyState.backArmed = true
            KeyEventType.KeyUp -> {
                val fire = keyState.backArmed && !event.dialbirdIsCanceled
                keyState.backArmed = false
                if (fire) {
                    editing = false
                    keyState.resetIme()
                    keyboard?.hide()
                }
            }
        }
        return true
    }

    val browseHintDesc = stringResource(Res.string.a11y_tv_field_browse_hint)
    val editHintDesc = stringResource(Res.string.a11y_tv_field_edit_hint)
    val tvBehavior = if (!isTv) {
        Modifier
    } else {
        Modifier
            .semantics {
                stateDescription = if (editing) editHintDesc else browseHintDesc
            }
            .onFocusChanged { focusState ->
                hasFocus = focusState.hasFocus
                if (!focusState.hasFocus) {
                    editing = false
                    keyState.resetAll()
                }
            }
            // The TV keyboard can consume Back before Compose receives an ordinary
            // preview event, including keyboards that report zero occlusion. Complete
            // that same key press here and leave focus on the read-only field.
            .onPreInterceptKeyBeforeSoftKeyboard(::handleEditBack)
            .onPreviewKeyEvent { ev ->
                if (!editing) {
                    when {
                        // Ctrl+Alt is emitted for AltGr on some hardware keyboards.
                        ev.isMetaPressed || ev.isCtrlPressed != ev.isAltPressed -> false
                        ev.isConfirmKeyPress() -> {
                            when (ev.type) {
                                KeyEventType.KeyDown -> {
                                    if (ev.dialbirdRepeatCount == 0 && enabled) keyState.confirmArmed = true
                                    true
                                }
                                KeyEventType.KeyUp -> {
                                    val fire = keyState.confirmArmed && enabled && !ev.dialbirdIsCanceled
                                    keyState.confirmArmed = false
                                    if (fire) {
                                        keyState.resetIme()
                                        editing = true
                                    }
                                    true
                                }
                                else -> false
                            }
                        }
                        ev.isDpadDownKey() -> {
                            when (ev.type) {
                                KeyEventType.KeyDown -> {
                                    val moved = focusManager.moveFocus(FocusDirection.Down)
                                    keyState.dpadMoveConsumedDir = if (moved) FocusDirection.Down else null
                                    moved
                                }
                                KeyEventType.KeyUp -> {
                                    val consumed = keyState.dpadMoveConsumedDir == FocusDirection.Down
                                    if (consumed) keyState.dpadMoveConsumedDir = null
                                    consumed
                                }
                                else -> false
                            }
                        }
                        ev.isDpadUpKey() -> {
                            when (ev.type) {
                                KeyEventType.KeyDown -> {
                                    val moved = focusManager.moveFocus(FocusDirection.Up)
                                    keyState.dpadMoveConsumedDir = if (moved) FocusDirection.Up else null
                                    moved
                                }
                                KeyEventType.KeyUp -> {
                                    val consumed = keyState.dpadMoveConsumedDir == FocusDirection.Up
                                    if (consumed) keyState.dpadMoveConsumedDir = null
                                    consumed
                                }
                                else -> false
                            }
                        }
                        ev.isDpadLeftKey() -> {
                            when (ev.type) {
                                KeyEventType.KeyDown -> {
                                    val moved = focusManager.moveFocus(FocusDirection.Left)
                                    keyState.dpadMoveConsumedDir = if (moved) FocusDirection.Left else null
                                    moved
                                }
                                KeyEventType.KeyUp -> {
                                    val consumed = keyState.dpadMoveConsumedDir == FocusDirection.Left
                                    if (consumed) keyState.dpadMoveConsumedDir = null
                                    consumed
                                }
                                else -> false
                            }
                        }
                        ev.isDpadRightKey() -> {
                            when (ev.type) {
                                KeyEventType.KeyDown -> {
                                    val moved = focusManager.moveFocus(FocusDirection.Right)
                                    keyState.dpadMoveConsumedDir = if (moved) FocusDirection.Right else null
                                    moved
                                }
                                KeyEventType.KeyUp -> {
                                    val consumed = keyState.dpadMoveConsumedDir == FocusDirection.Right
                                    if (consumed) keyState.dpadMoveConsumedDir = null
                                    consumed
                                }
                                else -> false
                            }
                        }
                        ev.isDeleteKey() -> {
                            if (ev.type == KeyEventType.KeyDown && enabled) {
                                editing = true
                                keyState.imeRequestedThisEdit = true
                                if (textFieldValue.text.isNotEmpty()) {
                                    val next = browseBackspace(textFieldValue)
                                    val changed = next.text != textFieldValue.text
                                    textFieldValue = next
                                    if (changed) {
                                        pendingEchoes.recordEmit(next.text)
                                        onValueChange(next.text)
                                    }
                                }
                                true
                            } else {
                                false
                            }
                        }
                        else -> {
                            // UI-P1-10: Auto-enter Edit Mode on printable hardware keyboard keystrokes.
                            if (enabled && ev.type == KeyEventType.KeyDown) {
                                when (val kcRes = ev.dialbirdKeyChar()) {
                                    DialbirdKeyCharResult.CombiningAccent -> {
                                        // Dead key diacritic: hand off to native OutlinedTextField composition.
                                        keyState.imeRequestedThisEdit = true
                                        editing = true
                                        false
                                    }
                                    is DialbirdKeyCharResult.Printable -> {
                                        val next = browseInsert(textFieldValue, kcRes.text)
                                        textFieldValue = next
                                        pendingEchoes.recordEmit(next.text)
                                        onValueChange(next.text)
                                        keyState.imeRequestedThisEdit = true
                                        editing = true
                                        true
                                    }
                                    DialbirdKeyCharResult.None -> false
                                }
                            } else {
                                false
                            }
                        }
                    }
                } else {
                    when {
                        ev.isBackOrEscapeKey() -> handleEditBack(ev)
                        ev.isDpadDownKey() -> {
                            val cursorEnd = displayedValue.selection.end.coerceIn(0, displayedValue.text.length)
                            val onLastLine = singleLine || '\n' !in displayedValue.text.substring(cursorEnd)
                            if (!imeVisible && onLastLine) {
                                if (ev.type == KeyEventType.KeyDown) {
                                    editing = false
                                    keyState.resetIme()
                                    focusManager.moveFocus(FocusDirection.Down)
                                }
                                true
                            } else {
                                false
                            }
                        }
                        ev.isDpadUpKey() -> {
                            val cursorStart = displayedValue.selection.start.coerceIn(0, displayedValue.text.length)
                            val onFirstLine = singleLine || '\n' !in displayedValue.text.substring(0, cursorStart)
                            if (!imeVisible && onFirstLine) {
                                if (ev.type == KeyEventType.KeyDown) {
                                    editing = false
                                    keyState.resetIme()
                                    focusManager.moveFocus(FocusDirection.Up)
                                }
                                true
                            } else {
                                false
                            }
                        }
                        ev.isDpadLeftKey() || ev.isDpadRightKey() -> {
                            if (!imeVisible && singleLine && displayedValue.text.isEmpty()) {
                                if (ev.type == KeyEventType.KeyDown && ev.dialbirdRepeatCount == 0) {
                                    editing = false
                                    keyState.resetIme()
                                    keyboard?.hide()
                                    focusManager.moveFocus(
                                        if (ev.isDpadLeftKey()) FocusDirection.Left else FocusDirection.Right,
                                    )
                                }
                                true
                            } else {
                                false
                            }
                        }
                        else -> false
                    }
                }
            }
            .pointerInput(enabled) {
                if (enabled) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        keyState.resetIme()
                        editing = true
                    }
                }
            }
    }

    val submitAction = onSearch ?: onDone
    fun submitField() {
        editing = false
        keyState.resetIme()
        keyboard?.hide()
        submitAction?.invoke()
    }
    val submitKeys = if (enabled && submitAction != null) {
        Modifier.onFocusChanged { if (!it.hasFocus) keyState.searchArmed = null }
            .onPreviewKeyEvent { event ->
                if (isTv && !editing) return@onPreviewKeyEvent false
                if (event.key != Key.Enter && event.key != Key.NumPadEnter) return@onPreviewKeyEvent false
                when (event.type) {
                    KeyEventType.KeyDown -> if (event.dialbirdRepeatCount == 0) keyState.searchArmed = event.key
                    KeyEventType.KeyUp -> {
                        // Observe every release, including one delivered after focus moved. JVM uses this
                        // event to retire the held key before the next physical press.
                        val submit = !event.dialbirdIsCanceled && keyState.searchArmed == event.key
                        keyState.searchArmed = null
                        if (submit) submitField()
                    }
                }
                true
            }
    } else Modifier
    val resolvedActions = remember(keyboardActions, keyboard, focusManager, submitAction) {
        keyboardActions ?: KeyboardActions(
            onSearch = { submitField() },
            onDone = { submitField() },
            onNext = {
                editing = false
                keyState.resetIme()
                keyboard?.hide()
                focusManager.moveFocus(FocusDirection.Down)
            },
        )
    }

    val baseTextStyle = LocalTextStyle.current
    val effectiveTextStyle = if (forceLtr) {
        baseTextStyle.copy(textDirection = TextDirection.Ltr)
    } else {
        baseTextStyle
    }

    val resolvedColors = if (isTv && editing && !isError) {
        colors.copy(
            focusedIndicatorColor = DialbirdAccentText,
            cursorColor = DialbirdAccentText,
        )
    } else {
        colors
    }

    val showTvModeBadge = isTv && enabled && (hasFocus || editing)
    val resolvedTrailingIcon: (@Composable () -> Unit)? = when {
        trailingIcon != null && showTvModeBadge -> {
            {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.padding(end = 4.dp),
                ) {
                    TvFieldModeBadge(editing = editing)
                    trailingIcon()
                }
            }
        }
        trailingIcon != null -> trailingIcon
        showTvModeBadge -> {
            {
                Box(modifier = Modifier.padding(end = 6.dp)) {
                    TvFieldModeBadge(editing = editing)
                }
            }
        }
        else -> null
    }

    val resolvedSupportingText: (@Composable () -> Unit)? = when {
        supportingText != null -> supportingText
        isError && !errorMessage.isNullOrBlank() -> {
            { Text(errorMessage, color = DialbirdRose, fontSize = 12.sp) }
        }
        else -> null
    }

    val errorSemanticsMod = if (isError && !errorMessage.isNullOrBlank()) {
        Modifier.semantics { error(errorMessage) }
    } else {
        Modifier
    }

    OutlinedTextField(
        value = displayedValue,
        onValueChange = { next ->
            val textChanged = next.text != textFieldValue.text
            textFieldValue = next
            if (textChanged) {
                pendingEchoes.recordEmit(next.text)
                onValueChange(next.text)
            }
        },
        modifier = modifier.then(errorSemanticsMod).then(tvBehavior).then(submitKeys),
        enabled = enabled,
        readOnly = isTv && !editing,
        isError = isError,
        textStyle = effectiveTextStyle,
        singleLine = singleLine,
        minLines = minLines,
        maxLines = maxLines,
        label = label,
        placeholder = placeholder,
        supportingText = resolvedSupportingText,
        trailingIcon = resolvedTrailingIcon,
        keyboardOptions = when {
            onSearch != null -> keyboardOptions.copy(imeAction = ImeAction.Search)
            onDone != null -> keyboardOptions.copy(imeAction = ImeAction.Done)
            else -> keyboardOptions
        },
        keyboardActions = resolvedActions,
        visualTransformation = visualTransformation,
        shape = DialbirdShapeControl,
        colors = resolvedColors,
    )
}

@Composable
private fun TvFieldModeBadge(editing: Boolean) {
    val palette = LocalDialbirdColors.current
    val badgeText = stringResource(if (editing) Res.string.a11y_tv_editing_badge else Res.string.a11y_tv_ok_to_edit)
    val badgeTint = if (editing) palette.accentText else palette.focusRing
    Box(
        modifier = Modifier
            .widthIn(max = 112.dp)
            .drawWithCache {
                val sw = CinemaTokens.BorderWidthHairline.toPx()
                val half = sw / 2f
                val r = CinemaTokens.RadiusBadge.toPx()
                val cr = CornerRadius(r, r)
                val insetCr = CornerRadius((r - half).coerceAtLeast(0f))
                val insetSize = Size((size.width - sw).coerceAtLeast(0f), (size.height - sw).coerceAtLeast(0f))
                val stroke = Stroke(width = sw)
                val fill = badgeTint.copy(alpha = 0.14f)
                val outline = badgeTint.copy(alpha = 0.7f)
                onDrawBehind {
                    drawRoundRect(fill, cornerRadius = cr)
                    drawRoundRect(outline, Offset(half, half), insetSize, insetCr, style = stroke)
                }
            }
            .padding(horizontal = 6.dp, vertical = 2.dp),
    ) {
        Text(
            text = badgeText,
            color = badgeTint,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

// JVM and Android ICU both support extended grapheme clusters. Use the entire
// cluster when an external selection accidentally lands within a surrogate pair.
private val grapheme by lazy { Regex("\\X") }

internal fun browseInsert(value: TextFieldValue, input: String): TextFieldValue {
    var start = value.selection.min
    var end = value.selection.max
    // Do not split a surrogate pair or the glyph formed by a combining sequence.
    for (match in grapheme.findAll(value.text)) {
        if (start > match.range.first && start in match.range) {
            start = if (value.selection.collapsed) match.range.last + 1 else match.range.first
        }
        if (end in match.range) {
            if (end > match.range.first) end = match.range.last + 1
            break
        }
    }
    return TextFieldValue(value.text.replaceRange(start, end, input), TextRange(start + input.length))
}

internal fun browseBackspace(value: TextFieldValue): TextFieldValue {
    val selection = value.selection
    if (selection.max == 0) return value
    val first = if (selection.collapsed) selection.min - 1 else selection.min
    var start = first
    var end = selection.max
    for (match in grapheme.findAll(value.text)) {
        if (first in match.range) start = match.range.first
        if (selection.max - 1 in match.range) {
            end = match.range.last + 1
            break
        }
    }
    return TextFieldValue(value.text.removeRange(start, end), TextRange(start))
}
