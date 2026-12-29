package com.dialbird.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdObsidian
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.pin_digits_entered
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.dialbird.shared.ui.generated.resources.common_clear
import com.dialbird.shared.ui.generated.resources.common_delete
import org.jetbrains.compose.resources.stringResource

/** Shared 2x5 TV PIN keypad layout used by both [ProfilePinPromptDialog] and `ParentPinDialog`. */
internal val DIALBIRD_TV_PIN_ROWS: List<List<Char>> = listOf(
    listOf('1', '2', '3', '4', '5'),
    listOf('6', '7', '8', '9', '0'),
)

private val DialbirdPinBoxShape = RoundedCornerShape(10.dp)
private val DialbirdPinStepBarShape = RoundedCornerShape(2.dp)

/**
 * Repeat-filtered hardware 0-9 / Backspace key handler for PIN dialogs.
 * On TV, suppresses key repeats (`repeatCount > 0`) and only mutates on `KeyDown` when [enabled].
 * On non-TV, optionally suppresses repeated digit keys when [blockNonTvDigitRepeats] is true.
 */
internal fun handleDialbirdPinKeyEvent(
    ev: KeyEvent,
    isTv: Boolean,
    enabled: Boolean,
    blockNonTvDigitRepeats: Boolean = false,
    onDigit: (Char) -> Unit,
    onBackspace: () -> Unit,
): Boolean {
    val digit = ev.dialbirdDigitCharOrNull()
    if (digit == null && !ev.isDeleteKey()) return false
    val repeat = ev.dialbirdRepeatCount
    if (!isTv) return blockNonTvDigitRepeats && digit != null && repeat > 0
    if (ev.type == KeyEventType.KeyDown && repeat == 0 && enabled) {
        if (digit != null) onDigit(digit) else onBackspace()
    }
    return true
}

// M148: Return the real Boolean result from requestFocus(FocusDirection.Enter) so unattached
// FocusRequesters under Compose UI 1.10 (which warn and return false instead of throwing) still trigger fallbacks.
internal fun FocusRequester.requestFocusSafely(): Boolean = try {
    requestFocus(FocusDirection.Enter)
} catch (_: IllegalStateException) {
    false
}

@Composable
internal fun DialbirdPinStepIndicator(
    isSecondStep: Boolean,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .height(4.dp)
                .clip(DialbirdPinStepBarShape)
                .background(if (isSecondStep) DialbirdLiveGreen else DialbirdAccentText),
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .height(4.dp)
                .clip(DialbirdPinStepBarShape)
                .background(if (isSecondStep) DialbirdAccentText else DialbirdCardDivider),
        )
    }
}

@Composable
internal fun DialbirdPinDotsDisplay(
    length: Int,
    isError: Boolean,
    dotColor: Color = DialbirdGold,
    outlinedEmpty: Boolean = false,
    minSlots: Int = 4,
    modifier: Modifier = Modifier,
) {
    val digitCount = stringResource(Res.string.pin_digits_entered, length)
    Box(
        modifier = modifier
            .semantics {
                contentDescription = digitCount
                liveRegion = LiveRegionMode.Polite
            }
            .fillMaxWidth()
            .clip(DialbirdPinBoxShape)
            .background(DialbirdObsidian)
            .border(1.dp, if (isError) DialbirdRose else DialbirdBorderSubtle, DialbirdPinBoxShape)
            .padding(horizontal = 14.dp, vertical = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        val slotCount = maxOf(minSlots, length)
        Row(
            horizontalArrangement = Arrangement.spacedBy(if (outlinedEmpty) 12.dp else 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            for (idx in 0 until slotCount) {
                val filled = idx < length
                Box(
                    modifier = Modifier
                        .size(if (outlinedEmpty) 14.dp else 12.dp)
                        .clip(CircleShape)
                        .background(
                            when {
                                filled -> dotColor
                                else -> Color.Transparent
                            },
                        )
                        .let { base ->
                            if (!filled) {
                                base.border(1.5.dp, DialbirdTextMuted, CircleShape)
                            } else {
                                base
                            }
                        },
                )
            }
        }
    }
}

/**
 * Shared TV-safe 2x5 numeric keypad + Backspace/Clear controls.
 * When typing the final allowed digit disables the digit pills, moves focus to [fullFocusRequester]
 * (typically the Submit button or Backspace) so D-pad focus is never stranded on a disabled pill.
 */
@Composable
internal fun DialbirdTvPinKeypad(
    valueLength: Int,
    maxDigits: Int,
    enabled: Boolean,
    initialFocus: FocusRequester,
    fullFocusRequester: FocusRequester? = null,
    clearFirst: Boolean = false,
    maxRowWidth: Dp = Dp.Unspecified,
    rowSpacing: Dp = 8.dp,
    onDigit: (Char) -> Unit,
    onBackspace: () -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isFull = valueLength >= maxDigits
    val hadDigits = remember(initialFocus) { mutableStateOf(false) }
    LaunchedEffect(valueLength, enabled, initialFocus, fullFocusRequester) {
        val emptied = hadDigits.value && valueLength == 0
        hadDigits.value = valueLength > 0
        if (enabled && isFull && fullFocusRequester != null) {
            withFrameNanos { }
            fullFocusRequester.requestFocusSafely()
        } else if (enabled && emptied) {
            // Both Clear and Backspace have just lost their focus targets.
            withFrameNanos { }
            initialFocus.requestFocusSafely()
        }
    }
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(rowSpacing),
    ) {
        val rowModifier = if (maxRowWidth != Dp.Unspecified) {
            Modifier.widthIn(max = maxRowWidth).fillMaxWidth()
        } else {
            Modifier.fillMaxWidth()
        }
        DIALBIRD_TV_PIN_ROWS.forEachIndexed { rowIdx, rowDigits ->
            Row(
                modifier = rowModifier,
                horizontalArrangement = Arrangement.spacedBy(rowSpacing),
            ) {
                rowDigits.forEachIndexed { colIdx, digit ->
                    DialbirdActionPill(
                        label = digit.toString(),
                        enabled = enabled && valueLength < maxDigits,
                        focusRequester = if (rowIdx == 0 && colIdx == 0) initialFocus else null,
                        modifier = Modifier.weight(1f),
                    ) {
                        onDigit(digit)
                    }
                }
            }
        }
        Row(
            modifier = rowModifier,
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        ) {
            if (clearFirst) {
                DialbirdActionPill(
                    label = stringResource(Res.string.common_clear),
                    enabled = enabled && valueLength > 0,
                    onClick = onClear,
                )
                DialbirdActionPill(
                    label = "⌫",
                    enabled = enabled && valueLength > 0,
                    contentDescription = stringResource(Res.string.common_delete),
                    onClick = onBackspace,
                )
            } else {
                DialbirdActionPill(
                    label = "⌫",
                    contentDescription = stringResource(Res.string.common_delete),
                    enabled = enabled && valueLength > 0,
                    modifier = Modifier.weight(1f),
                    onClick = onBackspace,
                )
                DialbirdActionPill(
                    label = stringResource(Res.string.common_clear),
                    enabled = enabled && valueLength > 0,
                    modifier = Modifier.weight(1f),
                    onClick = onClear,
                )
            }
        }
    }
}
