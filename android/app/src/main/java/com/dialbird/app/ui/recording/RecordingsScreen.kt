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
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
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
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.ui.PlayerView
import androidx.compose.ui.res.stringResource
import com.dialbird.app.MainUiState
import com.dialbird.app.MainViewModel
import com.dialbird.app.R
import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.DvrPaddingPolicy
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.recording.AdBreakMarker
import com.dialbird.app.recording.AutoDvrRuleTypes
import com.dialbird.app.recording.CommercialSkipMarkers
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingScheduler
import com.dialbird.app.ui.AdaptiveDialog
import com.dialbird.app.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDateTime
import java.util.Locale
import java.util.TimeZone

private val RECORDING_SPEED_OPTIONS = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)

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
    val uiState by viewModel.uiState.collectAsState()
    val activeLocale = rememberActiveDialbirdLocale()
    val isTv = uiState.isTvDevice
    val use24Hour = uiState.use24HourTime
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
    var exact by remember { mutableStateOf(RecordingScheduler.hasExactAccess(ctx)) }
    val grant = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        exact = RecordingScheduler.hasExactAccess(ctx)
    }
    val notify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val first = remember { FocusRequester() }
    val primary = remember { FocusRequester() }
    val firstStepperFocus = remember { FocusRequester() }
    AdaptiveDialog(onDismissRequest = { if (!busy) onDismiss() }, maxWidth = 560.dp) {
        CompositionLocalProvider(LocalVideoOverlaySurface provides false) {
            Column(Modifier.fillMaxWidth().background(PlexCardSurface, RoundedCornerShape(14.dp)).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(if (timed) R.string.guide_schedule_recording else R.string.recordings_dialog_record_live), color = PlexWhite, fontWeight = FontWeight.Bold)
                    Text(channel.title, color = PlexAccentText)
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
                        Text("$startLbl – $endLbl · ${zone.id}", color = PlexTextMuted)
                    } else {
                        val nowLaterDownMod = if (isTv && timed) {
                            Modifier.focusProperties { down = firstStepperFocus }
                        } else {
                            Modifier
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            PlexActionPill(stringResource(R.string.common_now), selected = !timed, modifier = nowLaterDownMod) { timed = false }
                            PlexActionPill(stringResource(R.string.recordings_dialog_later), selected = timed, modifier = nowLaterDownMod) {
                                timed = true
                                val now = System.currentTimeMillis()
                                if (startMs <= now) {
                                    startMs = snapUpToNextFiveMinutes(now + 3_600_000L)
                                }
                            }
                        }
                        if (timed) {
                            val zoneId = zone.toZoneId()
                            val selectedZoned = Instant.ofEpochMilli(startMs).atZone(zoneId)
                            val dateLabel = LocaleFormatters.formatDayDate(startMs, zoneId, activeLocale)
                            val timeWithZoneLabel = formatEpochMsInZone(startMs, zone, use24Hour, activeLocale)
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
                            if (isTv) {
                                Text(
                                    "$dateLabel · $timeWithZoneLabel",
                                    color = PlexWhite,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    PlexActionPill(stringResource(R.string.recordings_step_minus_1d), focusRequester = firstStepperFocus) {
                                        startMs = selectedZoned.minusDays(1).withSecond(0).withNano(0).toInstant().toEpochMilli()
                                        error = null
                                    }
                                    PlexActionPill(stringResource(R.string.recordings_step_plus_1d)) {
                                        startMs = selectedZoned.plusDays(1).withSecond(0).withNano(0).toInstant().toEpochMilli()
                                        error = null
                                    }
                                    PlexActionPill(stringResource(R.string.recordings_step_minus_1h)) {
                                        startMs = selectedZoned.minusHours(1).withSecond(0).withNano(0).toInstant().toEpochMilli()
                                        error = null
                                    }
                                    PlexActionPill(stringResource(R.string.recordings_step_plus_1h)) {
                                        startMs = selectedZoned.plusHours(1).withSecond(0).withNano(0).toInstant().toEpochMilli()
                                        error = null
                                    }
                                    PlexActionPill(stringResource(R.string.recordings_step_minus_15m)) {
                                        startMs = selectedZoned.minusMinutes(15).withSecond(0).withNano(0).toInstant().toEpochMilli()
                                        error = null
                                    }
                                    PlexActionPill(stringResource(R.string.recordings_step_plus_15m)) {
                                        startMs = selectedZoned.plusMinutes(15).withSecond(0).withNano(0).toInstant().toEpochMilli()
                                        error = null
                                    }
                                    PlexActionPill(stringResource(R.string.recordings_step_minus_5m)) {
                                        startMs = selectedZoned.minusMinutes(5).withSecond(0).withNano(0).toInstant().toEpochMilli()
                                        error = null
                                    }
                                    PlexActionPill(stringResource(R.string.recordings_step_plus_5m)) {
                                        startMs = selectedZoned.plusMinutes(5).withSecond(0).withNano(0).toInstant().toEpochMilli()
                                        error = null
                                    }
                                }
                            } else {
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    PlexActionPill(dateLabel) {
                                        android.app.DatePickerDialog(ctx, { _, y, m, d ->
                                            startMs = resolveLocalPicker(selectedZoned.toLocalDateTime().with(java.time.LocalDate.of(y, m + 1, d)))
                                            error = null
                                        }, selectedZoned.year, selectedZoned.monthValue - 1, selectedZoned.dayOfMonth).show()
                                    }
                                    PlexActionPill(timeWithZoneLabel) {
                                        android.app.TimePickerDialog(ctx, { _, h, m ->
                                            startMs = resolveLocalPicker(selectedZoned.toLocalDateTime().withHour(h).withMinute(m))
                                            error = null
                                        }, selectedZoned.hour, selectedZoned.minute, use24Hour).show()
                                    }
                                }
                                Text(stringResource(R.string.recordings_local_time_zone, zone.id), color = PlexTextMuted)
                            }
                        }
                        ClubhouseTextField(
                            value = minutes,
                            onValueChange = { if (it.length <= 4 && it.all(Char::isDigit)) minutes = it },
                            label = { Text(stringResource(R.string.recordings_duration_minutes)) },
                            singleLine = true,
                            forceLtr = true,
                            modifier = Modifier.fillMaxWidth(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        )
                    }
                    if (timed || fromGuide) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(stringResource(R.string.recordings_pre_padding_label), color = PlexTextMuted, fontSize = 12.sp)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                DvrPaddingPolicy.PRE_OPTIONS_MIN.forEach { mins ->
                                    val lbl = stringResource(R.string.common_minutes_label, mins)
                                    PlexActionPill(lbl, selected = prePaddingMin == mins, accentTint = PlexGold) {
                                        prePaddingMin = mins
                                    }
                                }
                            }
                        }
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(stringResource(R.string.recordings_post_padding_label), color = PlexTextMuted, fontSize = 12.sp)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            DvrPaddingPolicy.POST_OPTIONS_MIN.forEach { mins ->
                                val lbl = stringResource(R.string.common_minutes_plus_label, mins)
                                PlexActionPill(lbl, selected = postPaddingMin == mins, accentTint = PlexGold) {
                                    postPaddingMin = mins
                                }
                            }
                        }
                    }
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
                    if (confirmPreemption) Text(stringResource(R.string.recordings_preemption_warning, channel.title), color = PlexAccentText)
                    else Text(storageSummary, color = PlexTextMuted)
                    if (Build.VERSION.SDK_INT >= 35)
                        Text(stringResource(R.string.recordings_android15_limit_note), color = PlexTextMuted)
                    val alarmSettingsFallback = stringResource(R.string.recordings_alarm_settings_fallback)
                    if (timed && !exact && Build.VERSION.SDK_INT >= 31) {
                        Text(stringResource(R.string.recordings_alarm_permission_prompt), color = PlexTextMuted)
                        PlexActionPill(stringResource(R.string.recordings_allow_scheduled)) {
                            runCatching { grant.launch(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${ctx.packageName}"))) }
                                .onFailure { error = alarmSettingsFallback }
                        }
                    }
                    if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                        PlexActionPill(stringResource(R.string.recordings_enable_notifications)) { notify.launch(Manifest.permission.POST_NOTIFICATIONS) }
                    }
                    error?.let { Text(it, color = PlexRose) }
                }
                val errFutureTime = stringResource(R.string.recordings_err_future_time)
                val errDurationRange = stringResource(R.string.recordings_err_duration_range)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PlexActionPill(stringResource(if (confirmPreemption) R.string.recordings_keep_watching else R.string.common_cancel), focusRequester = first, enabled = !busy, onClick = onDismiss)
                    PlexActionPill(
                        stringResource(
                            when {
                                timed -> R.string.recordings_schedule_action
                                confirmPreemption -> R.string.recordings_stop_and_record
                                else -> R.string.recordings_record_now
                            }
                        ),
                        focusRequester = primary, selected = true, enabled = !busy && (!timed || exact)) {
                        val now = System.currentTimeMillis()
                        val ms = when {
                            fromGuide -> maxOf(now, startSec!! * 1000L)
                            !timed -> now
                            else -> startMs.takeIf { it > now }
                                ?: run { error = errFutureTime; return@PlexActionPill }
                        }
                        val until = if (fromGuide) endSec!! * 1000 else {
                            val count = minutes.toIntOrNull()?.takeIf { it in 1..720 }
                                ?: run { error = errDurationRange; return@PlexActionPill }
                            ms + count * 60_000L
                        }
                        if (ms <= now && !confirmPreemption && viewModel.recordingWillInterruptViewing(channel)) {
                            confirmPreemption = true
                            return@PlexActionPill
                        }
                        busy = true
                        scope.launch {
                            error = viewModel.addRecording(
                                channel = channel,
                                title = title.trim(),
                                startMs = ms,
                                endMs = until,
                                prePaddingMin = if (timed || fromGuide) prePaddingMin else 0,
                                postPaddingMin = postPaddingMin,
                            )
                            busy = false
                            if (error == null) onDismiss()
                        }
                    }
                }
            }
        }
        LaunchedEffect(Unit) {
            if (confirmPreemption || (timed && !exact)) first.requestFocus() else primary.requestFocus()
        }
        LaunchedEffect(confirmPreemption, timed && !exact) {
            if (confirmPreemption || (timed && !exact)) first.requestFocus()
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RecordingsScreen(state: MainUiState, viewModel: MainViewModel, zone: TimeZone) {
    var picker by remember { mutableStateOf(false) }
    var target by remember { mutableStateOf<ChannelEntity?>(null) }
    var playing by remember { mutableStateOf<Recording?>(null) }
    var playFromStart by remember { mutableStateOf(false) }
    var remove by remember { mutableStateOf<Recording?>(null) }
    var search by remember { mutableStateOf("") }
    var showAddRuleDialog by remember { mutableStateOf(false) }
    val channelsById = remember(state.allEnabledChannels) {
        state.allEnabledChannels.associateBy { it.channelId }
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
    val allowed = state.recordings.filter(viewModel::canAccessRecording)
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
    val chasePlayReadyIds by produceState(initialValue = emptySet<String>(), key1 = activeRecordings) {
        if (activeRecordings.isEmpty()) {
            value = emptySet()
            return@produceState
        }
        while (true) {
            val ready = withContext(Dispatchers.IO) {
                activeRecordings.filter { viewModel.canChasePlayRecording(it) }.map { it.id }.toSet()
            }
            value = ready
            delay(2_000L)
        }
    }
    val current = playing?.let { p -> allowed.firstOrNull { it.id == p.id } }
    if (current != null) {
        Dialog(onDismissRequest = { playing = null; playFromStart = false },
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
            SavedPlayer(
                item = current,
                viewModel = viewModel,
                startFromBeginning = playFromStart,
                onClose = { playing = null; playFromStart = false },
            )
        }
        return
    }
    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            val smbConfigured = state.smbDvr.enabled && state.smbDvr.host.isNotBlank() && state.smbDvr.share.isNotBlank()
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                PlexActionPill(stringResource(R.string.recordings_new_recording), selected = true, enabled = state.visibleChannels.isNotEmpty()) { picker = true }
                if (smbConfigured) {
                    PlexActionPill(
                        label = stringResource(if (state.isSyncingNasLibrary) R.string.common_syncing else R.string.recordings_nas_sync_btn),
                        accentTint = PlexGold,
                        enabled = !state.isSyncingNasLibrary,
                    ) { viewModel.syncSharedNasDvrLibrary() }
                }
            }
        }
        item(key = "auto_dvr_rules_card") {
            AutoDvrRulesCard(
                rules = state.autoDvrRules,
                channelsById = channelsById,
                hasFavoriteTeams = hasFavoriteTeams,
                onAutoRecordMyTeams = { viewModel.addMyTeamsAutoDvrRules() },
                onAddRule = { showAddRuleDialog = true },
                onToggleRule = { id, enabled -> viewModel.toggleAutoDvrRule(id, enabled) },
                onDeleteRule = { id -> viewModel.deleteAutoDvrRule(id) },
            )
        }
        if (!canSchedule && Build.VERSION.SDK_INT >= 31 && allowed.any { it.status == Recording.SCHEDULED }) {
            item {
                PlexInfoCard(
                    title = stringResource(R.string.recordings_alarm_card_title),
                    body = stringResource(R.string.recordings_alarm_card_body),
                    actionLabel = stringResource(R.string.recordings_open_android_settings),
                    onAction = {
                        runCatching { context.startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${context.packageName}"))) }
                            .onFailure {
                                android.widget.Toast.makeText(
                                    context,
                                    AppLocaleContext.wrap(context).getString(R.string.recordings_alarm_settings_fallback),
                                    android.widget.Toast.LENGTH_LONG,
                                ).show()
                            }
                    },
                )
            }
        }
        if (allowed.isEmpty()) item {
            PlexInfoCard(stringResource(R.string.recordings_empty_title), stringResource(R.string.recordings_empty_body))
        }
        items(allowed, key = { it.id }) { item ->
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

            Column(
                Modifier.fillMaxWidth().background(PlexCardSurface, RoundedCornerShape(10.dp)).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = item.title,
                        color = PlexWhite,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (item.status == Recording.ACTIVE) {
                            PlexMetadataTag(
                                text = stringResource(if (isChasePlayReady) R.string.recordings_badge_chase_play else R.string.recordings_status_recording),
                                tint = if (isChasePlayReady) PlexLiveGreen else PlexAccentText,
                            )
                        }
                        val (storageRes, storageTint) = when {
                            item.isSmbStored -> R.string.recordings_badge_nas_smb to PlexAccentText
                            item.isExternalStorage -> R.string.recordings_badge_external_saf to PlexAccentText
                            else -> R.string.recordings_badge_internal to PlexTextMuted
                        }
                        PlexMetadataTag(text = stringResource(storageRes), tint = storageTint)
                        val adMarkerCount = remember(item.adMarkersJson) { CommercialSkipMarkers.decode(item.adMarkersJson).size }
                        if (adMarkerCount > 0) {
                            PlexMetadataTag(
                                text = stringResource(R.string.recordings_badge_ad_breaks, adMarkerCount),
                                tint = PlexGold,
                            )
                        }
                        if (item.failoverCount > 0) {
                            PlexMetadataTag(
                                text = stringResource(R.string.recordings_badge_failover),
                                tint = PlexLiveGreen,
                            )
                        }
                        item.originDevice?.takeIf { it.isNotBlank() }?.let { origin ->
                            PlexMetadataTag(
                                text = stringResource(R.string.recordings_badge_origin_device, origin),
                                tint = PlexTextMuted,
                            )
                        }
                    }
                }
                val paddingNote = buildList {
                    if (item.prePaddingMinutes > 0) add(stringResource(R.string.recordings_pre_pad_tag, item.prePaddingMinutes))
                    if (item.postPaddingMinutes > 0) add(stringResource(R.string.recordings_overtime_pad_tag, item.postPaddingMinutes))
                }.joinToString(" / ")
                val metaParts = buildList {
                    add(item.channelTitle)
                    add(readableDateTimeLabel(item.startMs, zone, state.use24HourTime, activeLocale))
                    add(displayStatus)
                    if (paddingNote.isNotEmpty()) add(paddingNote)
                }
                Text(metaParts.joinToString(" · "), color = PlexTextMuted, fontSize = 13.sp)
                if (displayDetail.isNotBlank()) Text(displayDetail, color = PlexTextMuted, fontSize = 12.sp)
                if (canResume && progress != null) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (progressFraction > 0f) {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .height(4.dp)
                                    .clip(RoundedCornerShape(2.dp))
                                    .background(PlexBorderSubtle),
                            ) {
                                Box(
                                    Modifier
                                        .fillMaxWidth(progressFraction)
                                        .fillMaxHeight()
                                        .background(PlexGold),
                                )
                            }
                        }
                        val posText = LocaleFormatters.formatDuration(progress.positionMs, isRtl)
                        val resumeText = if (totalDurMs > 0L) {
                            stringResource(R.string.recordings_resume_at_of, posText, LocaleFormatters.formatDuration(totalDurMs, isRtl))
                        } else {
                            stringResource(R.string.recordings_resume_at, posText)
                        }
                        Text(resumeText, color = PlexAccentText, fontSize = 12.sp)
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (item.status == Recording.COMPLETE || item.status == Recording.PARTIAL) {
                        PlexActionPill(stringResource(if (canResume) R.string.common_resume else R.string.common_play), selected = true) {
                            playFromStart = false
                            playing = item
                        }
                        if (canResume) {
                            PlexActionPill(stringResource(R.string.player_start_over)) {
                                viewModel.clearWatchProgress(progressKey)
                                playFromStart = true
                                playing = item
                            }
                        }
                    } else if (item.status == Recording.ACTIVE) {
                        PlexActionPill(
                            label = stringResource(if (isChasePlayReady) R.string.recordings_play_chase_play else R.string.recordings_buffering),
                            selected = isChasePlayReady,
                            accentTint = if (isChasePlayReady) PlexLiveGreen else null,
                            enabled = isChasePlayReady,
                        ) {
                            playFromStart = false
                            playing = item
                        }
                    }
                    if (item.status == Recording.ACTIVE) PlexActionPill(stringResource(R.string.player_stop_recording)) { viewModel.stopRecording(item) }
                    else PlexActionPill(stringResource(if (item.status == Recording.SCHEDULED) R.string.recordings_cancel_schedule else R.string.common_delete)) { remove = item }
                }
            }
        }
    }
    if (picker) AdaptiveDialog(onDismissRequest = { picker = false }, maxWidth = 520.dp) {
        Column(Modifier.fillMaxWidth().background(PlexCardSurface, RoundedCornerShape(12.dp)).padding(14.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(stringResource(R.string.recordings_choose_channel), color = PlexWhite)
                PlexActionPill(stringResource(R.string.common_close)) { picker = false }
            }
            ClubhouseTextField(search, { search = it }, label = { Text(stringResource(R.string.recordings_search_channels)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
            LazyColumn(Modifier.heightIn(max = 380.dp)) {
                items(state.visibleChannels.filter { it.title.contains(search, true) }, key = { it.channelId }) { ch ->
                    PlexActionPill(ch.title, modifier = Modifier.fillMaxWidth()) { picker = false; target = ch }
                }
            }
        }
    }
    if (showAddRuleDialog) {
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
    target?.takeIf(state.parent::allows)?.let { ch -> RecordDialog(ch, ch.title, null, null, zone, viewModel) { target = null } }
    remove?.let { item ->
        androidx.compose.material3.AlertDialog(onDismissRequest = { remove = null },
            title = { Text(stringResource(if (item.status == Recording.SCHEDULED) R.string.recordings_cancel_dialog_title else R.string.recordings_delete_dialog_title)) },
            text = { Text(item.title) }, dismissButton = { PlexActionPill(stringResource(R.string.recordings_keep)) { remove = null } },
            confirmButton = { PlexActionPill(stringResource(R.string.common_confirm)) { viewModel.removeRecording(item); remove = null } })
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AutoDvrRulesCard(
    rules: List<AutoDvrRuleEntity>,
    channelsById: Map<String, ChannelEntity>,
    hasFavoriteTeams: Boolean,
    onAutoRecordMyTeams: () -> Unit,
    onAddRule: () -> Unit,
    onToggleRule: (String, Boolean) -> Unit,
    onDeleteRule: (String) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(PlexCardSurface)
            .border(1.dp, PlexBorderSubtle.copy(alpha = 0.7f), RoundedCornerShape(12.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = stringResource(R.string.recordings_auto_dvr_title, rules.size),
                color = PlexWhite,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = stringResource(R.string.recordings_auto_dvr_subtitle),
                color = PlexTextMuted,
                fontSize = 13.sp,
            )
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            PlexActionPill(
                label = stringResource(R.string.recordings_auto_dvr_my_teams),
                selected = true,
                accentTint = PlexGold,
                enabled = hasFavoriteTeams,
                onClick = onAutoRecordMyTeams,
            )
            PlexActionPill(
                label = stringResource(R.string.recordings_auto_dvr_add_rule),
                onClick = onAddRule,
            )
        }
        if (rules.isEmpty()) {
            Text(
                text = stringResource(R.string.recordings_auto_dvr_empty),
                color = PlexTextSubtle,
                fontSize = 12.sp,
            )
        } else {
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
                            .clip(RoundedCornerShape(10.dp))
                            .background(PlexObsidian)
                            .border(
                                1.dp,
                                if (rule.enabled) PlexBorderSubtle.copy(alpha = 0.6f) else Color(0x33F43F5E),
                                RoundedCornerShape(10.dp),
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
                                        color = PlexWhite,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    PlexMetadataTag(
                                        text = stringResource(typeLabelRes),
                                        tint = if (rule.enabled) PlexAccentText else PlexTextMuted,
                                    )
                                }
                                if (metaText.isNotBlank()) {
                                    Text(
                                        text = metaText,
                                        color = PlexTextMuted,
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
                                Switch(
                                    checked = rule.enabled,
                                    onCheckedChange = { onToggleRule(rule.id, it) },
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(16.dp))
                                        .border(
                                            2.dp,
                                            if (switchFocused) ClubhouseFocus else Color.Transparent,
                                            RoundedCornerShape(16.dp),
                                        )
                                        .onFocusChanged { switchFocused = it.isFocused }
                                        .semantics { contentDescription = toggleDesc },
                                    colors = SwitchDefaults.colors(
                                        checkedThumbColor = PlexInk,
                                        checkedTrackColor = PlexGold,
                                        uncheckedThumbColor = PlexWhite,
                                        uncheckedTrackColor = PlexBorderSubtle,
                                    ),
                                )
                                PlexActionPill(
                                    label = stringResource(R.string.common_delete),
                                    accentTint = PlexRose,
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
    var showChannelPicker by remember { mutableStateOf(false) }
    var channelSearch by remember { mutableStateOf("") }
    var validationError by remember { mutableStateOf<String?>(null) }

    val errQuery = stringResource(R.string.recordings_auto_dvr_err_query)
    val errChannel = stringResource(R.string.recordings_auto_dvr_err_channel)

    AdaptiveDialog(onDismissRequest = onDismiss, maxWidth = 560.dp) {
        CompositionLocalProvider(LocalVideoOverlaySurface provides false) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(PlexCardSurface)
                    .border(1.dp, PlexBorderSubtle, RoundedCornerShape(14.dp))
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.recordings_auto_dvr_dialog_title),
                        color = PlexWhite,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f),
                    )
                    PlexActionPill(stringResource(R.string.common_close), onClick = onDismiss)
                }
                Column(
                    modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(stringResource(R.string.recordings_auto_dvr_type_label), color = PlexTextMuted, fontSize = 12.sp)
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            listOf(
                                AutoDvrRuleTypes.TEAM to R.string.recordings_auto_dvr_type_team,
                                AutoDvrRuleTypes.KEYWORD to R.string.recordings_auto_dvr_type_keyword,
                                AutoDvrRuleTypes.CHANNEL_SHOW to R.string.recordings_auto_dvr_type_channel_show,
                            ).forEach { (typeKey, resId) ->
                                PlexActionPill(
                                    label = stringResource(resId),
                                    selected = ruleType == typeKey,
                                    accentTint = PlexGold,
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
                                color = if (selectedChannel != null) PlexAccentText else PlexTextMuted,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            PlexActionPill(
                                label = stringResource(R.string.recordings_choose_channel),
                                selected = selectedChannel == null,
                                accentTint = PlexGold,
                                enabled = channels.isNotEmpty(),
                            ) {
                                showChannelPicker = true
                            }
                        }
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(stringResource(R.string.recordings_pre_padding_label), color = PlexTextMuted, fontSize = 12.sp)
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            DvrPaddingPolicy.PRE_OPTIONS_MIN.forEach { mins ->
                                PlexActionPill(
                                    label = stringResource(R.string.common_minutes_label, mins),
                                    selected = prePad == mins,
                                    accentTint = PlexGold,
                                ) { prePad = mins }
                            }
                        }
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(stringResource(R.string.recordings_post_padding_label), color = PlexTextMuted, fontSize = 12.sp)
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            DvrPaddingPolicy.POST_OPTIONS_MIN.forEach { mins ->
                                PlexActionPill(
                                    label = stringResource(R.string.common_minutes_plus_label, mins),
                                    selected = postPad == mins,
                                    accentTint = PlexGold,
                                ) { postPad = mins }
                            }
                        }
                    }
                    validationError?.let { err ->
                        Text(err, color = PlexRose, fontSize = 13.sp)
                    }
                }
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    PlexActionPill(stringResource(R.string.common_cancel), onClick = onDismiss)
                    PlexActionPill(
                        label = stringResource(R.string.recordings_auto_dvr_save_rule),
                        selected = true,
                        accentTint = PlexGold,
                    ) {
                        val cleanQuery = matchQuery.trim()
                        if (cleanQuery.isEmpty()) {
                            validationError = errQuery
                            return@PlexActionPill
                        }
                        val chosenChId = if (ruleType == AutoDvrRuleTypes.CHANNEL_SHOW) selectedChannel?.channelId else null
                        if (ruleType == AutoDvrRuleTypes.CHANNEL_SHOW && chosenChId.isNullOrBlank()) {
                            validationError = errChannel
                            return@PlexActionPill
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
    }

    if (showChannelPicker) {
        AdaptiveDialog(onDismissRequest = { showChannelPicker = false }, maxWidth = 520.dp) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(PlexCardSurface, RoundedCornerShape(12.dp))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.recordings_choose_channel), color = PlexWhite, fontWeight = FontWeight.Bold)
                    PlexActionPill(stringResource(R.string.common_close)) { showChannelPicker = false }
                }
                ClubhouseTextField(
                    value = channelSearch,
                    onValueChange = { channelSearch = it },
                    label = { Text(stringResource(R.string.recordings_search_channels)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                LazyColumn(
                    modifier = Modifier.heightIn(max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(channels.filter { it.title.contains(channelSearch, ignoreCase = true) }, key = { it.channelId }) { ch ->
                        PlexActionPill(ch.title, modifier = Modifier.fillMaxWidth()) {
                            selectedChannel = ch
                            validationError = null
                            showChannelPicker = false
                        }
                    }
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
    onClose: () -> Unit,
) {
    val urisState by produceState<List<Uri>?>(initialValue = null, key1 = item.id, key2 = item.safDocumentUri, key3 = item.smbRelativePath) {
        value = withContext(Dispatchers.IO) { viewModel.resolveRecordingPlaybackUris(item) }
    }
    val uris = urisState
    if (uris == null) {
        Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            Text(stringResource(R.string.recordings_opening), color = Color(0xFFF6F2E8))
        }
        return
    }
    if (uris.isEmpty()) {
        PlexInfoCard(
            stringResource(R.string.recordings_unavailable_title),
            stringResource(R.string.recordings_unavailable_body),
            stringResource(R.string.common_back),
            onClose,
        )
        return
    }
    val uiState by viewModel.uiState.collectAsState()
    val adMarkers = remember(item.adMarkersJson) { CommercialSkipMarkers.decode(item.adMarkersJson) }
    var activeAdBreak by remember(uris) { mutableStateOf<AdBreakMarker?>(null) }
    val skippedBreakStarts = remember(uris) { mutableStateListOf<Long>() }
    val adSkippedMsg = stringResource(R.string.recordings_ad_skipped)
    val initialResumeMs = remember(item.id, startFromBeginning) {
        if (startFromBeginning) 0L else viewModel.getSavedWatchProgressMs("recording", item.id)
    }
    var playbackError by remember(uris) { mutableStateOf(false) }
    var keepScreenOn by remember(uris) { mutableStateOf(true) }
    var playbackSpeed by remember(uris) { mutableFloatStateOf(1.0f) }
    var showSpeedPicker by remember(uris) { mutableStateOf(false) }
    var completed by remember(uris) { mutableStateOf(false) }
    val player = remember(uris) {
        viewModel.createSavedRecordingPlayer(
            channelId = item.channelId,
            smbRelativePath = item.smbRelativePath,
        )
    }

    fun persistProgressNow() {
        if (completed) return
        val pos = player.currentPosition.takeIf { it >= 0L } ?: 0L
        val dur = player.duration.takeIf { it > 0L } ?: (item.endMs - item.startMs).coerceAtLeast(0L)
        if (pos >= 5_000L) {
            viewModel.saveRecordingWatchProgress(item, pos, dur)
        }
    }

    DisposableEffect(player, uris) {
        viewModel.setSavedRecordingOpen(true)
        val playerListener = object : Player.Listener {
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                playbackError = true
                keepScreenOn = false
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                keepScreenOn = isPlaying
                if (isPlaying) completed = false
                if (!isPlaying) persistProgressNow()
            }
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED && item.status != Recording.ACTIVE) {
                    completed = true
                    viewModel.clearWatchProgress(PlaybackProgressEntity.buildKey("recording", item.id))
                }
            }
        }
        player.addListener(playerListener)
        val mediaItems = uris.map { MediaItem.fromUri(it) }
        if (initialResumeMs > 0L) {
            player.setMediaItems(mediaItems, 0, initialResumeMs)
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
    LaunchedEffect(player, item.id) {
        while (true) {
            delay(5_000L)
            if (player.isPlaying) {
                persistProgressNow()
            }
        }
    }
    LaunchedEffect(player, adMarkers, uiState.commercialSkipMode) {
        if (adMarkers.isEmpty() || uiState.commercialSkipMode == CommercialSkipMode.OFF) {
            activeAdBreak = null
            return@LaunchedEffect
        }
        while (true) {
            if (player.isPlaying) {
                val pos = player.currentPosition.coerceAtLeast(0L)
                val match = CommercialSkipMarkers.findActiveBreak(adMarkers, pos)
                if (match != null && uiState.commercialSkipMode == CommercialSkipMode.AUTO_SKIP && match.startMs !in skippedBreakStarts) {
                    skippedBreakStarts.add(match.startMs)
                    player.seekTo(match.endMs)
                    viewModel.showToast(adSkippedMsg)
                    activeAdBreak = null
                } else {
                    activeAdBreak = if (uiState.commercialSkipMode == CommercialSkipMode.PROMPT) match else null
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
    BackHandler(onBack = onClose)
    val window = (LocalView.current.parent as? DialogWindowProvider)?.window
    DisposableEffect(window) {
        window?.let {
            WindowCompat.getInsetsController(it, it.decorView).apply {
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(WindowInsetsCompat.Type.systemBars())
            }
        }
        onDispose { window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
    LaunchedEffect(window, keepScreenOn, playbackError) {
        if (keepScreenOn && !playbackError) {
            window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }
    var controlsVisible by remember(uris) { mutableStateOf(true) }
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onPreviewKeyEvent { ev ->
                val native = ev.nativeKeyEvent
                when (native.keyCode) {
                    KeyEvent.KEYCODE_ESCAPE -> {
                        if (native.action == KeyEvent.ACTION_UP && !native.isCanceled) {
                            if (showSpeedPicker) showSpeedPicker = false else onClose()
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
        if (playbackError) {
            Box(Modifier.align(Alignment.Center).padding(24.dp)) {
                PlexInfoCard(
                    stringResource(R.string.recordings_decode_error_title),
                    stringResource(R.string.recordings_decode_error_body),
                    stringResource(R.string.common_back),
                    onClose,
                )
            }
        } else {
            AndroidView(factory = { PlayerView(it).apply {
                this.player = player
                setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
                setShowFastForwardButton(true)
                setShowRewindButton(true)
                setShowNextButton(uris.size > 1)
                setShowPreviousButton(uris.size > 1)
                setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { visibility ->
                    controlsVisible = visibility == android.view.View.VISIBLE
                    if (!controlsVisible) showSpeedPicker = false
                })
                isFocusable = true
                requestFocus()
                showController()
            } }, modifier = Modifier.fillMaxSize(), onRelease = { it.player = null }, update = { it.player = player })
            if (controlsVisible) {
                CompositionLocalProvider(LocalVideoOverlaySurface provides true) {
                    Column(
                        Modifier
                            .align(Alignment.TopCenter)
                            .fillMaxWidth()
                            .background(Color(0xCC0D1412))
                            .displayCutoutPadding()
                            .padding(horizontal = 16.dp, vertical = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = item.title,
                                modifier = Modifier.weight(1f),
                                color = Color(0xFFF6F2E8),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (item.status == Recording.ACTIVE) {
                                PlexMetadataTag(stringResource(R.string.recordings_badge_chase_play), tint = PlexLiveGreen)
                            }
                            PlexActionPill(stringResource(R.string.player_start_over)) {
                                completed = false
                                viewModel.clearWatchProgress(PlaybackProgressEntity.buildKey("recording", item.id))
                                player.seekTo(0, 0L)
                                player.playWhenReady = true
                            }
                            val jumpSec = uiState.commercialJumpSec
                            val jumpLabel = if (jumpSec < 60) {
                                stringResource(R.string.recordings_ad_jump_sec, jumpSec)
                            } else {
                                stringResource(R.string.recordings_ad_jump_min, jumpSec / 60)
                            }
                            PlexActionPill(
                                label = jumpLabel,
                                accentTint = PlexGold,
                            ) {
                                val nextPos = (player.currentPosition.coerceAtLeast(0L) + jumpSec * 1_000L).let { target ->
                                    val dur = player.duration
                                    if (dur > 0L) target.coerceAtMost((dur - 1_000L).coerceAtLeast(0L)) else target
                                }
                                player.seekTo(nextPos)
                            }
                            PlexActionPill(
                                label = formatSpeedLabel(playbackSpeed),
                                selected = playbackSpeed != 1.0f || showSpeedPicker,
                                accentTint = PlexGold,
                            ) { showSpeedPicker = !showSpeedPicker }
                            PlexActionPill(stringResource(R.string.common_close), onClick = onClose)
                        }
                        if (showSpeedPicker) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                RECORDING_SPEED_OPTIONS.forEach { sp ->
                                    PlexActionPill(
                                        label = formatSpeedLabel(sp),
                                        selected = playbackSpeed == sp,
                                        accentTint = PlexGold,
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
                CompositionLocalProvider(LocalVideoOverlaySurface provides true) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(end = 24.dp, bottom = 92.dp),
                    ) {
                        PlexActionPill(
                            label = stringResource(R.string.recordings_skip_commercial_btn),
                            selected = true,
                            accentTint = PlexGold,
                        ) {
                            if (adBreak.startMs !in skippedBreakStarts) skippedBreakStarts.add(adBreak.startMs)
                            player.seekTo(adBreak.endMs)
                            activeAdBreak = null
                            viewModel.showToast(adSkippedMsg)
                        }
                    }
                }
            }
        }
    }
}
