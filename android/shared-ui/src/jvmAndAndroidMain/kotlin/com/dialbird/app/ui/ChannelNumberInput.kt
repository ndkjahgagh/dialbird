package com.dialbird.app.ui

import androidx.compose.runtime.*
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import org.jetbrains.compose.resources.stringResource

/** A held key must not repeat digits or select the control behind a completed tune. */
internal class ChannelNumberInput(
    enabled: Boolean = true,
) {
    var enabled: Boolean = enabled
        internal set
    var digits by mutableStateOf("")
        private set
    var pendingChoice by mutableStateOf("")
        private set
    private var consumeRelease = false
    private var overflow by mutableStateOf(false)
    val isOverflow get() = overflow
    val active get() = digits.isNotEmpty() || overflow
    val display: String @Composable get() = if (overflow) stringResource(Res.string.channel_digits_overflow) else digits

    fun append(digit: Char, repeat: Int) {
        if (!enabled || repeat != 0 || overflow || digit !in '0'..'9') return
        if (digits.length >= 6) {
            digits = ""
            overflow = true
        } else digits += digit
    }

    fun cancel() {
        digits = ""
        overflow = false
        pendingChoice = ""
    }

    fun commit() {
        pendingChoice = digits
        digits = ""
        overflow = false
    }

    fun handle(event: KeyEvent): Boolean {
        if (!enabled) {
            if (active) cancel()
            consumeRelease = false
            return false
        }
        val down = event.type == KeyEventType.KeyDown
        // Android back callbacks own cancellation, including predictive back.
        if (event.key == Key.Back && PlatformSystemInfo.sdkInt > 0) return false
        val confirmOrBack = event.isConfirmKeyPress() || event.isBackOrEscapeKey()
        if (confirmOrBack && consumeRelease) {
            if (!down) consumeRelease = false
            if (!down || event.dialbirdRepeatCount > 0) return true
            consumeRelease = false
        }
        if (!down) return false
        event.dialbirdDigitCharOrNull()?.let {
            append(it, event.dialbirdRepeatCount)
            return true
        }
        if (!active) return false
        if (!confirmOrBack) {
            cancel()
            return false
        }
        consumeRelease = true
        if (event.isConfirmKeyPress()) commit() else cancel()
        return true
    }
}

@Composable
internal fun rememberChannelNumberInput(
    store: DialbirdStore,
    profile: String,
    enabled: Boolean,
    channel: String? = null,
): ChannelNumberInput {
    val input = remember(store, profile, enabled, channel) { ChannelNumberInput(enabled = enabled) }
    LaunchedEffect(input, input.digits, input.active, enabled) {
        if (!enabled) {
            if (input.active) input.cancel()
        } else if (input.active) {
            delay(1_400)
            if (input.active) input.commit()
        }
    }
    val choice = input.pendingChoice
    if (choice.isNotEmpty()) {
        val inputs by remember(store) { store.uiState.map(::ChannelNumberInputs).distinctUntilChanged() }
            .collectAsStateMultiplatform(remember(store) { ChannelNumberInputs(store.uiState.value) })
        val matches = remember(choice, inputs) {
            store.channelNumberMatches(choice)
        }
        if (matches.size < 2) {
            LaunchedEffect(input, choice) {
                input.cancel()
                val single = matches.singleOrNull()
                if (single != null) store.openChannelInSinglePlayer(single)
                else store.jumpToChannelNumber(choice)
            }
        } else {
            ChannelPickerDialog(
                title = stringResource(Res.string.recordings_choose_channel),
                channels = matches,
                sources = inputs.sources,
                onSelect = { ch ->
                    input.cancel()
                    store.openChannelInSinglePlayer(ch)
                },
                onDismiss = input::cancel,
            )
        }
    }
    return input
}

private data class ChannelNumberInputs(
    val visibleChannels: List<ChannelEntity>,
    val channelPrefs: Map<String, ChannelPrefEntity>,
    val sources: List<PlaylistSourceEntity>,
    val activeProfile: UserProfileEntity,
    val parent: ParentRules,
) {
    constructor(state: MainUiState) :
        this(state.visibleChannels, state.channelPrefs, state.sources, state.activeProfile, state.parent)
}
