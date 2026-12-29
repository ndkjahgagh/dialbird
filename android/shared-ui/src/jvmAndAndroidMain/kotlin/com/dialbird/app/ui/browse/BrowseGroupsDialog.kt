package com.dialbird.app.ui.browse

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.produceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.db.GroupPrefEntity
import com.dialbird.app.data.mapping.CatalogSortPolicy
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.rememberTvFocusRestoreScope
import com.dialbird.app.ui.requestFocusSafely
import com.dialbird.app.ui.theme.ChannelBadgeOrLogo
import com.dialbird.app.ui.theme.ClubhouseFocus
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdObsidian
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.dialbirdSwitchColors

import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

internal suspend fun LazyListState.revealReorderedRow(index: Int, key: String) {
    val viewport = layoutInfo
    val row = viewport.visibleItemsInfo.firstOrNull { it.key == key && it.index == index }
    if (row == null || row.offset < viewport.viewportStartOffset ||
        row.offset + row.size > viewport.viewportEndOffset
    ) {
        scrollToItem(index)
        withFrameNanos { }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BrowseGroupsAndOrderDialog(
    state: MainUiState,
    viewModel: DialbirdStore,
    reorderGroupName: String?,
    onChangeReorderGroup: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    // A1: Count across ALL enabled rows (including standby copies) so groups never read 0 when merged.
    val allGroupCounts by produceState<Map<String, Int>>(
        emptyMap(), state.allEnabledChannels, state.channelPrefs,
    ) {
        value = withContext(Dispatchers.Default) {
            val counts = LinkedHashMap<String, Int>()
            for ((i, ch) in state.allEnabledChannels.withIndex()) {
                if (i % 256 == 0) ensureActive()
                val grp = effectiveChannelGroup(ch, state.channelPrefs)
                if (grp.isNotBlank()) counts[grp] = (counts[grp] ?: 0) + 1
            }
            counts
        }
    }
    val visibleGroups by produceState<Map<String, List<String>>?>(
        null, state.visibleChannels, state.channelPrefs,
    ) {
        // produceState retains the last completed order while its replacement is
        // computed. Publishing an intermediate empty map disposes the lazy list
        // and consumes the pending reorder before the new order can arrive.
        value = withContext(Dispatchers.Default) {
            val groups = LinkedHashMap<String, MutableList<String>>()
            for ((i, channel) in state.visibleChannels.withIndex()) {
                if (i % 256 == 0) ensureActive()
                groups.getOrPut(effectiveChannelGroup(channel, state.channelPrefs)) { ArrayList() }.add(channel.channelId)
            }
            groups
        }
    }
    val allGroupNames = remember(allGroupCounts, state.buckets, state.groupPrefs) {
        val allRawBucketSet = allGroupCounts.keys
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
            .sortedWith(compareBy({ state.groupPrefs[it]?.sortOrder ?: CatalogSortPolicy.DEFAULT_GROUP_SORT_ORDER }, { it }))
        visibleInOrder + hiddenInOrder
    }
    val foldedHiddenGroups = remember(state.hiddenGroups) {
        state.hiddenGroups.mapTo(HashSet(state.hiddenGroups.size)) { CatalogSortPolicy.foldGroupKey(it) }
    }
    var searchQuery by remember { mutableStateOf("") }
    var undoSnapshot by remember { mutableStateOf<Map<String, GroupPrefEntity>?>(null) }
    val bucketResByGroup = remember(allGroupNames) {
        allGroupNames.mapNotNull { grp ->
            DialbirdStringMappers.bucketLabelRes(grp)?.let { grp to it }
        }.toMap()
    }
    val distinctBucketRes = remember(bucketResByGroup) {
        bucketResByGroup.values.distinct()
    }
    // Keep resource reads in composition so changing app language updates every label.
    val labels = distinctBucketRes.map { resId -> key(resId) { stringResource(resId) } }
    val localizedLabels = remember(allGroupNames, bucketResByGroup, distinctBucketRes, labels) {
        val localizedByRes = distinctBucketRes.zip(labels).toMap()
        allGroupNames.associateWith { grp ->
            bucketResByGroup[grp]?.let(localizedByRes::get) ?: grp
        }
    }
    val filteredGroupNames = remember(allGroupNames, searchQuery, localizedLabels) {
        val q = searchQuery.trim()
        if (q.isEmpty()) allGroupNames
        else allGroupNames.filter {
            it.contains(q, ignoreCase = true) ||
                localizedLabels[it]?.contains(q, ignoreCase = true) == true
        }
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
        val groupList = rememberLazyListState()
        var dialogReorderTarget by remember(activeReorderGroup) { mutableStateOf<ReorderFocusTarget?>(null) }
        val dialogReorderFocus = remember { FocusRequester() }
        if (activeReorderGroup != null) {
            val reorderList = rememberLazyListState()
            val projectedGroups = visibleGroups
            val orderedChannelIds = projectedGroups?.get(activeReorderGroup).orEmpty()
            val positions = remember(viewModel, state.visibleChannels) {
                viewModel.visiblePositions(state.visibleChannels)
            }
            BindReorderFocusEffect(
                orderedKeys = orderedChannelIds,
                fallback = backFocus,
                reveal = { index -> reorderList.revealReorderedRow(index, "ord_${orderedChannelIds[index]}") },
                target = dialogReorderTarget,
                focusRequester = dialogReorderFocus,
                onConsumed = { dialogReorderTarget = null },
            )
            if (projectedGroups == null) {
                androidx.compose.material3.CircularProgressIndicator(color = DialbirdAccentText)
            } else if (orderedChannelIds.isEmpty()) {
                Text(stringResource(Res.string.browse_no_visible_in_group), color = DialbirdTextMuted, fontSize = 13.sp)
            } else {
                LazyColumn(
                    state = reorderList,
                    modifier = Modifier.fillMaxWidth().heightIn(max = 380.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    itemsIndexed(orderedChannelIds, key = { _, id -> "ord_$id" }, contentType = { _, _ -> "group_reorder_ch" }) { idx, id ->
                        // Resolve only composed rows against the latest visibility while regrouping.
                        val ch = positions[id]?.let(state.visibleChannels::getOrNull)?.takeIf {
                            effectiveChannelGroup(it, state.channelPrefs) == activeReorderGroup
                        } ?: return@itemsIndexed
                        val moveUpDesc = stringResource(Res.string.a11y_move_up, ch.title)
                        val moveDownDesc = stringResource(Res.string.a11y_move_down, ch.title)
                        val canUp = idx > 0
                        val canDown = idx < orderedChannelIds.lastIndex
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
                                enabled = canUp && !state.isMutationRestricted,
                                focusRequester = upReq,
                                maxLines = 1,
                                contentDescription = moveUpDesc,
                            ) {
                                dialogReorderTarget = ReorderFocusTarget(ch.channelId, -1, idx)
                                viewModel.moveChannelOrder(ch.channelId, -1)
                            }
                            DialbirdActionPill(
                                label = "↓",
                                enabled = canDown && !state.isMutationRestricted,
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
            var pendingVisibility by remember(state.activeProfile.id) { mutableStateOf<Pair<String, Boolean>?>(null) }
            LaunchedEffect(pendingVisibility, filteredGroupNames, foldedHiddenGroups, state.buckets) {
                val (name, hidden) = pendingVisibility ?: return@LaunchedEffect
                // Wait for the hidden-group projection update; only require bucket absence when hiding,
                // because unhiding a group whose channels are all filtered out never adds it to state.buckets.
                if ((CatalogSortPolicy.foldGroupKey(name) in foldedHiddenGroups) != hidden ||
                    (hidden && name in state.buckets)
                ) return@LaunchedEffect
                val index = filteredGroupNames.indexOf(name)
                if (index >= 0) {
                    withFrameNanos { }
                    groupList.revealReorderedRow(index, name)
                    if (!groupFocusRestore.rememberRequester("toggle_$name").requestFocusSafely()) doneFocus.requestFocusSafely()
                } else doneFocus.requestFocusSafely()
                pendingVisibility = null
            }
            fun moveGroup(name: String, index: Int, direction: Int) {
                val pending = dialogReorderTarget?.takeIf { it.itemKey == name && it.direction == direction }
                val from = pending?.requestedIndex ?: index
                dialogReorderTarget = ReorderFocusTarget(
                    name, direction, index, (from + direction).coerceIn(0, state.buckets.lastIndex),
                )
                viewModel.moveGroupOrder(name, direction)
            }
            val pendingMove = dialogReorderTarget
            val moveRequester = pendingMove?.let { target ->
                val index = state.buckets.indexOf(target.itemKey)
                val preferUp = index > 0 && (target.direction < 0 || index == state.buckets.lastIndex)
                groupFocusRestore.rememberRequester(if (preferUp) "up_${target.itemKey}" else "down_${target.itemKey}")
            }
            BindReorderFocusEffect(
                orderedKeys = state.buckets,
                fallback = doneFocus,
                reveal = { index ->
                    val name = state.buckets[index]
                    val row = filteredGroupNames.indexOf(name)
                    if (row >= 0) groupList.revealReorderedRow(row, name)
                },
                target = pendingMove,
                focusRequester = moveRequester ?: doneFocus,
                onConsumed = { if (dialogReorderTarget == pendingMove) dialogReorderTarget = null },
            )
            val visibleGroupCounts = remember(visibleGroups) { visibleGroups.orEmpty().mapValues { it.value.size } }
            val bucketIndexByName = remember(state.buckets) {
                HashMap<String, Int>(state.buckets.size * 2).apply {
                    state.buckets.forEachIndexed { idx, name -> putIfAbsent(name, idx) }
                }
            }
            val overBackupLimit = state.groupPrefs.size > ConfigBackupCodec.MAX_GROUP_PREFS ||
                allGroupNames.size > ConfigBackupCodec.MAX_GROUP_PREFS && state.hiddenGroups.size > ConfigBackupCodec.MAX_GROUP_PREFS
            ClubhouseTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = { Text(stringResource(Res.string.browse_groups_search_placeholder), color = DialbirdTextMuted, fontSize = 13.sp) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DialbirdActionPill(
                    label = stringResource(Res.string.browse_groups_all_on),
                    enabled = filteredGroupNames.isNotEmpty() && !state.isMutationRestricted,
                    onClick = {
                        undoSnapshot = state.groupPrefs
                        viewModel.setGroupsHidden(filteredGroupNames.toSet(), hidden = false)
                    },
                )
                DialbirdActionPill(
                    label = stringResource(Res.string.browse_groups_all_off),
                    enabled = filteredGroupNames.isNotEmpty() && !state.isMutationRestricted,
                    onClick = {
                        undoSnapshot = state.groupPrefs
                        viewModel.setGroupsHidden(filteredGroupNames.toSet(), hidden = true)
                    },
                )
                DialbirdActionPill(
                    label = stringResource(Res.string.common_undo),
                    enabled = undoSnapshot != null && !state.isMutationRestricted,
                    accentTint = DialbirdGold,
                    onClick = {
                        undoSnapshot?.let { snap ->
                            undoSnapshot = null
                            viewModel.restoreGroupPrefsSnapshot(snap)
                        }
                    },
                )
            }
            if (overBackupLimit) {
                Text(
                    text = stringResource(Res.string.browse_groups_limit_warning, ConfigBackupCodec.MAX_GROUP_PREFS),
                    color = DialbirdRose,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(bottom = 6.dp),
                )
            }
            LazyColumn(
                state = groupList,
                modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(filteredGroupNames, key = { it }, contentType = { "group_manage_row" }) { grp ->
                    val isHidden = CatalogSortPolicy.foldGroupKey(grp) in foldedHiddenGroups
                    val totalGroupCount = allGroupCounts[grp] ?: 0
                    val visibleGroupCount = visibleGroupCounts[grp] ?: 0
                    val grpLabel = localizedLabels[grp] ?: grp
                    val reorderDesc = stringResource(Res.string.a11y_reorder_channels_in, grpLabel)
                    val moveUpDesc = stringResource(Res.string.a11y_move_up, grpLabel)
                    val moveDownDesc = stringResource(Res.string.a11y_move_down, grpLabel)
                    val showGroupDesc = stringResource(Res.string.a11y_show_group, grpLabel)
                    BoxWithConstraints(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(BrowseDialogRowShape)
                            .background(DialbirdObsidian)
                            .border(1.dp, DialbirdCardDivider, BrowseDialogRowShape)
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        val label: @Composable (Modifier) -> Unit = { modifier ->
                            Text(
                                text = "$grpLabel ($totalGroupCount)",
                                color = DialbirdWhite,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = modifier,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        val controls: @Composable () -> Unit = {
                            if (!isHidden) {
                                if (visibleGroupCount > 1) {
                                    DialbirdActionPill(
                                        label = stringResource(Res.string.browse_order),
                                        enabled = !state.isMutationRestricted,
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
                                val upReq = groupFocusRestore.rememberRequester("up_$grp")
                                val downReq = groupFocusRestore.rememberRequester("down_$grp")
                                DialbirdActionPill("↑", enabled = canUp && !state.isMutationRestricted, focusRequester = upReq, maxLines = 1, contentDescription = moveUpDesc) {
                                    moveGroup(grp, bucketIdx, -1)
                                }
                                DialbirdActionPill("↓", enabled = canDown && !state.isMutationRestricted, focusRequester = downReq, maxLines = 1, contentDescription = moveDownDesc) {
                                    moveGroup(grp, bucketIdx, 1)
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
                                        .focusRequester(groupFocusRestore.rememberRequester("toggle_$grp"))
                                        .onFocusChanged { swFocused = it.isFocused }
                                        .semantics { contentDescription = showGroupDesc },
                                    checked = !isHidden,
                                    enabled = !state.isMutationRestricted,
                                    onCheckedChange = { checked ->
                                        if (swFocused || state.isTvDevice) pendingVisibility = grp to !checked
                                        undoSnapshot = state.groupPrefs
                                        viewModel.toggleGroupHidden(grp)
                                    },
                                    colors = dialbirdSwitchColors(),
                                )
                            }
                        }
                        if (maxWidth < 380.dp * LocalDensity.current.fontScale) {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                label(Modifier.fillMaxWidth())
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) { controls() }
                            }
                        } else {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                label(Modifier.weight(1f))
                                controls()
                            }
                        }
                    }
                }
            }
        }
    }
}
