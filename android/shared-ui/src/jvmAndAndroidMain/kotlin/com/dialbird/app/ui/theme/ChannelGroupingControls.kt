package com.dialbird.app.ui.theme

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.mapping.ChannelGrouping
import com.dialbird.app.ui.SnapshotKey
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChannelGroupingControls(
    channel: ChannelEntity,
    grouping: ChannelGrouping,
    channels: List<ChannelEntity>,
    sources: List<PlaylistSourceEntity>,
    providers: Map<String, String>,
    lookupBackup: (String) -> ChannelEntity?,
    isRtl: Boolean,
    onEdit: (ChannelGrouping.Edit) -> Unit,
) {
    val id = channel.channelId
    val enabled = remember(SnapshotKey(sources)) { ChannelGrouping.eligibleSources(sources) }
    val managed = grouping.isManaged(id)
    if (!managed && !ChannelGrouping.eligible(channel, enabled)) return
    var expanded by remember(id, grouping) { mutableStateOf(false) }
    var query by remember(id) { mutableStateOf("") }
    var pending by remember(id, SnapshotKey(channels), grouping, query, expanded) { mutableStateOf<ChannelGrouping.Edit?>(null) }
    val options by produceState<List<Pair<ChannelEntity, ChannelGrouping.Edit>>?>(
        null, expanded, id, SnapshotKey(channels), enabled, providers, grouping, query, lookupBackup,
    ) {
        value = null
        if (!expanded) return@produceState
        if (query.isNotBlank()) delay(120L)
        value = withContext(Dispatchers.Default) {
            // A dialog can outlive a catalog refresh. Never derive a new pairing
            // from its stale title, visibility or former canonical key.
            val primary = lookupBackup(id) ?: return@withContext emptyList()
            rankedBackupChannels(primary, channels, providers, query) {
                grouping.choice(primary, it, enabled) != null
            }.mapNotNull { peer -> grouping.choice(primary, peer, enabled)?.let { peer to it } }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (managed) {
            Text(
                stringResource(if (grouping.isSplit(id)) Res.string.feed_group_split_status else Res.string.feed_group_merged_status),
                color = DialbirdAccentText,
                fontSize = 13.sp,
            )
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (grouping.canBePrimary(id) && channels.size > 1) {
                DialbirdActionPill(
                    label = stringResource(if (expanded) Res.string.common_hide else Res.string.feed_group_manage),
                    selected = expanded,
                    accentTint = DialbirdGold,
                ) { expanded = !expanded }
            }
            if (managed) {
                DialbirdActionPill(stringResource(Res.string.feed_group_reset)) {
                    pending = ChannelGrouping.Edit.Reset(id)
                }
            }
        }
        if (expanded) {
            Text(stringResource(Res.string.feed_group_help), color = DialbirdTextMuted, fontSize = 13.sp, lineHeight = 18.sp)
            ClubhouseTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text(stringResource(Res.string.guide_ctx_backup_search)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            if (options?.isEmpty() == true) {
                Text(stringResource(Res.string.feed_group_empty), color = DialbirdTextMuted, fontSize = 12.sp)
            }
            for ((peer, edit) in options.orEmpty()) {
                val resource = if (edit is ChannelGrouping.Edit.Split) Res.string.feed_group_split else Res.string.feed_group_merge
                DialbirdActionPill(
                    label = stringResource(resource, backupChannelLabel(peer, providers, isRtl)),
                    maxLines = 3,
                    selected = pending == edit,
                    modifier = Modifier.fillMaxWidth(),
                    accentTint = DialbirdGold,
                ) { pending = edit }
                if (pending == edit) GroupingConfirmation(onCancel = { pending = null }) {
                    pending = null
                    onEdit(edit)
                }
            }
        }
        if (pending is ChannelGrouping.Edit.Reset) {
            GroupingConfirmation(onCancel = { pending = null }) {
                pending = null
                onEdit(ChannelGrouping.Edit.Reset(id))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GroupingConfirmation(onCancel: () -> Unit, onConfirm: () -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        DialbirdActionPill(stringResource(Res.string.common_cancel), onClick = onCancel)
        DialbirdActionPill(stringResource(Res.string.common_confirm), selected = true, accentTint = DialbirdGold, onClick = onConfirm)
    }
}
