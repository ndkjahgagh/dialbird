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
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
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
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.recording.AutoDvrRuleTypes
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.DialbirdTimePickerDialog
import com.dialbird.app.ui.theme.*
import com.dialbird.app.vm.dvr.AutoDvrRuleExplanation
import com.dialbird.app.vm.dvr.RecurringSchedule
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource
import java.util.Locale
import java.util.TimeZone

private val AUTO_DVR_TYPE_OPTIONS = listOf(
    AutoDvrRuleTypes.TEAM to Res.string.recordings_auto_dvr_type_team,
    AutoDvrRuleTypes.KEYWORD to Res.string.recordings_auto_dvr_type_keyword,
    AutoDvrRuleTypes.CHANNEL_SHOW to Res.string.recordings_auto_dvr_type_channel_show,
    AutoDvrRuleTypes.RECURRING to Res.string.recurring_type,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AutoDvrRulesCard(
    rules: List<AutoDvrRuleEntity>,
    channelsById: Map<String, ChannelEntity>,
    hasFavoriteTeams: Boolean,
    use24HourTime: Boolean,
    locale: Locale,
    addRuleFocusRequester: FocusRequester? = null,
    onAutoRecordMyTeams: () -> Unit,
    onAddRule: () -> Unit,
    onEditRule: (AutoDvrRuleEntity) -> Unit = {},
    onToggleRule: (String, Boolean) -> Unit,
    onDeleteRule: (String) -> Unit,
    ruleExplanations: List<AutoDvrRuleExplanation> = emptyList(),
) {
    val explanationsByRuleId = remember(ruleExplanations) {
        ruleExplanations.groupBy { it.ruleId }
    }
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
            if (rules.isNotEmpty()) Text(
                text = stringResource(Res.string.recordings_auto_dvr_subtitle),
                color = DialbirdTextMuted,
                fontSize = 13.sp,
            )
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (hasFavoriteTeams) DialbirdActionPill(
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
        if (rules.isNotEmpty()) {
            Box(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                rules.forEach { rule ->
                    val typeLabelRes = when (AutoDvrRuleTypes.normalize(rule.ruleType)) {
                        AutoDvrRuleTypes.TEAM -> Res.string.recordings_auto_dvr_type_team
                        AutoDvrRuleTypes.CHANNEL_SHOW -> Res.string.recordings_auto_dvr_type_channel_show
                        AutoDvrRuleTypes.RECURRING -> Res.string.recurring_type
                        else -> Res.string.recordings_auto_dvr_type_keyword
                    }
                    val channelTitle = rule.channelId?.let { channelsById[it]?.title }
                    val padSummary = buildList {
                        if (rule.prePaddingMinutes > 0) add(stringResource(Res.string.recordings_pre_pad_tag, rule.prePaddingMinutes))
                        if (rule.postPaddingMinutes > 0) add(stringResource(Res.string.recordings_overtime_pad_tag, rule.postPaddingMinutes))
                    }.joinToString(" / ")
                    val scheduleText = if (AutoDvrRuleTypes.normalize(rule.ruleType) == AutoDvrRuleTypes.RECURRING) {
                        recurringScheduleSummary(rule, use24HourTime, locale)
                    } else {
                        ""
                    }
                    val metaText = buildList {
                        if (scheduleText.isNotEmpty()) add(scheduleText)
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
                        Column(
                            modifier = Modifier.fillMaxWidth(),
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
                                    maxLines = 2,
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
                            val ruleExps = explanationsByRuleId[rule.id].orEmpty()
                            if (ruleExps.isNotEmpty()) {
                                Column(
                                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    ruleExps.take(5).forEach { exp ->
                                        val (expLabelRes, expTint) = when {
                                            exp.kind.equals("RETIME", ignoreCase = true) ->
                                                Res.string.recordings_auto_dvr_exp_retimed to DialbirdGold
                                            exp.kind.equals("CONFLICT", ignoreCase = true) ||
                                                exp.reason.equals("CAPACITY_CONFLICT", ignoreCase = true) ->
                                                Res.string.recordings_auto_dvr_exp_conflict to DialbirdRose
                                            exp.reason.equals("DISMISSED_BY_USER", ignoreCase = true) ->
                                                Res.string.recordings_auto_dvr_exp_dismissed to DialbirdTextMuted
                                            exp.reason.equals("PARENTAL_BLOCKED", ignoreCase = true) ->
                                                Res.string.recordings_auto_dvr_exp_parental_blocked to DialbirdRose
                                            exp.reason.equals("T01_GUIDE_HELD", ignoreCase = true) ->
                                                Res.string.recordings_auto_dvr_exp_guide_held to DialbirdGold
                                            else -> Res.string.recordings_auto_dvr_exp_skipped to DialbirdTextMuted
                                        }
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalArrangement = Arrangement.spacedBy(2.dp),
                                        ) {
                                            DialbirdMetadataTag(text = stringResource(expLabelRes), tint = expTint)
                                            val expSummary = listOf(exp.title, exp.detail)
                                                .filter { it.isNotBlank() }
                                                .joinToString(" · ")
                                            if (expSummary.isNotBlank()) {
                                                Text(
                                                    text = expSummary,
                                                    color = DialbirdTextMuted,
                                                    fontSize = 11.sp,
                                                    maxLines = 2,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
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
                                contentDescription = "${stringResource(Res.string.common_edit)} · ${rule.label}",
                                onClick = { onEditRule(rule) },
                            )
                            DialbirdActionPill(
                                label = stringResource(Res.string.common_delete),
                                contentDescription = "${stringResource(Res.string.common_delete)} · ${rule.label}",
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
                        contentDescription = "${stringResource(Res.string.common_delete)} · ${rule.titleQuery}",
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
    existingRules: List<AutoDvrRuleEntity> = emptyList(),
    use24HourTime: Boolean = false,
    locale: Locale = Locale.getDefault(),
    onSaveRecurring: (
        label: String,
        channelId: String,
        recurrenceRules: List<String>,
        startMinutes: Int,
        durationMinutes: Int,
        prePad: Int,
        postPad: Int,
    ) -> Unit = { _, _, _, _, _, _, _ -> },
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

    val initialRecurring = initialRule?.takeIf { AutoDvrRuleTypes.normalize(it.ruleType) == AutoDvrRuleTypes.RECURRING }
    val monthlyDay = initialRecurring?.let { RecurringSchedule.dayOfMonth(it.recurrenceRule) } ?: 0
    var recurringDays by remember(initialRule?.id) {
        mutableStateOf(initialRecurring?.let { RecurringSchedule.daysOf(it.recurrenceRule) }.orEmpty())
    }
    var startMinutes by remember(initialRule?.id) {
        mutableIntStateOf(
            initialRecurring?.recurrenceStartMinutes?.takeIf { it in 0..1439 } ?: RecurringSchedule.DEFAULT_START_MINUTES,
        )
    }
    var endMinutes by remember(initialRule?.id) {
        val duration = initialRecurring?.recurrenceDurationMinutes?.takeIf(RecurringSchedule::isValidDuration)
            ?: RecurringSchedule.DEFAULT_DURATION_MINUTES
        mutableIntStateOf(RecurringSchedule.endMinutes(startMinutes, duration))
    }
    val startTimeFocus = remember { FocusRequester() }
    val endTimeFocus = remember { FocusRequester() }
    // The time field whose picker is open, and the control that has focus when the form is shown again.
    var pickingTime by remember(initialRule?.id) { mutableStateOf<FocusRequester?>(null) }
    var returnFocus by remember(initialRule?.id) { mutableStateOf<FocusRequester?>(null) }
    val formScroll = rememberScrollState()
    var validationAttempt by remember(initialRule?.id) { mutableIntStateOf(0) }

    val errRecurringChannel = stringResource(Res.string.recurring_err_channel)
    val errRecurringDays = stringResource(Res.string.recurring_err_days)
    val errRecurringTime = stringResource(Res.string.recurring_err_time)
    val overlappingRule = remember(existingRules, selectedChannelId, recurringDays, startMinutes, endMinutes, initialRule?.id) {
        selectedChannelId?.let { channelId ->
            RecurringSchedule.overlappingRule(
                rules = existingRules,
                channelId = channelId,
                days = recurringDays,
                startMinutes = startMinutes,
                durationMinutes = RecurringSchedule.durationBetween(startMinutes, endMinutes),
                excludeRuleId = initialRule?.id.orEmpty(),
            )
        }
    }
    val errRecurringOverlap = stringResource(Res.string.recurring_err_overlap, overlappingRule?.label.orEmpty())
    val errQuery = stringResource(Res.string.recordings_auto_dvr_err_query)
    val errChannel = stringResource(Res.string.recordings_auto_dvr_err_channel)
    val typeFocus = remember { AUTO_DVR_TYPE_OPTIONS.map { FocusRequester() } }
    val channelButtonFocus = remember { FocusRequester() }
    val channelSearchFocus = remember { FocusRequester() }
    val recordableChannels = remember(channels) { channels.filterNot { SourceType.playsOnlyInApp(it.sourceId) } }
    val filteredChannels = rememberDebouncedFilteredChannels(channels = recordableChannels, query = channelSearch)

    val openTimeField = pickingTime
    if (openTimeField != null) {
        val isStart = openTimeField === startTimeFocus
        val shown = if (isStart) startMinutes else endMinutes
        DialbirdTimePickerDialog(
            initialHour = shown / 60,
            initialMinute = shown % 60,
            is24Hour = use24HourTime,
            title = stringResource(if (isStart) Res.string.recurring_start_title else Res.string.recurring_end_title),
            onTimeSelected = { hour, minute ->
                val picked = hour * 60 + minute
                if (isStart) {
                    // Moving the start keeps the length; the end is a separate choice.
                    endMinutes = RecurringSchedule.endMinutes(picked, RecurringSchedule.durationBetween(startMinutes, endMinutes))
                    startMinutes = picked
                } else {
                    endMinutes = picked
                }
                validationError = null
                pickingTime = null
            },
            onDismiss = { pickingTime = null },
        )
        return
    }

    val inlineActions = useInlineRecordingActions()
    val controls: @Composable () -> Unit = {
        RecordingFooter(validationError, inlineActions, validationAttempt) {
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
                    validationAttempt++
                    if (ruleType == AutoDvrRuleTypes.RECURRING) {
                        val channelId = selectedChannelId?.trim().orEmpty()
                        val duration = RecurringSchedule.durationBetween(startMinutes, endMinutes)
                        validationError = when {
                            channelId.isEmpty() -> errRecurringChannel
                            recurringDays.isEmpty() && monthlyDay == 0 -> errRecurringDays
                            !RecurringSchedule.isValidDuration(duration) -> errRecurringTime
                            overlappingRule != null -> errRecurringOverlap
                            else -> null
                        }
                        if (validationError != null) return@DialbirdActionPill
                        onSaveRecurring(
                            label.trim(),
                            channelId,
                            if (recurringDays.isEmpty()) {
                                listOf("MONTHLY:$monthlyDay")
                            } else {
                                RecurringSchedule.rulesForDays(recurringDays, initialRecurring?.recurrenceRule.orEmpty())
                            },
                            startMinutes,
                            duration,
                            prePad,
                            postPad,
                        )
                        onDismiss()
                        return@DialbirdActionPill
                    }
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
    }

    val dialogTitle = stringResource(
        when {
            pickingChannel -> Res.string.recordings_choose_channel
            initialRule != null -> Res.string.recordings_auto_dvr_edit_title
            else -> Res.string.recordings_auto_dvr_dialog_title
        },
    )
    val inlineHeading = !pickingChannel && inlineActions && useInlineRecordingHeading()

    // Keep the channel picker in this scaffold so platforms have only one active dialog.
    AdaptiveDialogScaffold(
        title = dialogTitle.takeUnless { inlineHeading },
        onDismissRequest = { if (pickingChannel) pickingChannel = false else onDismiss() },
        maxWidth = 560.dp,
        initialFocusRequester = if (pickingChannel) channelSearchFocus else returnFocus ?: typeFocus.first(),
        headerAction = if (pickingChannel) {
            {
                DialbirdActionPill(stringResource(Res.string.common_back)) { pickingChannel = false }
            }
        } else null,
        footer = if (pickingChannel || inlineActions) null else controls,
    ) {
        if (pickingChannel) {
            RecordingChannelChoices(
                channels = filteredChannels,
                query = channelSearch,
                onQueryChange = { channelSearch = it },
                searchFocus = channelSearchFocus,
            ) { ch ->
                selectedChannelId = ch.channelId
                pickedChannelTitle = ch.title
                validationError = null
                pickingChannel = false
            }
        } else {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(formScroll),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (inlineHeading) {
                    RecordingInlineHeader(
                        title = dialogTitle,
                        dismissEnabled = true,
                        onDismiss = onDismiss,
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(Res.string.recordings_auto_dvr_type_label), color = DialbirdTextMuted, fontSize = 12.sp)
                    FlowRow(
                        modifier = Modifier.selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        AUTO_DVR_TYPE_OPTIONS.forEachIndexed { idx, (typeKey, resId) ->
                            DialbirdActionPill(
                                label = stringResource(resId),
                                selected = ruleType == typeKey,
                                selectable = true,
                                accentTint = DialbirdGold,
                                focusRequester = typeFocus[idx],
                            ) {
                                ruleType = typeKey
                                returnFocus = typeFocus[idx]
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
                if (ruleType != AutoDvrRuleTypes.RECURRING) {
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
                }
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
                            focusRequester = channelButtonFocus,
                            enabled = recordableChannels.isNotEmpty(),
                        ) {
                            returnFocus = channelButtonFocus
                            pickingChannel = true
                        }
                    }
                }
                if (ruleType == AutoDvrRuleTypes.RECURRING) {
                    RecurringScheduleFields(
                        days = recurringDays,
                        monthlyDay = monthlyDay,
                        startMinutes = startMinutes,
                        endMinutes = endMinutes,
                        use24Hour = use24HourTime,
                        locale = locale,
                        startFocusRequester = startTimeFocus,
                        endFocusRequester = endTimeFocus,
                        onDaysChange = {
                            recurringDays = it
                            validationError = null
                        },
                        onPickStart = {
                            returnFocus = startTimeFocus
                            pickingTime = startTimeFocus
                        },
                        onPickEnd = {
                            returnFocus = endTimeFocus
                            pickingTime = endTimeFocus
                        },
                    )
                }

                val prePaddingLabel = stringResource(Res.string.recordings_pre_padding_label)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(prePaddingLabel, color = DialbirdTextMuted, fontSize = 12.sp)
                    FlowRow(
                        modifier = Modifier.selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        DvrPaddingPolicy.preChoices(initialRule?.prePaddingMinutes ?: defaultPrePad).forEach { mins ->
                            val lbl = stringResource(Res.string.common_minutes_label, mins)
                            DialbirdActionPill(
                                label = lbl,
                                selected = prePad == mins,
                                selectable = true,
                                accentTint = DialbirdGold,
                                contentDescription = "$prePaddingLabel: $lbl",
                            ) { prePad = mins }
                        }
                    }
                }
                val postPaddingLabel = stringResource(Res.string.recordings_post_padding_label)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(postPaddingLabel, color = DialbirdTextMuted, fontSize = 12.sp)
                    FlowRow(
                        modifier = Modifier.selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        DvrPaddingPolicy.postChoices(initialRule?.postPaddingMinutes ?: defaultPostPad).forEach { mins ->
                            val lbl = stringResource(Res.string.common_minutes_plus_label, mins)
                            DialbirdActionPill(
                                label = lbl,
                                selected = postPad == mins,
                                selectable = true,
                                accentTint = DialbirdGold,
                                contentDescription = "$postPaddingLabel: $lbl",
                            ) { postPad = mins }
                        }
                    }
                }
                if (inlineActions) controls()
            }
        }
    }
}
