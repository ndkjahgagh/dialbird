package com.dialbird.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.stringResource

/** A held key must not repeat digits or select the control behind a completed tune. */
internal class ChannelNumberInput {
    var digits by mutableStateOf("")
        private set
    var pendingChoice by mutableStateOf("")
        private set
    private var consumeRelease = false
    private var overflow by mutableStateOf(false)
    val active get() = digits.isNotEmpty() || overflow
    val display: String @Composable get() = if (overflow) stringResource(Res.string.channel_digits_overflow) else digits

    fun append(digit: Char, repeat: Int) {
        if (repeat != 0 || overflow || digit !in '0'..'9') return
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
        val down = event.type == KeyEventType.KeyDown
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
    val input = remember(store, profile, enabled, channel) { ChannelNumberInput() }
    LaunchedEffect(input, input.digits, input.active) {
        if (input.active) {
            delay(1_400)
            if (input.active) input.commit()
        }
    }
    val choice = input.pendingChoice
    if (choice.isNotEmpty()) {
        val state by store.uiState.collectAsStateMultiplatform()
        val matches = remember(choice, state.visibleChannels, state.channelPrefs, state.activeProfile, state.parent) {
            store.channelNumberMatches(choice)
        }
        if (matches.size < 2) {
            LaunchedEffect(input, choice) {
                input.cancel()
                store.jumpToChannelNumber(choice)
            }
        } else {
            val first = remember { FocusRequester() }
            AdaptiveDialogScaffold(
                title = stringResource(Res.string.recordings_choose_channel),
                initialFocusRequester = first,
                onDismissRequest = input::cancel,
                maxWidth = 520.dp,
            ) {
                LazyColumn(Modifier.heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    itemsIndexed(matches, key = { _, ch -> ch.channelId }) { index, ch ->
                        val provider = state.sources.firstOrNull { it.id == ch.sourceId }?.name
                            ?.takeIf { it.isNotBlank() && "://" !in it }
                        DialbirdActionPill(
                            label = listOfNotNull(ch.channelNumber?.toString(), ch.title, provider,
                                ch.bucket.takeIf { it.isNotBlank() }).distinct().joinToString(" · "),
                            modifier = Modifier.fillMaxWidth(),
                            focusRequester = first.takeIf { index == 0 },
                        ) {
                            input.cancel()
                            store.channelNumberMatches(choice).firstOrNull { it.channelId == ch.channelId }
                                ?.let { store.openChannelInSinglePlayer(it) }
                        }
                    }
                }
            }
        }
    }
    return input
}
