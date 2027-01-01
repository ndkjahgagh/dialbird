package com.dialbird.app.ui.theme

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import com.dialbird.app.ui.DialbirdCheckGlyph
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.EpgChannelOption
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.mapping.ChannelGrouping
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.i18n.labelRes
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.DialbirdChevronGlyph
import com.dialbird.shared.ui.generated.resources.*
import com.dialbird.app.ui.guide.SnapshotKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ChannelContextMenuDialog(
    channel: ChannelEntity,
    isFavorite: Boolean,
    pref: ChannelPrefEntity?,
    hasAcknowledgedExternalWarning: Boolean,
    onAcknowledgeExternalWarning: () -> Unit,
    onToggleFavorite: () -> Unit,
    onToggleHidden: (() -> Unit)? = null,
    onSetDecoderOverride: ((VideoDecoderMode?) -> Unit)?,
    onSetEpgOffset: ((Int) -> Unit)?,
    onSetAudioModeOverride: ((AudioOutputMode?) -> Unit)? = null,
    onSetAudioOffsetMs: ((Int) -> Unit)? = null,
    onSetCustomEpgTvgId: ((String) -> Unit)? = null,
    currentCustomTitle: String? = pref?.customTitle,
    originalTitle: String = channel.title,
    onRenameChannel: ((String?) -> Unit)? = null,
    currentCustomGroup: String? = pref?.customGroup,
    availableCustomGroups: List<String> = emptyList(),
    onAssignCustomGroup: ((String?) -> Unit)? = null,
    onSearchEpgChannels: (suspend (String) -> List<EpgChannelOption>)? = null,
    onSuggestEpgChannel: (suspend () -> String?)? = null,
    backupCandidates: List<ChannelEntity> = emptyList(),
    backupSources: List<PlaylistSourceEntity> = emptyList(),
    backupPrefs: Map<String, ChannelPrefEntity> = emptyMap(),
    lookupBackup: ((String) -> ChannelEntity?)? = null,
    grouping: ChannelGrouping = ChannelGrouping.EMPTY,
    onEditGrouping: ((ChannelGrouping.Edit) -> Unit)? = null,
    onSetBackupChannelId: ((String?) -> Unit)? = null,
    onSetBackupSlot: ((Int, String?) -> Unit)? = null,
    onCastChannel: (() -> Unit)? = null,
    onOpenExternal: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    val decMode = pref?.preferredVideoDecoder?.takeIf { it != "AUTO" }?.let { VideoDecoderMode.fromString(it) }
    val audioMode = pref?.preferredAudioMode?.takeIf { it != "AUTO" }?.let { AudioOutputMode.fromString(it) }
    val curAudioOffset = pref?.audioOffsetMs ?: 0
    val curOffset = pref?.epgOffsetMinutes ?: 0
    val effectiveTitle = currentCustomTitle?.trim()?.takeIf { it.isNotEmpty() } ?: channel.title
    val effectiveGroup = currentCustomGroup?.trim()?.takeIf { it.isNotEmpty() } ?: channel.bucket
    var customTitleDraft by rememberSaveable(channel.channelId, currentCustomTitle) { mutableStateOf(currentCustomTitle.orEmpty()) }
    var customGroupDraft by rememberSaveable(channel.channelId, currentCustomGroup) { mutableStateOf(currentCustomGroup.orEmpty()) }
    var customTvgDraft by rememberSaveable(channel.channelId, pref?.customEpgTvgId) { mutableStateOf(pref?.customEpgTvgId.orEmpty()) }
    var epgSearchQuery by rememberSaveable(channel.channelId) { mutableStateOf("") }
    var epgOptions by remember(channel.channelId) { mutableStateOf<List<EpgChannelOption>>(emptyList()) }
    var isSearchingEpg by remember(channel.channelId) { mutableStateOf(false) }
    var showManualTvgInput by rememberSaveable(channel.channelId) { mutableStateOf(false) }
    var backupSearchQuery by rememberSaveable(channel.channelId) { mutableStateOf("") }
    var showBackupPicker by rememberSaveable(channel.channelId) { mutableStateOf(false) }
    var editingBackup by rememberSaveable(channel.channelId) { mutableIntStateOf(0) }
    val orderedBackups = remember(pref) { pref?.effectiveBackupChannelIds().orEmpty() }
    val hasActiveOverride = decMode != null || audioMode != null || curAudioOffset != 0 || curOffset != 0 ||
        (onEditGrouping != null && grouping.isManaged(channel.channelId)) ||
        !pref?.customEpgTvgId.isNullOrBlank() || orderedBackups.isNotEmpty()
    var showAdvancedOverrides by rememberSaveable(channel.channelId) { mutableStateOf(hasActiveOverride) }
    val firstFocus = remember { FocusRequester() }
    var showExternalWarning by remember(channel.channelId) { mutableStateOf(false) }
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl

    if (onSetCustomEpgTvgId != null && onSearchEpgChannels != null && showAdvancedOverrides) {
        val currentOnSearchEpg by rememberUpdatedState(onSearchEpgChannels)
        LaunchedEffect(channel.channelId, epgSearchQuery, showAdvancedOverrides) {
            isSearchingEpg = true
            if (epgSearchQuery.isNotBlank()) delay(180L)
            val hits = try {
                currentOnSearchEpg(epgSearchQuery.trim())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                emptyList()
            }
            epgOptions = hits
            isSearchingEpg = false
        }
    }

    if (showExternalWarning) {
        ExternalPlayerWarningDialog(
            onCancel = { showExternalWarning = false },
            onContinue = {
                showExternalWarning = false
                onAcknowledgeExternalWarning()
                onOpenExternal?.invoke()
                onDismiss()
            },
        )
        return
    }

    // UI-P3-01: Pinned header + sticky Close via AdaptiveDialogScaffold, progressive disclosure for advanced overrides.
    AdaptiveDialogScaffold(
        title = effectiveTitle,
        onDismissRequest = onDismiss,
        maxWidth = 540.dp,
        initialFocusRequester = firstFocus,
    ) {
        val displayEffectiveGroup = DialbirdStringMappers.localizedBucketLabel(effectiveGroup)
        val subtitle = if (effectiveTitle != originalTitle) {
            listOf(displayEffectiveGroup, originalTitle).filter { it.isNotBlank() }.joinToString(" · ")
        } else {
            displayEffectiveGroup
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ChannelBadgeOrLogo(channel, size = 38.dp)
            Text(
                text = subtitle,
                color = DialbirdTextMuted,
                fontSize = 12.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DialbirdActionPill(
                    label = stringResource(if (isFavorite) Res.string.guide_ctx_remove_favorite else Res.string.guide_ctx_add_favorite),
                    selected = isFavorite,
                    accentTint = DialbirdGold,
                    focusRequester = firstFocus,
                    onClick = {
                        onToggleFavorite()
                        onDismiss()
                    },
                )
                if (onCastChannel != null) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.cast_to_tv),
                        accentTint = DialbirdGold,
                        onClick = {
                            onCastChannel()
                            onDismiss()
                        },
                    )
                }
                if (onOpenExternal != null) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.guide_ctx_open_external),
                        onClick = {
                            if (hasAcknowledgedExternalWarning) {
                                onOpenExternal()
                                onDismiss()
                            } else {
                                showExternalWarning = true
                            }
                        },
                    )
                }
                if (onToggleHidden != null) {
                    DialbirdActionPill(
                        label = stringResource(if (pref?.hidden == true) Res.string.guide_ctx_unhide_channel else Res.string.guide_ctx_hide_channel),
                        accentTint = DialbirdRose,
                        onClick = {
                            onToggleHidden()
                            onDismiss()
                        },
                    )
                }
            }

            if (onRenameChannel != null || onAssignCustomGroup != null) {
                Spacer(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))
            }
            if (onRenameChannel != null) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        if (!currentCustomTitle.isNullOrBlank()) {
                            stringResource(Res.string.guide_ctx_rename_with_orig, originalTitle)
                        } else {
                            stringResource(Res.string.guide_ctx_rename_channel)
                        },
                        color = DialbirdTextMuted,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val saveNameFocus = remember { FocusRequester() }
                    ClubhouseTextField(
                        value = customTitleDraft,
                        onValueChange = { customTitleDraft = it },
                        label = { Text(stringResource(Res.string.guide_ctx_custom_channel_name)) },
                        placeholder = { Text(channel.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().focusProperties { down = saveNameFocus },
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        DialbirdActionPill(
                            label = stringResource(Res.string.guide_ctx_save_name),
                            selected = true,
                            accentTint = DialbirdGold,
                            focusRequester = saveNameFocus,
                        ) {
                            val trimmed = customTitleDraft.trim()
                            onRenameChannel(trimmed.ifEmpty { null })
                        }
                        if (customTitleDraft.isNotBlank() || !currentCustomTitle.isNullOrBlank()) {
                            DialbirdActionPill(stringResource(Res.string.guide_ctx_reset_name)) {
                                customTitleDraft = ""
                                onRenameChannel(null)
                            }
                        }
                    }
                }
            }

            if (onAssignCustomGroup != null) {
                val groupOptions = remember(availableCustomGroups, currentCustomGroup) {
                    (availableCustomGroups + listOfNotNull(currentCustomGroup))
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .distinct()
                }
                val defaultBucketDisplay = if (channel.bucket.isBlank()) {
                    stringResource(Res.string.common_none)
                } else {
                    DialbirdStringMappers.localizedBucketLabel(channel.bucket)
                }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        stringResource(Res.string.guide_ctx_assign_group_default, defaultBucketDisplay),
                        color = DialbirdTextMuted,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    FlowRow(
                        modifier = Modifier.selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        DialbirdActionPill(
                            label = stringResource(Res.string.common_default),
                            selected = currentCustomGroup.isNullOrBlank(),
                            selectable = true,
                        ) {
                            customGroupDraft = ""
                            onAssignCustomGroup(null)
                        }
                        groupOptions.forEach { groupName ->
                            DialbirdActionPill(
                                label = DialbirdStringMappers.localizedBucketLabel(groupName),
                                selected = currentCustomGroup.equals(groupName, ignoreCase = true),
                                accentTint = DialbirdGold,
                                selectable = true,
                            ) {
                                customGroupDraft = groupName
                                onAssignCustomGroup(groupName)
                            }
                        }
                    }
                    val assignGroupFocus = remember { FocusRequester() }
                    ClubhouseTextField(
                        value = customGroupDraft,
                        onValueChange = { customGroupDraft = it },
                        label = { Text(stringResource(Res.string.guide_ctx_custom_group_name)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().focusProperties {
                            if (customGroupDraft.isNotBlank()) down = assignGroupFocus
                        },
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        DialbirdActionPill(
                            label = stringResource(Res.string.guide_ctx_assign_group),
                            selected = customGroupDraft.isNotBlank(),
                            accentTint = DialbirdGold,
                            enabled = customGroupDraft.isNotBlank(),
                            focusRequester = assignGroupFocus,
                        ) {
                            val trimmed = customGroupDraft.trim()
                            onAssignCustomGroup(trimmed.ifEmpty { null })
                        }
                        if (!currentCustomGroup.isNullOrBlank() || customGroupDraft.isNotBlank()) {
                            DialbirdActionPill(stringResource(Res.string.guide_ctx_clear_group)) {
                                customGroupDraft = ""
                                onAssignCustomGroup(null)
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))
            // Progressive disclosure toggle for Stream & EPG power-user overrides (UI-P3-01)
            DialbirdActionPill(
                label = stringResource(
                    if (showAdvancedOverrides) Res.string.guide_ctx_hide_advanced_overrides
                    else Res.string.guide_ctx_show_advanced_overrides,
                ),
                selected = showAdvancedOverrides,
                leadingIcon = { tint -> DialbirdChevronGlyph(expanded = showAdvancedOverrides, tint = tint) },
                modifier = Modifier.fillMaxWidth(),
                onClick = { showAdvancedOverrides = !showAdvancedOverrides },
            )

            if (showAdvancedOverrides) {
                if (onSetBackupChannelId != null) {
                    val providerLabel = stringResource(Res.string.provider_health_fallback)
                    val providers = remember(backupSources, providerLabel) {
                        backupProviderNames(backupSources, providerLabel)
                    }
                    if (onEditGrouping != null) {
                        ChannelGroupingControls(
                            channel, grouping, backupCandidates, backupSources, providers, isRtl, onEditGrouping,
                        )
                    }
                    val activeBackupId = orderedBackups.firstOrNull().orEmpty()
                    val backupRows by produceState(
                        initialValue = emptyMap<String, ChannelEntity>(),
                        orderedBackups, SnapshotKey(backupCandidates), SnapshotKey(backupPrefs), lookupBackup,
                    ) {
                        value = withContext(Dispatchers.Default) {
                            resolveBackupRows(orderedBackups, backupPrefs) { id ->
                                if (lookupBackup != null) lookupBackup(id)
                                else backupCandidates.firstOrNull { it.channelId == id }
                            }
                        }
                    }
                    val activeBackupCh = backupRows[activeBackupId]
                    val rankedBackups by produceState(
                        initialValue = emptyList<ChannelEntity>(),
                        showBackupPicker,
                        channel.channelId,
                        channel.canonicalKey,
                        channel.sourceId,
                        SnapshotKey(backupCandidates),
                        SnapshotKey(backupPrefs),
                        SnapshotKey(backupSources),
                        providers,
                        backupSearchQuery,
                    ) {
                        if (!showBackupPicker) {
                            value = emptyList()
                            return@produceState
                        }
                        val q = backupSearchQuery.trim()
                        if (q.isNotEmpty()) delay(120L)
                        value = withContext(Dispatchers.Default) {
                            rankedBackupChannels(
                                primary = channel,
                                channels = backupCandidates,
                                providers = providers,
                                query = q,
                                sourceTypeById = backupSources.associate { it.id to it.sourceType },
                                include = { backupPrefs[it.channelId]?.hidden != true },
                            )
                        }
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = when {
                                onSetBackupSlot != null -> stringResource(Res.string.guide_ctx_backup_order)
                                activeBackupCh != null -> stringResource(
                                    Res.string.guide_ctx_backup_active,
                                    backupChannelLabel(activeBackupCh, providers, isRtl),
                                )
                                activeBackupId.isNotEmpty() -> stringResource(
                                    Res.string.guide_ctx_backup_active, stringResource(Res.string.err_channel_unavailable),
                                )
                                else -> stringResource(Res.string.guide_ctx_backup_auto)
                            },
                            color = DialbirdTextMuted,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (onSetBackupSlot != null) {
                                repeat(ChannelPrefEntity.MAX_BACKUP_SLOTS) { slot ->
                                    val id = orderedBackups.getOrNull(slot)
                                    val slotLabel = stringResource(Res.string.guide_ctx_backup_slot, slot + 1)
                                    val title = when {
                                        id == null -> stringResource(Res.string.common_add)
                                        else -> backupRows[id]?.let { backupChannelLabel(it, providers, isRtl) }
                                            ?: stringResource(Res.string.err_channel_unavailable)
                                    }
                                    FlowRow(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        DialbirdActionPill(
                                            label = "$slotLabel · $title",
                                            selected = showBackupPicker && editingBackup == slot,
                                            enabled = slot <= orderedBackups.size && backupCandidates.size > 1,
                                        ) {
                                            showBackupPicker = editingBackup != slot || !showBackupPicker
                                            editingBackup = slot
                                            backupSearchQuery = ""
                                        }
                                        if (id != null) {
                                            if (slot > 0) {
                                                DialbirdActionPill(label = stringResource(Res.string.a11y_move_up, slotLabel)) {
                                                    showBackupPicker = false
                                                    onSetBackupSlot(slot - 1, id)
                                                }
                                            }
                                            val clear = stringResource(Res.string.common_clear)
                                            DialbirdActionPill(label = clear, contentDescription = "$clear, $slotLabel") {
                                                showBackupPicker = false
                                                onSetBackupSlot(slot, null)
                                            }
                                        }
                                    }
                                }
                            } else DialbirdActionPill(
                                label = stringResource(if (showBackupPicker) Res.string.common_hide else Res.string.guide_ctx_backup_choose),
                                selected = showBackupPicker,
                                accentTint = DialbirdGold,
                                enabled = backupCandidates.size > 1,
                            ) { showBackupPicker = !showBackupPicker }
                            if (activeBackupId.isNotEmpty()) {
                                DialbirdActionPill(stringResource(Res.string.common_reset_default)) {
                                    showBackupPicker = false
                                    onSetBackupChannelId(null)
                                }
                            }
                        }
                        if (showBackupPicker) {
                            ClubhouseTextField(
                                value = backupSearchQuery,
                                onValueChange = { backupSearchQuery = it },
                                label = { Text(stringResource(Res.string.guide_ctx_backup_search)) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            FlowRow(
                                modifier = Modifier.selectableGroup(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                rankedBackups.forEach { cand ->
                                    if (backupPrefs[cand.channelId]?.hidden == true) return@forEach
                                    DialbirdActionPill(
                                        label = backupChannelLabel(cand, providers, isRtl),
                                        selected = cand.channelId == orderedBackups.getOrNull(editingBackup),
                                        enabled = editingBackup < orderedBackups.size || cand.channelId !in orderedBackups,
                                        accentTint = DialbirdGold,
                                        selectable = true,
                                    ) {
                                        if (onSetBackupSlot != null) onSetBackupSlot(editingBackup, cand.channelId)
                                        else onSetBackupChannelId(cand.channelId)
                                        showBackupPicker = false
                                    }
                                }
                            }
                        }
                    }
                }

                if (onSetDecoderOverride != null) Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(Res.string.guide_ctx_per_channel_decoder), color = DialbirdTextMuted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    FlowRow(
                        modifier = Modifier.selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        DialbirdActionPill(stringResource(Res.string.common_auto), selected = decMode == null, selectable = true) { onSetDecoderOverride(null) }
                        DialbirdActionPill(stringResource(VideoDecoderMode.HARDWARE.labelRes()), selected = decMode == VideoDecoderMode.HARDWARE, selectable = true) { onSetDecoderOverride(VideoDecoderMode.HARDWARE) }
                        DialbirdActionPill(stringResource(VideoDecoderMode.SOFTWARE.labelRes()), selected = decMode == VideoDecoderMode.SOFTWARE, selectable = true) { onSetDecoderOverride(VideoDecoderMode.SOFTWARE) }
                    }
                }

                if (onSetAudioModeOverride != null) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(stringResource(Res.string.guide_ctx_per_channel_audio), color = DialbirdTextMuted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        FlowRow(
                            modifier = Modifier.selectableGroup(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            DialbirdActionPill(stringResource(Res.string.common_auto_global), selected = audioMode == null, selectable = true) { onSetAudioModeOverride(null) }
                            CTX_AUDIO_MODES.forEach { mode ->
                                DialbirdActionPill(stringResource(mode.labelRes()), selected = audioMode == mode, accentTint = DialbirdGold, selectable = true) {
                                    onSetAudioModeOverride(mode)
                                }
                            }
                        }
                    }
                }

                if (onSetAudioOffsetMs != null) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            if (curAudioOffset == 0) {
                                stringResource(Res.string.guide_ctx_per_channel_audio_sync_global)
                            } else {
                                stringResource(Res.string.guide_ctx_per_channel_audio_sync_ms, curAudioOffset)
                            },
                            color = DialbirdTextMuted,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        FlowRow(
                            modifier = Modifier.selectableGroup(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            CTX_AUDIO_OFFSETS_MS.forEach { ms ->
                                val lbl = when {
                                    ms == 0 -> stringResource(Res.string.common_global)
                                    ms > 0 -> stringResource(Res.string.common_ms_plus_short, ms)
                                    else -> stringResource(Res.string.common_ms_short, ms)
                                }
                                DialbirdActionPill(lbl, selected = curAudioOffset == ms, accentTint = DialbirdGold, selectable = true) {
                                    onSetAudioOffsetMs(ms)
                                }
                            }
                        }
                    }
                }

                if (onSetEpgOffset != null) Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(Res.string.guide_ctx_epg_offset_min, curOffset), color = DialbirdTextMuted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    FlowRow(
                        modifier = Modifier.selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        CTX_EPG_OFFSETS_MIN.forEach { m ->
                            val lbl = if (m > 0) stringResource(Res.string.common_minutes_plus_short, m) else stringResource(Res.string.common_minutes_short, m)
                            DialbirdActionPill(lbl, selected = curOffset == m, accentTint = DialbirdGold, selectable = true) { onSetEpgOffset(m) }
                        }
                    }
                }

                if (onSetCustomEpgTvgId != null) {
                    val activeCustomTvg = pref?.customEpgTvgId?.trim().orEmpty()
                    val effectiveTvgId = activeCustomTvg.ifEmpty { channel.tvgId.trim() }
                    val noneLower = stringResource(Res.string.common_none_lower)
                    val wrappedEffectiveTvg = if (effectiveTvgId.isBlank()) noneLower else LocaleFormatters.bidiWrap(effectiveTvgId, isRtl)
                    val wrappedDefaultTvg = if (channel.tvgId.isBlank()) noneLower else LocaleFormatters.bidiWrap(channel.tvgId, isRtl)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            if (onSearchEpgChannels != null) {
                                stringResource(Res.string.guide_ctx_epg_picker_active, wrappedEffectiveTvg)
                            } else {
                                stringResource(Res.string.guide_ctx_manual_tvgid_default, wrappedDefaultTvg)
                            },
                            color = DialbirdTextMuted,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (onSearchEpgChannels != null) {
                            if (onSuggestEpgChannel != null && activeCustomTvg.isBlank() &&
                                (channel.tvgIdLower.isBlank() || channel.tvgIdLower.startsWith("dialbird-name:"))
                            ) {
                                var suggestion by remember(channel.channelId, channel.title) { mutableStateOf<String?>(null) }
                                val suggest by rememberUpdatedState(onSuggestEpgChannel)
                                LaunchedEffect(channel.channelId, channel.title) {
                                    suggestion = suggest()
                                }
                                suggestion?.takeIf { epgSearchQuery.isBlank() && customTvgDraft.isBlank() }?.let { id ->
                                    DialbirdActionPill(
                                        stringResource(Res.string.guide_ctx_apply_suggested_epg, LocaleFormatters.bidiWrap(id, isRtl)),
                                    ) {
                                        customTvgDraft = id
                                        onSetCustomEpgTvgId(id)
                                    }
                                }
                            }
                            ClubhouseTextField(
                                value = epgSearchQuery,
                                onValueChange = { epgSearchQuery = it },
                                label = { Text(stringResource(Res.string.guide_ctx_search_epg_channels)) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            val quickSeed = remember(channel.channelId, channel.callSign, channel.network, channel.title) {
                                channel.callSign.ifBlank {
                                    channel.network.ifBlank {
                                        com.dialbird.app.ui.takeGraphemes(channel.title.trim(), 18)
                                    }
                                }.trim()
                            }
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                if (epgSearchQuery.isBlank() && quickSeed.isNotBlank()) {
                                    DialbirdActionPill(stringResource(Res.string.guide_ctx_find_seed, quickSeed)) {
                                        epgSearchQuery = quickSeed
                                    }
                                }
                                if (epgSearchQuery.isNotBlank()) {
                                    DialbirdActionPill(stringResource(Res.string.guide_ctx_clear_search)) {
                                        epgSearchQuery = ""
                                    }
                                }
                                if (activeCustomTvg.isNotEmpty() || customTvgDraft.isNotBlank()) {
                                    DialbirdActionPill(stringResource(Res.string.common_reset_default)) {
                                        customTvgDraft = ""
                                        onSetCustomEpgTvgId("")
                                    }
                                }
                                DialbirdActionPill(
                                    label = stringResource(if (showManualTvgInput) Res.string.guide_ctx_hide_manual_tvgid else Res.string.guide_ctx_manual_tvgid),
                                    selected = showManualTvgInput,
                                ) {
                                    showManualTvgInput = !showManualTvgInput
                                }
                            }
                            when {
                                isSearchingEpg && epgOptions.isEmpty() -> {
                                    Text(stringResource(Res.string.guide_ctx_searching_epg), color = DialbirdTextMuted, fontSize = 12.sp)
                                }
                                epgOptions.isEmpty() -> {
                                    Text(
                                        stringResource(Res.string.guide_ctx_no_epg_matches),
                                        color = DialbirdTextMuted,
                                        fontSize = 12.sp,
                                    )
                                }
                                else -> {
                                    val displayed = epgOptions.take(12)
                                    Column(
                                        modifier = Modifier.selectableGroup(),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        displayed.forEach { option ->
                                            EpgChannelOptionRow(
                                                option = option,
                                                selected = option.tvgId.equals(effectiveTvgId, ignoreCase = true),
                                                onClick = {
                                                    customTvgDraft = option.tvgId
                                                    onSetCustomEpgTvgId(option.tvgId)
                                                },
                                            )
                                        }
                                        if (epgOptions.size > displayed.size) {
                                            Text(
                                                stringResource(Res.string.guide_ctx_showing_epg_matches, displayed.size, epgOptions.size),
                                                color = DialbirdTextSubtle,
                                                fontSize = 11.sp,
                                            )
                                        }
                                    }
                                }
                            }
                            if (showManualTvgInput) {
                                ClubhouseTextField(
                                    value = customTvgDraft,
                                    onValueChange = { customTvgDraft = it },
                                    label = { Text(stringResource(Res.string.guide_ctx_custom_tvgid_label)) },
                                    singleLine = true,
                                    forceLtr = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    DialbirdActionPill(stringResource(Res.string.guide_ctx_apply_epg_id), selected = true, accentTint = DialbirdGold) {
                                        onSetCustomEpgTvgId(customTvgDraft.trim())
                                    }
                                }
                            }
                        } else {
                            ClubhouseTextField(
                                value = customTvgDraft,
                                onValueChange = { customTvgDraft = it },
                                label = { Text(stringResource(Res.string.guide_ctx_custom_tvgid_label)) },
                                singleLine = true,
                                forceLtr = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                DialbirdActionPill(stringResource(Res.string.guide_ctx_apply_epg_id), selected = true, accentTint = DialbirdGold) {
                                    onSetCustomEpgTvgId(customTvgDraft.trim())
                                }
                                if (customTvgDraft.isNotBlank() || !pref?.customEpgTvgId.isNullOrBlank()) {
                                    DialbirdActionPill(stringResource(Res.string.common_reset_default)) {
                                        customTvgDraft = ""
                                        onSetCustomEpgTvgId("")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private val CTX_AUDIO_MODES = AudioOutputMode.entries.filter { it != AudioOutputMode.AUTO }
private val CTX_AUDIO_OFFSETS_MS = listOf(-200, -100, -50, 0, 50, 100, 200)
private val CTX_EPG_OFFSETS_MIN = listOf(-60, -30, 0, 30, 60)

@Composable
private fun EpgChannelOptionRow(
    option: EpgChannelOption,
    selected: Boolean,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val palette = LocalDialbirdColors.current
    val bg = if (focused || selected) palette.cardFocused else palette.pillIdle
    val borderColor = when {
        focused -> palette.focusRing
        selected -> palette.accentText
        else -> palette.borderSubtle
    }
    val borderWidth = if (focused) 2.dp else 1.dp
    val titleColor = if (selected) palette.accentText else palette.textPrimary
    val subtitleColor = if (selected || focused) palette.textPrimary else palette.textMuted
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val interactionSource = remember { MutableInteractionSource() }
    val indication = LocalIndication.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(DialbirdShapeControl)
            .background(bg)
            .border(borderWidth, borderColor, DialbirdShapeControl)
            .onFocusChanged { focused = it.hasFocus }
            .selectable(
                selected = selected,
                interactionSource = interactionSource,
                indication = indication,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (selected) DialbirdCheckGlyph(tint = titleColor, size = 16.dp)
            else Spacer(Modifier.size(16.dp))
            Text(
                text = LocaleFormatters.bidiWrap(option.tvgId, isRtl),
                color = titleColor,
                fontSize = 13.sp,
                fontWeight = if (selected || focused) FontWeight.Bold else FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (option.sampleTitle.isNotBlank()) {
            Text(
                text = option.sampleTitle,
                color = subtitleColor,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
