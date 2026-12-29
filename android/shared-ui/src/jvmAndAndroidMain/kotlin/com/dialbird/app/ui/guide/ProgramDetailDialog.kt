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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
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
import com.dialbird.app.ui.RestoreFocusOnOverlayDismiss
import com.dialbird.app.ui.theme.ChannelBadgeOrLogo
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.ui.theme.formatEpochClock
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource
import java.time.Instant
import java.time.LocalDate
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
    val followed = state.followedProgrammes.firstOrNull { rule ->
        !rule.deleted && program.title.isNotBlank() &&
            rule.titleQuery.equals(program.title.trim(), ignoreCase = true) &&
            (rule.channelId.isNullOrBlank() || rule.channelId == channel.channelId)
    }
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
        isFollowedProgramme = followed != null,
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
                if (followed != null) viewModel.removeFollowedProgramme(followed.id)
                else viewModel.toggleFollowProgramme(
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
    val recordingFocus = remember { FocusRequester() }
    val match = actionPlan.recordingMatch
    val canManageTarget = canRecord && match != null && (
        (match.local != null && onManageLocal != null) || (match.server != null && onManageServer != null)
    )
    // Invalidate a pending destructive action on a replacement, reschedule or privilege change,
    // but keep it open across progress updates to the same recording.
    var confirming by remember(
        channel.sourceId, channel.channelId, program.startEpochSec, program.endEpochSec,
        canManageTarget, match?.status, match?.local?.sourceId, match?.local?.id,
        match?.local?.startMs, match?.local?.endMs, match?.server?.sourceId, match?.server?.accountScope,
        match?.server?.id, match?.server?.startEpochSec, match?.server?.endEpochSec,
    ) { mutableStateOf(false) }
    val today = Instant.ofEpochSecond(nowSec).atZone(activeTimeZone.toZoneId()).toLocalDate()
    val timeRange = remember(
        program.startEpochSec, program.endEpochSec, today, activeTimeZone, activeLocale, use24Hour, isRtl,
    ) {
        formatGuideDetailRange(
            program.startEpochSec, program.endEpochSec, activeTimeZone, activeLocale, use24Hour, isRtl, today,
        )
    }

    AdaptiveDialogScaffold(
        title = program.title.ifBlank { channel.title },
        onDismissRequest = onDismiss,
        maxWidth = if (showAsInspector) 360.dp else 520.dp,
        initialFocusRequester = if (initialFocusKind == GuideProgramActionKind.VIEW_RECORDING_STATUS) {
            recordingFocus
        } else primaryFocus,
        alignEnd = showAsInspector,
    ) {
        RestoreFocusOnOverlayDismiss(
            overlayOpen = confirming,
            restoreTarget = recordingFocus,
            fallbackTarget = primaryFocus,
        )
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
                        style = TabularTextStyle,
                        color = DialbirdTextMuted,
                        fontSize = 11.sp,
                    )
                }
            }
            if (actionPlan.replayEligibility == GuideProgramReplayEligibility.EXPIRED) {
                Text(stringResource(Res.string.guide_outside_catchup_window), color = DialbirdTextMuted, fontSize = 13.sp)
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
                                focusRequester = recordingFocus,
                                selected = action.isPrimary,
                                accentTint = if (actionPlan.recordingStatus == GuideProgramRecordingStatus.RECORDING) palette.error else palette.accent,
                                onClick = { if (canManageTarget) confirming = true else onViewRecording() },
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
                                selected = action.isPrimary,
                                accentTint = palette.accent,
                                onClick = { onToggleReminder(actionPlan.existingReminder) },
                            )
                        }
                        GuideProgramActionKind.FOLLOW_PROGRAMME,
                        GuideProgramActionKind.UNFOLLOW_PROGRAMME -> {
                            val followed = action.kind == GuideProgramActionKind.UNFOLLOW_PROGRAMME
                            DialbirdActionPill(
                                label = stringResource(
                                    if (followed) Res.string.guide_following_programme else Res.string.guide_follow_programme,
                                ),
                                modifier = Modifier.semantics { toggleableState = ToggleableState(followed) },
                                role = Role.Checkbox,
                                selected = action.isPrimary,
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

    // Keep the detail window, its scroll position and focus targets mounted under the confirmation.
    if (confirming && canManageTarget && match != null) {
        val active = match.status == GuideProgramRecordingStatus.RECORDING
        val start = match.local?.startMs?.div(1000L) ?: match.server?.startEpochSec ?: program.startEpochSec
        val end = match.local?.endMs?.div(1000L) ?: match.server?.endEpochSec ?: program.endEpochSec
        val range = remember(start, end, activeTimeZone, activeLocale, use24Hour, isRtl) {
            formatGuideDetailRange(start, end, activeTimeZone, activeLocale, use24Hour, isRtl)
        }
        val title = (match.local?.title ?: match.server?.title).orEmpty().ifBlank { program.title }
        DialbirdConfirmDialog(
            title = stringResource(if (active) Res.string.player_stop_recording else Res.string.recordings_cancel_dialog_title),
            body = "$title\n$range",
            confirmLabel = stringResource(if (active) Res.string.player_stop_recording else Res.string.recordings_cancel_schedule),
            cancelLabel = stringResource(Res.string.recordings_keep),
            destructive = true,
            onConfirm = {
                if (confirming) {
                    confirming = false
                    match.local?.let { onManageLocal?.invoke(it) }
                    match.server?.let { onManageServer?.invoke(it) }
                    onDismiss()
                }
            },
            onDismiss = { confirming = false },
        )
    }
}

/** A confirmation always names its date. Details may omit today's date but must show midnight crossings. */
internal fun formatGuideDetailRange(
    startSec: Long,
    endSec: Long,
    timeZone: TimeZone,
    locale: Locale,
    use24Hour: Boolean,
    isRtl: Boolean,
    today: LocalDate? = null,
): String {
    val zone = timeZone.toZoneId()
    val startDay = Instant.ofEpochSecond(startSec).atZone(zone).toLocalDate()
    val endDay = Instant.ofEpochSecond(endSec).atZone(zone).toLocalDate()
    fun endpoint(seconds: Long, includeDate: Boolean): String {
        val clock = formatEpochClock(seconds, timeZone, use24Hour, locale)
        return if (includeDate) "${LocaleFormatters.formatFullDate(seconds * 1000L, zone, locale)} · $clock" else clock
    }
    return LocaleFormatters.bidiWrap(
        "${endpoint(startSec, startDay != today)} – ${endpoint(endSec, endDay != startDay)}",
        isRtl,
    )
}
