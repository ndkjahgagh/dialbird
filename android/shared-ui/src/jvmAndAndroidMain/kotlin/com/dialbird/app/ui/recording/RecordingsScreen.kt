package com.dialbird.app.ui.recording

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource
import com.dialbird.app.DialbirdStore
import com.dialbird.app.FollowedProgrammeMatch
import com.dialbird.app.MainUiState
import com.dialbird.app.vm.DispatcharrPlayback
import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.DvrPaddingPolicy
import com.dialbird.app.data.config.FollowedProgrammeRule
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.DispatcharrDvrPrivilege
import com.dialbird.app.data.ingest.DispatcharrRecordingStatus
import com.dialbird.app.data.ingest.DispatcharrServerRecording
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.recording.AdBreakMarker
import com.dialbird.app.recording.AutoDvrRuleTypes
import com.dialbird.app.recording.CommercialSkipMarkers
import com.dialbird.app.recording.MultipartTimeline
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingOrigin
import com.dialbird.app.recording.RecordingTarget
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.DialbirdConfirmDialog
import com.dialbird.app.ui.DialbirdDatePickerDialog
import com.dialbird.app.ui.DialbirdTimePickerDialog
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.LocalSavedRecordingPlayerFactory
import com.dialbird.app.ui.NoopSavedRecordingPlayer
import com.dialbird.app.ui.PlayQualityPolicies
import com.dialbird.app.ui.PlatformBackHandler
import com.dialbird.app.ui.PlatformDialogDecorEffect
import com.dialbird.app.ui.PlatformDialogWindowEffect
import com.dialbird.app.ui.PlatformLifecycleObserver
import com.dialbird.app.ui.PlatformRepeatWhileStarted
import com.dialbird.app.ui.PlatformSavedRecordingPlayer
import com.dialbird.app.ui.PlatformSavedVideoSurface
import com.dialbird.app.ui.PlatformSystemInfo
import com.dialbird.app.ui.RestoreFocusOnOverlayDismiss
import com.dialbird.app.ui.collectAsStateMultiplatform
import com.dialbird.app.ui.dialbirdIsCanceled
import com.dialbird.app.ui.dialbirdRepeatCount
import com.dialbird.app.ui.isConfirmKey
import com.dialbird.app.ui.isDpadDownKey
import com.dialbird.app.ui.isDpadLeftKey
import com.dialbird.app.ui.isDpadRightKey
import com.dialbird.app.ui.isDpadUpKey
import com.dialbird.app.ui.isEscapeKey
import com.dialbird.app.ui.isMediaFastForwardKey
import com.dialbird.app.ui.isMediaPauseKey
import com.dialbird.app.ui.isMediaPlayKey
import com.dialbird.app.ui.isMediaPlayPauseKey
import com.dialbird.app.ui.isMediaRewindKey
import com.dialbird.app.ui.isSpaceKey
import com.dialbird.app.ui.rememberPlatformExactAlarmSettingsLauncher
import com.dialbird.app.ui.rememberPlatformNotificationPermissionRequester
import com.dialbird.app.ui.rememberTvFocusRestoreScope
import com.dialbird.app.ui.theme.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.LocalDateTime
import java.util.Locale
import java.util.TimeZone

private val RECORDING_SPEED_OPTIONS = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
private val AUTO_DVR_TYPE_OPTIONS = listOf(
    AutoDvrRuleTypes.TEAM to Res.string.recordings_auto_dvr_type_team,
    AutoDvrRuleTypes.KEYWORD to Res.string.recordings_auto_dvr_type_keyword,
    AutoDvrRuleTypes.CHANNEL_SHOW to Res.string.recordings_auto_dvr_type_channel_show,
)
private val RecordingCardShape = RoundedCornerShape(10.dp)
private val AutoDvrCardShape = RoundedCornerShape(12.dp)
private val AutoDvrSwitchRingShape = RoundedCornerShape(20.dp)
private val SavedPlayerTopScrim = Brush.verticalGradient(
    listOf(Color(0xEB070C0A), Color(0xBD070C0A), Color.Transparent),
)

@Immutable
private data class SavedPlayerPrefs(
    val isTvDevice: Boolean,
    val commercialSkipMode: CommercialSkipMode,
    val commercialJumpSec: Int,
    val parentalUnlocked: Boolean,
)

private fun snapUpToNextFiveMinutes(epochMs: Long): Long {
    val fiveMinMs = 5L * 60_000L
    val rem = Math.floorMod(epochMs, fiveMinMs)
    return if (rem == 0L) epochMs else (epochMs - rem) + fiveMinMs
}

private fun formatSpeedLabel(speed: Float): String = when {
    speed == 0.75f -> "0.75x"
    speed == 1.0f -> "1.0x"
    speed == 1.25f -> "1.25x"
    speed == 1.5f -> "1.5x"
    speed == 2.0f -> "2.0x"
    else -> String.format(Locale.ROOT, "%.2gx", speed)
}

private fun readableDateTimeLabel(ms: Long, zone: TimeZone, use24Hour: Boolean, locale: Locale): String {
    val zoneId = zone.toZoneId()
    val date = LocaleFormatters.formatDayDate(ms, zoneId, locale)
    val time = LocaleFormatters.formatTime(ms, zoneId, use24Hour, locale)
    return "$date · $time"
}

@Composable
private fun mapRecordingStatusAndDetail(item: Recording): Pair<String, String> =
    stringResource(DialbirdStringMappers.recordingStatusLabelRes(item)) to
        DialbirdStringMappers.localizedRecordingDetail(item)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RecordDialog(channel: ChannelEntity, programTitle: String, startSec: Long?, endSec: Long?,
                 zone: TimeZone, viewModel: DialbirdStore, onDismiss: () -> Unit) {
    val platformUi = LocalDialbirdPlatformUi.current
    val scope = rememberCoroutineScope()
    val uiState by viewModel.uiState.collectAsStateMultiplatform()
    val activeLocale = rememberActiveDialbirdLocale()
    val isTv = uiState.isTvDevice
    val use24Hour = uiState.use24HourTime
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val opened = remember { System.currentTimeMillis() }
    var timed by remember { mutableStateOf(startSec != null && startSec * 1000 > opened) }
    var title by remember { mutableStateOf(programTitle.ifBlank { channel.title }) }
    var startMs by remember {
        mutableLongStateOf(startSec?.times(1000L) ?: snapUpToNextFiveMinutes(opened + 3_600_000L))
    }
    val fromGuide = startSec != null && endSec != null
    var minutes by remember { mutableStateOf("60") }
    var prePaddingMin by remember { mutableIntStateOf(uiState.dvrPrePaddingMin) }
    var postPaddingMin by remember { mutableIntStateOf(uiState.dvrPostPaddingMin) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirmPreemption by remember { mutableStateOf(false) }
    var showDatePicker by remember { mutableStateOf(false) }
    var showTimePicker by remember { mutableStateOf(false) }
    val canServerRecord = remember(channel.channelId, uiState.dispatcharrDvrPrivilegesBySource, uiState.sources) {
        viewModel.canRecordOnDispatcharr(channel)
    }
    var targetLocation by remember(channel.channelId, canServerRecord) {
        mutableStateOf(if (canServerRecord) RecordingTarget.DISPATCHARR_SERVER else RecordingTarget.THIS_DEVICE)
    }
    val targetingServer = canServerRecord && targetLocation == RecordingTarget.DISPATCHARR_SERVER
    val desktop = PlatformSystemInfo.sdkInt == 0
    val canFollow = !targetingServer && !timed && remember(
        channel.channelId, uiState.singlePlayer.activeEngineBackend, uiState.singlePlayer.activeChannelId,
        uiState.activeProfile.id, uiState.recordings, uiState.smbDvr.enabled, uiState.dvrSafTreeUri,
    ) { viewModel.canRecordAndWatch(channel, desktop) }
    val followUnavailable = stringResource(Res.string.recordings_unavailable_title) + " · " +
        stringResource(Res.string.recordings_play_chase_play)
    var followCapture by remember(channel.channelId, canFollow) { mutableStateOf(false) }
    var exact by remember { mutableStateOf(platformUi.hasExactAlarmPermission()) }
    val first = remember { FocusRequester() }
    val primary = remember { FocusRequester() }
    val firstStepperFocus = remember { FocusRequester() }
    val alarmSettingsFallback = stringResource(Res.string.recordings_alarm_settings_fallback)
    val errFutureTime = stringResource(Res.string.recordings_err_future_time)
    val errDurationRange = stringResource(Res.string.recordings_err_duration_range)
    val errRecordFailed = stringResource(Res.string.common_error_prefix, stringResource(Res.string.recordings_status_failed))
    val grantExactAlarm = rememberPlatformExactAlarmSettingsLauncher(
        onReturned = { exact = platformUi.hasExactAlarmPermission() },
        onUnavailable = { error = alarmSettingsFallback },
    )
    val requestNotifyPermission = rememberPlatformNotificationPermissionRequester()

    val zoneId = zone.toZoneId()
    val selectedZoned = Instant.ofEpochMilli(startMs).atZone(zoneId)
    fun resolveLocalPicker(local: LocalDateTime): Long {
        val normalized = local.withSecond(0).withNano(0)
        val now = System.currentTimeMillis()
        val offsets = zoneId.rules.getValidOffsets(normalized)
        return when {
            offsets.isNotEmpty() -> {
                val chosen = offsets.firstOrNull { normalized.toInstant(it).toEpochMilli() > now } ?: offsets.first()
                normalized.toInstant(chosen).toEpochMilli()
            }
            else -> normalized.atZone(zoneId).toInstant().toEpochMilli()
        }
    }

    AdaptiveDialogScaffold(
        title = stringResource(if (timed) Res.string.guide_schedule_recording else Res.string.recordings_dialog_record_live),
        onDismissRequest = { if (!busy) onDismiss() },
        maxWidth = 560.dp,
        dismissEnabled = !busy,
        initialFocusRequester = if (confirmPreemption) first else primary,
        footer = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DialbirdActionPill(
                    stringResource(if (confirmPreemption && !followCapture) Res.string.recordings_keep_watching else Res.string.common_cancel),
                    focusRequester = first,
                    enabled = !busy,
                    onClick = onDismiss,
                )
                // UI-P1-18: Keep Schedule actionable when exact-alarm permission is missing so tapping it
                // directly opens Android's exact-alarm grant screen instead of silently disabling.
                DialbirdActionPill(
                    stringResource(
                        when {
                            !targetingServer && timed && !exact && PlatformSystemInfo.sdkInt >= 31 -> Res.string.recordings_allow_scheduled
                            timed -> Res.string.recordings_schedule_action
                            followCapture -> Res.string.recordings_record_now
                            confirmPreemption -> Res.string.recordings_stop_and_record
                            else -> Res.string.recordings_record_now
                        }
                    ),
                    focusRequester = primary,
                    selected = true,
                    enabled = !busy,
                ) {
                    if (!targetingServer && timed && !exact && PlatformSystemInfo.sdkInt >= 31) {
                        grantExactAlarm()
                        return@DialbirdActionPill
                    }
                    val now = System.currentTimeMillis()
                    val ms = when {
                        fromGuide -> maxOf(now, startSec!! * 1000L)
                        !timed -> now
                        else -> startMs.takeIf { it > now }
                            ?: run { error = errFutureTime; return@DialbirdActionPill }
                    }
                    val until = if (fromGuide) endSec!! * 1000 else {
                        val count = minutes.toIntOrNull()?.takeIf { it in 1..720 }
                            ?: run { error = errDurationRange; return@DialbirdActionPill }
                        ms + count * 60_000L
                    }
                    if (followCapture && canFollow && ms <= now) {
                        busy = true
                        viewModel.recordAndWatch(channel, title.trim(), ms, until, postPaddingMin, desktop, followUnavailable)
                        onDismiss()
                        return@DialbirdActionPill
                    }
                    if (!targetingServer && ms <= now && !confirmPreemption && viewModel.recordingWillInterruptViewing(channel)) {
                        confirmPreemption = true
                        return@DialbirdActionPill
                    }
                    busy = true
                    scope.launch {
                        error = try {
                            if (targetingServer) {
                                viewModel.scheduleDispatcharrRecording(
                                    channel = channel,
                                    title = title.trim(),
                                    startMs = ms,
                                    endMs = until,
                                    prePaddingMin = if (timed || fromGuide) prePaddingMin else 0,
                                    postPaddingMin = postPaddingMin,
                                )
                            } else {
                                viewModel.addRecording(
                                    channel = channel,
                                    title = title.trim(),
                                    startMs = ms,
                                    endMs = until,
                                    prePaddingMin = if (timed || fromGuide) prePaddingMin else 0,
                                    postPaddingMin = postPaddingMin,
                                )
                            }
                        } catch (c: CancellationException) {
                            throw c
                        } catch (t: Throwable) {
                            t.message?.takeIf { it.isNotBlank() } ?: errRecordFailed
                        } finally {
                            busy = false
                        }
                        if (error == null) onDismiss()
                    }
                }
            }
        },
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(channel.title, color = DialbirdAccentText)
            ClubhouseTextField(
                value = title,
                onValueChange = { title = it },
                label = { Text(stringResource(Res.string.recordings_dialog_title_label)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            if (fromGuide) {
                val startLbl = readableDateTimeLabel(startSec!! * 1000L, zone, use24Hour, activeLocale)
                val endLbl = LocaleFormatters.formatTime(endSec!! * 1000L, zone.toZoneId(), use24Hour, activeLocale)
                val rangeToken = LocaleFormatters.bidiWrap("$startLbl – $endLbl", isRtl)
                val tzToken = LocaleFormatters.bidiWrap(zone.id, isRtl)
                Text("$rangeToken · $tzToken", color = DialbirdTextMuted)
            } else {
                val nowLaterDownMod = if (isTv && timed) {
                    Modifier.focusProperties { down = firstStepperFocus }
                } else {
                    Modifier
                }
                Row(modifier = Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    DialbirdActionPill(stringResource(Res.string.common_now), selected = !timed, selectable = true, modifier = nowLaterDownMod) { timed = false }
                    DialbirdActionPill(stringResource(Res.string.recordings_dialog_later), selected = timed, selectable = true, modifier = nowLaterDownMod) {
                        timed = true
                        val now = System.currentTimeMillis()
                        if (startMs <= now) {
                            startMs = snapUpToNextFiveMinutes(now + 3_600_000L)
                        }
                    }
                }
                if (timed) {
                    val dateLabel = LocaleFormatters.formatDayDate(startMs, zoneId, activeLocale)
                    val timeWithZoneLabel = formatEpochMsInZone(startMs, zone, use24Hour, activeLocale)
                    if (isTv) {
                        Text(
                            LocaleFormatters.bidiWrap("$dateLabel · $timeWithZoneLabel", isRtl),
                            color = DialbirdWhite,
                            fontWeight = FontWeight.SemiBold,
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            DialbirdActionPill(stringResource(Res.string.recordings_step_minus_1d), focusRequester = firstStepperFocus) {
                                startMs = selectedZoned.minusDays(1).withSecond(0).withNano(0).toInstant().toEpochMilli()
                                error = null
                            }
                            DialbirdActionPill(stringResource(Res.string.recordings_step_plus_1d)) {
                                startMs = selectedZoned.plusDays(1).withSecond(0).withNano(0).toInstant().toEpochMilli()
                                error = null
                            }
                            DialbirdActionPill(stringResource(Res.string.recordings_step_minus_1h)) {
                                startMs = selectedZoned.minusHours(1).withSecond(0).withNano(0).toInstant().toEpochMilli()
                                error = null
                            }
                            DialbirdActionPill(stringResource(Res.string.recordings_step_plus_1h)) {
                                startMs = selectedZoned.plusHours(1).withSecond(0).withNano(0).toInstant().toEpochMilli()
                                error = null
                            }
                            DialbirdActionPill(stringResource(Res.string.recordings_step_minus_15m)) {
                                startMs = selectedZoned.minusMinutes(15).withSecond(0).withNano(0).toInstant().toEpochMilli()
                                error = null
                            }
                            DialbirdActionPill(stringResource(Res.string.recordings_step_plus_15m)) {
                                startMs = selectedZoned.plusMinutes(15).withSecond(0).withNano(0).toInstant().toEpochMilli()
                                error = null
                            }
                            DialbirdActionPill(stringResource(Res.string.recordings_step_minus_5m)) {
                                startMs = selectedZoned.minusMinutes(5).withSecond(0).withNano(0).toInstant().toEpochMilli()
                                error = null
                            }
                            DialbirdActionPill(stringResource(Res.string.recordings_step_plus_5m)) {
                                startMs = selectedZoned.plusMinutes(5).withSecond(0).withNano(0).toInstant().toEpochMilli()
                                error = null
                            }
                        }
                    } else {
                        // UI-P2-05: Dialbird-themed Compose Date/Time pickers instead of legacy Holo dialogs.
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            DialbirdActionPill(dateLabel) { showDatePicker = true }
                            DialbirdActionPill(LocaleFormatters.bidiWrap(timeWithZoneLabel, isRtl)) { showTimePicker = true }
                        }
                        Text(
                            stringResource(Res.string.recordings_local_time_zone, LocaleFormatters.bidiWrap(zone.id, isRtl)),
                            color = DialbirdTextMuted,
                        )
                    }
                }
                ClubhouseTextField(
                    value = minutes,
                    onValueChange = { if (it.length <= 4 && it.all(Char::isDigit)) minutes = it },
                    label = { Text(stringResource(Res.string.recordings_duration_minutes)) },
                    singleLine = true,
                    forceLtr = true,
                    isError = error == errDurationRange,
                    modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
            }
            if (timed || fromGuide) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(Res.string.recordings_pre_padding_label), color = DialbirdTextMuted, fontSize = 12.sp)
                    FlowRow(modifier = Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        DvrPaddingPolicy.PRE_OPTIONS_MIN.forEach { mins ->
                            val lbl = stringResource(Res.string.common_minutes_label, mins)
                            DialbirdActionPill(lbl, selected = prePaddingMin == mins, selectable = true, accentTint = DialbirdGold) {
                                prePaddingMin = mins
                            }
                        }
                    }
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(Res.string.recordings_post_padding_label), color = DialbirdTextMuted, fontSize = 12.sp)
                FlowRow(modifier = Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    DvrPaddingPolicy.POST_OPTIONS_MIN.forEach { mins ->
                        val lbl = stringResource(Res.string.common_minutes_plus_label, mins)
                        DialbirdActionPill(lbl, selected = postPaddingMin == mins, selectable = true, accentTint = DialbirdGold) {
                            postPaddingMin = mins
                        }
                    }
                }
            }
            if (canServerRecord) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(Res.string.recordings_target_label), color = DialbirdTextMuted, fontSize = 12.sp)
                    Row(modifier = Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        DialbirdActionPill(
                            label = stringResource(Res.string.recordings_target_dispatcharr),
                            selected = targetingServer,
                            selectable = true,
                            accentTint = DialbirdGold,
                        ) {
                            targetLocation = RecordingTarget.DISPATCHARR_SERVER
                            confirmPreemption = false
                            error = null
                        }
                        DialbirdActionPill(
                            label = stringResource(Res.string.recordings_target_this_device),
                            selected = !targetingServer,
                            selectable = true,
                            accentTint = DialbirdGold,
                        ) {
                            targetLocation = RecordingTarget.THIS_DEVICE
                            error = null
                        }
                    }
                }
            }
            if (!targetingServer) {
                val smb = uiState.smbDvr
                val smbActive = smb.enabled && smb.host.isNotBlank() && smb.share.isNotBlank()
                val storageSummary = when {
                    smbActive -> {
                        val cleanSub = smb.subdir.trim().trim('\\', '/')
                        val unc = if (cleanSub.isNotEmpty()) "\\\\${smb.host}\\${smb.share}\\$cleanSub" else "\\\\${smb.host}\\${smb.share}"
                        stringResource(Res.string.recordings_storage_smb_summary, "\u2066$unc\u2069")
                    }
                    !uiState.dvrSafTreeUri.isNullOrBlank() -> stringResource(
                        Res.string.recordings_storage_external_summary,
                        uiState.dvrSafFolderLabel ?: stringResource(Res.string.settings_dvr_selected_folder_fallback),
                    )
                    else -> stringResource(Res.string.recordings_storage_internal_summary)
                }
                if (canFollow) {
                    com.dialbird.app.ui.settings.SettingToggleRow(
                        title = stringResource(Res.string.recordings_watch_capture),
                        subtitle = stringResource(Res.string.recordings_watch_capture_detail),
                        checked = followCapture,
                        enabled = !busy,
                        onCheckedChange = { followCapture = it; confirmPreemption = false },
                    )
                }
                if (confirmPreemption) Text(stringResource(Res.string.recordings_preemption_warning, channel.title), color = DialbirdAccentText)
                else Text(storageSummary, color = DialbirdTextMuted)
                if (PlatformSystemInfo.sdkInt >= 35)
                    Text(stringResource(Res.string.recordings_android15_limit_note), color = DialbirdTextMuted)
                if (timed && !exact && PlatformSystemInfo.sdkInt >= 31) {
                    Text(stringResource(Res.string.recordings_alarm_permission_prompt), color = DialbirdTextMuted)
                }
                if (PlatformSystemInfo.sdkInt >= 33 && !platformUi.hasNotificationPermission()) {
                    DialbirdActionPill(stringResource(Res.string.recordings_enable_notifications)) { requestNotifyPermission() }
                }
            }
            error?.let {
                Text(
                    it,
                    color = DialbirdRose,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }
        LaunchedEffect(confirmPreemption) {
            if (confirmPreemption) runCatching { first.requestFocus() }
        }
    }

    if (showDatePicker) {
        DialbirdDatePickerDialog(
            initialDate = selectedZoned.toLocalDate(),
            onDateSelected = { chosenDate ->
                startMs = resolveLocalPicker(selectedZoned.toLocalDateTime().with(chosenDate))
                error = null
                showDatePicker = false
            },
            onDismiss = { showDatePicker = false },
        )
    }
    if (showTimePicker) {
        DialbirdTimePickerDialog(
            initialHour = selectedZoned.hour,
            initialMinute = selectedZoned.minute,
            is24Hour = use24Hour,
            onTimeSelected = { h, m ->
                startMs = resolveLocalPicker(selectedZoned.toLocalDateTime().withHour(h).withMinute(m))
                error = null
                showTimePicker = false
            },
            onDismiss = { showTimePicker = false },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class)
@Composable
fun RecordingsScreen(state: MainUiState, viewModel: DialbirdStore, zone: TimeZone) {
    val platformUi = LocalDialbirdPlatformUi.current
    var picker by remember { mutableStateOf(false) }
    var target by remember { mutableStateOf<ChannelEntity?>(null) }
    var playing by remember(state.activeProfile.id) { mutableStateOf<Recording?>(null) }
    var lastPlayedId by remember { mutableStateOf<String?>(null) }
    var playFromStart by remember { mutableStateOf(false) }
    var remove by remember { mutableStateOf<Recording?>(null) }
    val owner = state.activeProfile.id
    var removeServer by remember(owner) { mutableStateOf<DispatcharrServerRecording?>(null) }
    var playingServer by remember(owner) { mutableStateOf<DispatcharrPlayback?>(null) }
    var opening by remember(owner) { mutableStateOf<Pair<DispatcharrServerRecording, Boolean>?>(null) }
    var removeRule by remember { mutableStateOf<AutoDvrRuleEntity?>(null) }
    val replaysLocked = state.effectiveParentRules.run { restricted && lockReplays }
    val bookmarks = if (!replaysLocked && state.dispatcharrRecordings.isNotEmpty()) {
        remember(viewModel, owner) {
            viewModel.dvr.observeDispatcharrProgress(owner).map { rows -> rows.associateBy { it.itemId } }
        }.collectAsStateMultiplatform(initial = emptyMap()).value
    } else emptyMap()
    LaunchedEffect(opening, owner, replaysLocked, playing) {
        val request = opening ?: return@LaunchedEffect
        if (!replaysLocked && playing == null) {
            val session = viewModel.dvr.openDispatcharrPlayback(request.first, owner, request.second)
            if (opening === request && session != null && viewModel.dvr.isDispatcharrPlaybackCurrent(session)) {
                playingServer = session
            }
        }
        if (opening === request) opening = null
    }
    val mutationRestricted = state.isMutationRestricted
    val serverRecordings = remember(state.dispatcharrRecordings, state.activeProfile, state.parent, state.channelPrefs, state.sources, state.allEnabledChannels) {
        state.dispatcharrRecordings.filter(viewModel::canAccessDispatcharrRecording)
    }
    var showAddRuleDialog by remember { mutableStateOf(false) }
    LaunchedEffect(
        state.parent,
        state.activeProfile,
        state.recordings,
        state.dispatcharrRecordings,
        state.allEnabledChannels,
        state.channelPrefs, playing, playingServer, mutationRestricted, state.sources, state.dispatcharrDvrPrivilegesBySource,
    ) {
        if (mutationRestricted) {
            picker = false
            showAddRuleDialog = false
            remove = null
            removeServer = null
            removeRule = null
            if (target != null && !viewModel.isChannelAllowedByParental(target!!)) {
                target = null
            }
        }
        val activeRec = playing
        if (activeRec != null && !viewModel.canAccessRecording(activeRec)) {
            playing = null
            playFromStart = false
        }
        val activeServer = playingServer
        if (activeServer != null && !viewModel.dvr.isDispatcharrPlaybackCurrent(activeServer)) {
            playingServer = null
        }
        if (replaysLocked) {
            playing = null
            playingServer = null
            playFromStart = false
        }
    }
    val hasDispatcharrSources = remember(state.sources) {
        state.sources.any { it.enabled && it.sourceType == SourceType.DISPATCHARR.name }
    }
    val serverListVisible = hasDispatcharrSources && !replaysLocked && playingServer == null && playing == null
    LaunchedEffect(serverListVisible, state.sources, owner) {
        // Reconcile a growing recording when returning from its player.
        if (serverListVisible) {
            viewModel.refreshDispatcharrDvr(silent = true)
        }
    }
    LaunchedEffect(serverListVisible, serverRecordings, state.isSyncingDispatcharrDvr) {
        if (!serverListVisible || state.isSyncingDispatcharrDvr) return@LaunchedEffect
        val waitSec = nextDispatcharrRefreshSeconds(serverRecordings, System.currentTimeMillis() / 1000L)
            ?: return@LaunchedEffect
        delay(waitSec * 1_000L)
        viewModel.refreshDispatcharrDvr(silent = true)
    }
    val listState = rememberLazyListState()
    val playedCardFocus = remember { FocusRequester() }
    val channelsById = remember(state.autoDvrRules, state.allEnabledChannels) {
        val ids = state.autoDvrRules.mapNotNullTo(HashSet()) { it.channelId }
        if (ids.isEmpty()) emptyMap()
        else state.allEnabledChannels.filter { it.channelId in ids }.associateBy { it.channelId }
    }
    val hasFavoriteTeams = remember(state.myTeamEntities) {
        state.myTeamEntities.any { it.enabled }
    }
    val activeLocale = rememberActiveDialbirdLocale()
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    var canSchedule by remember { mutableStateOf(platformUi.hasExactAlarmPermission()) }
    PlatformLifecycleObserver(
        onResume = { canSchedule = platformUi.hasExactAlarmPermission() },
    )
    val mayManageTrash = !mutationRestricted && !replaysLocked && !state.isProfileSelectionRequired &&
        state.enabledModules.effectiveDvr
    var showTrash by remember(owner, mayManageTrash) { mutableStateOf(false) }
    val hiddenIds = key(owner) {
        remember(viewModel, owner) { viewModel.dvr.observeLocalTrash(viewModel.prefs, owner) }
            .collectAsStateMultiplatform<Set<String>?>(initial = null).value
    }
    val trashScope = rememberCoroutineScope()
    val trashError = stringResource(Res.string.recordings_trash_error)
    fun changeTrash(item: Recording, hidden: Boolean) {
        trashScope.launch {
            if (!viewModel.dvr.setLocalTrashed(viewModel.prefs, owner, item, hidden)) {
                viewModel.showToast(trashError)
            }
        }
    }
    var accessible by remember(owner, state.activeProfile, state.parent) {
        mutableStateOf(state.recordings.filter(viewModel::canAccessRecording))
    }
    LaunchedEffect(
        state.recordings, state.parent, state.allEnabledChannels, state.activeProfile, state.channelPrefs, state.sources,
    ) {
        accessible = withContext(Dispatchers.Default) {
            state.recordings.filter(viewModel::canAccessRecording)
        }
    }
    val (trashed, allowed) = remember(accessible, hiddenIds) {
        if (hiddenIds == null) emptyList<Recording>() to emptyList<Recording>()
        else accessible.partition { it.id in hiddenIds && viewModel.dvr.isTrashEligible(it) }
    }
    LaunchedEffect(state.pendingOpenRecordingId, allowed, hiddenIds) {
        val pendingId = state.pendingOpenRecordingId ?: return@LaunchedEffect
        if (pendingId in hiddenIds.orEmpty()) {
            viewModel.consumePendingOpenRecordingId()
            return@LaunchedEffect
        }
        val match = allowed.firstOrNull { it.id == pendingId }
        if (match != null && !replaysLocked && viewModel.canAccessRecording(match)) {
            viewModel.consumePendingOpenRecordingId()
            playFromStart = false
            playing = match
        }
    }
    val activeRecordings = remember(allowed) { allowed.filter { it.status == Recording.ACTIVE } }
    val current = playing?.takeUnless { replaysLocked }?.let { p -> allowed.firstOrNull { it.id == p.id } }
    var chasePlayReadyIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    LaunchedEffect(activeRecordings) {
        if (activeRecordings.isEmpty()) chasePlayReadyIds = emptySet()
    }
    PlatformRepeatWhileStarted(
        key1 = activeRecordings,
        key2 = current != null,
    ) {
        if (activeRecordings.isEmpty() || current != null) return@PlatformRepeatWhileStarted
        val activeIds = activeRecordings.mapTo(HashSet(activeRecordings.size)) { it.id }
        val knownReady = HashSet(chasePlayReadyIds.filter { it in activeIds })
        chasePlayReadyIds = knownReady.toSet()
        while (true) {
            val pending = activeRecordings.filter { it.id !in knownReady }
            if (pending.isEmpty()) break
            val newlyReady = withContext(Dispatchers.IO) {
                pending.filter { viewModel.canChasePlayRecording(it) }.map { it.id }
            }
            if (newlyReady.isNotEmpty()) {
                knownReady.addAll(newlyReady)
                chasePlayReadyIds = knownReady.toSet()
            }
            if (pending.size == newlyReady.size) break
            val allNasOnly = pending.all { it.id in newlyReady || it.sourceId == Recording.NAS_SHARED_SOURCE_ID }
            delay(if (allNasOnly) 15_000L else 2_000L)
        }
    }
    val focusRestore = rememberTvFocusRestoreScope()
    val anyModalOpen = picker || target != null || showAddRuleDialog || remove != null || showTrash ||
        removeServer != null || removeRule != null || state.pendingForceRemoveRecording != null
    com.dialbird.app.ui.RestoreFocusOnOverlayDismiss(
        overlayOpen = current != null || playingServer != null,
        restoreTargetProvider = {
            if (lastPlayedId != null) playedCardFocus else focusRestore.restoreTarget()
        },
        enabled = state.isTvDevice,
    )
    com.dialbird.app.ui.RestoreFocusOnOverlayDismiss(
        overlayOpen = anyModalOpen,
        restoreTargetProvider = { focusRestore.restoreTarget() },
        enabled = state.isTvDevice,
    )
    LazyColumn(
        state = listState,
        modifier = Modifier.focusRestorer(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = PaddingValues(bottom = 28.dp),
    ) {
        item(key = "rec_header", contentType = "rec_header") {
            val smbConfigured = state.smbDvr.enabled && state.smbDvr.host.isNotBlank() && state.smbDvr.share.isNotBlank()
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DialbirdActionPill(
                    stringResource(Res.string.recordings_new_recording),
                    selected = true,
                    enabled = !mutationRestricted && state.visibleChannels.isNotEmpty(),
                    focusRequester = focusRestore.rememberRequester("new_rec"),
                ) {
                    focusRestore.mark("new_rec")
                    picker = true
                }
                if (mayManageTrash) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.recordings_trash),
                        enabled = trashed.isNotEmpty(),
                        focusRequester = focusRestore.rememberRequester("local_trash"),
                    ) {
                        focusRestore.mark("local_trash")
                        showTrash = true
                    }
                }
                if (smbConfigured) {
                    DialbirdActionPill(
                        label = stringResource(if (state.isSyncingNasLibrary) Res.string.common_syncing else Res.string.recordings_nas_sync_btn),
                        accentTint = DialbirdGold,
                        enabled = !state.isSyncingNasLibrary,
                    ) { viewModel.syncSharedNasDvrLibrary() }
                }
                if (hasDispatcharrSources && (state.dispatcharrDvrPrivilegesBySource.isNotEmpty() || serverRecordings.isNotEmpty())) {
                    DialbirdActionPill(
                        label = stringResource(if (state.isSyncingDispatcharrDvr) Res.string.common_syncing else Res.string.recordings_refresh_server),
                        accentTint = DialbirdGold,
                        enabled = !state.isSyncingDispatcharrDvr,
                    ) { viewModel.refreshDispatcharrDvr(silent = false) }
                }
            }
        }
        if (PlatformSystemInfo.sdkInt >= 34 && state.enabledModules.effectiveDvr) {
            item(key = "dvr_android14_tip", contentType = "dvr_android14_tip") {
                DialbirdInfoCard(
                    title = stringResource(Res.string.dvr_android14_tip_title),
                    body = stringResource(Res.string.dvr_android14_tip_body),
                )
            }
        }
        if (!state.isMutationRestricted) {
            item(key = "auto_dvr_rules_card", contentType = "auto_dvr_rules") {
                AutoDvrRulesCard(
                    rules = state.autoDvrRules,
                    channelsById = channelsById,
                    hasFavoriteTeams = hasFavoriteTeams,
                    addRuleFocusRequester = focusRestore.rememberRequester("add_rule"),
                    onAutoRecordMyTeams = { viewModel.addMyTeamsAutoDvrRules() },
                    onAddRule = {
                        focusRestore.mark("add_rule")
                        showAddRuleDialog = true
                    },
                    onToggleRule = { id, enabled -> viewModel.toggleAutoDvrRule(id, enabled) },
                    onDeleteRule = { id ->
                        focusRestore.mark("add_rule")
                        removeRule = state.autoDvrRules.firstOrNull { it.id == id }
                    },
                )
            }
            val activeFollowedProgrammes = state.followedProgrammes.filterNot { it.deleted }
            if (activeFollowedProgrammes.isNotEmpty()) {
                item(key = "followed_programmes_card", contentType = "followed_programmes") {
                    FollowedProgrammesCard(
                        rules = activeFollowedProgrammes,
                        upcomingMatches = state.upcomingFollowedMatches,
                        zone = zone,
                        use24HourTime = state.use24HourTime,
                        locale = activeLocale,
                        onRemoveRule = { id -> viewModel.removeFollowedProgramme(id) },
                    )
                }
            }
        }
        if (!canSchedule && PlatformSystemInfo.sdkInt >= 31 && allowed.any { it.status == Recording.SCHEDULED }) {
            item(key = "rec_alarm", contentType = "rec_alarm") {
                val alarmFallbackMsg = stringResource(Res.string.recordings_alarm_settings_fallback)
                val openAlarmSettings = rememberPlatformExactAlarmSettingsLauncher(
                    onReturned = { canSchedule = platformUi.hasExactAlarmPermission() },
                    onUnavailable = { viewModel.showToast(alarmFallbackMsg) },
                )
                DialbirdInfoCard(
                    title = stringResource(Res.string.recordings_alarm_card_title),
                    body = stringResource(Res.string.recordings_alarm_card_body),
                    actionLabel = stringResource(Res.string.recordings_open_android_settings),
                    onAction = { openAlarmSettings() },
                )
            }
        }
        if (hiddenIds != null && allowed.isEmpty() && serverRecordings.isEmpty() && trashed.isEmpty()) item(key = "rec_empty", contentType = "rec_empty") {
            DialbirdInfoCard(stringResource(Res.string.recordings_empty_title), stringResource(Res.string.recordings_empty_body))
        }
        if (serverRecordings.isNotEmpty()) {
            item(key = "dsp_rec_hdr", contentType = "dsp_rec_hdr") {
                Text(
                    text = stringResource(Res.string.recordings_dispatcharr_section_title),
                    color = DialbirdAccentText,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
            items(serverRecordings, key = { "dsp_${it.sourceId}_${it.id}" }, contentType = { "dsp_rec_card" }) { rec ->
                val priv = state.dispatcharrDvrPrivilegesBySource[rec.sourceId] ?: DispatcharrDvrPrivilege.UNKNOWN
                val canManage = priv == DispatcharrDvrPrivilege.MANAGE && !state.isMutationRestricted
                val statusLabel = stringResource(
                    when (rec.status) {
                        DispatcharrRecordingStatus.SCHEDULED -> Res.string.recordings_status_scheduled
                        DispatcharrRecordingStatus.RECORDING -> Res.string.recordings_status_recording
                        DispatcharrRecordingStatus.COMPLETED -> Res.string.recordings_status_saved
                        DispatcharrRecordingStatus.FAILED -> Res.string.recordings_status_failed
                        DispatcharrRecordingStatus.STOPPED -> Res.string.recordings_status_stopped
                        DispatcharrRecordingStatus.UNKNOWN -> Res.string.recordings_status_saved
                    }
                )
                val statusTint = when (rec.status) {
                    DispatcharrRecordingStatus.RECORDING -> DialbirdRose
                    DispatcharrRecordingStatus.COMPLETED -> DialbirdLiveGreen
                    DispatcharrRecordingStatus.SCHEDULED -> DialbirdAccentText
                    DispatcharrRecordingStatus.FAILED -> DialbirdRose
                    else -> DialbirdTextMuted
                }
                val startDateText = remember(rec.startEpochSec, zone, state.use24HourTime, activeLocale) {
                    if (rec.startEpochSec > 0L) {
                        readableDateTimeLabel(rec.startEpochSec * 1000L, zone, state.use24HourTime, activeLocale)
                    } else ""
                }
                var cardFocused by remember(rec.id) { mutableStateOf(false) }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RecordingCardShape)
                        .background(if (cardFocused) DialbirdCardSurfaceFocused else DialbirdCardSurface)
                        .border(1.dp, if (cardFocused) DialbirdBorderSubtle else DialbirdCardDivider, RecordingCardShape)
                        .onFocusChanged { cardFocused = it.hasFocus }
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = rec.title.ifBlank { rec.channelName },
                        color = DialbirdWhite,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        DialbirdMetadataTag(text = statusLabel, tint = statusTint)
                        DialbirdMetadataTag(text = stringResource(Res.string.recordings_origin_dispatcharr), tint = DialbirdGold)
                        if (rec.sourceName.isNotBlank()) {
                            DialbirdMetadataTag(text = rec.sourceName, tint = DialbirdTextMuted)
                        }
                    }
                    val meta = listOf(rec.channelName, startDateText).filter { it.isNotBlank() }.joinToString(" · ")
                    if (meta.isNotEmpty()) {
                        Text(meta, color = DialbirdTextMuted, style = TabularTextStyle, fontSize = 13.sp)
                    }
                    if (rec.errorMessage.isNotBlank()) {
                        Text(rec.errorMessage, color = DialbirdRose, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    val saved = if (!replaysLocked) viewModel.dvr.visibleDispatcharrProgressId(rec, owner)?.let { bookmarks[it] }
                        ?.takeIf { it.profileId == owner && it.positionMs >= 5_000L } else null
                    if (saved != null) {
                        Text(
                            stringResource(Res.string.recordings_resume_at, LocaleFormatters.formatDuration(saved.positionMs, isRtl)),
                            color = DialbirdAccentText, style = TabularTextStyle, fontSize = 12.sp,
                        )
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        val playable = when (rec.status) {
                            DispatcharrRecordingStatus.COMPLETED,
                            DispatcharrRecordingStatus.RECORDING,
                            DispatcharrRecordingStatus.STOPPED -> rec.fileUrl.isNotBlank()
                            else -> false
                        }
                        if (playable && !replaysLocked) {
                            val playFocusKey = "server_play_${rec.sourceId}_${rec.id}"
                            DialbirdActionPill(
                                label = stringResource(if (saved != null) Res.string.common_resume else Res.string.common_play),
                                selected = true,
                                focusRequester = focusRestore.rememberRequester(playFocusKey),
                            ) {
                                focusRestore.mark(playFocusKey)
                                lastPlayedId = null
                                opening = rec to false
                            }
                            if (saved != null) {
                                DialbirdActionPill(stringResource(Res.string.player_start_over)) { opening = rec to true }
                            }
                        }
                        if (canManage && rec.status == DispatcharrRecordingStatus.RECORDING) {
                            DialbirdActionPill(
                                label = stringResource(Res.string.player_stop_recording),
                                accentTint = DialbirdRose,
                            ) { viewModel.stopDispatcharrRecording(rec) }
                        } else if (canManage) {
                            val delFocusKey = "server_del_${rec.sourceId}_${rec.id}"
                            DialbirdActionPill(
                                label = stringResource(
                                    if (rec.status == DispatcharrRecordingStatus.SCHEDULED) Res.string.recordings_cancel_schedule
                                    else Res.string.common_delete,
                                ),
                                accentTint = DialbirdRose,
                                focusRequester = focusRestore.rememberRequester(delFocusKey),
                            ) {
                                focusRestore.mark(delFocusKey)
                                removeServer = rec
                            }
                        }
                    }
                }
            }
        }
        items(allowed, key = { it.id }, contentType = { "rec_card" }) { item ->
            val (displayStatus, displayDetail) = mapRecordingStatusAndDetail(item)
            val isChasePlayReady = item.status == Recording.ACTIVE && item.id in chasePlayReadyIds
            val progressKey = PlaybackProgressEntity.buildKey("recording", item.id)
            val progress = state.progressByKey[progressKey]
            val totalDurMs = progress?.durationMs?.takeIf { it > 0L }
                ?: (item.endMs - item.startMs).coerceAtLeast(0L)
            val progressFraction = if (progress != null && totalDurMs > 0L && progress.positionMs >= 5_000L) {
                (progress.positionMs.toFloat() / totalDurMs.toFloat()).coerceIn(0f, 1f)
            } else 0f
            val canResume = progress != null && progress.positionMs >= 5_000L &&
                (progress.durationMs <= 0L || (progress.positionMs * 100L) / progress.durationMs < 95L)
            var cardHasFocus by remember(item.id) { mutableStateOf(false) }
            val railColor = when {
                item.status == Recording.ACTIVE && isChasePlayReady -> DialbirdLiveGreen
                item.status == Recording.ACTIVE -> DialbirdRose
                item.status == Recording.FAILED -> DialbirdRose
                item.status == Recording.SCHEDULED -> DialbirdGold
                item.status == Recording.PARTIAL -> DialbirdAccentText
                else -> DialbirdCardDivider
            }
            val statusBadgeTint = when {
                item.status == Recording.ACTIVE && isChasePlayReady -> DialbirdLiveGreen
                item.status == Recording.ACTIVE -> DialbirdRose
                item.status == Recording.COMPLETE -> DialbirdLiveGreen
                item.status == Recording.SCHEDULED -> DialbirdAccentText
                item.status == Recording.PARTIAL -> DialbirdAccentText
                item.status == Recording.FAILED -> DialbirdRose
                else -> DialbirdTextMuted
            }
            val dateLabel = remember(item.startMs, zone, state.use24HourTime, activeLocale) {
                readableDateTimeLabel(item.startMs, zone, state.use24HourTime, activeLocale)
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RecordingCardShape)
                    .background(if (cardHasFocus) DialbirdCardSurfaceFocused else DialbirdCardSurface)
                    .drawWithCache {
                        val railW = 3.dp.toPx()
                        val x = if (isRtl) size.width - railW else 0f
                        val origin = Offset(x, 0f)
                        val railSize = Size(railW, size.height)
                        onDrawBehind {
                            drawRect(color = railColor, topLeft = origin, size = railSize)
                        }
                    }
                    .border(1.dp, if (cardHasFocus) DialbirdBorderSubtle else DialbirdCardDivider, RecordingCardShape)
                    .onFocusChanged { cardHasFocus = it.hasFocus }
                    .padding(start = 15.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                // UI-P1-18: Full-width title above metadata badge row so phone widths never crush titles.
                Text(
                    text = item.title,
                    color = DialbirdWhite,
                    fontWeight = FontWeight.Bold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth(),
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    DialbirdMetadataTag(
                        text = if (item.status == Recording.ACTIVE && isChasePlayReady) {
                            stringResource(Res.string.recordings_badge_chase_play)
                        } else {
                            displayStatus
                        },
                        tint = statusBadgeTint,
                    )
                    val originRes = when (item.origin) {
                        RecordingOrigin.SMB_NAS -> Res.string.recordings_origin_smb_nas
                        RecordingOrigin.DISPATCHARR_SERVER -> Res.string.recordings_origin_dispatcharr
                        RecordingOrigin.THIS_DEVICE -> Res.string.recordings_origin_this_device
                    }
                    DialbirdMetadataTag(text = stringResource(originRes), tint = DialbirdAccentText)
                    if (!item.isSmbStored) {
                        val (storageRes, storageTint) = if (item.isExternalStorage) {
                            Res.string.recordings_badge_external_saf to DialbirdAccentText
                        } else {
                            Res.string.recordings_badge_internal to DialbirdTextMuted
                        }
                        DialbirdMetadataTag(text = stringResource(storageRes), tint = storageTint)
                    }
                    val adMarkerCount = remember(item.adMarkersJson) { CommercialSkipMarkers.decode(item.adMarkersJson).size }
                    if (adMarkerCount > 0) {
                        DialbirdMetadataTag(
                            text = stringResource(Res.string.recordings_badge_ad_breaks, adMarkerCount),
                            tint = DialbirdAccentText,
                        )
                    }
                    if (item.failoverCount > 0) {
                        DialbirdMetadataTag(
                            text = stringResource(Res.string.recordings_badge_failover),
                            tint = DialbirdLiveGreen,
                        )
                    }
                    item.originDevice?.takeIf { it.isNotBlank() }?.let { origin ->
                        DialbirdMetadataTag(
                            text = stringResource(Res.string.recordings_badge_origin_device, origin),
                            tint = DialbirdTextMuted,
                        )
                    }
                }
                val paddingNote = buildList {
                    if (item.prePaddingMinutes > 0) add(stringResource(Res.string.recordings_pre_pad_tag, item.prePaddingMinutes))
                    if (item.postPaddingMinutes > 0) add(stringResource(Res.string.recordings_overtime_pad_tag, item.postPaddingMinutes))
                }.joinToString(" / ")
                val metaParts = buildList {
                    add(item.channelTitle)
                    add(dateLabel)
                    if (paddingNote.isNotEmpty()) add(paddingNote)
                }
                Text(metaParts.joinToString(" · "), color = DialbirdTextMuted, style = TabularTextStyle, fontSize = 13.sp)
                if (displayDetail.isNotBlank()) Text(displayDetail, color = DialbirdTextMuted, fontSize = 12.sp)
                val resumeProgress = progress?.takeIf { canResume }
                if (resumeProgress != null) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (progressFraction > 0f) {
                            val barTrack = DialbirdBorderSubtle
                            val barFill = DialbirdGold
                            // UI-P1-20: Keep media progress bars consistently LTR across locales.
                            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                Box(
                                    Modifier
                                        .fillMaxWidth()
                                        .height(4.dp)
                                        .drawBehind {
                                            val r = size.height / 2f
                                            drawRoundRect(barTrack, cornerRadius = CornerRadius(r, r))
                                            drawRoundRect(barFill, size = Size(size.width * progressFraction, size.height), cornerRadius = CornerRadius(r, r))
                                        },
                                )
                            }
                        }
                        val posText = remember(resumeProgress.positionMs, isRtl) {
                            LocaleFormatters.formatDuration(resumeProgress.positionMs, isRtl)
                        }
                        val totalText = remember(totalDurMs, isRtl) {
                            if (totalDurMs > 0L) LocaleFormatters.formatDuration(totalDurMs, isRtl) else ""
                        }
                        val resumeText = if (totalText.isNotEmpty()) {
                            stringResource(Res.string.recordings_resume_at_of, posText, totalText)
                        } else {
                            stringResource(Res.string.recordings_resume_at, posText)
                        }
                        Text(resumeText, color = DialbirdAccentText, style = TabularTextStyle, fontSize = 12.sp)
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val restoreReq = if (item.id == lastPlayedId) playedCardFocus else null
                    if (!replaysLocked && (item.status == Recording.COMPLETE || item.status == Recording.PARTIAL)) {
                        DialbirdActionPill(
                            label = stringResource(if (canResume) Res.string.common_resume else Res.string.common_play),
                            selected = true,
                            focusRequester = restoreReq,
                        ) {
                            lastPlayedId = item.id
                            playFromStart = false
                            playing = item
                        }
                        if (canResume) {
                            DialbirdActionPill(stringResource(Res.string.player_start_over)) {
                                viewModel.clearWatchProgress(progressKey)
                                lastPlayedId = item.id
                                playFromStart = true
                                playing = item
                            }
                        }
                    } else if (item.status == Recording.ACTIVE) {
                        DialbirdActionPill(
                            label = stringResource(if (isChasePlayReady) Res.string.recordings_play_chase_play else Res.string.recordings_buffering),
                            selected = isChasePlayReady,
                            accentTint = if (isChasePlayReady) DialbirdLiveGreen else null,
                            focusRequester = restoreReq,
                            enabled = isChasePlayReady && !replaysLocked,
                        ) {
                            lastPlayedId = item.id
                            playFromStart = false
                            playing = item
                        }
                    }
                    val isStaleSharedNas = if (
                        item.sourceId == Recording.NAS_SHARED_SOURCE_ID &&
                        item.status == Recording.ACTIVE &&
                        item.endMs > 0L
                    ) {
                        val nowMs = LocalMinuteClockEpoch.current
                        item.endMs + com.dialbird.app.recording.SmbSharedDvrIndex.STALE_ACTIVE_GRACE_MS < nowMs
                    } else {
                        false
                    }
                    if (item.status == Recording.ACTIVE && !isStaleSharedNas) {
                        if (!mutationRestricted && item.sourceId != Recording.NAS_SHARED_SOURCE_ID) {
                            DialbirdActionPill(stringResource(Res.string.player_stop_recording), accentTint = DialbirdRose) { viewModel.stopRecording(item) }
                        }
                    } else if (!mutationRestricted) {
                        val local = mayManageTrash && viewModel.dvr.isTrashEligible(item)
                        if (local) {
                            DialbirdActionPill(stringResource(Res.string.recordings_move_to_trash)) {
                                changeTrash(item, true)
                            }
                        }
                        val rmKey = "rm_${item.id}"
                        DialbirdActionPill(
                            stringResource(when {
                                item.status == Recording.SCHEDULED -> Res.string.recordings_cancel_schedule
                                local -> Res.string.recordings_permanent_delete
                                else -> Res.string.common_delete
                            }),
                            accentTint = DialbirdRose,
                            focusRequester = focusRestore.rememberRequester(rmKey),
                        ) {
                            focusRestore.mark(rmKey)
                            remove = item
                        }
                    }
                }
            }
        }
    }
    if (showTrash && mayManageTrash) {
        AdaptiveDialogScaffold(
            title = stringResource(Res.string.recordings_trash),
            onDismissRequest = { showTrash = false },
            maxWidth = 560.dp,
            autoFocusCloseOnTv = true,
        ) {
            Text(stringResource(Res.string.recordings_trash_explanation), color = DialbirdTextMuted, fontSize = 14.sp)
            if (trashed.isEmpty()) {
                Text(stringResource(Res.string.recordings_trash_empty), color = DialbirdWhite)
            }
            LazyColumn(
                modifier = Modifier.heightIn(max = 390.dp).weight(1f, fill = false),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(trashed, key = { it.id }) { item ->
                    DialbirdInfoCard(
                        title = item.title,
                        body = readableDateTimeLabel(item.startMs, zone, state.use24HourTime, activeLocale),
                        actionLabel = stringResource(Res.string.recordings_restore),
                        onAction = { changeTrash(item, false) },
                    )
                }
            }
        }
    }
    if (picker) {
        RecordingChannelPickerDialog(
            channels = state.visibleChannels,
            onSelect = { ch ->
                picker = false
                target = ch
            },
            onDismiss = { picker = false },
        )
    }
    if (showAddRuleDialog && !state.isMutationRestricted) {
        AddAutoDvrRuleDialog(
            channels = state.visibleChannels,
            defaultPrePad = state.dvrPrePaddingMin,
            defaultPostPad = state.dvrPostPaddingMin,
            onSave = { label, ruleType, query, channelId, prePad, postPad ->
                viewModel.addAutoDvrRule(
                    label = label,
                    ruleType = ruleType,
                    matchQuery = query,
                    channelId = channelId,
                    prePad = prePad,
                    postPad = postPad,
                )
            },
            onDismiss = { showAddRuleDialog = false },
        )
    }
    target?.takeIf { ch -> !state.isMutationRestricted || viewModel.isChannelAllowedByParental(ch) }
        ?.let { ch -> RecordDialog(ch, ch.title, null, null, zone, viewModel) { target = null } }
    // UI-P2-05: DialbirdConfirmDialog with explicit destructive labels and safe initial TV focus.
    remove?.let { item ->
        val isScheduled = item.status == Recording.SCHEDULED
        DialbirdConfirmDialog(
            title = stringResource(if (isScheduled) Res.string.recordings_cancel_dialog_title else Res.string.recordings_delete_dialog_title),
            body = item.title,
            confirmLabel = stringResource(if (isScheduled) Res.string.recordings_cancel_schedule else Res.string.common_delete),
            cancelLabel = stringResource(Res.string.recordings_keep),
            destructive = true,
            onConfirm = {
                viewModel.removeRecording(item)
                remove = null
            },
            onDismiss = { remove = null },
        )
    }
    state.pendingForceRemoveRecording?.let { pending ->
        val bodyText = if (pending.nasTargetMismatch) {
            stringResource(Res.string.recordings_delete_nas_mismatch_body)
        } else {
            val storageName = when (pending.storageLabel) {
                "SMB" -> stringResource(Res.string.recordings_badge_nas_smb)
                "SAF" -> stringResource(Res.string.recordings_badge_external_saf)
                else -> stringResource(Res.string.recordings_badge_internal)
            }
            stringResource(Res.string.recordings_delete_storage_failed_body, storageName)
        }
        DialbirdConfirmDialog(
            title = stringResource(Res.string.recordings_delete_storage_failed_title),
            body = bodyText,
            confirmLabel = stringResource(Res.string.recordings_remove_list_only),
            cancelLabel = stringResource(Res.string.recordings_keep),
            destructive = true,
            onConfirm = { viewModel.confirmForceRemoveRecordingFromList() },
            onDismiss = { viewModel.dismissForceRemoveRecording() },
        )
    }
    removeRule?.takeIf { !state.isMutationRestricted }?.let { rule ->
        DialbirdConfirmDialog(
            title = stringResource(Res.string.recordings_delete_rule_title),
            body = stringResource(Res.string.recordings_delete_rule_body, rule.label),
            confirmLabel = stringResource(Res.string.common_delete),
            cancelLabel = stringResource(Res.string.common_cancel),
            destructive = true,
            onConfirm = {
                val id = rule.id
                removeRule = null
                viewModel.deleteAutoDvrRule(id)
            },
            onDismiss = { removeRule = null },
        )
    }
    removeServer?.let { serverRec ->
        val isScheduled = serverRec.status == DispatcharrRecordingStatus.SCHEDULED
        DialbirdConfirmDialog(
            title = stringResource(if (isScheduled) Res.string.recordings_cancel_dialog_title else Res.string.recordings_delete_dialog_title),
            body = serverRec.title.ifBlank { serverRec.channelName },
            confirmLabel = stringResource(if (isScheduled) Res.string.recordings_cancel_schedule else Res.string.common_delete),
            cancelLabel = stringResource(Res.string.recordings_keep),
            destructive = true,
            onConfirm = {
                viewModel.deleteDispatcharrRecording(serverRec)
                removeServer = null
            },
            onDismiss = { removeServer = null },
        )
    }
    playingServer?.takeUnless { replaysLocked }?.let { session ->
        val serverRec = session.recording
        val (uri, headers, originBase) = session.media
        val syntheticItem = remember(serverRec) {
            Recording(
                id = session.progressId,
                channelId = "",
                sourceId = serverRec.sourceId,
                channelTitle = serverRec.channelName,
                groupKey = "",
                feedKey = "",
                title = serverRec.title.ifBlank { serverRec.channelName },
                startMs = serverRec.startEpochSec * 1000L,
                endMs = serverRec.endEpochSec * 1000L,
                status = when (serverRec.status) {
                    DispatcharrRecordingStatus.RECORDING -> Recording.ACTIVE
                    DispatcharrRecordingStatus.STOPPED -> Recording.PARTIAL
                    else -> Recording.COMPLETE
                },
            )
        }
        Dialog(
            onDismissRequest = { playingServer = null },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            SavedPlayer(
                item = syntheticItem,
                viewModel = viewModel,
                profileId = state.activeProfile.id,
                startFromBeginning = false,
                overrideUris = listOf(uri),
                serverSession = session,
                httpHeaders = headers,
                allowedHttpOriginBaseUrl = originBase,
                onClose = { playingServer = null },
            )
        }
    }
    if (current != null) {
        Dialog(
            onDismissRequest = { playing = null; playFromStart = false },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            SavedPlayer(
                item = current,
                viewModel = viewModel,
                profileId = state.activeProfile.id,
                startFromBeginning = playFromStart,
                onClose = { playing = null; playFromStart = false },
            )
        }
    }
}

@Composable
private fun RecordingChannelPickerDialog(
    channels: List<ChannelEntity>,
    onSelect: (ChannelEntity) -> Unit,
    onDismiss: () -> Unit,
) {
    var search by remember { mutableStateOf("") }
    val pickerFiltered by produceState(
        initialValue = channels,
        key1 = channels,
        key2 = search,
    ) {
        val q = search.trim()
        value = if (q.isEmpty()) {
            channels
        } else {
            delay(120L)
            withContext(Dispatchers.Default) {
                channels.filter { it.title.contains(q, true) }
            }
        }
    }
    val pickerInitialFocus = remember { FocusRequester() }
    AdaptiveDialogScaffold(
        title = stringResource(Res.string.recordings_choose_channel),
        onDismissRequest = onDismiss,
        maxWidth = 520.dp,
        initialFocusRequester = pickerInitialFocus,
    ) {
        ClubhouseTextField(
            value = search,
            onValueChange = { search = it },
            label = { Text(stringResource(Res.string.recordings_search_channels)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().focusRequester(pickerInitialFocus),
        )
        LazyColumn(
            modifier = Modifier.heightIn(max = 380.dp).weight(1f, fill = false),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(pickerFiltered, key = { it.channelId }, contentType = { "rec_picker_ch" }) { ch ->
                DialbirdActionPill(ch.title, modifier = Modifier.fillMaxWidth()) { onSelect(ch) }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AutoDvrRulesCard(
    rules: List<AutoDvrRuleEntity>,
    channelsById: Map<String, ChannelEntity>,
    hasFavoriteTeams: Boolean,
    addRuleFocusRequester: FocusRequester? = null,
    onAutoRecordMyTeams: () -> Unit,
    onAddRule: () -> Unit,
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FollowedProgrammesCard(
    rules: List<FollowedProgrammeRule>,
    upcomingMatches: List<FollowedProgrammeMatch>,
    zone: TimeZone,
    use24HourTime: Boolean,
    locale: Locale,
    onRemoveRule: (String) -> Unit,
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
        Text(
            text = "${stringResource(Res.string.guide_following_programme)} (${rules.size})",
            color = DialbirdWhite,
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold,
        )
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            rules.forEach { rule ->
                val matchesForRule = upcomingMatches.filter { it.ruleId == rule.id }
                val metaParts = buildList {
                    rule.channelName?.takeIf { it.isNotBlank() }?.let { add(it) }
                    if (rule.notifyEnabled) add("-${rule.notifyBeforeMinutes}m")
                    if (rule.autoRecord) add("Auto-DVR")
                    if (matchesForRule.isNotEmpty()) {
                        val nextMatch = matchesForRule.first()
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
private fun AddAutoDvrRuleDialog(
    channels: List<ChannelEntity>,
    defaultPrePad: Int,
    defaultPostPad: Int,
    onSave: (label: String, ruleType: String, query: String, channelId: String?, prePad: Int, postPad: Int) -> Unit,
    onDismiss: () -> Unit,
) {
    var ruleType by remember { mutableStateOf(AutoDvrRuleTypes.TEAM) }
    var label by remember { mutableStateOf("") }
    var matchQuery by remember { mutableStateOf("") }
    var selectedChannel by remember { mutableStateOf<ChannelEntity?>(null) }
    var prePad by remember { mutableIntStateOf(defaultPrePad.coerceIn(0, 15)) }
    var postPad by remember { mutableIntStateOf(defaultPostPad.coerceIn(0, 90)) }
    var pickingChannel by remember { mutableStateOf(false) }
    var channelSearch by remember { mutableStateOf("") }
    var validationError by remember { mutableStateOf<String?>(null) }

    val errQuery = stringResource(Res.string.recordings_auto_dvr_err_query)
    val errChannel = stringResource(Res.string.recordings_auto_dvr_err_channel)
    val firstTypeFocus = remember { FocusRequester() }
    val channelSearchFocus = remember { FocusRequester() }
    val filteredChannels by androidx.compose.runtime.produceState(
        initialValue = channels,
        key1 = channels,
        key2 = channelSearch,
    ) {
        val q = channelSearch.trim()
        value = if (q.isEmpty()) {
            channels
        } else {
            kotlinx.coroutines.delay(120L)
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                channels.filter { it.title.contains(q, ignoreCase = true) }
            }
        }
    }

    // UI-P0-10: Single AdaptiveDialogScaffold switching inline between form and channel picker (no nested dialog!).
    AdaptiveDialogScaffold(
        title = stringResource(
            if (pickingChannel) Res.string.recordings_choose_channel else Res.string.recordings_auto_dvr_dialog_title,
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
                        val chosenChId = if (ruleType == AutoDvrRuleTypes.CHANNEL_SHOW) selectedChannel?.channelId else null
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
                        selectedChannel = ch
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
                        AUTO_DVR_TYPE_OPTIONS.forEachIndexed { idx, (typeKey, resId) ->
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

                if (ruleType == AutoDvrRuleTypes.CHANNEL_SHOW) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = selectedChannel?.let {
                                stringResource(Res.string.recordings_auto_dvr_selected_channel, it.title)
                            } ?: stringResource(Res.string.recordings_auto_dvr_no_channel),
                            color = if (selectedChannel != null) DialbirdAccentText else DialbirdTextMuted,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        DialbirdActionPill(
                            label = stringResource(Res.string.recordings_choose_channel),
                            selected = selectedChannel == null,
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

private val SavedPlayerBottomScrim = Brush.verticalGradient(
    listOf(Color.Transparent, Color(0xBA070C0A), Color(0xEC070C0A)),
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SavedPlayer(
    item: Recording,
    viewModel: DialbirdStore,
    profileId: String,
    startFromBeginning: Boolean = false,
    overrideUris: List<String>? = null,
    serverSession: DispatcharrPlayback? = null,
    httpHeaders: Map<String, String> = emptyMap(),
    allowedHttpOriginBaseUrl: String? = null,
    onClose: () -> Unit,
) {
    val platformUi = LocalDialbirdPlatformUi.current
    val playerFactory = LocalSavedRecordingPlayerFactory.current
    val initialPrefs = remember(viewModel) {
        val s = viewModel.uiState.value
        SavedPlayerPrefs(
            isTvDevice = s.isTvDevice,
            commercialSkipMode = s.commercialSkipMode,
            commercialJumpSec = s.commercialJumpSec,
            parentalUnlocked = s.parent.enabled && s.parent.unlocked,
        )
    }
    val prefsFlow = remember(viewModel) {
        viewModel.uiState
            .map { s ->
                SavedPlayerPrefs(
                    isTvDevice = s.isTvDevice,
                    commercialSkipMode = s.commercialSkipMode,
                    commercialJumpSec = s.commercialJumpSec,
                    parentalUnlocked = s.parent.enabled && s.parent.unlocked,
                )
            }
            .distinctUntilChanged()
    }
    val prefs by prefsFlow.collectAsStateMultiplatform(initial = initialPrefs)
    val playbackPalette = if (prefs.isTvDevice) HybridTvOledPalette else BroadcastOledDarkPalette
    val urisState by produceState<List<String>?>(
        initialValue = overrideUris,
        key1 = item.id,
        key2 = item.safDocumentUri,
        key3 = item.smbRelativePath to overrideUris,
    ) {
        value = overrideUris ?: withContext(Dispatchers.IO) { viewModel.resolveRecordingPlaybackUriStrings(item) }
    }
    val uris = urisState
    if (uris == null) {
        CompositionLocalProvider(
            LocalDialbirdColors provides playbackPalette,
            LocalVideoOverlaySurface provides true,
        ) {
            Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CircularProgressIndicator(color = DialbirdAccentText)
                    Text(stringResource(Res.string.recordings_opening), color = Color(0xFFE6E3DA), fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
        return
    }
    if (uris.isEmpty()) {
        // UI-P0-10: Solid dark backdrop + safe/overscan padding + initial TV focus on Close.
        val unavailableBackFocus = remember { FocusRequester() }
        LaunchedEffect(prefs.isTvDevice) {
            if (prefs.isTvDevice) {
                delay(40L)
                runCatching { unavailableBackFocus.requestFocus() }
            }
        }
        BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            val safeX = if (prefs.isTvDevice) PlayQualityPolicies.tvOverscanHorizontalDp(maxWidth.value, immersive = false).dp else 20.dp
            val safeY = if (prefs.isTvDevice) PlayQualityPolicies.tvOverscanVerticalDp(maxHeight.value, immersive = false).dp else 20.dp
            Box(Modifier.windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = safeX, vertical = safeY)) {
                DialbirdInfoCard(
                    title = stringResource(Res.string.recordings_unavailable_title),
                    body = stringResource(Res.string.recordings_unavailable_body),
                    actionLabel = stringResource(Res.string.common_back),
                    onAction = onClose,
                    actionFocusRequester = unavailableBackFocus,
                )
            }
        }
        return
    }
    val sessionKey = item.id to serverSession
    val adMarkers = remember(item.adMarkersJson) { CommercialSkipMarkers.decode(item.adMarkersJson) }
    var activeAdBreak by remember(sessionKey) { mutableStateOf<AdBreakMarker?>(null) }
    val skippedBreakStarts = remember(sessionKey) { mutableStateListOf<Long>() }
    var adSkippedBannerVisible by remember(sessionKey) { mutableStateOf(false) }
    val adSkippedMsg = stringResource(Res.string.recordings_ad_skipped)
    val initialProgress = remember(item.id, profileId, startFromBeginning, overrideUris) {
        if (startFromBeginning || overrideUris != null) null else viewModel.getSavedWatchProgress("recording", item.id)
    }
    val multipartTimeline = remember(sessionKey) { MultipartTimeline(uris.size) }
    var trackedUris by remember(sessionKey) { mutableStateOf(uris) }
    LaunchedEffect(adSkippedBannerVisible) {
        if (adSkippedBannerVisible) {
            delay(2_500L)
            adSkippedBannerVisible = false
        }
    }
    val isGrowingState = rememberUpdatedState(item.status == Recording.ACTIVE)
    PlatformRepeatWhileStarted(
        key1 = item.id,
        key2 = item.status,
        key3 = item.sourceId,
    ) {
        if (item.status == Recording.ACTIVE && item.sourceId == Recording.NAS_SHARED_SOURCE_ID) {
            while (true) {
                delay(20_000L)
                viewModel.syncSharedNasDvrLibrary(silent = true)
            }
        }
    }
    var playbackSpeed by remember(sessionKey) { mutableFloatStateOf(1.0f) }
    var showSpeedPicker by remember(sessionKey) { mutableStateOf(false) }
    var topBarFocused by remember(sessionKey) { mutableStateOf(false) }
    var bottomControlsFocused by remember(sessionKey) { mutableStateOf(false) }
    var isScrubbing by remember(sessionKey) { mutableStateOf(false) }
    var scrubCumMs by remember(sessionKey) { mutableStateOf<Long?>(null) }
    var completed by remember(sessionKey) { mutableStateOf(false) }
    val player: PlatformSavedRecordingPlayer = remember(sessionKey, httpHeaders, allowedHttpOriginBaseUrl, playerFactory) {
        playerFactory?.create(
            item.channelId.ifBlank { null },
            item.smbRelativePath.orEmpty(),
            item.smbTargetId.orEmpty(),
            { isGrowingState.value },
            httpHeaders,
            allowedHttpOriginBaseUrl,
        ) ?: NoopSavedRecordingPlayer()
    }
    LaunchedEffect(sessionKey, uris, platformUi) {
        if (uris.size > trackedUris.size) {
            val added = uris.subList(trackedUris.size, uris.size)
            multipartTimeline.expandTo(uris.size)
            withContext(Dispatchers.IO) { platformUi.prefillMultipartTimeline(multipartTimeline, uris) }
            player.appendMediaItems(added)
            trackedUris = uris
        } else {
            multipartTimeline.expandTo(uris.size)
            trackedUris = uris
            withContext(Dispatchers.IO) { platformUi.prefillMultipartTimeline(multipartTimeline, uris) }
        }
    }
    val playerState by player.state.collectAsStateMultiplatform()
    val playbackError = playerState.hasError
    val keepScreenOn = playerState.isPlaying

    // Follow newly rotated progressive capture parts (e.g., stream-1.ts) dynamically during live chase-play.
    LaunchedEffect(player, item.id, item.status, overrideUris, platformUi) {
        if (overrideUris != null || item.status != Recording.ACTIVE) return@LaunchedEffect
        while (isGrowingState.value) {
            delay(4_000L)
            val refreshed = withContext(Dispatchers.IO) { viewModel.resolveRecordingPlaybackUriStrings(item) }
            if (refreshed.size > trackedUris.size) {
                val added = refreshed.subList(trackedUris.size, refreshed.size)
                multipartTimeline.expandTo(refreshed.size)
                withContext(Dispatchers.IO) { platformUi.prefillMultipartTimeline(multipartTimeline, refreshed) }
                player.appendMediaItems(added)
                trackedUris = refreshed
            }
        }
    }

    fun seekToCumulativeMs(targetCumMs: Long) {
        multipartTimeline.syncFromPartDurations(player.state.value.partDurationsMs)
        val resolved = multipartTimeline.resolvePartAndOffset(targetCumMs) ?: return
        player.seekTo(resolved.first, resolved.second)
    }

    fun seekRelativeCumulativeMs(deltaMs: Long) {
        val snap = player.state.value
        multipartTimeline.syncFromPartDurations(snap.partDurationsMs)
        val partIdx = snap.currentPartIndex.coerceIn(0, (trackedUris.size - 1).coerceAtLeast(0))
        val partDur = snap.durationMs.takeIf { it > 0L } ?: 0L
        if (partDur > 0L) multipartTimeline.updatePartDuration(partIdx, partDur)
        val (targetPart, targetOffset) = multipartTimeline.resolveRelativeJump(
            currentPartIndex = partIdx,
            currentPartPosMs = snap.currentPositionMs.coerceAtLeast(0L),
            deltaMs = deltaMs,
        )
        player.seekTo(targetPart, targetOffset)
    }

    var serverPlayed by remember(sessionKey) { mutableStateOf(false) }
    // READY may precede any real playback. Never replace an existing bookmark until
    // the player's clock advances, including when Start over was explicitly chosen.
    LaunchedEffect(player, serverSession) {
        val session = serverSession ?: return@LaunchedEffect
        var previous = session.startMs
        while (!serverPlayed) {
            delay(250)
            val snap = player.state.value
            if (snap.hasError || !snap.isPlaying || snap.isBuffering) continue
            if (snap.currentPositionMs > previous) {
                if (session.restart) {
                    viewModel.dvr.saveDispatcharrProgress(session, 0L, 0L, ended = false, restart = true)
                }
                serverPlayed = true
            }
            previous = snap.currentPositionMs
        }
    }
    fun persistProgressNow() {
        if (completed) return
        val snap = player.state.value
        if (serverSession != null) {
            if (serverPlayed && !snap.hasError && !snap.isBuffering) {
                viewModel.dvr.saveDispatcharrProgress(serverSession, snap.currentPositionMs, snap.durationMs, snap.isEnded)
            }
            return
        }
        if (overrideUris != null) return
        multipartTimeline.syncFromPartDurations(snap.partDurationsMs)
        val partCount = maxOf(1, trackedUris.size)
        val partIdx = snap.currentPartIndex.coerceIn(0, partCount - 1)
        val partPos = snap.currentPositionMs.coerceAtLeast(0L)
        val partDur = snap.durationMs.takeIf { it > 0L } ?: 0L
        if (partDur > 0L) multipartTimeline.updatePartDuration(partIdx, partDur)
        val cumPos = multipartTimeline.cumulativePositionMsOrNull(partIdx, partPos) ?: partPos
        val totalDur = multipartTimeline.totalDurationMs((item.endMs - item.startMs).coerceAtLeast(0L))
        val isLastPart = partIdx >= partCount - 1
        if (partPos >= 5_000L || cumPos >= 5_000L || partIdx > 0) {
            viewModel.saveRecordingWatchProgress(
                recording = item,
                positionMs = cumPos,
                durationMs = totalDur,
                partIndex = partIdx,
                partPositionMs = partPos,
                isLastPart = isLastPart,
                profileId = profileId,
            )
        }
    }

    fun clearLocalProgress() {
        if (overrideUris == null) {
            viewModel.clearWatchProgress(PlaybackProgressEntity.buildKey("recording", item.id), profileId)
        }
    }

    LaunchedEffect(playerState.partDurationsMs) {
        multipartTimeline.syncFromPartDurations(playerState.partDurationsMs)
    }
    val wasPlayingState = remember(player) { BooleanArray(1) }
    LaunchedEffect(player, playerState.isPlaying) {
        val playingNow = playerState.isPlaying
        if (playingNow) {
            completed = false
        } else if (wasPlayingState[0]) {
            persistProgressNow()
        }
        wasPlayingState[0] = playingNow
    }
    LaunchedEffect(playerState.isEnded, isGrowingState.value) {
        if (playerState.isEnded && serverSession != null) {
            persistProgressNow()
        } else if (playerState.isEnded && !isGrowingState.value) {
            completed = true
            clearLocalProgress()
        }
    }

    var isDisposed by remember(player, sessionKey) { mutableStateOf(false) }
    PlatformLifecycleObserver(
        onStop = {
            if (!isDisposed) {
                persistProgressNow()
                player.pause()
            }
        },
    )
    DisposableEffect(player, sessionKey) {
        isDisposed = false
        viewModel.setSavedRecordingOpen(true)
        val startPart = (initialProgress?.partIndex ?: 0).coerceIn(0, (uris.size - 1).coerceAtLeast(0))
        val startPos = when {
            serverSession != null -> serverSession.startMs
            initialProgress == null -> 0L
            initialProgress.partPositionMs > 0L || initialProgress.partIndex > 0 -> initialProgress.partPositionMs.coerceAtLeast(0L)
            else -> initialProgress.positionMs.coerceAtLeast(0L)
        }
        player.setMediaItems(uris, startPart, startPos)
        player.setPlaybackSpeed(playbackSpeed)
        player.prepareAndPlay()
        onDispose {
            isDisposed = true
            persistProgressNow()
            player.release()
            viewModel.setSavedRecordingOpen(false)
        }
    }
    LaunchedEffect(player, playbackSpeed) {
        runCatching { player.setPlaybackSpeed(playbackSpeed) }
    }
    LaunchedEffect(player, item.id) {
        while (true) {
            delay(5_000L)
            if (player.state.value.isPlaying) {
                persistProgressNow()
            }
        }
    }
    LaunchedEffect(player, adMarkers, prefs.commercialSkipMode) {
        if (adMarkers.isEmpty() || prefs.commercialSkipMode == CommercialSkipMode.OFF) {
            activeAdBreak = null
            return@LaunchedEffect
        }
        while (true) {
            val snap = player.state.value
            if (snap.isPlaying) {
                multipartTimeline.syncFromPartDurations(snap.partDurationsMs)
                val partIdx = snap.currentPartIndex.coerceIn(0, (trackedUris.size - 1).coerceAtLeast(0))
                val cumPos = multipartTimeline.cumulativePositionMsOrNull(partIdx, snap.currentPositionMs.coerceAtLeast(0L))
                if (cumPos == null) {
                    activeAdBreak = null
                } else {
                    val match = CommercialSkipMarkers.findActiveBreak(adMarkers, cumPos)
                    if (match != null && prefs.commercialSkipMode == CommercialSkipMode.AUTO_SKIP && match.startMs !in skippedBreakStarts) {
                        val target = multipartTimeline.resolvePartAndOffset(match.endMs)
                        if (target != null) {
                            skippedBreakStarts.add(match.startMs)
                            player.seekTo(target.first, target.second)
                            adSkippedBannerVisible = true
                        }
                        activeAdBreak = null
                    } else {
                        activeAdBreak = if (prefs.commercialSkipMode == CommercialSkipMode.PROMPT) match else null
                    }
                }
            }
            delay(500L)
        }
    }

    var controlsVisible by remember(sessionKey) { mutableStateOf(true) }
    val surfaceFocusRequester = remember { FocusRequester() }
    val playPauseFocus = remember { FocusRequester() }
    val skipAdFocus = remember { FocusRequester() }
    val speedToggleFocus = remember { FocusRequester() }
    val errorBackFocus = remember { FocusRequester() }
    val osdKeepAlive = remember { Channel<Unit>(Channel.CONFLATED) }
    fun bumpOsd() {
        controlsVisible = true
        osdKeepAlive.trySend(Unit)
    }

    val keepControlsShown = topBarFocused || bottomControlsFocused || showSpeedPicker || isScrubbing
    LaunchedEffect(controlsVisible, playerState.isPlaying, keepControlsShown, playbackError) {
        if (controlsVisible && playerState.isPlaying && !keepControlsShown && !playbackError) {
            while (true) {
                val sig = withTimeoutOrNull(4_000L) { osdKeepAlive.receive() }
                if (sig == null) {
                    controlsVisible = false
                    showSpeedPicker = false
                    break
                }
            }
        }
    }

    fun handleSavedPlayerBack() {
        when {
            showSpeedPicker -> showSpeedPicker = false
            prefs.isTvDevice && (topBarFocused || bottomControlsFocused || controlsVisible) && !playbackError -> {
                topBarFocused = false
                bottomControlsFocused = false
                controlsVisible = false
            }
            else -> onClose()
        }
    }
    PlatformBackHandler {
        handleSavedPlayerBack()
    }
    PlatformDialogDecorEffect()
    PlatformDialogWindowEffect(
        secure = prefs.parentalUnlocked,
        keepScreenOn = keepScreenOn && !playbackError,
        immersiveBars = true,
    )
    RestoreFocusOnOverlayDismiss(
        overlayOpen = showSpeedPicker,
        restoreTarget = speedToggleFocus,
        enabled = prefs.isTvDevice && !playbackError,
    )
    LaunchedEffect(controlsVisible, prefs.isTvDevice, playbackError) {
        if (!prefs.isTvDevice || playbackError) return@LaunchedEffect
        withFrameNanos { }
        if (controlsVisible) {
            if (!topBarFocused && !bottomControlsFocused) {
                runCatching { playPauseFocus.requestFocus() }
            }
        } else if (activeAdBreak == null) {
            runCatching { surfaceFocusRequester.requestFocus() }
        }
    }
    val hadAdBreak = remember(sessionKey) { BooleanArray(1) }
    LaunchedEffect(activeAdBreak != null, prefs.isTvDevice, controlsVisible) {
        val hasAd = activeAdBreak != null
        if (hadAdBreak[0] && !hasAd && prefs.isTvDevice && !topBarFocused && !bottomControlsFocused && !playbackError) {
            withFrameNanos { }
            runCatching {
                if (controlsVisible) playPauseFocus.requestFocus() else surfaceFocusRequester.requestFocus()
            }
        }
        hadAdBreak[0] = hasAd
    }
    LaunchedEffect(playbackError, prefs.isTvDevice) {
        if (playbackError && prefs.isTvDevice) {
            delay(40L)
            runCatching { errorBackFocus.requestFocus() }
        }
    }
    LaunchedEffect(activeAdBreak?.startMs, controlsVisible) {
        if (activeAdBreak != null && !controlsVisible && prefs.isTvDevice) {
            delay(40L)
            runCatching { skipAdFocus.requestFocus() }
        }
    }

    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onPreviewKeyEvent { ev ->
                val isDown = ev.type == KeyEventType.KeyDown
                val isUp = ev.type == KeyEventType.KeyUp
                val repeatCount = ev.dialbirdRepeatCount
                val isCanceled = ev.dialbirdIsCanceled
                val ad = activeAdBreak
                if (ad != null && !playbackError && isDown && repeatCount == 0 &&
                    (ev.isMediaFastForwardKey() || (isConfirmKey(ev.key) && !controlsVisible))
                ) {
                    if (ad.startMs !in skippedBreakStarts) skippedBreakStarts.add(ad.startMs)
                    seekToCumulativeMs(ad.endMs)
                    activeAdBreak = null
                    adSkippedBannerVisible = true
                    return@onPreviewKeyEvent true
                }
                when {
                    ev.isEscapeKey() -> {
                        if (isUp && !isCanceled) {
                            handleSavedPlayerBack()
                        }
                        true
                    }
                    ev.isSpaceKey() || ev.isMediaPlayPauseKey() -> {
                        if (isUp && !isCanceled && !playbackError) {
                            player.setPlayWhenReady(!playerState.isPlaying)
                            bumpOsd()
                        }
                        true
                    }
                    ev.isMediaPlayKey() -> {
                        if (isDown && !playbackError) {
                            player.play()
                            bumpOsd()
                        }
                        true
                    }
                    ev.isMediaPauseKey() -> {
                        if (isDown && !playbackError) {
                            player.pause()
                            bumpOsd()
                        }
                        true
                    }
                    ev.isMediaFastForwardKey() -> {
                        if (isDown && !playbackError) {
                            seekRelativeCumulativeMs(15_000L)
                            bumpOsd()
                        }
                        true
                    }
                    ev.isMediaRewindKey() -> {
                        if (isDown && !playbackError) {
                            seekRelativeCumulativeMs(-15_000L)
                            bumpOsd()
                        }
                        true
                    }
                    !controlsVisible && !playbackError && isDown && repeatCount == 0 &&
                        (ev.isDpadUpKey() || ev.isDpadDownKey() || ev.isDpadLeftKey() || ev.isDpadRightKey() || isConfirmKey(ev.key)) -> {
                        bumpOsd()
                        true
                    }
                    else -> false
                }
            },
    ) {
        val tvSafeX = if (prefs.isTvDevice) PlayQualityPolicies.tvOverscanHorizontalDp(maxWidth.value, immersive = false).dp else 0.dp
        val tvSafeY = if (prefs.isTvDevice) PlayQualityPolicies.tvOverscanVerticalDp(maxHeight.value, immersive = false).dp else 0.dp
        if (playbackError) {
            Box(
                Modifier
                    .align(Alignment.Center)
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(horizontal = maxOf(24.dp, tvSafeX), vertical = maxOf(24.dp, tvSafeY))
                    .widthIn(max = 560.dp),
            ) {
                DialbirdInfoCard(
                    title = stringResource(Res.string.recordings_decode_error_title),
                    body = stringResource(Res.string.recordings_decode_error_body),
                    actionLabel = stringResource(Res.string.common_back),
                    onAction = onClose,
                    actionFocusRequester = errorBackFocus,
                )
            }
        } else {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .focusRequester(surfaceFocusRequester)
                    .focusable(!controlsVisible && !keepControlsShown && activeAdBreak == null)
                    .pointerInput(topBarFocused, bottomControlsFocused, showSpeedPicker, keepControlsShown) {
                        detectTapGestures(
                            onTap = {
                                if (controlsVisible && !keepControlsShown) {
                                    controlsVisible = false
                                    showSpeedPicker = false
                                } else {
                                    bumpOsd()
                                }
                            },
                        )
                    },
            ) {
                PlatformSavedVideoSurface(
                    player = player,
                    modifier = Modifier.fillMaxSize(),
                )
                if (playerState.isBuffering && playerState.isPlaying) {
                    CircularProgressIndicator(
                        color = DialbirdAccentText,
                        modifier = Modifier.align(Alignment.Center),
                    )
                }
            }
            if (controlsVisible || keepControlsShown) {
                CompositionLocalProvider(
                    LocalDialbirdColors provides playbackPalette,
                    LocalVideoOverlaySurface provides true,
                ) {
                    val overlayFg = LocalDialbirdColors.current.overlayText
                    val overlayMuted = LocalDialbirdColors.current.overlayTextMuted
                    Column(
                        Modifier
                            .align(Alignment.TopCenter)
                            .fillMaxWidth()
                            .background(SavedPlayerTopScrim)
                            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top))
                            .padding(start = tvSafeX, end = tvSafeX, top = tvSafeY)
                            .onFocusChanged { topBarFocused = it.hasFocus }
                            .focusGroup()
                            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        // UI-P0-10: Keep title + Close pinned on row 1, action pills scrollable on row 2 so Close never clips.
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                Text(
                                    text = item.title,
                                    color = overlayFg,
                                    fontSize = if (prefs.isTvDevice) 17.sp else 15.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (item.channelTitle.isNotBlank() && !item.channelTitle.equals(item.title, ignoreCase = true)) {
                                    Text(
                                        text = item.channelTitle,
                                        color = overlayMuted,
                                        fontSize = 12.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            if (item.status == Recording.ACTIVE) {
                                DialbirdMetadataTag(stringResource(Res.string.recordings_badge_chase_play), tint = DialbirdLiveGreen)
                            }
                            DialbirdActionPill(stringResource(Res.string.common_close), onClick = onClose)
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            DialbirdActionPill(stringResource(Res.string.player_start_over)) {
                                completed = false
                                if (serverSession != null) {
                                    viewModel.dvr.saveDispatcharrProgress(serverSession, 0L, 0L, ended = false, restart = true)
                                }
                                clearLocalProgress()
                                player.seekTo(0, 0L)
                                player.setPlayWhenReady(true)
                                bumpOsd()
                            }
                            val jumpSec = prefs.commercialJumpSec
                            val jumpLabel = if (jumpSec < 60) {
                                stringResource(Res.string.recordings_ad_jump_sec, jumpSec)
                            } else {
                                stringResource(Res.string.recordings_ad_jump_min, jumpSec / 60)
                            }
                            DialbirdActionPill(
                                label = jumpLabel,
                                accentTint = DialbirdGold,
                            ) {
                                seekRelativeCumulativeMs(jumpSec * 1_000L)
                                bumpOsd()
                            }
                            DialbirdActionPill(
                                label = formatSpeedLabel(playbackSpeed),
                                selected = playbackSpeed != 1.0f || showSpeedPicker,
                                accentTint = DialbirdGold,
                                focusRequester = speedToggleFocus,
                            ) {
                                showSpeedPicker = !showSpeedPicker
                                bumpOsd()
                            }
                        }
                        if (showSpeedPicker) {
                            FlowRow(
                                modifier = Modifier.selectableGroup(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                RECORDING_SPEED_OPTIONS.forEach { sp ->
                                    DialbirdActionPill(
                                        label = formatSpeedLabel(sp),
                                        selected = playbackSpeed == sp,
                                        selectable = true,
                                        accentTint = DialbirdGold,
                                    ) {
                                        playbackSpeed = sp
                                        showSpeedPicker = false
                                        bumpOsd()
                                    }
                                }
                            }
                        }
                    }

                    // Bottom Hybrid Compose Transport OSD (shared across Android TV/handheld and Desktop).
                    val currentPartIdx = playerState.currentPartIndex.coerceIn(0, (trackedUris.size - 1).coerceAtLeast(0))
                    val cumPosMs = multipartTimeline.cumulativePositionMsOrNull(
                        currentPartIdx,
                        playerState.currentPositionMs.coerceAtLeast(0L),
                    ) ?: playerState.currentPositionMs.coerceAtLeast(0L)
                    val totalDurMs = multipartTimeline.totalDurationMs((item.endMs - item.startMs).coerceAtLeast(0L))
                    val displayCumMs = (scrubCumMs ?: cumPosMs).coerceAtLeast(0L)
                    val sliderFraction = if (totalDurMs > 0L) {
                        (displayCumMs.toFloat() / totalDurMs.toFloat()).coerceIn(0f, 1f)
                    } else {
                        0f
                    }
                    val timelineA11y = stringResource(Res.string.a11y_playback_timeline_slider)
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .background(SavedPlayerBottomScrim)
                            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
                            .padding(horizontal = maxOf(16.dp, tvSafeX), vertical = maxOf(12.dp, tvSafeY)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            modifier = Modifier
                                .widthIn(max = HybridTvPlaybackCapsuleWidth)
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(HybridTvPlaybackCapsuleRadius))
                                .background(playbackPalette.overlayCard)
                                .border(1.dp, playbackPalette.overlayBorder, RoundedCornerShape(HybridTvPlaybackCapsuleRadius))
                                .onFocusChanged { bottomControlsFocused = it.hasFocus }
                                .focusGroup()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = LocaleFormatters.formatDuration(displayCumMs, isRtl = isRtl),
                                        color = overlayFg,
                                        style = TabularTextStyle,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    if (trackedUris.size > 1) {
                                        Text(
                                            text = "${currentPartIdx + 1}/${trackedUris.size}",
                                            color = overlayMuted,
                                            style = TabularTextStyle,
                                            fontSize = 11.sp,
                                        )
                                    }
                                    Text(
                                        text = LocaleFormatters.formatDuration(totalDurMs, isRtl = isRtl),
                                        color = overlayMuted,
                                        style = TabularTextStyle,
                                        fontSize = 12.sp,
                                    )
                                }
                                if (!prefs.isTvDevice) {
                                    Slider(
                                        value = sliderFraction,
                                        onValueChange = { frac ->
                                            if (totalDurMs > 0L) {
                                                isScrubbing = true
                                                scrubCumMs = (frac.coerceIn(0f, 1f) * totalDurMs.toFloat()).toLong()
                                                bumpOsd()
                                            }
                                        },
                                        onValueChangeFinished = {
                                            scrubCumMs?.let { seekToCumulativeMs(it) }
                                            isScrubbing = false
                                            scrubCumMs = null
                                            bumpOsd()
                                        },
                                        enabled = totalDurMs > 0L,
                                        colors = SliderDefaults.colors(
                                            thumbColor = DialbirdGold,
                                            activeTrackColor = DialbirdGold,
                                            inactiveTrackColor = Color(0x48FFFFFF),
                                        ),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .semantics { contentDescription = timelineA11y },
                                    )
                                } else {
                                    val barTrack = Color(0x48FFFFFF)
                                    val barFill = DialbirdGold
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(10.dp)
                                            .padding(vertical = 3.dp)
                                            .semantics { contentDescription = timelineA11y }
                                            .drawBehind {
                                                val r = size.height / 2f
                                                drawRoundRect(barTrack, cornerRadius = CornerRadius(r, r))
                                                if (sliderFraction > 0f) {
                                                    drawRoundRect(
                                                        barFill,
                                                        size = Size(size.width * sliderFraction, size.height),
                                                        cornerRadius = CornerRadius(r, r),
                                                    )
                                                }
                                            },
                                    )
                                }
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (trackedUris.size > 1) {
                                    val prevPartNum = if (playerState.currentPositionMs > 3_000L) currentPartIdx + 1 else currentPartIdx.coerceAtLeast(1)
                                    DialbirdActionPill(
                                        label = "|<",
                                        enabled = currentPartIdx > 0 || playerState.currentPositionMs > 3_000L,
                                        contentDescription = stringResource(Res.string.a11y_previous_part, prevPartNum, trackedUris.size),
                                    ) {
                                        val prevIdx = if (playerState.currentPositionMs > 3_000L) currentPartIdx else (currentPartIdx - 1).coerceAtLeast(0)
                                        player.seekTo(prevIdx, 0L)
                                        bumpOsd()
                                    }
                                }
                                DialbirdActionPill(stringResource(Res.string.player_seek_minus_15s)) {
                                    seekRelativeCumulativeMs(-15_000L)
                                    bumpOsd()
                                }
                                DialbirdActionPill(
                                    label = stringResource(if (playerState.isPlaying) Res.string.common_pause else Res.string.common_play),
                                    selected = true,
                                    accentTint = DialbirdGold,
                                    focusRequester = playPauseFocus,
                                ) {
                                    player.setPlayWhenReady(!playerState.isPlaying)
                                    bumpOsd()
                                }
                                DialbirdActionPill(stringResource(Res.string.player_seek_plus_15s)) {
                                    seekRelativeCumulativeMs(15_000L)
                                    bumpOsd()
                                }
                                if (trackedUris.size > 1) {
                                    val nextPartNum = (currentPartIdx + 2).coerceAtMost(trackedUris.size)
                                    DialbirdActionPill(
                                        label = ">|",
                                        enabled = currentPartIdx < trackedUris.lastIndex,
                                        contentDescription = stringResource(Res.string.a11y_next_part, nextPartNum, trackedUris.size),
                                    ) {
                                        val nextIdx = (currentPartIdx + 1).coerceAtMost(trackedUris.lastIndex)
                                        player.seekTo(nextIdx, 0L)
                                        bumpOsd()
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (!playbackError) {
                activeAdBreak?.let { adBreak ->
                CompositionLocalProvider(
                    LocalDialbirdColors provides playbackPalette,
                    LocalVideoOverlaySurface provides true,
                ) {
                    val skipBottomOffset = if (controlsVisible || keepControlsShown) 168.dp else 36.dp
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .windowInsetsPadding(WindowInsets.safeDrawing)
                            .padding(end = 24.dp + tvSafeX, bottom = skipBottomOffset + tvSafeY),
                    ) {
                        DialbirdActionPill(
                            label = stringResource(Res.string.recordings_skip_commercial_btn),
                            selected = true,
                            accentTint = DialbirdGold,
                            focusRequester = skipAdFocus,
                        ) {
                            if (adBreak.startMs !in skippedBreakStarts) skippedBreakStarts.add(adBreak.startMs)
                            seekToCumulativeMs(adBreak.endMs)
                            activeAdBreak = null
                            adSkippedBannerVisible = true
                        }
                    }
                }
            }
            }
            if (adSkippedBannerVisible && !playbackError) {
                CompositionLocalProvider(
                    LocalDialbirdColors provides playbackPalette,
                    LocalVideoOverlaySurface provides true,
                ) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .windowInsetsPadding(WindowInsets.safeDrawing)
                            .padding(top = maxOf(16.dp, tvSafeY), start = 24.dp + tvSafeX, end = 24.dp + tvSafeX)
                            .clip(RoundedCornerShape(50))
                            .background(DialbirdObsidian.copy(alpha = 0.92f))
                            .border(1.dp, DialbirdGold.copy(alpha = 0.7f), RoundedCornerShape(50))
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                    ) {
                        Text(
                            text = adSkippedMsg,
                            color = DialbirdGold,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                }
            }
        }
    }
}
