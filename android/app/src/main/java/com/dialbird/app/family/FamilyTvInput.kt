package com.dialbird.app.family

import android.content.res.Configuration
import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import com.dialbird.app.ui.theme.LocalDialbirdColors
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.dialbird.app.R

// Navigation, PIN validation and dialog close can replace a focus target in
// the same frame. Wait for attachment and prefer an explicit mounted fallback.
internal suspend fun FocusRequester.requestFamilyFocus(fallback: FocusRequester? = null): Boolean {
    fun FocusRequester.tryAttached(): Boolean = try {
        requestFocus(androidx.compose.ui.focus.FocusDirection.Enter)
    } catch (_: IllegalStateException) {
        false
    }
    repeat(3) {
        withFrameNanos { }
        if (tryAttached()) return true
    }
    return fallback?.tryAttached() == true
}

@Composable
internal fun isFamilyTelevision(): Boolean =
    com.dialbird.app.ui.theme.LocalIsTvDevice.current ||
    LocalConfiguration.current.uiMode and Configuration.UI_MODE_TYPE_MASK == Configuration.UI_MODE_TYPE_TELEVISION

// A TV IME can trap D-pad focus inside an EditText even after Back has hidden it.
// The entry is a normal focusable button. Only an explicit selection opens the pad.
@Composable
internal fun FamilyTvInput(
    label: String,
    value: String,
    focus: FocusRequester,
    pin: Boolean = false,
    enabled: Boolean = true,
    onDone: (String) -> Unit,
) {
    val palette = LocalDialbirdColors.current
    var open by remember { mutableStateOf(false) }
    var restoreOnCancel by remember { mutableStateOf(false) }
    LaunchedEffect(open, restoreOnCancel, enabled) {
        if (!open && restoreOnCancel && enabled) {
            focus.requestFamilyFocus()
            restoreOnCancel = false
        }
    }
    var digits by remember { mutableStateOf("") }
    val limit = if (pin) 8 else 4
    fun display(text: String) = if (pin) "•".repeat(text.length) else text
    fun close() {
        digits = ""
        open = false
    }
    fun push(n: Int) {
        if (digits.length < limit) digits += n
    }
    PadButton(
        if (value.isEmpty()) label else label + "   " + display(value),
        Modifier.fillMaxWidth().focusRequester(focus).onPreviewKeyEvent { event ->
            val key = event.nativeKeyEvent
            val n = numberFromKey(key.keyCode)
            if (!enabled || n == null) false else {
                if (key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0) {
                    digits = n.toString()
                    open = true
                }
                true
            }
        },
        enabled = enabled,
    ) {
        digits = value
        open = true
    }
    if (!open) return
    Dialog(
        onDismissRequest = {
            restoreOnCancel = true
            close()
        },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
    ) {
        val first = remember { FocusRequester() }
        val cancel = remember { FocusRequester() }
        LaunchedEffect(first, cancel) { first.requestFamilyFocus(cancel) }
        Column(
            modifier = Modifier.widthIn(max = 360.dp).fillMaxWidth()
                .background(palette.canvas, RoundedCornerShape(22.dp))
                .onPreviewKeyEvent { event ->
                    val key = event.nativeKeyEvent
                    val n = numberFromKey(key.keyCode)
                    if (n == null && key.keyCode != KeyEvent.KEYCODE_DEL) false else {
                        if (key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0) {
                            if (n != null) push(n) else digits = digits.dropLast(1)
                        }
                        true
                    }
                }
                .verticalScroll(rememberScrollState()).padding(18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(label, color = palette.textPrimary, style = MaterialTheme.typography.titleMedium)
            Text(display(digits).ifEmpty { "—" }, color = palette.accentText,
                style = MaterialTheme.typography.headlineSmall)
            repeat(3) { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    repeat(3) { col ->
                        val n = 1 + 3 * row + col
                        val modifier = Modifier.weight(1f)
                        PadButton(n.toString(), if (n == 1) modifier.focusRequester(first) else modifier) { push(n) }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PadButton(stringResource(R.string.fam_cancel), Modifier.weight(1f).focusRequester(cancel)) {
                    restoreOnCancel = true
                    close()
                }
                PadButton("0", Modifier.weight(1f)) { push(0) }
                PadButton(stringResource(R.string.fam_backspace), Modifier.weight(1f)) { digits = digits.dropLast(1) }
            }
            PadButton(stringResource(R.string.fam_continue), Modifier.fillMaxWidth(), primary = true) {
                val answer = digits
                close()
                onDone(answer)
            }
        }
    }
}

private fun numberFromKey(code: Int): Int? = when (code) {
    in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> code - KeyEvent.KEYCODE_0
    in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> code - KeyEvent.KEYCODE_NUMPAD_0
    else -> null
}

@Composable
private fun PadButton(
    title: String,
    modifier: Modifier,
    primary: Boolean = false,
    enabled: Boolean = true,
    action: () -> Unit,
) {
    val palette = LocalDialbirdColors.current
    var focused by remember { mutableStateOf(false) }
    Button(
        onClick = action,
        enabled = enabled,
        modifier = modifier.heightIn(min = 48.dp).onFocusChanged { focused = it.isFocused },
        shape = RoundedCornerShape(14.dp),
        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = if (focused) palette.textPrimary else if (primary) palette.accent else palette.pillIdle,
            contentColor = if (focused) palette.canvas else if (primary) palette.onAccent else palette.pillTextIdle,
        ),
    ) {
        Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge)
    }
}
