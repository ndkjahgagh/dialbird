package com.dialbird.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

private enum class PairingResetPhase { CONFIRM, WORKING, DONE, FAILED }

/**
 * Confirms and runs a LAN DVR pairing reset, which revokes every paired device. Initial focus is on Cancel.
 * Closes itself as soon as [allowed] is false, e.g. when parental controls re-lock while it is open.
 * [onReset] returns false when the reset was refused or could not be saved.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CompanionPairingResetDialog(
    allowed: Boolean,
    onReset: suspend () -> Boolean,
    onDismiss: () -> Unit,
) {
    val currentOnDismiss by rememberUpdatedState(onDismiss)
    LaunchedEffect(allowed) {
        if (!allowed) currentOnDismiss()
    }
    if (!allowed) return

    val scope = rememberCoroutineScope()
    val palette = LocalDialbirdColors.current
    val cancelFocus = remember { FocusRequester() }
    val closeFocus = remember { FocusRequester() }
    var phase by remember { mutableStateOf(PairingResetPhase.CONFIRM) }
    val working = phase == PairingResetPhase.WORKING

    // The buttons are disabled while working, so put keyboard focus back once there is a result.
    LaunchedEffect(phase) {
        val target = when (phase) {
            PairingResetPhase.DONE -> closeFocus
            PairingResetPhase.FAILED -> cancelFocus
            else -> return@LaunchedEffect
        }
        withFrameNanos { }
        runCatching { target.requestFocus() }
    }

    val footer: @Composable () -> Unit = {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            DialbirdActionPill(
                label = stringResource(Res.string.common_cancel),
                enabled = !working,
                focusRequester = cancelFocus,
                onClick = onDismiss,
            )
            DialbirdActionPill(
                label = stringResource(Res.string.settings_companion_reset_confirm_action),
                accentTint = palette.error,
                enabled = !working,
                onClick = {
                    if (phase != PairingResetPhase.WORKING) {
                        phase = PairingResetPhase.WORKING
                        scope.launch {
                            val reset = runSuspendCatching { onReset() }.getOrDefault(false)
                            phase = if (reset) PairingResetPhase.DONE else PairingResetPhase.FAILED
                        }
                    }
                },
            )
        }
    }
    AdaptiveDialogScaffold(
        title = stringResource(Res.string.settings_companion_reset_confirm_title),
        onDismissRequest = onDismiss,
        maxWidth = 460.dp,
        dismissEnabled = !working,
        closeFocusRequester = closeFocus,
        initialFocusRequester = cancelFocus,
        // Once done, the header's Close is the only action left.
        footer = if (phase == PairingResetPhase.DONE) null else footer,
    ) {
        Text(
            text = stringResource(
                when (phase) {
                    PairingResetPhase.CONFIRM -> Res.string.settings_companion_reset_confirm_body
                    PairingResetPhase.WORKING -> Res.string.settings_companion_reset_working
                    PairingResetPhase.DONE -> Res.string.settings_companion_reset_done
                    PairingResetPhase.FAILED -> Res.string.settings_companion_reset_failed
                },
            ),
            color = if (phase == PairingResetPhase.FAILED) palette.error else DialbirdTextMuted,
            fontSize = 13.sp,
            lineHeight = 19.sp,
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}
