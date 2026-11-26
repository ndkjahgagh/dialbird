package com.dialbird.app.ui.theme

import android.app.UiModeManager
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.TextFieldColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection

@Composable
fun clubhouseFieldColors(): TextFieldColors = OutlinedTextFieldDefaults.colors(
    focusedTextColor = PlexWhite,
    unfocusedTextColor = PlexWhite,
    disabledTextColor = PlexTextSubtle,
    focusedLabelColor = PlexAccentText,
    unfocusedLabelColor = PlexTextMuted,
    focusedPlaceholderColor = PlexTextMuted,
    unfocusedPlaceholderColor = PlexTextMuted,
    focusedSupportingTextColor = PlexTextMuted,
    unfocusedSupportingTextColor = PlexTextMuted,
    focusedBorderColor = ClubhouseFocus,
    unfocusedBorderColor = PlexBorderSubtle,
    cursorColor = PlexAccentText,
    focusedContainerColor = PlexCardSurface,
    unfocusedContainerColor = PlexCardSurface,
    disabledContainerColor = PlexObsidian,
)

/**
 * TV-safe OutlinedTextField with explicit Browse Mode vs. Edit Mode on Android TV.
 * - On TV, D-pad traversal moves freely Up/Down/Left/Right without popping the IME.
 * - Pressing OK/Enter enters Edit Mode and shows the keyboard (also works with hardware keyboards).
 * - Pressing Back/Escape or IME Done exits Edit Mode back to Browse Mode without dismissing dialogs.
 * - On phones/tablets, behaves as a standard Material 3 OutlinedTextField using Dialbird theme colors.
 */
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
    colors: TextFieldColors = clubhouseFieldColors(),
    keyboardOptions: KeyboardOptions = KeyboardOptions(
        imeAction = if (singleLine) ImeAction.Done else ImeAction.Default,
    ),
    keyboardActions: KeyboardActions? = null,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    forceLtr: Boolean = false,
) {
    val context = LocalContext.current
    val isTv = remember(context) {
        val uiModeMgr = context.getSystemService(UiModeManager::class.java)
        uiModeMgr?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    }

    var editing by remember { mutableStateOf(false) }
    var imeRequestedThisEdit by remember { mutableStateOf(false) }
    var imeSeenWhileEditing by remember { mutableStateOf(false) }
    var confirmArmed by remember { mutableStateOf(false) }
    var backArmed by remember { mutableStateOf(false) }
    var textFieldValue by remember { mutableStateOf(TextFieldValue(value, TextRange(value.length))) }
    if (textFieldValue.text != value) {
        val clampedStart = textFieldValue.selection.start.coerceIn(0, value.length)
        val clampedEnd = textFieldValue.selection.end.coerceIn(0, value.length)
        textFieldValue = textFieldValue.copy(text = value, selection = TextRange(clampedStart, clampedEnd))
    }
    val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current

    // Under targetSdk 36 Predictive Back, ComponentDialog dispatches TV Back via OnBackInvokedDispatcher
    // rather than KeyEvent.KEYCODE_BACK; intercept here so Back exits Edit Mode without dismissing dialogs.
    BackHandler(enabled = isTv && editing) {
        backArmed = false
        editing = false
        imeRequestedThisEdit = false
        imeSeenWhileEditing = false
        keyboard?.hide()
    }

    LaunchedEffect(editing, imeVisible, isTv, enabled) {
        if (!isTv) return@LaunchedEffect
        if (!enabled) {
            editing = false
            imeRequestedThisEdit = false
            imeSeenWhileEditing = false
            confirmArmed = false
            backArmed = false
            return@LaunchedEffect
        }
        if (editing) {
            if (!imeRequestedThisEdit) {
                // Wait one frame after readOnly flips false before requesting IME so a prior field's
                // closing IME animation cannot prematurely latch imeSeenWhileEditing.
                withFrameNanos { }
                keyboard?.show()
                imeRequestedThisEdit = true
            } else if (imeVisible) {
                imeSeenWhileEditing = true
            } else if (imeSeenWhileEditing) {
                // Soft IME dismissed via Done or Back consumed by IME -> return to TV Browse Mode.
                editing = false
                imeRequestedThisEdit = false
                imeSeenWhileEditing = false
            }
        } else {
            imeRequestedThisEdit = false
            imeSeenWhileEditing = false
        }
    }

    val tvBehavior = if (!isTv) {
        Modifier
    } else {
        Modifier
            .onFocusChanged { focusState ->
                if (!focusState.hasFocus) {
                    editing = false
                    imeRequestedThisEdit = false
                    imeSeenWhileEditing = false
                    confirmArmed = false
                    backArmed = false
                }
            }
            .onPreviewKeyEvent { ev ->
                val key = ev.nativeKeyEvent
                if (!editing) {
                    when (key.keyCode) {
                        KeyEvent.KEYCODE_DPAD_CENTER,
                        KeyEvent.KEYCODE_ENTER,
                        KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                            when (key.action) {
                                KeyEvent.ACTION_DOWN -> {
                                    if (key.repeatCount == 0 && enabled) confirmArmed = true
                                    true
                                }
                                KeyEvent.ACTION_UP -> {
                                    if (confirmArmed && enabled) {
                                        confirmArmed = false
                                        imeRequestedThisEdit = false
                                        imeSeenWhileEditing = false
                                        editing = true
                                    }
                                    true
                                }
                                else -> false
                            }
                        }
                        KeyEvent.KEYCODE_DPAD_DOWN -> {
                            if (key.action == KeyEvent.ACTION_DOWN) {
                                focusManager.moveFocus(FocusDirection.Down)
                            }
                            true
                        }
                        KeyEvent.KEYCODE_DPAD_UP -> {
                            if (key.action == KeyEvent.ACTION_DOWN) {
                                focusManager.moveFocus(FocusDirection.Up)
                            }
                            true
                        }
                        KeyEvent.KEYCODE_DPAD_LEFT -> {
                            if (key.action == KeyEvent.ACTION_DOWN) {
                                focusManager.moveFocus(FocusDirection.Left)
                            }
                            true
                        }
                        KeyEvent.KEYCODE_DPAD_RIGHT -> {
                            if (key.action == KeyEvent.ACTION_DOWN) {
                                focusManager.moveFocus(FocusDirection.Right)
                            }
                            true
                        }
                        else -> false
                    }
                } else {
                    when (key.keyCode) {
                        KeyEvent.KEYCODE_BACK,
                        KeyEvent.KEYCODE_ESCAPE -> {
                            when (key.action) {
                                KeyEvent.ACTION_DOWN -> {
                                    if (key.repeatCount == 0) backArmed = true
                                    true
                                }
                                KeyEvent.ACTION_UP -> {
                                    if (backArmed) {
                                        backArmed = false
                                        editing = false
                                        imeRequestedThisEdit = false
                                        imeSeenWhileEditing = false
                                        keyboard?.hide()
                                    }
                                    true
                                }
                                else -> true
                            }
                        }
                        KeyEvent.KEYCODE_DPAD_DOWN -> {
                            val cursorEnd = textFieldValue.selection.end.coerceIn(0, textFieldValue.text.length)
                            val onLastLine = singleLine || '\n' !in textFieldValue.text.substring(cursorEnd)
                            if (!imeVisible && onLastLine) {
                                if (key.action == KeyEvent.ACTION_DOWN) {
                                    editing = false
                                    imeRequestedThisEdit = false
                                    imeSeenWhileEditing = false
                                    focusManager.moveFocus(FocusDirection.Down)
                                }
                                true
                            } else {
                                false
                            }
                        }
                        KeyEvent.KEYCODE_DPAD_UP -> {
                            val cursorStart = textFieldValue.selection.start.coerceIn(0, textFieldValue.text.length)
                            val onFirstLine = singleLine || '\n' !in textFieldValue.text.substring(0, cursorStart)
                            if (!imeVisible && onFirstLine) {
                                if (key.action == KeyEvent.ACTION_DOWN) {
                                    editing = false
                                    imeRequestedThisEdit = false
                                    imeSeenWhileEditing = false
                                    focusManager.moveFocus(FocusDirection.Up)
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
                        imeRequestedThisEdit = false
                        imeSeenWhileEditing = false
                        editing = true
                    }
                }
            }
    }

    val resolvedActions = keyboardActions ?: KeyboardActions(
        onDone = {
            editing = false
            imeRequestedThisEdit = false
            imeSeenWhileEditing = false
            keyboard?.hide()
        },
        onNext = {
            editing = false
            imeRequestedThisEdit = false
            imeSeenWhileEditing = false
            keyboard?.hide()
            focusManager.moveFocus(FocusDirection.Down)
        },
    )

    val baseTextStyle = LocalTextStyle.current
    val effectiveTextStyle = if (forceLtr) {
        baseTextStyle.copy(textDirection = TextDirection.Ltr)
    } else {
        baseTextStyle
    }
    val effectiveLayoutDirection = if (forceLtr) LayoutDirection.Ltr else LocalLayoutDirection.current

    CompositionLocalProvider(LocalLayoutDirection provides effectiveLayoutDirection) {
        OutlinedTextField(
            value = textFieldValue,
            onValueChange = { next ->
                val textChanged = next.text != textFieldValue.text
                textFieldValue = next
                if (textChanged) onValueChange(next.text)
            },
            modifier = modifier.then(tvBehavior),
            enabled = enabled,
            readOnly = isTv && !editing,
            textStyle = effectiveTextStyle,
            singleLine = singleLine,
            minLines = minLines,
            maxLines = maxLines,
            label = label,
            placeholder = placeholder,
            supportingText = supportingText,
            keyboardOptions = keyboardOptions,
            keyboardActions = resolvedActions,
            visualTransformation = visualTransformation,
            colors = colors,
        )
    }
}
