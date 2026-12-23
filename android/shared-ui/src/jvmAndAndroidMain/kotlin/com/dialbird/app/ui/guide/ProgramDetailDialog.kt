package com.dialbird.app.ui.guide

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import com.dialbird.app.ui.DialbirdConfirmDialog
import com.dialbird.app.ui.ReminderAlarmNotice
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.data.ingest.DispatcharrDvrPrivilege
import com.dialbird.app.data.ingest.DispatcharrRecordingStatus
import com.dialbird.app.data.ingest.DispatcharrServerRecording
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.recording.Recording
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.theme.ChannelBadgeOrLogo
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.formatEpochClock
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource
import java.util.Locale
import java.util.TimeZone

/** Opens [ProgramDetailDialog] with the store actions every guide surface shares. Leaving actions call [onDismiss] first. */
@Composable
internal fun ProgramDetailHost(
    channel: ChannelEntity,
    program: EpgProgramEntity,
    state: MainUiState,
    viewModel: DialbirdStore,
    nowSec: Long,
    activeTimeZone: TimeZone,
    allowCatchup: Boolean,
    requestNotifyPermission: () -> Unit,
    onRecord: () -> Unit,
    onWatchLive: () -> Unit,
    onOpenChannelOptions: () -> Unit,
    onDismiss: () -> Unit,
    showAsInspector: Boolean = false,
    isSyntheticCatchupEligible: Boolean = false,
    canSaveCatchup: Boolean = false,
) {
    val canMutate = !state.isMutationRestricted
    val dvrEnabled = state.enabledModules.effectiveDvr
    ProgramDetailDialog(
        channel = channel,
        program = program,
        nowSec = nowSec,
        activeTimeZone = activeTimeZone,
        use24Hour = state.use24HourTime,
        reminders = state.reminders,
        recordings = if (dvrEnabled) state.recordings else emptyList(),
        dispatcharrRecordings = if (dvrEnabled) state.dispatcharrRecordings else emptyList(),
        onManageLocal = { item ->
            if (item.status == Recording.ACTIVE) viewModel.stopRecording(item) else viewModel.removeRecording(item)
        },
        onManageServer = if (state.dispatcharrDvrPrivilegesBySource[channel.sourceId] == DispatcharrDvrPrivilege.MANAGE) {
            { item ->
                if (item.status == DispatcharrRecordingStatus.RECORDING) viewModel.stopDispatcharrRecording(item)
                else viewModel.deleteDispatcharrRecording(item)
            }
        } else null,
        onViewRecording = {
            onDismiss()
            if (dvrEnabled) viewModel.selectSection(NavSection.RECORDINGS)
        },
        showAsInspector = showAsInspector,
        allowCatchup = allowCatchup,
        isSyntheticCatchupEligible = isSyntheticCatchupEligible,
        isFollowedProgramme = program.title.isNotBlank() && state.followedProgrammes.any { rule ->
            !rule.deleted &&
                rule.titleQuery.equals(program.title.trim(), ignoreCase = true) &&
                (rule.channelId.isNullOrBlank() || rule.channelId == channel.channelId)
        },
        canRecord = dvrEnabled && canMutate,
        canFollowProgramme = canMutate,
        canManageReminders = canMutate,
        onRecord = {
            if (dvrEnabled && canMutate) {
                onDismiss()
                onRecord()
            }
        },
        onWatchLive = {
            onDismiss()
            onWatchLive()
        },
        onPlayCatchup = {
            if (allowCatchup) {
                onDismiss()
                viewModel.openCatchupProgram(channel, program)
            }
        },
        onStartOver = {
            if (allowCatchup) {
                onDismiss()
                viewModel.openCatchupProgram(channel, program, startOver = true)
            }
        },
        onSaveCatchup = if (canSaveCatchup) {
            {
                onDismiss()
                viewModel.saveCatchup(channel, program)
            }
        } else null,
        onPlaySyntheticCatchup = {
            onDismiss()
            viewModel.playSyntheticCatchup(channel, program)
        },
        onToggleFollowProgramme = {
            if (canMutate) {
                viewModel.toggleFollowProgramme(
                    title = program.title,
                    channelId = channel.channelId,
                    channelName = channel.title,
                )
            }
        },
        onToggleReminder = { existing ->
            if (canMutate) {
                if (existing != null) {
                    viewModel.cancelReminder(existing.reminderId)
                } else {
                    requestNotifyPermission()
                    viewModel.scheduleReminder(
                        title = program.title,
                        subtitle = channel.title,
                        channelId = channel.channelId,
                        gameId = "",
                        triggerEpochSec = program.startEpochSec,
                    )
                }
            }
        },
        onOpenChannelOptions = {
            onDismiss()
            onOpenChannelOptions()
        },
        onDismiss = onDismiss,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ProgramDetailDialog(
    channel: ChannelEntity,
    program: EpgProgramEntity,
    nowSec: Long,
    activeTimeZone: TimeZone,
    use24Hour: Boolean,
    reminders: List<ReminderEntity>,
    onRecord: () -> Unit,
    onWatchLive: () -> Unit,
    onPlayCatchup: () -> Unit,
    onToggleReminder: (ReminderEntity?) -> Unit,
    onOpenChannelOptions: () -> Unit,
    onDismiss: () -> Unit,
    showAsInspector: Boolean = false,
    allowCatchup: Boolean = true,
    isSyntheticCatchupEligible: Boolean = false,
    isFollowedProgramme: Boolean = false,
    canRecord: Boolean = true,
    onPlaySyntheticCatchup: () -> Unit = {},
    onToggleFollowProgramme: () -> Unit = {},
    onSaveCatchup: (() -> Unit)? = null,
    canFollowProgramme: Boolean = true,
    canManageReminders: Boolean = true,
    recordings: List<Recording> = emptyList(),
    dispatcharrRecordings: List<DispatcharrServerRecording> = emptyList(),
    onStartOver: () -> Unit = onPlayCatchup,
    onViewRecording: () -> Unit = onDismiss,
    onManageLocal: ((Recording) -> Unit)? = null,
    onManageServer: ((DispatcharrServerRecording) -> Unit)? = null,
) {
    val palette = LocalDialbirdColors.current
    val activeLocale = rememberActiveDialbirdLocale()
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val isTallScript = activeLocale.language.lowercase(Locale.ROOT) in GUIDE_TALL_SCRIPT_LANGS
    val primaryFocus = remember { FocusRequester() }
    val actionPlan = remember(
        channel, program, nowSec, reminders, recordings, dispatcharrRecordings,
        allowCatchup, isSyntheticCatchupEligible, onSaveCatchup != null,
        canRecord, canManageReminders, canFollowProgramme, isFollowedProgramme,
    ) {
        resolveGuideProgramActionPlan(
            channel = channel,
            program = program,
            nowSec = nowSec,
            reminders = reminders,
            recordings = recordings,
            dispatcharrRecordings = dispatcharrRecordings,
            allowCatchup = allowCatchup,
            isSyntheticCatchupEligible = isSyntheticCatchupEligible,
            canSaveCatchup = onSaveCatchup != null,
            canRecord = canRecord,
            canManageReminders = canManageReminders,
            canFollowProgramme = canFollowProgramme,
            isFollowedProgramme = isFollowedProgramme,
            includeSecondaryDialogActions = true,
        )
    }
    val initialFocusKind = actionPlan.initialFocusAction?.kind
    var confirmedTarget by remember(channel.channelId, program) { mutableStateOf<GuideRecordingMatch?>(null) }
    val match = remember(channel, program, recordings, dispatcharrRecordings) {
        findGuideRecording(channel, program, recordings, dispatcharrRecordings)
    }
    val canManageTarget = canRecord && match != null && (
        (match.local != null && onManageLocal != null) || (match.server != null && onManageServer != null)
    )
    if (canManageTarget && match != null && confirmedTarget == match) {
        val active = match.status == GuideProgramRecordingStatus.RECORDING
        DialbirdConfirmDialog(
            title = stringResource(if (active) Res.string.player_stop_recording else Res.string.recordings_cancel_dialog_title),
            body = match.local?.title ?: match.server?.title?.ifBlank { program.title } ?: program.title,
            confirmLabel = stringResource(if (active) Res.string.player_stop_recording else Res.string.recordings_cancel_schedule),
            cancelLabel = stringResource(Res.string.recordings_keep),
            destructive = true,
            onConfirm = {
                confirmedTarget = null
                match.local?.let { onManageLocal?.invoke(it) }
                match.server?.let { onManageServer?.invoke(it) }
                onDismiss()
            },
            onDismiss = { confirmedTarget = null },
        )
        return
    }

    val day = java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM, activeLocale).apply {
        timeZone = activeTimeZone
    }
    val programDay = day.format(java.util.Date(program.startEpochSec * 1000L))
    val datePrefix = if (programDay == day.format(java.util.Date(nowSec * 1000L))) "" else "$programDay · "
    val timeRange = datePrefix + LocaleFormatters.bidiWrap(
        "${formatEpochClock(program.startEpochSec, activeTimeZone, use24Hour, activeLocale)} – ${formatEpochClock(program.endEpochSec, activeTimeZone, use24Hour, activeLocale)}",
        isRtl,
    )

    AdaptiveDialogScaffold(
        title = program.title.ifBlank { channel.title },
        onDismissRequest = onDismiss,
        maxWidth = if (showAsInspector) 360.dp else 520.dp,
        initialFocusRequester = primaryFocus,
        alignEnd = showAsInspector,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ChannelBadgeOrLogo(channel, size = 36.dp)
                Column(Modifier.weight(1f)) {
                    Text(
                        channel.title,
                        color = DialbirdAccentText,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = timeRange,
                        color = DialbirdTextMuted,
                        fontSize = 11.sp,
                    )
                }
            }
            if (actionPlan.replayEligibility == GuideProgramReplayEligibility.EXPIRED) {
                Text(stringResource(Res.string.guide_outside_catchup_window), color = DialbirdTextMuted)
            }
            if (program.description.isNotBlank()) {
                Text(program.description, color = DialbirdTextMuted, fontSize = 13.sp, lineHeight = if (isTallScript) 22.sp else 19.sp)
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (action in actionPlan.actions) {
                    val req = if (action.kind == initialFocusKind) primaryFocus else null
                    when (action.kind) {
                        GuideProgramActionKind.WATCH_LIVE -> {
                            DialbirdActionPill(
                                label = stringResource(Res.string.guide_watch_live_title),
                                focusRequester = req,
                                selected = action.isPrimary,
                                accentTint = DialbirdLiveGreen,
                                onClick = onWatchLive,
                            )
                        }
                        GuideProgramActionKind.TUNE_CHANNEL -> {
                            DialbirdActionPill(
                                label = stringResource(Res.string.guide_tune_channel),
                                focusRequester = req,
                                selected = action.isPrimary,
                                accentTint = if (action.isPrimary) DialbirdLiveGreen else null,
                                onClick = onWatchLive,
                            )
                        }
                        GuideProgramActionKind.START_OVER -> {
                            // G03: Start Over on a live program is secondary to Watch Live and passes startOver = true.
                            DialbirdActionPill(
                                label = stringResource(Res.string.guide_start_over_catchup),
                                focusRequester = req,
                                selected = false,
                                accentTint = palette.accent,
                                onClick = onStartOver,
                            )
                        }
                        GuideProgramActionKind.PLAY_CATCHUP -> {
                            DialbirdActionPill(
                                label = stringResource(Res.string.guide_play_catchup_replay),
                                focusRequester = req,
                                selected = action.isPrimary,
                                accentTint = palette.accent,
                                onClick = onPlayCatchup,
                            )
                        }
                        GuideProgramActionKind.SAVE_CATCHUP -> {
                            onSaveCatchup?.let { save ->
                                DialbirdActionPill(label = stringResource(Res.string.vod_download), onClick = save)
                            }
                        }
                        GuideProgramActionKind.PLAY_SYNTHETIC_CATCHUP -> {
                            DialbirdActionPill(
                                label = stringResource(Res.string.guide_synthetic_catchup),
                                focusRequester = req,
                                selected = action.isPrimary,
                                accentTint = palette.accent,
                                onClick = onPlaySyntheticCatchup,
                            )
                        }
                        GuideProgramActionKind.VIEW_RECORDING_STATUS -> {
                            val labelRes = if (actionPlan.recordingStatus == GuideProgramRecordingStatus.RECORDING) {
                                Res.string.recordings_status_recording
                            } else {
                                Res.string.recordings_status_scheduled
                            }
                            DialbirdActionPill(
                                label = stringResource(labelRes),
                                focusRequester = req,
                                selected = action.isPrimary,
                                accentTint = if (actionPlan.recordingStatus == GuideProgramRecordingStatus.RECORDING) palette.error else palette.accent,
                                onClick = { if (canManageTarget) confirmedTarget = match else onViewRecording() },
                            )
                        }
                        GuideProgramActionKind.SCHEDULE_RECORDING -> {
                            DialbirdActionPill(
                                label = stringResource(Res.string.guide_schedule_recording),
                                focusRequester = req,
                                selected = action.isPrimary,
                                accentTint = if (action.isPrimary) palette.accent else null,
                                onClick = onRecord,
                            )
                        }
                        GuideProgramActionKind.RECORD_PROGRAM -> {
                            DialbirdActionPill(
                                label = stringResource(Res.string.guide_record_program),
                                focusRequester = req,
                                selected = action.isPrimary,
                                onClick = onRecord,
                            )
                        }
                        GuideProgramActionKind.SET_REMINDER -> {
                            DialbirdActionPill(
                                label = stringResource(Res.string.guide_set_reminder),
                                focusRequester = req,
                                selected = action.isPrimary,
                                accentTint = if (action.isPrimary) palette.accent else null,
                                onClick = { onToggleReminder(null) },
                            )
                        }
                        GuideProgramActionKind.CANCEL_REMINDER -> {
                            DialbirdActionPill(
                                label = stringResource(Res.string.guide_cancel_reminder),
                                focusRequester = req,
                                selected = true,
                                accentTint = palette.accent,
                                onClick = { onToggleReminder(actionPlan.existingReminder) },
                            )
                        }
                        GuideProgramActionKind.FOLLOW_PROGRAMME -> {
                            DialbirdActionPill(
                                label = stringResource(Res.string.guide_follow_programme),
                                selected = false,
                                accentTint = DialbirdAccentText,
                                onClick = onToggleFollowProgramme,
                            )
                        }
                        GuideProgramActionKind.UNFOLLOW_PROGRAMME -> {
                            DialbirdActionPill(
                                label = stringResource(Res.string.guide_following_programme),
                                selected = true,
                                accentTint = DialbirdAccentText,
                                onClick = onToggleFollowProgramme,
                            )
                        }
                        GuideProgramActionKind.CHANNEL_OPTIONS -> {
                            DialbirdActionPill(
                                label = stringResource(Res.string.guide_channel_options),
                                onClick = onOpenChannelOptions,
                            )
                        }
                    }
                }
            }
            if (actionPlan.actions.any {
                    it.kind == GuideProgramActionKind.SET_REMINDER || it.kind == GuideProgramActionKind.CANCEL_REMINDER
                }
            ) {
                ReminderAlarmNotice()
            }
        }
    }
}
