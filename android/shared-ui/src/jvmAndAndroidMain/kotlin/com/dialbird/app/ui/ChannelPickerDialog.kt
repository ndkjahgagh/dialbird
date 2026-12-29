package com.dialbird.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.ui.theme.DialbirdActionPill

/**
 * Shared TV-safe channel picker dialog used by channel-number disambiguation and settings channel pickers.
 */
@Composable
internal fun ChannelPickerDialog(
    title: String,
    channels: List<ChannelEntity>,
    sources: List<PlaylistSourceEntity>,
    onSelect: (ChannelEntity) -> Unit,
    onDismiss: () -> Unit,
    maxWidth: Dp = 520.dp,
    maxListHeight: Dp = 360.dp,
) {
    val first = remember { FocusRequester() }
    val sourceNamesById = remember(sources) {
        sources.associate { src ->
            src.id to src.name.takeIf { it.isNotBlank() && "://" !in it }
        }
    }
    AdaptiveDialogScaffold(
        title = title,
        initialFocusRequester = first,
        onDismissRequest = onDismiss,
        maxWidth = maxWidth,
    ) {
        LazyColumn(
            modifier = Modifier.heightIn(max = maxListHeight),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            itemsIndexed(channels, key = { _, ch -> ch.channelId }, contentType = { _, _ -> "channel_choice" }) { index, ch ->
                val provider = sourceNamesById[ch.sourceId]
                DialbirdActionPill(
                    label = listOfNotNull(
                        ch.channelNumber?.toString(),
                        ch.title,
                        provider,
                        DialbirdStringMappers.localizedBucketLabel(ch.bucket).takeIf { it.isNotBlank() },
                    ).distinct().joinToString(" · "),
                    modifier = Modifier.fillMaxWidth(),
                    focusRequester = first.takeIf { index == 0 },
                ) {
                    onSelect(ch)
                }
            }
        }
    }
}
