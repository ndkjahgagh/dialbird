package com.dialbird.app.ui.recording

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.FollowedProgrammeMatch
import com.dialbird.app.data.config.DvrPaddingPolicy
import com.dialbird.app.data.config.FollowedProgrammeRule
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.recording.AutoDvrRuleTypes
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.theme.*
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource
import java.util.Locale
import java.util.TimeZone

private val AUTO_DVR_TYPE_OPTIONS = listOf(
    AutoDvrRuleTypes.TEAM to Res.string.recordings_auto_dvr_type_team,
    AutoDvrRuleTypes.KEYWORD to Res.string.recordings_auto_dvr_type_keyword,
    AutoDvrRuleTypes.CHANNEL_SHOW to Res.string.recordings_auto_dvr_type_channel_show,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AutoDvrRulesCard(
    rules: List<AutoDvrRuleEntity>,
    channelsById: Map<String, ChannelEntity>,
    hasFavoriteTeams: Boolean,
    addRuleFocusRequester: FocusRequester? = null,
    onAutoRecordMyTeams: () -> Unit,
    onAddRule: () -> Unit,
    onEditRule: (AutoDvrRuleEntity) -> Unit = {},
    onToggleRule: (String, Boolean) -> Unit,
    onDeleteRule: (String) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(AutoDvrCardShape)
            .background(DialbirdCardSurface)
            .border(1.dp, DialbirdBorderSubtle.copy(alpha = 0.7f), AutoDvrCardShape)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = stringResource(Res.string.recordings_auto_dvr_title, rules.size),
                color = DialbirdWhite,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = stringResource(Res.string.recordings_auto_dvr_subtitle),
                color = DialbirdTextMuted,
                fontSize = 13.sp,
            )
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            DialbirdActionPill(
                label = stringResource(Res.string.recordings_auto_dvr_my_teams),
                selected = true,
                accentTint = DialbirdGold,
                enabled = hasFavoriteTeams,
                onClick = onAutoRecordMyTeams,
            )
            DialbirdActionPill(
                label = stringResource(Res.string.recordings_auto_dvr_add_rule),
                focusRequester = addRuleFocusRequester,
                onClick = onAddRule,
            )
        }
        if (rules.isEmpty()) {
            Text(
                text = stringResource(Res.string.recordings_auto_dvr_empty),
                color = DialbirdTextSubtle,
                fontSize = 12.sp,
            )
        } else {
            Box(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                rules.forEach { rule ->
                    val typeLabelRes = when (AutoDvrRuleTypes.normalize(rule.ruleType)) {
                        AutoDvrRuleTypes.TEAM -> Res.string.recordings_auto_dvr_type_team
                        AutoDvrRuleTypes.CHANNEL_SHOW -> Res.string.recordings_auto_dvr_type_channel_show
                        AutoDvrRuleTypes.RECURRING -> Res.string.recordings_status_scheduled
                        else -> Res.string.recordings_auto_dvr_type_keyword
                    }
                    val channelTitle = rule.channelId?.let { channelsById[it]?.title }
                    val padSummary = buildList {
                        if (rule.prePaddingMinutes > 0) add(stringResource(Res.string.recordings_pre_pad_tag, rule.prePaddingMinutes))
                        if (rule.postPaddingMinutes > 0) add(stringResource(Res.string.recordings_overtime_pad_tag, rule.postPaddingMinutes))
                    }.joinToString(" / ")
                    val metaText = buildList {
                        if (!rule.matchQuery.equals(rule.label, ignoreCase = true)) add(rule.matchQuery)
                        if (!channelTitle.isNullOrBlank()) add(channelTitle)
                        if (padSummary.isNotEmpty()) add(padSummary)
                    }.joinToString(" · ")
                    val toggleDesc = stringResource(Res.string.a11y_enable_auto_dvr_rule, rule.label)
                    var switchFocused by remember(rule.id) { mutableStateOf(false) }

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RecordingCardShape)
                            .background(DialbirdObsidian)
                            .border(
                                1.dp,
                                if (rule.enabled) DialbirdBorderSubtle.copy(alpha = 0.6f) else DialbirdCardDivider,
                                RecordingCardShape,
                            )
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(
                                modifier = Modifier.weight(1f).padding(end = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(
                                        text = rule.label,
                                        color = if (rule.enabled) DialbirdWhite else DialbirdTextMuted,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    DialbirdMetadataTag(
                                        text = stringResource(typeLabelRes),
                                        tint = if (rule.enabled) DialbirdAccentText else DialbirdTextMuted,
                                    )
                                }
                                if (metaText.isNotBlank()) {
                                    Text(
                                        text = metaText,
                                        color = DialbirdTextMuted,
                                        fontSize = 12.sp,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .border(
                                            2.dp,
                                            if (switchFocused) ClubhouseFocus else Color.Transparent,
                                            AutoDvrSwitchRingShape,
                                        )
                                        .padding(2.dp),
                                ) {
                                    Switch(
                                        checked = rule.enabled,
                                        onCheckedChange = { onToggleRule(rule.id, it) },
                                        modifier = Modifier
                                            .onFocusChanged { switchFocused = it.isFocused }
                                            .semantics { contentDescription = toggleDesc },
                                        colors = dialbirdSwitchColors(),
                                    )
                                }
                                DialbirdActionPill(
                                    label = stringResource(Res.string.common_edit),
                                    onClick = { onEditRule(rule) },
                                )
                                DialbirdActionPill(
                                    label = stringResource(Res.string.common_delete),
                                    accentTint = DialbirdRose,
                                    onClick = { onDeleteRule(rule.id) },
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
internal fun FollowedProgrammesCard(
    rules: List<FollowedProgrammeRule>,
    upcomingMatches: List<FollowedProgrammeMatch>,
    zone: TimeZone,
    use24HourTime: Boolean,
    locale: Locale,
    onRemoveRule: (String) -> Unit,
) {
    val autoRecordLabel = stringResource(Res.string.guide_schedule_recording)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(AutoDvrCardShape)
            .background(DialbirdCardSurface)
            .border(1.dp, DialbirdBorderSubtle.copy(alpha = 0.7f), AutoDvrCardShape)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = "${stringResource(Res.string.guide_following_programme)} (${rules.size})",
            color = DialbirdWhite,
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold,
        )
        val nextMatchByRule = remember(upcomingMatches) {
            buildMap {
                for (match in upcomingMatches) {
                    putIfAbsent(match.ruleId, match)
                }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            rules.forEach { rule ->
                val nextMatch = nextMatchByRule[rule.id]
                val notifyTag = if (rule.notifyEnabled) {
                    stringResource(Res.string.recordings_pre_pad_tag, rule.notifyBeforeMinutes)
                } else {
                    null
                }
                val metaParts = buildList {
                    rule.channelName?.takeIf { it.isNotBlank() }?.let { add(it) }
                    if (notifyTag != null) add(notifyTag)
                    if (rule.autoRecord) add(autoRecordLabel)
                    if (nextMatch != null) {
                        add(readableDateTimeLabel(nextMatch.startEpochSec * 1000L, zone, use24HourTime, locale))
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RecordingCardShape)
                        .background(DialbirdObsidian)
                        .border(1.dp, DialbirdBorderSubtle.copy(alpha = 0.6f), RecordingCardShape)
                        .padding(10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(
                        modifier = Modifier.weight(1f).padding(end = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(
                            text = rule.titleQuery,
                            color = DialbirdWhite,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (metaParts.isNotEmpty()) {
                            Text(
                                text = metaParts.joinToString(" · "),
                                color = DialbirdTextMuted,
                                fontSize = 12.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    DialbirdActionPill(
                        label = stringResource(Res.string.common_delete),
                        accentTint = DialbirdRose,
                        onClick = { onRemoveRule(rule.id) },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AddAutoDvrRuleDialog(
    channels: List<ChannelEntity>,
    defaultPrePad: Int,
    defaultPostPad: Int,
    initialRule: AutoDvrRuleEntity? = null,
    onSave: (label: String, ruleType: String, query: String, channelId: String?, prePad: Int, postPad: Int) -> Unit,
    onDismiss: () -> Unit,
) {
    var ruleType by remember(initialRule?.id) {
        mutableStateOf(initialRule?.let { AutoDvrRuleTypes.normalize(it.ruleType) } ?: AutoDvrRuleTypes.TEAM)
    }
    var label by remember(initialRule?.id) { mutableStateOf(initialRule?.label.orEmpty()) }
    var matchQuery by remember(initialRule?.id) { mutableStateOf(initialRule?.matchQuery.orEmpty()) }
    // Hold the id, not the row: a source sync can republish channels while the dialog is open.
    var selectedChannelId by remember(initialRule?.id) { mutableStateOf(initialRule?.channelId) }
    val selectedChannel = remember(channels, selectedChannelId) {
        channels.firstOrNull { it.channelId == selectedChannelId }
    }
    var pickedChannelTitle by remember(initialRule?.id) { mutableStateOf<String?>(null) }
    val selectedChannelTitle = selectedChannel?.title ?: pickedChannelTitle
    var prePad by remember(initialRule?.id) {
        mutableIntStateOf(
            com.dialbird.app.data.config.DvrPaddingPolicy.clampPre(initialRule?.prePaddingMinutes ?: defaultPrePad),
        )
    }
    var postPad by remember(initialRule?.id) {
        mutableIntStateOf(
            com.dialbird.app.data.config.DvrPaddingPolicy.clampPost(initialRule?.postPaddingMinutes ?: defaultPostPad),
        )
    }
    var pickingChannel by remember(initialRule?.id) { mutableStateOf(false) }
    var channelSearch by remember(initialRule?.id) { mutableStateOf("") }
    var validationError by remember(initialRule?.id) { mutableStateOf<String?>(null) }

    val errQuery = stringResource(Res.string.recordings_auto_dvr_err_query)
    val errChannel = stringResource(Res.string.recordings_auto_dvr_err_channel)
    val firstTypeFocus = remember { FocusRequester() }
    val channelSearchFocus = remember { FocusRequester() }
    val filteredChannels = rememberDebouncedFilteredChannels(channels = channels, query = channelSearch)

    // UI-P0-10: Single AdaptiveDialogScaffold switching inline between form and channel picker (no nested dialog!).
    AdaptiveDialogScaffold(
        title = stringResource(
            when {
                pickingChannel -> Res.string.recordings_choose_channel
                initialRule != null -> Res.string.recordings_auto_dvr_edit_title
                else -> Res.string.recordings_auto_dvr_dialog_title
            },
        ),
        onDismissRequest = { if (pickingChannel) pickingChannel = false else onDismiss() },
        maxWidth = 560.dp,
        initialFocusRequester = if (pickingChannel) channelSearchFocus else firstTypeFocus,
        footer = if (pickingChannel) {
            {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                ) {
                    DialbirdActionPill(stringResource(Res.string.common_back)) { pickingChannel = false }
                }
            }
        } else {
            {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    DialbirdActionPill(stringResource(Res.string.common_cancel), onClick = onDismiss)
                    DialbirdActionPill(
                        label = stringResource(Res.string.recordings_auto_dvr_save_rule),
                        selected = true,
                        accentTint = DialbirdGold,
                    ) {
                        val cleanQuery = matchQuery.trim()
                        if (cleanQuery.isEmpty()) {
                            validationError = errQuery
                            return@DialbirdActionPill
                        }
                        val chosenChId = when {
                            // A channel that is no longer listed may only carry over from a rule of the same type.
                            ruleType == AutoDvrRuleTypes.CHANNEL_SHOW -> selectedChannelId.takeIf {
                                selectedChannelTitle != null ||
                                    initialRule?.let { rule -> AutoDvrRuleTypes.normalize(rule.ruleType) } == ruleType
                            }
                            ruleType == AutoDvrRuleTypes.RECURRING -> selectedChannelId
                            initialRule != null && ruleType == AutoDvrRuleTypes.normalize(initialRule.ruleType) -> initialRule.channelId
                            else -> null
                        }
                        if (ruleType == AutoDvrRuleTypes.CHANNEL_SHOW && chosenChId.isNullOrBlank()) {
                            validationError = errChannel
                            return@DialbirdActionPill
                        }
                        onSave(
                            label.trim().ifBlank { cleanQuery },
                            ruleType,
                            cleanQuery,
                            chosenChId,
                            prePad,
                            postPad,
                        )
                        onDismiss()
                    }
                }
            }
        },
    ) {
        if (pickingChannel) {
            ClubhouseTextField(
                value = channelSearch,
                onValueChange = { channelSearch = it },
                label = { Text(stringResource(Res.string.recordings_search_channels)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().focusRequester(channelSearchFocus),
            )
            LazyColumn(
                modifier = Modifier.heightIn(max = 360.dp).weight(1f, fill = false),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(filteredChannels, key = { it.channelId }, contentType = { "rule_picker_ch" }) { ch ->
                    DialbirdActionPill(ch.title, modifier = Modifier.fillMaxWidth()) {
                        selectedChannelId = ch.channelId
                        pickedChannelTitle = ch.title
                        validationError = null
                        pickingChannel = false
                    }
                }
            }
        } else {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(Res.string.recordings_auto_dvr_type_label), color = DialbirdTextMuted, fontSize = 12.sp)
                    FlowRow(
                        modifier = Modifier.selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val options = if (initialRule?.ruleType.equals(AutoDvrRuleTypes.RECURRING, ignoreCase = true)) {
                            AUTO_DVR_TYPE_OPTIONS + (AutoDvrRuleTypes.RECURRING to Res.string.recordings_status_scheduled)
                        } else {
                            AUTO_DVR_TYPE_OPTIONS
                        }
                        options.forEachIndexed { idx, (typeKey, resId) ->
                            DialbirdActionPill(
                                label = stringResource(resId),
                                selected = ruleType == typeKey,
                                selectable = true,
                                accentTint = DialbirdGold,
                                focusRequester = if (idx == 0) firstTypeFocus else null,
                            ) {
                                ruleType = typeKey
                                validationError = null
                            }
                        }
                    }
                }

                val queryLabelRes = when (ruleType) {
                    AutoDvrRuleTypes.TEAM -> Res.string.recordings_auto_dvr_query_team
                    AutoDvrRuleTypes.CHANNEL_SHOW -> Res.string.recordings_auto_dvr_query_show
                    else -> Res.string.recordings_auto_dvr_query_keyword
                }
                ClubhouseTextField(
                    value = matchQuery,
                    onValueChange = {
                        matchQuery = it
                        validationError = null
                    },
                    label = { Text(stringResource(queryLabelRes)) },
                    singleLine = true,
                    isError = validationError == errQuery,
                    modifier = Modifier.fillMaxWidth(),
                )
                ClubhouseTextField(
                    value = label,
                    onValueChange = { label = it },
                    label = { Text(stringResource(Res.string.recordings_auto_dvr_label_field)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                if (ruleType == AutoDvrRuleTypes.CHANNEL_SHOW || ruleType == AutoDvrRuleTypes.RECURRING) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = selectedChannelTitle?.let {
                                stringResource(Res.string.recordings_auto_dvr_selected_channel, it)
                            } ?: stringResource(Res.string.recordings_auto_dvr_no_channel),
                            color = if (selectedChannelTitle != null) DialbirdAccentText else DialbirdTextMuted,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        DialbirdActionPill(
                            label = stringResource(Res.string.recordings_choose_channel),
                            selected = selectedChannelTitle == null,
                            accentTint = DialbirdGold,
                            enabled = channels.isNotEmpty(),
                        ) {
                            pickingChannel = true
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(Res.string.recordings_pre_padding_label), color = DialbirdTextMuted, fontSize = 12.sp)
                    FlowRow(
                        modifier = Modifier.selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        DvrPaddingPolicy.PRE_OPTIONS_MIN.forEach { mins ->
                            DialbirdActionPill(
                                label = stringResource(Res.string.common_minutes_label, mins),
                                selected = prePad == mins,
                                selectable = true,
                                accentTint = DialbirdGold,
                            ) { prePad = mins }
                        }
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(Res.string.recordings_post_padding_label), color = DialbirdTextMuted, fontSize = 12.sp)
                    FlowRow(
                        modifier = Modifier.selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        DvrPaddingPolicy.POST_OPTIONS_MIN.forEach { mins ->
                            DialbirdActionPill(
                                label = stringResource(Res.string.common_minutes_plus_label, mins),
                                selected = postPad == mins,
                                selectable = true,
                                accentTint = DialbirdGold,
                            ) { postPad = mins }
                        }
                    }
                }
                validationError?.let { err ->
                    Text(
                        err,
                        color = DialbirdRose,
                        fontSize = 13.sp,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
        }
    }
}
