package com.dialbird.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.ui.theme.CinemaTokens
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdObsidian
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdTextSubtle
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.vm.ux.UnifiedWorkCopyGroup
import com.dialbird.app.vm.ux.WorkCopyAvailability
import com.dialbird.app.vm.ux.WorkCopyOption
import com.dialbird.app.vm.ux.WorkCopySourceKind
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

private val CopyRowShape = RoundedCornerShape(CinemaTokens.RadiusControl)

internal fun workCopySourceLabelRes(kind: WorkCopySourceKind): StringResource = when (kind) {
    WorkCopySourceKind.PLEX -> Res.string.plex_label
    WorkCopySourceKind.JELLYFIN -> Res.string.jellyfin_label
    WorkCopySourceKind.LOCAL_FILE -> Res.string.work_copies_source_local_file
    WorkCopySourceKind.OFFLINE_DOWNLOAD -> Res.string.work_copies_source_download
    WorkCopySourceKind.SAVED_RECORDING -> Res.string.work_copies_source_recording
    WorkCopySourceKind.IPTV_VOD -> Res.string.work_copies_source_iptv_vod
}

internal fun workCopyAvailabilityLabelRes(avail: WorkCopyAvailability): StringResource = when (avail) {
    WorkCopyAvailability.AVAILABLE -> Res.string.work_copies_avail_available
    WorkCopyAvailability.OFFLINE_ONLY -> Res.string.work_copies_avail_offline_only
    WorkCopyAvailability.UNAVAILABLE -> Res.string.work_copies_avail_unavailable
    WorkCopyAvailability.RESTRICTED -> Res.string.work_copies_avail_restricted
}

/** G02: Returns candidate copies from other groups that can be manually linked into [group]. */
internal fun resolveLinkableCopyCandidates(
    group: UnifiedWorkCopyGroup,
    allGroups: List<UnifiedWorkCopyGroup>,
): List<WorkCopyOption> {
    if (allGroups.isEmpty()) return emptyList()
    val existingKeys = group.copies.mapTo(HashSet(group.copies.size)) { it.copyKey }
    val out = ArrayList<WorkCopyOption>()
    val seen = HashSet<String>()
    for (other in allGroups) {
        if (other.workGroupKey == group.workGroupKey) continue
        for (copy in other.copies) {
            if (copy.copyKey.isNotBlank() && copy.copyKey !in existingKeys && seen.add(copy.copyKey)) {
                out += copy
            }
        }
    }
    return out
}

/** G02: Resolves a stable manual group target ID without reusing an `isolated:` singleton prefix. */
internal fun resolveManualLinkTargetGroupId(group: UnifiedWorkCopyGroup): String {
    val raw = group.workGroupKey.trim()
    return when {
        raw.isEmpty() -> "manual:${group.primaryCopy.copyKey}"
        raw.startsWith("isolated:") -> "manual:${raw.removePrefix("isolated:")}"
        else -> raw
    }
}

/** G02: Builds the combined copy keys and target group ID when linking [chosenCopy] into [group]. */
internal fun buildManualLinkCopyKeys(
    group: UnifiedWorkCopyGroup,
    chosenCopy: WorkCopyOption,
): Pair<List<String>, String> {
    val combinedKeys = (group.copies.map { it.copyKey } + chosenCopy.copyKey).distinct()
    return combinedKeys to resolveManualLinkTargetGroupId(group)
}

internal fun hasLinkableCopyCandidate(
    group: UnifiedWorkCopyGroup,
    allGroups: List<UnifiedWorkCopyGroup>,
): Boolean {
    if (allGroups.isEmpty()) return false
    val existingKeys = group.copies.mapTo(HashSet(group.copies.size)) { it.copyKey }
    return allGroups.any { other ->
        other.workGroupKey != group.workGroupKey && other.copies.any { copy ->
            copy.copyKey.isNotBlank() && copy.copyKey !in existingKeys
        }
    }
}

/** Keep manual linking reachable by remote even when no two copies were grouped automatically. */
@Composable
internal fun HomeWorkCopyAction(
    group: UnifiedWorkCopyGroup?,
    allGroups: List<UnifiedWorkCopyGroup>,
    modifier: Modifier = Modifier,
    onOpen: (UnifiedWorkCopyGroup) -> Unit,
) {
    if (group == null) return
    val showAction = remember(group, SnapshotKey(allGroups)) {
        group.hasMultipleCopies || hasLinkableCopyCandidate(group, allGroups)
    }
    if (!showAction) return
    val label = stringResource(
        if (group.hasMultipleCopies) Res.string.work_copies_choose_btn else Res.string.work_copies_link_another_btn,
    )
    DialbirdActionPill(
        label = label,
        contentDescription = "$label, ${group.title}",
        accentTint = if (group.hasMultipleCopies) DialbirdGold else null,
        modifier = modifier,
        onClick = { onOpen(group) },
    )
}

/**
 * G02: Cross-provider Work Copy Chooser listing every copy of a logical work with its source,
 * edition, availability, conversion note, independent resume position, and reversible grouping actions.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WorkCopyChooserDialog(
    group: UnifiedWorkCopyGroup,
    onPlayCopy: (copy: WorkCopyOption, startOver: Boolean) -> Unit,
    onUngroupCopy: (copyKey: String) -> Unit,
    onResetGrouping: (copyKey: String) -> Unit,
    onDismiss: () -> Unit,
    allWorkCopyGroups: List<UnifiedWorkCopyGroup> = emptyList(),
    onLinkCopies: ((copyKeys: List<String>, targetGroupId: String) -> Unit)? = null,
    isBusy: Boolean = false,
) {
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val firstPlayFocus = remember(group.workGroupKey) { FocusRequester() }
    val hasPlayableCopy = remember(group.copies) {
        group.copies.any {
            it.available == WorkCopyAvailability.AVAILABLE || it.available == WorkCopyAvailability.OFFLINE_ONLY
        }
    }
    val linkableCandidates = remember(group, allWorkCopyGroups) {
        resolveLinkableCopyCandidates(group, allWorkCopyGroups)
    }
    var showLinkPicker by remember(group.workGroupKey) { mutableStateOf(false) }

    AdaptiveDialogScaffold(
        title = group.title,
        onDismissRequest = onDismiss,
        maxWidth = 640.dp,
        initialFocusRequester = firstPlayFocus.takeIf { hasPlayableCopy },
        autoFocusCloseOnTv = !hasPlayableCopy,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(Res.string.work_copies_dialog_subtitle),
                color = DialbirdTextMuted,
                fontSize = 13.sp,
            )
            if (group.highestExcludedReason.isNotBlank()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(CopyRowShape)
                        .background(DialbirdGold.copy(alpha = 0.12f))
                        .border(1.dp, DialbirdGold.copy(alpha = 0.55f), CopyRowShape)
                        .padding(10.dp),
                ) {
                    Text(
                        text = stringResource(Res.string.work_copies_excluded_reason_prefix, group.highestExcludedReason),
                        color = DialbirdWhite,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
            // G02: Single LazyColumn keeps copy rows and expanded link candidates scrollable together
            // even on compact landscape phones, split-screen, or 720p TV at high font scale.
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 460.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                itemsIndexed(group.copies, key = { _, c -> c.copyKey }) { index, copy ->
                    val playable = copy.available == WorkCopyAvailability.AVAILABLE ||
                        copy.available == WorkCopyAvailability.OFFLINE_ONLY
                    val hasResume = copy.resumePositionMs > 0L
                    val availTint = when (copy.available) {
                        WorkCopyAvailability.AVAILABLE -> DialbirdLiveGreen
                        WorkCopyAvailability.OFFLINE_ONLY -> DialbirdAccentText
                        WorkCopyAvailability.UNAVAILABLE -> DialbirdGold
                        WorkCopyAvailability.RESTRICTED -> DialbirdRose
                    }
                    val conversionText = when {
                        copy.conversionSummary.isNotBlank() -> copy.conversionSummary
                        copy.requiresConversion -> stringResource(Res.string.work_copies_conversion_needed)
                        else -> ""
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(CopyRowShape)
                            .background(DialbirdObsidian)
                            .border(
                                1.dp,
                                if (index == 0 && playable) DialbirdGold.copy(alpha = 0.6f) else DialbirdBorderSubtle,
                                CopyRowShape,
                            )
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            DialbirdMetadataTag(
                                text = stringResource(workCopySourceLabelRes(copy.sourceKind)),
                                tint = DialbirdAccentText,
                            )
                            if (copy.editionLabel.isNotBlank()) {
                                DialbirdMetadataTag(text = copy.editionLabel, tint = DialbirdGold)
                            }
                            DialbirdMetadataTag(
                                text = stringResource(workCopyAvailabilityLabelRes(copy.available)),
                                tint = availTint,
                            )
                            if (conversionText.isNotEmpty()) {
                                DialbirdMetadataTag(text = conversionText, tint = DialbirdGold)
                            }
                        }
                        if (copy.title.isNotBlank() && copy.title != group.title) {
                            Text(
                                text = copy.title,
                                color = DialbirdWhite,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (hasResume || copy.durationMs > 0L) {
                            val timeText = buildList {
                                if (hasResume) add(LocaleFormatters.formatDuration(copy.resumePositionMs, isRtl))
                                if (copy.durationMs > 0L) add(LocaleFormatters.formatDuration(copy.durationMs, isRtl))
                            }.joinToString(" / ")
                            Text(
                                text = timeText,
                                color = DialbirdTextSubtle,
                                style = TabularTextStyle,
                                fontSize = 12.sp,
                            )
                        }
                        if (copy.exclusionReason.isNotBlank()) {
                            Text(
                                text = copy.exclusionReason,
                                color = DialbirdGold,
                                fontSize = 12.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            DialbirdActionPill(
                                label = stringResource(if (hasResume) Res.string.common_resume else Res.string.common_play),
                                selected = index == 0 && playable,
                                accentTint = DialbirdGold,
                                enabled = playable && !isBusy,
                                focusRequester = if (index == 0 && playable) firstPlayFocus else null,
                                onClick = { onPlayCopy(copy, false) },
                            )
                            if (hasResume) {
                                DialbirdActionPill(
                                    label = stringResource(Res.string.player_start_over),
                                    enabled = playable && !isBusy,
                                    onClick = { onPlayCopy(copy, true) },
                                )
                            }
                            if (group.copies.size > 1) {
                                DialbirdActionPill(
                                    label = stringResource(Res.string.work_copies_separate_btn),
                                    enabled = !isBusy,
                                    onClick = { onUngroupCopy(copy.copyKey) },
                                )
                            }
                            if (copy.isManualGrouped || group.isManuallyGrouped) {
                                DialbirdActionPill(
                                    label = stringResource(Res.string.work_copies_reset_grouping_btn),
                                    enabled = !isBusy,
                                    onClick = { onResetGrouping(copy.copyKey) },
                                )
                            }
                        }
                    }
                }
                if (onLinkCopies != null && linkableCandidates.isNotEmpty()) {
                    item(key = "link_toggle") {
                        DialbirdActionPill(
                            label = stringResource(Res.string.work_copies_link_another_btn),
                            selected = showLinkPicker,
                            enabled = !isBusy,
                            accentTint = DialbirdAccentText,
                            onClick = { showLinkPicker = !showLinkPicker },
                        )
                    }
                    if (showLinkPicker) {
                        item(key = "link_picker_title") {
                            Text(
                                text = stringResource(Res.string.work_copies_link_picker_title),
                                color = DialbirdAccentText,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                        }
                        itemsIndexed(linkableCandidates, key = { _, c -> "link_${c.copyKey}" }) { _, candidate ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(CopyRowShape)
                                    .background(DialbirdObsidian)
                                    .border(1.dp, DialbirdBorderSubtle, CopyRowShape)
                                    .padding(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    DialbirdMetadataTag(
                                        text = stringResource(workCopySourceLabelRes(candidate.sourceKind)),
                                        tint = DialbirdAccentText,
                                    )
                                    if (candidate.editionLabel.isNotBlank()) {
                                        DialbirdMetadataTag(text = candidate.editionLabel, tint = DialbirdGold)
                                    }
                                }
                                Text(
                                    text = candidate.title.ifBlank { candidate.copyKey },
                                    color = DialbirdWhite,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                DialbirdActionPill(
                                    label = stringResource(Res.string.work_copies_link_confirm_btn),
                                    enabled = !isBusy,
                                    accentTint = DialbirdGold,
                                    onClick = {
                                        val (combinedKeys, targetGroupId) = buildManualLinkCopyKeys(group, candidate)
                                        showLinkPicker = false
                                        onLinkCopies(combinedKeys, targetGroupId)
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
