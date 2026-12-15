package com.dialbird.app.ui.browse

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.rememberTvFocusRestoreScope
import com.dialbird.app.ui.requestFocusSafely
import com.dialbird.app.ui.theme.ChannelBadgeOrLogo
import com.dialbird.app.ui.theme.ClubhouseFocus
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdObsidian
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.dialbirdSwitchColors
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun BrowseGroupsAndOrderDialog(
    state: MainUiState,
    viewModel: DialbirdStore,
    reorderGroupName: String?,
    onChangeReorderGroup: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    val allGroupNames = remember(state.allEnabledChannels, state.buckets, state.groupPrefs, state.channelPrefs) {
        val allRawBucketSet = LinkedHashSet<String>()
        for (ch in state.allEnabledChannels) {
            if (ch.visibility != "visible") continue
            val grp = effectiveChannelGroup(ch, state.channelPrefs)
            if (grp.isNotBlank()) allRawBucketSet.add(grp)
        }
        val visibleInOrder = ArrayList<String>(state.buckets.size)
        val visibleSet = HashSet<String>(state.buckets.size * 2)
        for (bucket in state.buckets) {
            if (bucket in allRawBucketSet) {
                visibleInOrder.add(bucket)
                visibleSet.add(bucket)
            }
        }
        val hiddenInOrder = allRawBucketSet
            .filterNot { it in visibleSet }
            .sortedWith(compareBy({ state.groupPrefs[it]?.sortOrder ?: Int.MAX_VALUE / 2 }, { it }))
        visibleInOrder + hiddenInOrder
    }
    val activeReorderGroup = reorderGroupName
    val dialogTitle = if (activeReorderGroup != null) {
        stringResource(Res.string.browse_reorder_group_title, DialbirdStringMappers.localizedBucketLabel(activeReorderGroup))
    } else {
        stringResource(Res.string.browse_channel_groups)
    }
    val doneFocus = remember { FocusRequester() }
    val backFocus = remember { FocusRequester() }
    val groupFocusRestore = rememberTvFocusRestoreScope()
    var prevReorderGroup by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(activeReorderGroup, state.isTvDevice) {
        if (state.isTvDevice && prevReorderGroup != activeReorderGroup) {
            withFrameNanos { }
            if (activeReorderGroup != null) {
                backFocus.requestFocusSafely()
            } else {
                val target = groupFocusRestore.restoreTarget()
                val ok = target != null && target.requestFocusSafely()
                if (!ok) doneFocus.requestFocusSafely()
            }
        }
        prevReorderGroup = activeReorderGroup
    }

    AdaptiveDialogScaffold(
        title = dialogTitle,
        onDismissRequest = {
            if (reorderGroupName != null) {
                onChangeReorderGroup(null)
            } else {
                onDismiss()
            }
        },
        maxWidth = 580.dp,
        initialFocusRequester = doneFocus,
        headerAction = {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                if (activeReorderGroup != null) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.common_back),
                        focusRequester = backFocus,
                    ) { onChangeReorderGroup(null) }
                }
                DialbirdActionPill(
                    label = stringResource(Res.string.common_done),
                    focusRequester = doneFocus,
                    onClick = {
                        onChangeReorderGroup(null)
                        onDismiss()
                    },
                )
            }
        },
    ) {
        var dialogReorderTarget by remember(activeReorderGroup) { mutableStateOf<ReorderFocusTarget?>(null) }
        val dialogReorderFocus = remember { FocusRequester() }
        if (activeReorderGroup != null) {
            val groupChannels = remember(state.visibleChannels, state.channelPrefs, activeReorderGroup) {
                state.visibleChannels.filter { effectiveChannelGroup(it, state.channelPrefs) == activeReorderGroup }
            }
            val orderedChannelIds = remember(groupChannels) { groupChannels.map { it.channelId } }
            BindReorderFocusEffect(
                orderedKeys = orderedChannelIds,
                target = dialogReorderTarget,
                focusRequester = dialogReorderFocus,
                onConsumed = { dialogReorderTarget = null },
            )
            if (groupChannels.isEmpty()) {
                Text(stringResource(Res.string.browse_no_visible_in_group), color = DialbirdTextMuted, fontSize = 13.sp)
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 380.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    itemsIndexed(groupChannels, key = { _, ch -> "ord_${ch.channelId}" }, contentType = { _, _ -> "group_reorder_ch" }) { idx, ch ->
                        val moveUpDesc = stringResource(Res.string.a11y_move_up, ch.title)
                        val moveDownDesc = stringResource(Res.string.a11y_move_down, ch.title)
                        val canUp = idx > 0
                        val canDown = idx < groupChannels.lastIndex
                        val fDir = dialogReorderTarget?.takeIf { it.itemKey == ch.channelId }?.direction
                        val upReq = if (fDir != null && ((fDir < 0 && canUp) || (fDir > 0 && !canDown && canUp))) dialogReorderFocus else null
                        val downReq = if (fDir != null && ((fDir > 0 && canDown) || (fDir < 0 && !canUp && canDown))) dialogReorderFocus else null
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(BrowseDialogRowShape)
                                .background(DialbirdObsidian)
                                .border(1.dp, DialbirdCardDivider, BrowseDialogRowShape)
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            ChannelBadgeOrLogo(channel = ch, size = 28.dp)
                            Text(
                                text = buildString {
                                    ch.channelNumber?.let { append("#$it ") }
                                    append(ch.title)
                                },
                                color = DialbirdWhite,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            DialbirdActionPill(
                                label = "↑",
                                enabled = canUp,
                                focusRequester = upReq,
                                maxLines = 1,
                                contentDescription = moveUpDesc,
                            ) {
                                dialogReorderTarget = ReorderFocusTarget(ch.channelId, -1, idx)
                                viewModel.moveChannelOrder(ch.channelId, -1)
                            }
                            DialbirdActionPill(
                                label = "↓",
                                enabled = canDown,
                                focusRequester = downReq,
                                maxLines = 1,
                                contentDescription = moveDownDesc,
                            ) {
                                dialogReorderTarget = ReorderFocusTarget(ch.channelId, 1, idx)
                                viewModel.moveChannelOrder(ch.channelId, 1)
                            }
                        }
                    }
                }
            }
        } else {
            BindReorderFocusEffect(
                orderedKeys = state.buckets,
                target = dialogReorderTarget,
                focusRequester = dialogReorderFocus,
                onConsumed = { dialogReorderTarget = null },
            )
            val groupCounts = remember(state.visibleChannels, state.channelPrefs) {
                state.visibleChannels.groupingBy { effectiveChannelGroup(it, state.channelPrefs) }.eachCount()
            }
            val bucketIndexByName = remember(state.buckets) {
                HashMap<String, Int>(state.buckets.size * 2).apply {
                    state.buckets.forEachIndexed { idx, name -> putIfAbsent(name, idx) }
                }
            }
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(allGroupNames, key = { it }, contentType = { "group_manage_row" }) { grp ->
                    val isHidden = grp in state.hiddenGroups
                    val groupCount = groupCounts[grp] ?: 0
                    val grpLabel = DialbirdStringMappers.localizedBucketLabel(grp)
                    val reorderDesc = stringResource(Res.string.a11y_reorder_channels_in, grpLabel)
                    val moveUpDesc = stringResource(Res.string.a11y_move_up, grpLabel)
                    val moveDownDesc = stringResource(Res.string.a11y_move_down, grpLabel)
                    val showGroupDesc = stringResource(Res.string.a11y_show_group, grpLabel)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(BrowseDialogRowShape)
                            .background(DialbirdObsidian)
                            .border(1.dp, DialbirdCardDivider, BrowseDialogRowShape)
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = grpLabel,
                            color = DialbirdWhite,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (!isHidden) {
                            if (groupCount > 1) {
                                DialbirdActionPill(
                                    label = stringResource(Res.string.browse_order),
                                    focusRequester = groupFocusRestore.rememberRequester("grp_$grp"),
                                    contentDescription = reorderDesc,
                                ) {
                                    groupFocusRestore.mark("grp_$grp")
                                    onChangeReorderGroup(grp)
                                }
                            }
                            val bucketIdx = bucketIndexByName[grp] ?: -1
                            val canUp = bucketIdx > 0
                            val canDown = bucketIdx in 0 until state.buckets.lastIndex
                            val fDir = dialogReorderTarget?.takeIf { it.itemKey == grp }?.direction
                            val upReq = if (fDir != null && ((fDir < 0 && canUp) || (fDir > 0 && !canDown && canUp))) dialogReorderFocus else null
                            val downReq = if (fDir != null && ((fDir > 0 && canDown) || (fDir < 0 && !canUp && canDown))) dialogReorderFocus else null
                            DialbirdActionPill("↑", enabled = canUp, focusRequester = upReq, maxLines = 1, contentDescription = moveUpDesc) {
                                dialogReorderTarget = ReorderFocusTarget(grp, -1, bucketIdx)
                                viewModel.moveGroupOrder(grp, -1)
                            }
                            DialbirdActionPill("↓", enabled = canDown, focusRequester = downReq, maxLines = 1, contentDescription = moveDownDesc) {
                                dialogReorderTarget = ReorderFocusTarget(grp, 1, bucketIdx)
                                viewModel.moveGroupOrder(grp, 1)
                            }
                        }
                        var swFocused by remember(grp) { mutableStateOf(false) }
                        Box(
                            modifier = Modifier
                                .border(2.dp, if (swFocused) ClubhouseFocus else Color.Transparent, BrowseSwitchRingShape)
                                .padding(2.dp),
                        ) {
                            Switch(
                                modifier = Modifier
                                    .onFocusChanged { swFocused = it.isFocused }
                                    .semantics { contentDescription = showGroupDesc },
                                checked = !isHidden,
                                onCheckedChange = { viewModel.toggleGroupHidden(grp) },
                                colors = dialbirdSwitchColors(),
                            )
                        }
                    }
                }
            }
        }
    }
}
