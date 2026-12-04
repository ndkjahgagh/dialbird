package com.dialbird.app.ui.recording

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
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
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.ui.DefaultTimeBar
import androidx.media3.ui.PlayerView
import androidx.compose.ui.res.stringResource
import com.dialbird.app.MainUiState
import com.dialbird.app.MainViewModel
import com.dialbird.app.ui.theme.HybridTvOledPalette
import com.dialbird.app.ui.theme.HybridTvPlaybackCapsuleRadius
import com.dialbird.app.ui.theme.HybridTvPlaybackCapsuleWidth
import com.dialbird.app.R
import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.DvrPaddingPolicy
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.DispatcharrDvrPrivilege
import com.dialbird.app.data.ingest.DispatcharrRecordingStatus
import com.dialbird.app.data.ingest.DispatcharrServerRecording
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.recording.AdBreakMarker
import com.dialbird.app.recording.AutoDvrRuleTypes
import com.dialbird.app.recording.CommercialSkipMarkers
import com.dialbird.app.recording.MultipartTimeline
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingOrigin
import com.dialbird.app.recording.RecordingScheduler
import com.dialbird.app.recording.RecordingTarget
import com.dialbird.app.ui.AdaptiveDialog
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.DialbirdConfirmDialog
import com.dialbird.app.ui.DialbirdDatePickerDialog
import com.dialbird.app.ui.DialbirdTimePickerDialog
import com.dialbird.app.ui.rememberTvFocusRestoreScope
import com.dialbird.app.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDateTime
import java.util.Locale
import java.util.TimeZone

private val RECORDING_SPEED_OPTIONS = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
private val AUTO_DVR_TYPE_OPTIONS = listOf(
    AutoDvrRuleTypes.TEAM to R.string.recordings_auto_dvr_type_team,
    AutoDvrRuleTypes.KEYWORD to R.string.recordings_auto_dvr_type_keyword,
    AutoDvrRuleTypes.CHANNEL_SHOW to R.string.recordings_auto_dvr_type_channel_show,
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
                 zone: TimeZone, viewModel: MainViewModel, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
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
    var exact by remember { mutableStateOf(RecordingScheduler.hasExactAccess(ctx)) }
    val grant = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        exact = RecordingScheduler.hasExactAccess(ctx)
    }
    val notify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val first = remember { FocusRequester() }
    val primary = remember { FocusRequester() }
    val firstStepperFocus = remember { FocusRequester() }
    val alarmSettingsFallback = stringResource(R.string.recordings_alarm_settings_fallback)
    val errFutureTime = stringResource(R.string.recordings_err_future_time)
    val errDurationRange = stringResource(R.string.recordings_err_duration_range)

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
        title = stringResource(if (timed) R.string.guide_schedule_recording else R.string.recordings_dialog_record_live),
        onDismissRequest = { if (!busy) onDismiss() },
        maxWidth = 560.dp,
        dismissEnabled = !busy,
        initialFocusRequester = if (confirmPreemption) first else primary,
        footer = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DialbirdActionPill(
                    stringResource(if (confirmPreemption) R.string.recordings_keep_watching else R.string.common_cancel),
                    focusRequester = first,
                    enabled = !busy,
                    onClick = onDismiss,
                )
                // UI-P1-18: Keep Schedule actionable when exact-alarm permission is missing so tapping it
                // directly opens Android's exact-alarm grant screen instead of silently disabling.
                DialbirdActionPill(
                    stringResource(
                        when {
                            !targetingServer && timed && !exact && Build.VERSION.SDK_INT >= 31 -> R.string.recordings_allow_scheduled
                            timed -> R.string.recordings_schedule_action
                            confirmPreemption -> R.string.recordings_stop_and_record
                            else -> R.string.recordings_record_now
                        }
                    ),
                    focusRequester = primary,
                    selected = true,
                    enabled = !busy,
                ) {
                    if (!targetingServer && timed && !exact && Build.VERSION.SDK_INT >= 31) {
                        runCatching {
                            grant.launch(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${ctx.packageName}")))
                        }.onFailure { error = alarmSettingsFallback }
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
                    if (!targetingServer && ms <= now && !confirmPreemption && viewModel.recordingWillInterruptViewing(channel)) {
                        confirmPreemption = true
                        return@DialbirdActionPill
                    }
                    busy = true
                    scope.launch {
                        error = if (targetingServer) {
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
                        busy = false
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
                label = { Text(stringResource(R.string.recordings_dialog_title_label)) },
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
                    DialbirdActionPill(stringResource(R.string.common_now), selected = !timed, selectable = true, modifier = nowLaterDownMod) { timed = false }
                    DialbirdActionPill(stringResource(R.string.recordings_dialog_later), selected = timed, selectable = true, modifier = nowLaterDownMod) {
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
                            DialbirdActionPill(stringResource(R.string.recordings_step_minus_1d), focusRequester = firstStepperFocus) {
                                startMs = selectedZoned.minusDays(1).withSecond(0).withNano(0).toInstant().toEpochMilli()
                                error = null
                            }
                            DialbirdActionPill(stringResource(R.string.recordings_step_plus_1d)) {
                                startMs = selectedZoned.plusDays(1).withSecond(0).withNano(0).toInstant().toEpochMilli()
                                error = null
                            }
                            DialbirdActionPill(stringResource(R.string.recordings_step_minus_1h)) {
                                startMs = selectedZoned.minusHours(1).withSecond(0).withNano(0).toInstant().toEpochMilli()
                                error = null
                            }
                            DialbirdActionPill(stringResource(R.string.recordings_step_plus_1h)) {
                                startMs = selectedZoned.plusHours(1).withSecond(0).withNano(0).toInstant().toEpochMilli()
                                error = null
                            }
                            DialbirdActionPill(stringResource(R.string.recordings_step_minus_15m)) {
                                startMs = selectedZoned.minusMinutes(15).withSecond(0).withNano(0).toInstant().toEpochMilli()
                                error = null
                            }
                            DialbirdActionPill(stringResource(R.string.recordings_step_plus_15m)) {
                                startMs = selectedZoned.plusMinutes(15).withSecond(0).withNano(0).toInstant().toEpochMilli()
                                error = null
                            }
                            DialbirdActionPill(stringResource(R.string.recordings_step_minus_5m)) {
                                startMs = selectedZoned.minusMinutes(5).withSecond(0).withNano(0).toInstant().toEpochMilli()
                                error = null
                            }
                            DialbirdActionPill(stringResource(R.string.recordings_step_plus_5m)) {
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
                            stringResource(R.string.recordings_local_time_zone, LocaleFormatters.bidiWrap(zone.id, isRtl)),
                            color = DialbirdTextMuted,
                        )
                    }
                }
                ClubhouseTextField(
                    value = minutes,
                    onValueChange = { if (it.length <= 4 && it.all(Char::isDigit)) minutes = it },
                    label = { Text(stringResource(R.string.recordings_duration_minutes)) },
                    singleLine = true,
                    forceLtr = true,
                    isError = error == errDurationRange,
                    modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
            }
            if (timed || fromGuide) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.recordings_pre_padding_label), color = DialbirdTextMuted, fontSize = 12.sp)
                    FlowRow(modifier = Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        DvrPaddingPolicy.PRE_OPTIONS_MIN.forEach { mins ->
                            val lbl = stringResource(R.string.common_minutes_label, mins)
                            DialbirdActionPill(lbl, selected = prePaddingMin == mins, selectable = true, accentTint = DialbirdGold) {
                                prePaddingMin = mins
                            }
                        }
                    }
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.recordings_post_padding_label), color = DialbirdTextMuted, fontSize = 12.sp)
                FlowRow(modifier = Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    DvrPaddingPolicy.POST_OPTIONS_MIN.forEach { mins ->
                        val lbl = stringResource(R.string.common_minutes_plus_label, mins)
                        DialbirdActionPill(lbl, selected = postPaddingMin == mins, selectable = true, accentTint = DialbirdGold) {
                            postPaddingMin = mins
                        }
                    }
                }
            }
            if (canServerRecord) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.recordings_target_label), color = DialbirdTextMuted, fontSize = 12.sp)
                    Row(modifier = Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        DialbirdActionPill(
                            label = stringResource(R.string.recordings_target_dispatcharr),
                            selected = targetingServer,
                            selectable = true,
                            accentTint = DialbirdGold,
                        ) {
                            targetLocation = RecordingTarget.DISPATCHARR_SERVER
                            confirmPreemption = false
                            error = null
                        }
                        DialbirdActionPill(
                            label = stringResource(R.string.recordings_target_this_device),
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
                        stringResource(R.string.recordings_storage_smb_summary, "\u2066$unc\u2069")
                    }
                    !uiState.dvrSafTreeUri.isNullOrBlank() -> stringResource(
                        R.string.recordings_storage_external_summary,
                        uiState.dvrSafFolderLabel ?: stringResource(R.string.settings_dvr_selected_folder_fallback),
                    )
                    else -> stringResource(R.string.recordings_storage_internal_summary)
                }
                if (confirmPreemption) Text(stringResource(R.string.recordings_preemption_warning, channel.title), color = DialbirdAccentText)
                else Text(storageSummary, color = DialbirdTextMuted)
                if (Build.VERSION.SDK_INT >= 35)
                    Text(stringResource(R.string.recordings_android15_limit_note), color = DialbirdTextMuted)
                if (timed && !exact && Build.VERSION.SDK_INT >= 31) {
                    Text(stringResource(R.string.recordings_alarm_permission_prompt), color = DialbirdTextMuted)
                }
                if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    DialbirdActionPill(stringResource(R.string.recordings_enable_notifications)) { notify.launch(Manifest.permission.POST_NOTIFICATIONS) }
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
fun RecordingsScreen(state: MainUiState, viewModel: MainViewModel, zone: TimeZone) {
    var picker by remember { mutableStateOf(false) }
    var target by remember { mutableStateOf<ChannelEntity?>(null) }
    var playing by remember { mutableStateOf<Recording?>(null) }
    var lastPlayedId by remember { mutableStateOf<String?>(null) }
    var playFromStart by remember { mutableStateOf(false) }
    var remove by remember { mutableStateOf<Recording?>(null) }
    var removeServer by remember { mutableStateOf<DispatcharrServerRecording?>(null) }
    var playingServer by remember { mutableStateOf<Pair<DispatcharrServerRecording, Triple<Uri, Map<String, String>, String>>?>(null) }
    var removeRule by remember { mutableStateOf<AutoDvrRuleEntity?>(null) }
    var showAddRuleDialog by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val hasDispatcharrSources = remember(state.sources) {
        state.sources.any { it.enabled && it.sourceType == SourceType.DISPATCHARR.name }
    }
    LaunchedEffect(hasDispatcharrSources, state.sources) {
        if (hasDispatcharrSources) {
            viewModel.refreshDispatcharrDvr(silent = true)
        }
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
    val context = LocalContext.current
    val activeLocale = rememberActiveDialbirdLocale()
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var canSchedule by remember { mutableStateOf(RecordingScheduler.hasExactAccess(context)) }
    DisposableEffect(lifecycle, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) canSchedule = RecordingScheduler.hasExactAccess(context)
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val allowed by produceState(
        initialValue = emptyList<Recording>(),
        key1 = state.recordings,
        key2 = state.parent,
        key3 = state.allEnabledChannels,
    ) {
        value = withContext(Dispatchers.Default) {
            state.recordings.filter(viewModel::canAccessRecording)
        }
    }
    LaunchedEffect(state.pendingOpenRecordingId, allowed) {
        val pendingId = state.pendingOpenRecordingId ?: return@LaunchedEffect
        val match = allowed.firstOrNull { it.id == pendingId }
        if (match != null) {
            viewModel.consumePendingOpenRecordingId()
            playFromStart = false
            playing = match
        }
    }
    val activeRecordings = remember(allowed) { allowed.filter { it.status == Recording.ACTIVE } }
    val current = playing?.let { p -> allowed.firstOrNull { it.id == p.id } }
    val chasePlayReadyIds by produceState(
        initialValue = emptySet<String>(),
        key1 = activeRecordings,
        key2 = current != null,
        key3 = lifecycle,
    ) {
        if (activeRecordings.isEmpty() || current != null) {
            if (activeRecordings.isEmpty()) value = emptySet()
            return@produceState
        }
        val activeIds = activeRecordings.mapTo(HashSet(activeRecordings.size)) { it.id }
        val knownReady = HashSet<String>(value.filter { it in activeIds })
        value = knownReady.toSet()
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val pending = activeRecordings.filter { it.id !in knownReady }
                if (pending.isEmpty()) break
                val newlyReady = withContext(Dispatchers.IO) {
                    pending.filter { viewModel.canChasePlayRecording(it) }.map { it.id }
                }
                if (newlyReady.isNotEmpty()) {
                    knownReady.addAll(newlyReady)
                    value = knownReady.toSet()
                }
                if (pending.size == newlyReady.size) break
                val allNasOnly = pending.all { it.id in newlyReady || it.sourceId == Recording.NAS_SHARED_SOURCE_ID }
                delay(if (allNasOnly) 15_000L else 2_000L)
            }
        }
    }
    val focusRestore = rememberTvFocusRestoreScope()
    val anyModalOpen = picker || target != null || showAddRuleDialog || remove != null || removeRule != null
    com.dialbird.app.ui.RestoreFocusOnOverlayDismiss(
        overlayOpen = current != null,
        restoreTarget = if (lastPlayedId != null) playedCardFocus else null,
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
                    stringResource(R.string.recordings_new_recording),
                    selected = true,
                    enabled = state.visibleChannels.isNotEmpty(),
                    focusRequester = focusRestore.rememberRequester("new_rec"),
                ) {
                    focusRestore.mark("new_rec")
                    picker = true
                }
                if (smbConfigured) {
                    DialbirdActionPill(
                        label = stringResource(if (state.isSyncingNasLibrary) R.string.common_syncing else R.string.recordings_nas_sync_btn),
                        accentTint = DialbirdGold,
                        enabled = !state.isSyncingNasLibrary,
                    ) { viewModel.syncSharedNasDvrLibrary() }
                }
                if (hasDispatcharrSources && (state.dispatcharrDvrPrivilegesBySource.isNotEmpty() || state.dispatcharrRecordings.isNotEmpty())) {
                    DialbirdActionPill(
                        label = stringResource(if (state.isSyncingDispatcharrDvr) R.string.common_syncing else R.string.recordings_refresh_server),
                        accentTint = DialbirdGold,
                        enabled = !state.isSyncingDispatcharrDvr,
                    ) { viewModel.refreshDispatcharrDvr(silent = false) }
                }
            }
        }
        if (!state.parent.restricted) {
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
        }
        if (!canSchedule && Build.VERSION.SDK_INT >= 31 && allowed.any { it.status == Recording.SCHEDULED }) {
            item(key = "rec_alarm", contentType = "rec_alarm") {
                val alarmFallbackMsg = stringResource(R.string.recordings_alarm_settings_fallback)
                DialbirdInfoCard(
                    title = stringResource(R.string.recordings_alarm_card_title),
                    body = stringResource(R.string.recordings_alarm_card_body),
                    actionLabel = stringResource(R.string.recordings_open_android_settings),
                    onAction = {
                        runCatching { context.startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${context.packageName}"))) }
                            .onFailure { viewModel.showToast(alarmFallbackMsg) }
                    },
                )
            }
        }
        if (allowed.isEmpty() && state.dispatcharrRecordings.isEmpty()) item(key = "rec_empty", contentType = "rec_empty") {
            DialbirdInfoCard(stringResource(R.string.recordings_empty_title), stringResource(R.string.recordings_empty_body))
        }
        if (state.dispatcharrRecordings.isNotEmpty()) {
            item(key = "dsp_rec_hdr", contentType = "dsp_rec_hdr") {
                Text(
                    text = stringResource(R.string.recordings_dispatcharr_section_title),
                    color = DialbirdAccentText,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
            items(state.dispatcharrRecordings, key = { "dsp_${it.sourceId}_${it.id}" }, contentType = { "dsp_rec_card" }) { rec ->
                val priv = state.dispatcharrDvrPrivilegesBySource[rec.sourceId] ?: DispatcharrDvrPrivilege.UNKNOWN
                val canManage = priv == DispatcharrDvrPrivilege.MANAGE && !state.parent.restricted
                val statusLabel = stringResource(
                    when (rec.status) {
                        DispatcharrRecordingStatus.SCHEDULED -> R.string.recordings_status_scheduled
                        DispatcharrRecordingStatus.RECORDING -> R.string.recordings_status_recording
                        DispatcharrRecordingStatus.COMPLETED -> R.string.recordings_status_saved
                        DispatcharrRecordingStatus.FAILED -> R.string.recordings_status_failed
                        DispatcharrRecordingStatus.STOPPED -> R.string.recordings_status_stopped
                        DispatcharrRecordingStatus.UNKNOWN -> R.string.recordings_status_saved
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
                        DialbirdMetadataTag(text = stringResource(R.string.recordings_origin_dispatcharr), tint = DialbirdGold)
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
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if ((rec.status == DispatcharrRecordingStatus.COMPLETED || rec.status == DispatcharrRecordingStatus.RECORDING) &&
                            rec.fileUrl.isNotBlank()
                        ) {
                            DialbirdActionPill(label = stringResource(R.string.common_play), selected = true) {
                                scope.launch {
                                    val resolved = viewModel.resolveDispatcharrRecordingPlayback(rec)
                                    if (resolved != null) {
                                        playingServer = rec to resolved
                                    }
                                }
                            }
                        }
                        if (canManage && rec.status == DispatcharrRecordingStatus.RECORDING) {
                            DialbirdActionPill(
                                label = stringResource(R.string.player_stop_recording),
                                accentTint = DialbirdRose,
                            ) { viewModel.stopDispatcharrRecording(rec) }
                        } else if (canManage) {
                            DialbirdActionPill(
                                label = stringResource(
                                    if (rec.status == DispatcharrRecordingStatus.SCHEDULED) R.string.recordings_cancel_schedule
                                    else R.string.common_delete,
                                ),
                                accentTint = DialbirdRose,
                            ) { removeServer = rec }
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
                            stringResource(R.string.recordings_badge_chase_play)
                        } else {
                            displayStatus
                        },
                        tint = statusBadgeTint,
                    )
                    val originRes = when (item.origin) {
                        RecordingOrigin.SMB_NAS -> R.string.recordings_origin_smb_nas
                        RecordingOrigin.DISPATCHARR_SERVER -> R.string.recordings_origin_dispatcharr
                        RecordingOrigin.THIS_DEVICE -> R.string.recordings_origin_this_device
                    }
                    DialbirdMetadataTag(text = stringResource(originRes), tint = DialbirdAccentText)
                    if (!item.isSmbStored) {
                        val (storageRes, storageTint) = if (item.isExternalStorage) {
                            R.string.recordings_badge_external_saf to DialbirdAccentText
                        } else {
                            R.string.recordings_badge_internal to DialbirdTextMuted
                        }
                        DialbirdMetadataTag(text = stringResource(storageRes), tint = storageTint)
                    }
                    val adMarkerCount = remember(item.adMarkersJson) { CommercialSkipMarkers.decode(item.adMarkersJson).size }
                    if (adMarkerCount > 0) {
                        DialbirdMetadataTag(
                            text = stringResource(R.string.recordings_badge_ad_breaks, adMarkerCount),
                            tint = DialbirdAccentText,
                        )
                    }
                    if (item.failoverCount > 0) {
                        DialbirdMetadataTag(
                            text = stringResource(R.string.recordings_badge_failover),
                            tint = DialbirdLiveGreen,
                        )
                    }
                    item.originDevice?.takeIf { it.isNotBlank() }?.let { origin ->
                        DialbirdMetadataTag(
                            text = stringResource(R.string.recordings_badge_origin_device, origin),
                            tint = DialbirdTextMuted,
                        )
                    }
                }
                val paddingNote = buildList {
                    if (item.prePaddingMinutes > 0) add(stringResource(R.string.recordings_pre_pad_tag, item.prePaddingMinutes))
                    if (item.postPaddingMinutes > 0) add(stringResource(R.string.recordings_overtime_pad_tag, item.postPaddingMinutes))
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
                            stringResource(R.string.recordings_resume_at_of, posText, totalText)
                        } else {
                            stringResource(R.string.recordings_resume_at, posText)
                        }
                        Text(resumeText, color = DialbirdAccentText, style = TabularTextStyle, fontSize = 12.sp)
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val restoreReq = if (item.id == lastPlayedId) playedCardFocus else null
                    if (item.status == Recording.COMPLETE || item.status == Recording.PARTIAL) {
                        DialbirdActionPill(
                            label = stringResource(if (canResume) R.string.common_resume else R.string.common_play),
                            selected = true,
                            focusRequester = restoreReq,
                        ) {
                            lastPlayedId = item.id
                            playFromStart = false
                            playing = item
                        }
                        if (canResume) {
                            DialbirdActionPill(stringResource(R.string.player_start_over)) {
                                viewModel.clearWatchProgress(progressKey)
                                lastPlayedId = item.id
                                playFromStart = true
                                playing = item
                            }
                        }
                    } else if (item.status == Recording.ACTIVE) {
                        DialbirdActionPill(
                            label = stringResource(if (isChasePlayReady) R.string.recordings_play_chase_play else R.string.recordings_buffering),
                            selected = isChasePlayReady,
                            accentTint = if (isChasePlayReady) DialbirdLiveGreen else null,
                            focusRequester = restoreReq,
                            enabled = isChasePlayReady,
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
                        if (item.sourceId != Recording.NAS_SHARED_SOURCE_ID) {
                            DialbirdActionPill(stringResource(R.string.player_stop_recording), accentTint = DialbirdRose) { viewModel.stopRecording(item) }
                        }
                    } else {
                        val rmKey = "rm_${item.id}"
                        DialbirdActionPill(
                            stringResource(if (item.status == Recording.SCHEDULED) R.string.recordings_cancel_schedule else R.string.common_delete),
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
    if (showAddRuleDialog && !state.parent.restricted) {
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
    target?.takeIf { ch -> !state.parent.restricted || viewModel.isChannelAllowedByParental(ch) }
        ?.let { ch -> RecordDialog(ch, ch.title, null, null, zone, viewModel) { target = null } }
    // UI-P2-05: DialbirdConfirmDialog with explicit destructive labels and safe initial TV focus.
    remove?.let { item ->
        val isScheduled = item.status == Recording.SCHEDULED
        DialbirdConfirmDialog(
            title = stringResource(if (isScheduled) R.string.recordings_cancel_dialog_title else R.string.recordings_delete_dialog_title),
            body = item.title,
            confirmLabel = stringResource(if (isScheduled) R.string.recordings_cancel_schedule else R.string.common_delete),
            cancelLabel = stringResource(R.string.recordings_keep),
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
            stringResource(R.string.recordings_delete_nas_mismatch_body)
        } else {
            val storageName = when (pending.storageLabel) {
                "SMB" -> stringResource(R.string.recordings_badge_nas_smb)
                "SAF" -> stringResource(R.string.recordings_badge_external_saf)
                else -> stringResource(R.string.recordings_badge_internal)
            }
            stringResource(R.string.recordings_delete_storage_failed_body, storageName)
        }
        DialbirdConfirmDialog(
            title = stringResource(R.string.recordings_delete_storage_failed_title),
            body = bodyText,
            confirmLabel = stringResource(R.string.recordings_remove_list_only),
            cancelLabel = stringResource(R.string.recordings_keep),
            destructive = true,
            onConfirm = { viewModel.confirmForceRemoveRecordingFromList() },
            onDismiss = { viewModel.dismissForceRemoveRecording() },
        )
    }
    removeRule?.takeIf { !state.parent.restricted }?.let { rule ->
        DialbirdConfirmDialog(
            title = stringResource(R.string.recordings_delete_rule_title),
            body = stringResource(R.string.recordings_delete_rule_body, rule.label),
            confirmLabel = stringResource(R.string.common_delete),
            cancelLabel = stringResource(R.string.common_cancel),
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
            title = stringResource(if (isScheduled) R.string.recordings_cancel_dialog_title else R.string.recordings_delete_dialog_title),
            body = serverRec.title.ifBlank { serverRec.channelName },
            confirmLabel = stringResource(if (isScheduled) R.string.recordings_cancel_schedule else R.string.common_delete),
            cancelLabel = stringResource(R.string.recordings_keep),
            destructive = true,
            onConfirm = {
                viewModel.deleteDispatcharrRecording(serverRec)
                removeServer = null
            },
            onDismiss = { removeServer = null },
        )
    }
    playingServer?.let { (serverRec, resolved) ->
        val (uri, headers, originBase) = resolved
        val syntheticItem = remember(serverRec) {
            Recording(
                id = "00000000-0000-0000-0000-${serverRec.id.toString().padStart(12, '0').takeLast(12)}",
                channelId = "",
                sourceId = serverRec.sourceId,
                channelTitle = serverRec.channelName,
                groupKey = "",
                feedKey = "",
                title = serverRec.title.ifBlank { serverRec.channelName },
                startMs = serverRec.startEpochSec * 1000L,
                endMs = serverRec.endEpochSec * 1000L,
                status = if (serverRec.status == DispatcharrRecordingStatus.RECORDING) Recording.ACTIVE else Recording.COMPLETE,
            )
        }
        Dialog(
            onDismissRequest = { playingServer = null },
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        ) {
            SavedPlayer(
                item = syntheticItem,
                viewModel = viewModel,
                startFromBeginning = false,
                overrideUris = listOf(uri),
                httpHeaders = headers,
                allowedHttpOriginBaseUrl = originBase,
                onClose = { playingServer = null },
            )
        }
    }
    if (current != null) {
        Dialog(
            onDismissRequest = { playing = null; playFromStart = false },
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        ) {
            SavedPlayer(
                item = current,
                viewModel = viewModel,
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
        title = stringResource(R.string.recordings_choose_channel),
        onDismissRequest = onDismiss,
        maxWidth = 520.dp,
        initialFocusRequester = pickerInitialFocus,
    ) {
        ClubhouseTextField(
            value = search,
            onValueChange = { search = it },
            label = { Text(stringResource(R.string.recordings_search_channels)) },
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
                text = stringResource(R.string.recordings_auto_dvr_title, rules.size),
                color = DialbirdWhite,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = stringResource(R.string.recordings_auto_dvr_subtitle),
                color = DialbirdTextMuted,
                fontSize = 13.sp,
            )
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            DialbirdActionPill(
                label = stringResource(R.string.recordings_auto_dvr_my_teams),
                selected = true,
                accentTint = DialbirdGold,
                enabled = hasFavoriteTeams,
                onClick = onAutoRecordMyTeams,
            )
            DialbirdActionPill(
                label = stringResource(R.string.recordings_auto_dvr_add_rule),
                focusRequester = addRuleFocusRequester,
                onClick = onAddRule,
            )
        }
        if (rules.isEmpty()) {
            Text(
                text = stringResource(R.string.recordings_auto_dvr_empty),
                color = DialbirdTextSubtle,
                fontSize = 12.sp,
            )
        } else {
            Box(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                rules.forEach { rule ->
                    val typeLabelRes = when (AutoDvrRuleTypes.normalize(rule.ruleType)) {
                        AutoDvrRuleTypes.TEAM -> R.string.recordings_auto_dvr_type_team
                        AutoDvrRuleTypes.CHANNEL_SHOW -> R.string.recordings_auto_dvr_type_channel_show
                        else -> R.string.recordings_auto_dvr_type_keyword
                    }
                    val channelTitle = rule.channelId?.let { channelsById[it]?.title }
                    val padSummary = buildList {
                        if (rule.prePaddingMinutes > 0) add(stringResource(R.string.recordings_pre_pad_tag, rule.prePaddingMinutes))
                        if (rule.postPaddingMinutes > 0) add(stringResource(R.string.recordings_overtime_pad_tag, rule.postPaddingMinutes))
                    }.joinToString(" / ")
                    val metaText = buildList {
                        if (!rule.matchQuery.equals(rule.label, ignoreCase = true)) add(rule.matchQuery)
                        if (!channelTitle.isNullOrBlank()) add(channelTitle)
                        if (padSummary.isNotEmpty()) add(padSummary)
                    }.joinToString(" · ")
                    val toggleDesc = stringResource(R.string.a11y_enable_auto_dvr_rule, rule.label)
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
                                    label = stringResource(R.string.common_delete),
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

    val errQuery = stringResource(R.string.recordings_auto_dvr_err_query)
    val errChannel = stringResource(R.string.recordings_auto_dvr_err_channel)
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
            if (pickingChannel) R.string.recordings_choose_channel else R.string.recordings_auto_dvr_dialog_title,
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
                    DialbirdActionPill(stringResource(R.string.common_back)) { pickingChannel = false }
                }
            }
        } else {
            {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    DialbirdActionPill(stringResource(R.string.common_cancel), onClick = onDismiss)
                    DialbirdActionPill(
                        label = stringResource(R.string.recordings_auto_dvr_save_rule),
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
                label = { Text(stringResource(R.string.recordings_search_channels)) },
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
                    Text(stringResource(R.string.recordings_auto_dvr_type_label), color = DialbirdTextMuted, fontSize = 12.sp)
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
                    AutoDvrRuleTypes.TEAM -> R.string.recordings_auto_dvr_query_team
                    AutoDvrRuleTypes.CHANNEL_SHOW -> R.string.recordings_auto_dvr_query_show
                    else -> R.string.recordings_auto_dvr_query_keyword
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
                    label = { Text(stringResource(R.string.recordings_auto_dvr_label_field)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                if (ruleType == AutoDvrRuleTypes.CHANNEL_SHOW) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = selectedChannel?.let {
                                stringResource(R.string.recordings_auto_dvr_selected_channel, it.title)
                            } ?: stringResource(R.string.recordings_auto_dvr_no_channel),
                            color = if (selectedChannel != null) DialbirdAccentText else DialbirdTextMuted,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        DialbirdActionPill(
                            label = stringResource(R.string.recordings_choose_channel),
                            selected = selectedChannel == null,
                            accentTint = DialbirdGold,
                            enabled = channels.isNotEmpty(),
                        ) {
                            pickingChannel = true
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.recordings_pre_padding_label), color = DialbirdTextMuted, fontSize = 12.sp)
                    FlowRow(
                        modifier = Modifier.selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        DvrPaddingPolicy.PRE_OPTIONS_MIN.forEach { mins ->
                            DialbirdActionPill(
                                label = stringResource(R.string.common_minutes_label, mins),
                                selected = prePad == mins,
                                selectable = true,
                                accentTint = DialbirdGold,
                            ) { prePad = mins }
                        }
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.recordings_post_padding_label), color = DialbirdTextMuted, fontSize = 12.sp)
                    FlowRow(
                        modifier = Modifier.selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        DvrPaddingPolicy.POST_OPTIONS_MIN.forEach { mins ->
                            DialbirdActionPill(
                                label = stringResource(R.string.common_minutes_plus_label, mins),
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private fun SavedPlayer(
    item: Recording,
    viewModel: MainViewModel,
    startFromBeginning: Boolean = false,
    overrideUris: List<Uri>? = null,
    httpHeaders: Map<String, String> = emptyMap(),
    allowedHttpOriginBaseUrl: String? = null,
    onClose: () -> Unit,
) {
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
    val prefs by prefsFlow.collectAsStateWithLifecycle(initialValue = initialPrefs)
    val playbackPalette = if (prefs.isTvDevice) HybridTvOledPalette else com.dialbird.app.ui.theme.BroadcastOledDarkPalette
    val urisState by produceState<List<Uri>?>(initialValue = overrideUris, key1 = item.id, key2 = item.safDocumentUri, key3 = item.smbRelativePath to overrideUris) {
        if (overrideUris != null) {
            value = overrideUris
        } else {
            value = withContext(Dispatchers.IO) { viewModel.resolveRecordingPlaybackUris(item) }
        }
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
                    Text(stringResource(R.string.recordings_opening), color = Color(0xFFE6E3DA), fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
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
            val safeX = if (prefs.isTvDevice) com.dialbird.app.ui.PlayQualityPolicies.tvOverscanHorizontalDp(maxWidth.value, immersive = false).dp else 20.dp
            val safeY = if (prefs.isTvDevice) com.dialbird.app.ui.PlayQualityPolicies.tvOverscanVerticalDp(maxHeight.value, immersive = false).dp else 20.dp
            Box(Modifier.windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = safeX, vertical = safeY)) {
                DialbirdInfoCard(
                    title = stringResource(R.string.recordings_unavailable_title),
                    body = stringResource(R.string.recordings_unavailable_body),
                    actionLabel = stringResource(R.string.common_back),
                    onAction = onClose,
                    actionFocusRequester = unavailableBackFocus,
                )
            }
        }
        return
    }
    val adMarkers = remember(item.adMarkersJson) { CommercialSkipMarkers.decode(item.adMarkersJson) }
    var activeAdBreak by remember(uris) { mutableStateOf<AdBreakMarker?>(null) }
    val skippedBreakStarts = remember(uris) { mutableStateListOf<Long>() }
    val adSkippedMsg = stringResource(R.string.recordings_ad_skipped)
    val initialProgress = remember(item.id, startFromBeginning) {
        if (startFromBeginning) null else viewModel.getSavedWatchProgress("recording", item.id)
    }
    val multipartTimeline = remember(uris) { MultipartTimeline(uris.size) }
    var trackedUris by remember(uris) { mutableStateOf(uris) }
    LaunchedEffect(uris) {
        withContext(Dispatchers.IO) { multipartTimeline.prefillFromUris(uris) }
    }
    val isGrowingState = rememberUpdatedState(item.status == Recording.ACTIVE)
    val savedLifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(item.id, item.status, item.sourceId, savedLifecycle) {
        if (item.status == Recording.ACTIVE && item.sourceId == Recording.NAS_SHARED_SOURCE_ID) {
            savedLifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    delay(20_000L)
                    viewModel.syncSharedNasDvrLibrary(silent = true)
                }
            }
        }
    }
    var playbackError by remember(uris) { mutableStateOf(false) }
    var keepScreenOn by remember(uris) { mutableStateOf(true) }
    var playbackSpeed by remember(uris) { mutableFloatStateOf(1.0f) }
    var showSpeedPicker by remember(uris) { mutableStateOf(false) }
    var topBarFocused by remember(uris) { mutableStateOf(false) }
    var playerViewRef by remember(uris) { mutableStateOf<PlayerView?>(null) }
    var completed by remember(uris) { mutableStateOf(false) }
    val player = remember(uris, httpHeaders, allowedHttpOriginBaseUrl) {
        viewModel.createSavedRecordingPlayer(
            channelId = item.channelId.ifBlank { null },
            smbRelativePath = item.smbRelativePath,
            expectedTargetId = item.smbTargetId,
            isGrowingProvider = { isGrowingState.value },
            httpHeaders = httpHeaders,
            allowedHttpOriginBaseUrl = allowedHttpOriginBaseUrl,
        )
    }
    // Follow newly rotated progressive capture parts (e.g., stream-1.ts) dynamically during live chase-play.
    LaunchedEffect(player, item.id, item.status, overrideUris) {
        if (overrideUris != null || item.status != Recording.ACTIVE) return@LaunchedEffect
        while (isGrowingState.value) {
            delay(4_000L)
            val refreshed = withContext(Dispatchers.IO) { viewModel.resolveRecordingPlaybackUris(item) }
            if (refreshed.size > trackedUris.size) {
                val added = refreshed.subList(trackedUris.size, refreshed.size)
                multipartTimeline.expandTo(refreshed.size)
                withContext(Dispatchers.IO) { multipartTimeline.prefillFromUris(refreshed) }
                added.forEach { newUri -> player.addMediaItem(MediaItem.fromUri(newUri)) }
                trackedUris = refreshed
            }
        }
    }

    fun seekToCumulativeMs(targetCumMs: Long) {
        multipartTimeline.syncFromTimeline(player.currentTimeline)
        val resolved = multipartTimeline.resolvePartAndOffset(targetCumMs) ?: return
        player.seekTo(resolved.first, resolved.second)
    }

    fun persistProgressNow() {
        if (completed || overrideUris != null) return
        multipartTimeline.syncFromTimeline(player.currentTimeline)
        val partCount = maxOf(1, trackedUris.size)
        val partIdx = player.currentMediaItemIndex.coerceIn(0, partCount - 1)
        val partPos = player.currentPosition.coerceAtLeast(0L)
        val partDur = player.duration.takeIf { it > 0L } ?: 0L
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
            )
        }
    }

    DisposableEffect(player, uris) {
        viewModel.setSavedRecordingOpen(true)
        val playerListener = object : Player.Listener {
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                playbackError = true
                keepScreenOn = false
            }
            override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
                multipartTimeline.syncFromTimeline(timeline)
            }
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                multipartTimeline.syncFromTimeline(player.currentTimeline)
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                keepScreenOn = isPlaying
                if (isPlaying) completed = false
                if (!isPlaying) persistProgressNow()
            }
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED && !isGrowingState.value) {
                    completed = true
                    viewModel.clearWatchProgress(PlaybackProgressEntity.buildKey("recording", item.id))
                }
            }
        }
        player.addListener(playerListener)
        val mediaItems = uris.map { MediaItem.fromUri(it) }
        val startPart = (initialProgress?.partIndex ?: 0).coerceIn(0, (mediaItems.size - 1).coerceAtLeast(0))
        val startPos = when {
            initialProgress == null -> 0L
            initialProgress.partPositionMs > 0L || initialProgress.partIndex > 0 -> initialProgress.partPositionMs.coerceAtLeast(0L)
            else -> initialProgress.positionMs.coerceAtLeast(0L)
        }
        if (startPart > 0 || startPos > 0L) {
            player.setMediaItems(mediaItems, startPart, startPos)
        } else {
            player.setMediaItems(mediaItems)
        }
        player.setPlaybackSpeed(playbackSpeed)
        player.prepare()
        player.playWhenReady = true
        onDispose {
            persistProgressNow()
            player.removeListener(playerListener)
            player.release()
            viewModel.setSavedRecordingOpen(false)
        }
    }
    LaunchedEffect(player, playbackSpeed) {
        runCatching { player.setPlaybackSpeed(playbackSpeed) }
    }
    // UI-P0-10: Pause PlayerView auto-hide while TV/keyboard focus is on the Compose top bar or speed picker.
    LaunchedEffect(playerViewRef, topBarFocused, showSpeedPicker) {
        playerViewRef?.let { pv ->
            pv.controllerShowTimeoutMs = if (topBarFocused || showSpeedPicker) 0 else 4_000
            if (topBarFocused || showSpeedPicker) {
                pv.showController()
            }
        }
    }
    LaunchedEffect(player, item.id) {
        while (true) {
            delay(5_000L)
            if (player.isPlaying) {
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
            if (player.isPlaying) {
                multipartTimeline.syncFromTimeline(player.currentTimeline)
                val partIdx = player.currentMediaItemIndex.coerceIn(0, (trackedUris.size - 1).coerceAtLeast(0))
                val cumPos = multipartTimeline.cumulativePositionMsOrNull(partIdx, player.currentPosition.coerceAtLeast(0L))
                if (cumPos == null) {
                    activeAdBreak = null
                } else {
                    val match = CommercialSkipMarkers.findActiveBreak(adMarkers, cumPos)
                    if (match != null && prefs.commercialSkipMode == CommercialSkipMode.AUTO_SKIP && match.startMs !in skippedBreakStarts) {
                        val target = multipartTimeline.resolvePartAndOffset(match.endMs)
                        if (target != null) {
                            skippedBreakStarts.add(match.startMs)
                            player.seekTo(target.first, target.second)
                            viewModel.showToast(adSkippedMsg)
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
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(player, lifecycle) {
        val listener = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                persistProgressNow()
                player.pause()
            }
        }
        lifecycle.addObserver(listener)
        onDispose { lifecycle.removeObserver(listener) }
    }
    var controlsVisible by remember(uris) { mutableStateOf(true) }
    val skipAdFocus = remember { FocusRequester() }
    val speedToggleFocus = remember { FocusRequester() }
    val errorBackFocus = remember { FocusRequester() }
    fun handleSavedPlayerBack() {
        when {
            showSpeedPicker -> showSpeedPicker = false
            prefs.isTvDevice && (topBarFocused || controlsVisible) && !playbackError -> {
                topBarFocused = false
                controlsVisible = false
                playerViewRef?.hideController()
                playerViewRef?.requestFocus()
            }
            else -> onClose()
        }
    }
    BackHandler {
        handleSavedPlayerBack()
    }
    val window = (LocalView.current.parent as? DialogWindowProvider)?.window
    val parentalUnlocked = prefs.parentalUnlocked
    DisposableEffect(window) {
        window?.let {
            WindowCompat.getInsetsController(it, it.decorView).apply {
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(WindowInsetsCompat.Type.systemBars())
            }
        }
        onDispose {
            window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        }
    }
    LaunchedEffect(window, parentalUnlocked) {
        if (parentalUnlocked) {
            window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            withFrameNanos { }
            window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        }
    }
    LaunchedEffect(window, keepScreenOn, playbackError) {
        if (keepScreenOn && !playbackError) {
            window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }
    com.dialbird.app.ui.RestoreFocusOnOverlayDismiss(
        overlayOpen = showSpeedPicker,
        restoreTarget = speedToggleFocus,
        enabled = prefs.isTvDevice && !playbackError,
    )
    val hadAdBreak = remember(uris) { BooleanArray(1) }
    LaunchedEffect(activeAdBreak != null, prefs.isTvDevice) {
        val hasAd = activeAdBreak != null
        if (hadAdBreak[0] && !hasAd && prefs.isTvDevice && !topBarFocused && !playbackError) {
            withFrameNanos { }
            playerViewRef?.requestFocus()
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
    val appliedControllerPad = remember(uris) { IntArray(3) { -1 } }
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onPreviewKeyEvent { ev ->
                val native = ev.nativeKeyEvent
                val ad = activeAdBreak
                if (ad != null && native.action == KeyEvent.ACTION_DOWN && native.repeatCount == 0 &&
                    (native.keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD || (isConfirmKey(native.keyCode) && !controlsVisible))
                ) {
                    if (ad.startMs !in skippedBreakStarts) skippedBreakStarts.add(ad.startMs)
                    seekToCumulativeMs(ad.endMs)
                    activeAdBreak = null
                    viewModel.showToast(adSkippedMsg)
                    return@onPreviewKeyEvent true
                }
                when (native.keyCode) {
                    KeyEvent.KEYCODE_ESCAPE -> {
                        if (native.action == KeyEvent.ACTION_UP && !native.isCanceled) {
                            handleSavedPlayerBack()
                        }
                        true
                    }
                    KeyEvent.KEYCODE_SPACE -> {
                        if (native.action == KeyEvent.ACTION_UP && !native.isCanceled && !playbackError) {
                            player.playWhenReady = !player.playWhenReady
                        }
                        true
                    }
                    else -> false
                }
            },
    ) {
        val tvSafeX = if (prefs.isTvDevice) com.dialbird.app.ui.PlayQualityPolicies.tvOverscanHorizontalDp(maxWidth.value, immersive = false).dp else 0.dp
        val tvSafeY = if (prefs.isTvDevice) com.dialbird.app.ui.PlayQualityPolicies.tvOverscanVerticalDp(maxHeight.value, immersive = false).dp else 0.dp
        val density = LocalDensity.current
        val layoutDir = LocalLayoutDirection.current
        val safeDrawingInsets = WindowInsets.safeDrawing
        val controllerPadLeftPx = if (prefs.isTvDevice) with(density) { tvSafeX.roundToPx() } else safeDrawingInsets.getLeft(density, layoutDir)
        val controllerPadRightPx = if (prefs.isTvDevice) with(density) { tvSafeX.roundToPx() } else safeDrawingInsets.getRight(density, layoutDir)
        val controllerPadBottomPx = if (prefs.isTvDevice) with(density) { tvSafeY.roundToPx() } else safeDrawingInsets.getBottom(density)
        val tvCapsuleWidth = if (prefs.isTvDevice) with(density) {
            (maxWidth - tvSafeX * 2).coerceIn(0.dp, HybridTvPlaybackCapsuleWidth).roundToPx()
        } else 0
        if (playbackError) {
            Box(
                Modifier
                    .align(Alignment.Center)
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(horizontal = maxOf(24.dp, tvSafeX), vertical = maxOf(24.dp, tvSafeY))
                    .widthIn(max = 560.dp),
            ) {
                DialbirdInfoCard(
                    title = stringResource(R.string.recordings_decode_error_title),
                    body = stringResource(R.string.recordings_decode_error_body),
                    actionLabel = stringResource(R.string.common_back),
                    onAction = onClose,
                    actionFocusRequester = errorBackFocus,
                )
            }
        } else {
            AndroidView(
                factory = {
                    PlayerView(it).apply {
                        this.player = player
                        setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
                        setShowFastForwardButton(true)
                        setShowRewindButton(true)
                        setShowNextButton(trackedUris.size > 1)
                        setShowPreviousButton(trackedUris.size > 1)
                        setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { visibility ->
                            val visible = visibility == android.view.View.VISIBLE
                            if (!visible && (topBarFocused || showSpeedPicker)) {
                                showController()
                            } else {
                                controlsVisible = visible
                                if (!visible) showSpeedPicker = false
                            }
                        })
                        findViewById<android.view.View>(androidx.media3.ui.R.id.exo_controller)?.setPadding(
                            controllerPadLeftPx,
                            0,
                            controllerPadRightPx,
                            controllerPadBottomPx,
                        )
                        appliedControllerPad[0] = controllerPadLeftPx
                        appliedControllerPad[1] = controllerPadRightPx
                        appliedControllerPad[2] = controllerPadBottomPx
                        isFocusable = true
                        requestFocus()
                        showController()
                        playerViewRef = this
                    }
                },
                modifier = Modifier.fillMaxSize(),
                onRelease = {
                    it.player = null
                    if (playerViewRef === it) playerViewRef = null
                },
                update = {
                    if (it.player !== player) {
                        it.player = player
                    }
                    it.setShowNextButton(trackedUris.size > 1)
                    it.setShowPreviousButton(trackedUris.size > 1)
                    if (appliedControllerPad[0] != controllerPadLeftPx ||
                        appliedControllerPad[1] != controllerPadRightPx ||
                        appliedControllerPad[2] != controllerPadBottomPx
                    ) {
                        it.findViewById<android.view.View>(androidx.media3.ui.R.id.exo_controller)?.setPadding(
                            controllerPadLeftPx,
                            0,
                            controllerPadRightPx,
                            controllerPadBottomPx,
                        )
                        appliedControllerPad[0] = controllerPadLeftPx
                        appliedControllerPad[1] = controllerPadRightPx
                        appliedControllerPad[2] = controllerPadBottomPx
                    }
                    if (tvCapsuleWidth > 0) it.styleTvRecordingTransport(tvCapsuleWidth)
                    if (playerViewRef !== it) playerViewRef = it
                },
            )
            if (controlsVisible || topBarFocused || showSpeedPicker) {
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
                                DialbirdMetadataTag(stringResource(R.string.recordings_badge_chase_play), tint = DialbirdLiveGreen)
                            }
                            DialbirdActionPill(stringResource(R.string.common_close), onClick = onClose)
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            DialbirdActionPill(stringResource(R.string.player_start_over)) {
                                completed = false
                                viewModel.clearWatchProgress(PlaybackProgressEntity.buildKey("recording", item.id))
                                player.seekTo(0, 0L)
                                player.playWhenReady = true
                            }
                            val jumpSec = prefs.commercialJumpSec
                            val jumpLabel = if (jumpSec < 60) {
                                stringResource(R.string.recordings_ad_jump_sec, jumpSec)
                            } else {
                                stringResource(R.string.recordings_ad_jump_min, jumpSec / 60)
                            }
                            DialbirdActionPill(
                                label = jumpLabel,
                                accentTint = DialbirdGold,
                            ) {
                                multipartTimeline.syncFromTimeline(player.currentTimeline)
                                val partIdx = player.currentMediaItemIndex.coerceIn(0, (trackedUris.size - 1).coerceAtLeast(0))
                                val partDur = player.duration.takeIf { it > 0L } ?: 0L
                                if (partDur > 0L) multipartTimeline.updatePartDuration(partIdx, partDur)
                                val (targetPart, targetOffset) = multipartTimeline.resolveRelativeJump(
                                    currentPartIndex = partIdx,
                                    currentPartPosMs = player.currentPosition.coerceAtLeast(0L),
                                    deltaMs = jumpSec * 1_000L,
                                )
                                player.seekTo(targetPart, targetOffset)
                            }
                            DialbirdActionPill(
                                label = formatSpeedLabel(playbackSpeed),
                                selected = playbackSpeed != 1.0f || showSpeedPicker,
                                accentTint = DialbirdGold,
                                focusRequester = speedToggleFocus,
                            ) { showSpeedPicker = !showSpeedPicker }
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
                                    }
                                }
                            }
                        }
                    }
                }
            }
            activeAdBreak?.let { adBreak ->
                CompositionLocalProvider(
                    LocalDialbirdColors provides playbackPalette,
                    LocalVideoOverlaySurface provides true,
                ) {
                    val skipBottomOffset = if (controlsVisible) 112.dp else 36.dp
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .windowInsetsPadding(WindowInsets.safeDrawing)
                            .padding(end = 24.dp + tvSafeX, bottom = skipBottomOffset + tvSafeY),
                    ) {
                        DialbirdActionPill(
                            label = stringResource(R.string.recordings_skip_commercial_btn),
                            selected = true,
                            accentTint = DialbirdGold,
                            focusRequester = skipAdFocus,
                        ) {
                            if (adBreak.startMs !in skippedBreakStarts) skippedBreakStarts.add(adBreak.startMs)
                            seekToCumulativeMs(adBreak.endMs)
                            activeAdBreak = null
                            viewModel.showToast(adSkippedMsg)
                        }
                    }
                }
            }
        }
    }
}

/** Keep Media3's click, key, and scrub handling while centering its TV transport controls. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private fun PlayerView.styleTvRecordingTransport(widthPx: Int) {
    val bottomBar = findViewById<View>(androidx.media3.ui.R.id.exo_bottom_bar) ?: return
    val bottomParams = bottomBar.layoutParams as? FrameLayout.LayoutParams ?: return
    if (bottomParams.width == widthPx) return
    val density = resources.displayMetrics.density
    val palette = HybridTvOledPalette
    bottomBar.layoutParams = bottomParams.apply {
        width = widthPx
        gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
    }
    bottomBar.background = GradientDrawable().apply {
        cornerRadius = HybridTvPlaybackCapsuleRadius.value * density
        setColor(palette.overlayCard.toArgb())
        setStroke(density.toInt().coerceAtLeast(1), palette.overlayBorder.toArgb())
    }
    val timeBar = findViewById<DefaultTimeBar>(androidx.media3.ui.R.id.exo_progress)
    val timeParams = timeBar?.layoutParams as? FrameLayout.LayoutParams
    if (timeBar != null && timeParams != null) {
        timeBar.layoutParams = timeParams.apply {
            width = (widthPx - (24 * density).toInt()).coerceAtLeast(1)
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        }
        timeBar.setPlayedColor(palette.accent.toArgb())
        timeBar.setScrubberColor(palette.accent.toArgb())
    }
    if (widthPx >= 560 * density) {
        val transport = findViewById<View>(androidx.media3.ui.R.id.exo_center_controls)
        val transportParams = transport?.layoutParams as? FrameLayout.LayoutParams
        if (transport != null && transportParams != null) {
            transport.setPadding(0, 0, 0, 0)
            transport.layoutParams = transportParams.apply {
                height = bottomParams.height
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            }
        }
    }
}
