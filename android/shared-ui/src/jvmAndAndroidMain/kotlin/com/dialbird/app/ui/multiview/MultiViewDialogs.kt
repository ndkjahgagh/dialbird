package com.dialbird.app.ui.multiview

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import com.dialbird.app.ui.guide.SnapshotKey
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.MultiViewLayoutPreset
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.MultiViewPresetEntity
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.DialbirdConfirmDialog
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdDoubleRingCard
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalVideoOverlaySurface
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun friendlyMultiViewPresetLabel(preset: MultiViewLayoutPreset): String = when (preset) {
    MultiViewLayoutPreset.TWO_SIDE_BY_SIDE -> stringResource(Res.string.multiview_layout_1plus1)
    MultiViewLayoutPreset.PIP -> stringResource(Res.string.multiview_layout_pip)
    MultiViewLayoutPreset.GRID_2X2 -> stringResource(Res.string.multiview_layout_2x2)
    MultiViewLayoutPreset.FOCUS_1_PLUS_3 -> stringResource(Res.string.multiview_layout_1plus3)
}

@Composable
internal fun friendlyMultiViewLayoutLabel(layoutKey: String): String = when (layoutKey.trim().uppercase()) {
    "TWO_SIDE_BY_SIDE", "1+1", "2-SPLIT" -> stringResource(Res.string.multiview_layout_1plus1)
    "PIP", "PICTURE_IN_PICTURE" -> stringResource(Res.string.multiview_layout_pip)
    "2X2" -> stringResource(Res.string.multiview_layout_2x2)
    "1+3" -> stringResource(Res.string.multiview_layout_1plus3)
    else -> layoutKey
}

@Composable
internal fun LiveMatchPickerDialog(
    slotIndex: Int,
    games: List<GameEventItem>,
    onSelectGame: (GameEventItem, Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val firstFocus = remember { FocusRequester() }
    val uniqueGames = remember(games) { games.distinctBy { it.gameId } }
    AdaptiveDialogScaffold(
        title = "${stringResource(Res.string.multiview_pick_live_match)} · ${stringResource(Res.string.multiview_tile_number, slotIndex + 1)}",
        onDismissRequest = onDismiss,
        maxWidth = 520.dp,
        initialFocusRequester = firstFocus.takeIf { uniqueGames.isNotEmpty() },
        autoFocusCloseOnTv = true,
    ) {
        if (uniqueGames.isEmpty()) {
            Text(stringResource(Res.string.sports_no_events_title), color = DialbirdTextMuted, fontSize = 14.sp)
            return@AdaptiveDialogScaffold
        }
        LazyColumn(
            modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            itemsIndexed(uniqueGames, key = { _, g -> g.gameId }, contentType = { _, _ -> "live_match" }) { idx, game ->
                DialbirdDoubleRingCard(
                    modifier = Modifier.fillMaxWidth().let {
                        if (idx == 0) it.focusRequester(firstFocus) else it
                    },
                    onClick = { onSelectGame(game, 0) },
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = game.title,
                            color = DialbirdWhite,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val leagueLabel = DialbirdStringMappers.localizedLeagueLabel(game.league, game.leagueLabel)
                        val detailLabel = DialbirdStringMappers.localizedEspnStatusDetail(game.statusDetail)
                        val meta = listOf(leagueLabel, detailLabel).filter { it.isNotBlank() }.joinToString(" · ")
                        if (meta.isNotBlank()) {
                            Text(
                                text = meta,
                                color = DialbirdTextMuted,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (game.feeds.size > 1) {
                            game.feeds.forEachIndexed { feedIndex, feed ->
                                DialbirdActionPill(
                                    label = feed.title,
                                    contentDescription = "${game.title}, ${feed.title}",
                                    onClick = { onSelectGame(game, feedIndex) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun MultiViewPresetsDialog(
    presets: List<MultiViewPresetEntity>,
    canSaveCurrent: Boolean,
    canDeletePresets: Boolean = true,
    currentLayoutLabel: String,
    currentChannelCount: Int,
    onSaveCurrent: (String) -> Unit,
    onLoadPreset: (MultiViewPresetEntity) -> Unit,
    onDeletePreset: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var presetName by remember { mutableStateOf("") }
    var pendingDeletePreset by remember { mutableStateOf<MultiViewPresetEntity?>(null) }
    val closeFocus = remember { FocusRequester() }
    val uniquePresets = remember(presets) { presets.distinctBy { it.id } }
    CompositionLocalProvider(LocalVideoOverlaySurface provides false) {
        AdaptiveDialogScaffold(
            title = stringResource(Res.string.multiview_presets_title),
            onDismissRequest = onDismiss,
            maxWidth = 540.dp,
            closeFocusRequester = closeFocus,
            autoFocusCloseOnTv = true,
        ) {
            if (canSaveCurrent) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        pluralStringResource(Res.plurals.multiview_save_current_layout, currentChannelCount, currentLayoutLabel, currentChannelCount),
                        color = DialbirdTextMuted,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ClubhouseTextField(
                            value = presetName,
                            onValueChange = { presetName = it },
                            label = { Text(stringResource(Res.string.multiview_preset_name_label)) },
                            placeholder = { Text(stringResource(Res.string.multiview_preset_name_hint), color = DialbirdTextMuted, fontSize = 12.sp) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        // UI-P1-18: Disable Save when presetName is blank.
                        DialbirdActionPill(
                            label = stringResource(Res.string.common_save),
                            selected = presetName.isNotBlank(),
                            enabled = presetName.isNotBlank(),
                            accentTint = DialbirdGold,
                        ) {
                            val trimmed = presetName.trim()
                            if (trimmed.isNotEmpty()) {
                                onSaveCurrent(trimmed)
                                presetName = ""
                            }
                        }
                    }
                }
            }

            if (uniquePresets.isEmpty()) {
                Text(
                    stringResource(Res.string.multiview_presets_empty),
                    color = DialbirdTextMuted,
                    fontSize = 13.sp,
                )
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 300.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(uniquePresets, key = { "mvpreset_${it.id}" }, contentType = { "mv_preset" }) { preset ->
                        val deletePresetDesc = stringResource(Res.string.a11y_delete_preset, preset.name)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            DialbirdDoubleRingCard(
                                modifier = Modifier.weight(1f),
                                onClick = { onLoadPreset(preset) },
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                        Text(
                                            text = preset.name,
                                            color = DialbirdWhite,
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = friendlyMultiViewLayoutLabel(preset.layoutMode),
                                            color = DialbirdTextMuted,
                                            fontSize = 11.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    DialbirdMetadataTag(stringResource(Res.string.multiview_load_tag), DialbirdLiveGreen)
                                }
                            }
                            if (canDeletePresets) {
                                DialbirdActionPill(
                                    label = stringResource(Res.string.common_delete),
                                    accentTint = DialbirdRose,
                                    contentDescription = deletePresetDesc,
                                    onClick = { pendingDeletePreset = preset },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
    pendingDeletePreset?.let { preset ->
        // UI-P2-05: Styled DialbirdConfirmDialog focusing safe Cancel first (never pre-selecting destructive Delete).
        DialbirdConfirmDialog(
            title = stringResource(Res.string.multiview_delete_preset_title),
            body = stringResource(Res.string.multiview_delete_preset_body, preset.name),
            confirmLabel = stringResource(Res.string.common_delete),
            destructive = true,
            onConfirm = {
                val id = preset.id
                pendingDeletePreset = null
                onDeletePreset(id)
            },
            onDismiss = { pendingDeletePreset = null },
        )
    }
}

internal fun filterMultiViewOptions(
    channels: List<ChannelEntity>,
    query: String,
    localizedLabels: List<String>,
): List<ChannelEntity> {
    val matches = HashMap<String, Boolean>()
    return channels.filter { channel ->
        channel.title.contains(query, true) || matches.getOrPut(channel.bucket) {
            channel.bucket.contains(query, true) || DialbirdStringMappers.bucketLabel(channel.bucket)?.let {
                localizedLabels[it.ordinal].contains(query, true)
            } == true
        }
    }
}

@Composable
internal fun MultiViewPickerOverlay(
    channels: List<ChannelEntity>,
    initialChannels: List<ChannelEntity>,
    maxSelectable: Int,
    swapTileIndex: Int? = null,
    onLaunch: (List<ChannelEntity>) -> Unit,
    onDismiss: () -> Unit,
) {
    val cancelFocus = remember { FocusRequester() }
    val picked = remember(maxSelectable, swapTileIndex) {
        mutableStateListOf<ChannelEntity>().apply {
            if (swapTileIndex == null) addAll(initialChannels.take(maxSelectable))
        }
    }
    // Reconcile against the complete roster, independent of the temporary search filter.
    androidx.compose.runtime.LaunchedEffect(SnapshotKey(channels), picked) {
        if (picked.isEmpty()) return@LaunchedEffect
        val ids = picked.map { it.channelId }
        val eligible = withContext(Dispatchers.Default) {
            channels.asSequence().filter { it.channelId in ids }.associateBy { it.channelId }
        }
        if (picked.map { it.channelId } == ids) {
            picked.clear()
            picked.addAll(ids.mapNotNull { eligible[it] })
        }
    }
    var query by remember { mutableStateOf("") }
    val hasQuery = query.isNotBlank()
    // Resolve the fixed vocabulary in composition. Only the worker visits playlist rows.
    val labels = if (hasQuery) DialbirdStringMappers.BucketLabel.entries.map {
        stringResource(DialbirdStringMappers.bucketResource(it))
    } else emptyList()
    var filtered by remember(SnapshotKey(channels)) {
        mutableStateOf(channels, referentialEqualityPolicy())
    }
    androidx.compose.runtime.LaunchedEffect(SnapshotKey(channels), query, labels) {
        val q = query.trim()
        if (q.isEmpty()) {
            filtered = channels
            return@LaunchedEffect
        }
        delay(120L)
        filtered = withContext(Dispatchers.Default) {
            filterMultiViewOptions(channels, q, labels)
        }
    }

    AdaptiveDialogScaffold(
        title = if (swapTileIndex != null) {
            stringResource(Res.string.multiview_replace_tile_title, swapTileIndex + 1)
        } else {
            stringResource(Res.string.multiview_choose_channels)
        },
        onDismissRequest = onDismiss,
        maxWidth = 580.dp,
        initialFocusRequester = cancelFocus,
        headerAction = {
            DialbirdActionPill(stringResource(Res.string.common_cancel), focusRequester = cancelFocus, onClick = onDismiss)
        },
        footer = if (swapTileIndex == null) {
            {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(Res.string.multiview_selected_of_max, picked.size, maxSelectable), color = DialbirdTextMuted, style = TabularTextStyle, fontSize = 13.sp)
                    DialbirdActionPill(
                        stringResource(Res.string.common_watch),
                        enabled = picked.isNotEmpty(),
                        accentTint = DialbirdGold,
                        onClick = { onLaunch(picked.toList()) },
                    )
                }
            }
        } else {
            null
        },
    ) {
        ClubhouseTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text(stringResource(Res.string.multiview_search_channels_hint)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        if (filtered.isEmpty()) Text(stringResource(Res.string.browse_no_matching_channels), color = DialbirdTextMuted, fontSize = 14.sp)
        LazyColumn(modifier = Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(filtered, key = { "mvp_${it.channelId}" }, contentType = { "mv_picker_ch" }) { ch ->
                val isSelected = picked.any { it.channelId == ch.channelId }
                val existingTileIdx = if (swapTileIndex != null) {
                    initialChannels.indexOfFirst { it.channelId == ch.channelId }.takeIf { it >= 0 && it != swapTileIndex }
                } else null
                val option: @Composable () -> Unit = {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(ch.title, color = DialbirdWhite, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(DialbirdStringMappers.localizedBucketLabel(ch.bucket), color = DialbirdTextMuted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        if (swapTileIndex == null) {
                            val label = stringResource(
                                when {
                                    isSelected -> Res.string.multiview_selected
                                    picked.size >= maxSelectable -> Res.string.multiview_limit_reached
                                    else -> Res.string.common_add
                                },
                            )
                            DialbirdMetadataTag(label, if (isSelected) DialbirdAccentText else DialbirdTextMuted)
                        } else if (existingTileIdx != null) {
                            DialbirdMetadataTag(stringResource(Res.string.multiview_tile_number, existingTileIdx + 1), DialbirdAccentText)
                        }
                    }
                }
                if (existingTileIdx != null || (swapTileIndex == null && !isSelected && picked.size >= maxSelectable)) {
                    Box(Modifier.fillMaxWidth().semantics(mergeDescendants = true) { disabled() }) { option() }
                } else {
                    DialbirdDoubleRingCard(
                        onClick = {
                            when {
                                swapTileIndex != null -> onLaunch(listOf(ch))
                                isSelected -> picked.removeAll { it.channelId == ch.channelId }
                                picked.size < maxSelectable -> picked.add(ch)
                            }
                        },
                    ) { option() }
                }
            }
        }
    }
}
