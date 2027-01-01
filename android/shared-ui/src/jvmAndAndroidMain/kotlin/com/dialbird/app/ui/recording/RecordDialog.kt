package com.dialbird.app.ui.recording

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.DvrPaddingPolicy
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.recording.RecordingTarget
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.rememberPlatformDialogBoundsPx
import com.dialbird.app.ui.DialbirdDatePickerDialog
import com.dialbird.app.ui.DialbirdTimePickerDialog
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.PlatformLifecycleObserver
import com.dialbird.app.ui.PlatformRepeatWhileStarted
import com.dialbird.app.ui.PlatformSystemInfo
import com.dialbird.app.ui.collectAsStateMultiplatform
import com.dialbird.app.ui.rememberPlatformExactAlarmSettingsLauncher
import com.dialbird.app.ui.rememberPlatformNotificationPermissionRequester
import com.dialbird.app.ui.theme.*
import com.dialbird.shared.ui.generated.resources.*
import com.dialbird.shared.ui.generated.resources.err_recording_jellyfin_live
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZonedDateTime
import java.util.Locale
import java.util.TimeZone

private data class RecordingTimeStepperSpec(
    val labelRes: StringResource,
    val adjust: (ZonedDateTime) -> ZonedDateTime,
)

private val RECORDING_TIME_STEPPERS: List<RecordingTimeStepperSpec> = listOf(
    RecordingTimeStepperSpec(Res.string.recordings_step_minus_1d) { it.minusDays(1) },
    RecordingTimeStepperSpec(Res.string.recordings_step_plus_1d) { it.plusDays(1) },
    RecordingTimeStepperSpec(Res.string.recordings_step_minus_1h) { it.minusHours(1) },
    RecordingTimeStepperSpec(Res.string.recordings_step_plus_1h) { it.plusHours(1) },
    RecordingTimeStepperSpec(Res.string.recordings_step_minus_15m) { it.minusMinutes(15) },
    RecordingTimeStepperSpec(Res.string.recordings_step_plus_15m) { it.plusMinutes(15) },
    RecordingTimeStepperSpec(Res.string.recordings_step_minus_5m) { it.minusMinutes(5) },
    RecordingTimeStepperSpec(Res.string.recordings_step_plus_5m) { it.plusMinutes(5) },
)

internal sealed interface RecordWindowResult {
    data class Valid(
        val startMs: Long,
        val endMs: Long,
        // Local recordings start at the current time. Server retries identify the original guide window.
        val dispatcharrStartMs: Long = startMs,
    ) : RecordWindowResult
    data object ErrFutureTime : RecordWindowResult
    data object ErrProgrammeEnded : RecordWindowResult
    data object ErrDurationRange : RecordWindowResult
}

internal fun validateRecordWindow(
    fromGuide: Boolean,
    timed: Boolean,
    nowMs: Long,
    guideStartSec: Long?,
    guideEndSec: Long?,
    customStartMs: Long,
    durationMinutesText: String,
): RecordWindowResult {
    val startMs = when {
        fromGuide -> maxOf(nowMs, (guideStartSec ?: 0L) * 1000L)
        !timed -> nowMs
        else -> customStartMs.takeIf { it > nowMs } ?: return RecordWindowResult.ErrFutureTime
    }
    val endMs = if (fromGuide) {
        val guideEndMs = (guideEndSec ?: 0L) * 1000L
        if (guideEndMs <= startMs) return RecordWindowResult.ErrProgrammeEnded
        guideEndMs
    } else {
        val count = durationMinutesText.toIntOrNull()?.takeIf { it in 1..720 }
            ?: return RecordWindowResult.ErrDurationRange
        startMs + count * 60_000L
    }
    return RecordWindowResult.Valid(
        startMs, endMs, if (fromGuide && guideStartSec != null) guideStartSec * 1000L else startMs,
    )
}

internal const val INFERRED_END_SUGGESTED_POST_PADDING_MIN: Int = 60

/**
 * Live Dispatcharr (Ch 181): Computes the recommended initial post-padding for guide programmes whose
 * stop time was inferred from incomplete XMLTV metadata without altering the underlying EPG row.
 */
internal fun resolveSuggestedPostPaddingMin(
    defaultPostPaddingMin: Int,
    fromGuide: Boolean,
    isEndTimeInferred: Boolean,
): Int {
    val clampedDefault = DvrPaddingPolicy.clampPost(defaultPostPaddingMin)
    if (!fromGuide || !isEndTimeInferred) return clampedDefault
    return maxOf(clampedDefault, INFERRED_END_SUGGESTED_POST_PADDING_MIN)
}

internal fun resolveRecordTargetLocation(
    current: RecordingTarget,
    canServerRecord: Boolean,
    userChoseTargetLocation: Boolean,
): RecordingTarget = when {
    !canServerRecord -> RecordingTarget.THIS_DEVICE
    !userChoseTargetLocation -> RecordingTarget.DISPATCHARR_SERVER
    else -> current
}

internal fun snapUpToNextFiveMinutes(epochMs: Long): Long {
    val fiveMinMs = 5L * 60_000L
    val rem = Math.floorMod(epochMs, fiveMinMs)
    return if (rem == 0L) epochMs else (epochMs - rem) + fiveMinMs
}

internal fun readableDateTimeLabel(ms: Long, zone: TimeZone, use24Hour: Boolean, locale: Locale): String {
    val zoneId = zone.toZoneId()
    val date = LocaleFormatters.formatDayDate(ms, zoneId, locale)
    val time = LocaleFormatters.formatTime(ms, zoneId, use24Hour, locale)
    return "$date · $time"
}

@Composable
internal fun rememberDebouncedFilteredChannels(
    channels: List<ChannelEntity>,
    query: String,
    debounceMs: Long = 120L,
): List<ChannelEntity> {
    val filtered by produceState(
        initialValue = channels,
        key1 = channels,
        key2 = query,
    ) {
        val q = query.trim()
        value = if (q.isEmpty()) {
            channels
        } else {
            delay(debounceMs)
            withContext(Dispatchers.Default) {
                channels.filter { it.title.contains(q, ignoreCase = true) }
            }
        }
    }
    return filtered
}

@Composable
internal fun useInlineRecordingActions(): Boolean {
    val density = LocalDensity.current
    val height = rememberPlatformDialogBoundsPx().second
    val insets = WindowInsets.safeDrawing
    val inlineActions by remember(height, density, insets) {
        androidx.compose.runtime.derivedStateOf {
            with(density) {
                (height - insets.getTop(this) - insets.getBottom(this)).toDp() < 210.dp + 90.dp * fontScale
            }
        }
    }
    return inlineActions
}

@Composable
internal fun useInlineRecordingHeading(): Boolean {
    val density = LocalDensity.current
    val height = rememberPlatformDialogBoundsPx().second
    val insets = WindowInsets.safeDrawing
    val inlineHeading by remember(height, density, insets) {
        androidx.compose.runtime.derivedStateOf {
            with(density) {
                (height - insets.getTop(this) - insets.getBottom(this)).toDp() < 160.dp + 56.dp * fontScale
            }
        }
    }
    return inlineHeading
}

@Composable
internal fun RecordingInlineHeader(
    title: String,
    dismissEnabled: Boolean,
    onDismiss: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            color = DialbirdWhite,
            fontSize = 19.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = (-0.2).sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .padding(end = 8.dp)
                .semantics { heading() },
        )
        DialbirdActionPill(
            label = stringResource(Res.string.common_close),
            enabled = dismissEnabled,
            onClick = onDismiss,
        )
    }
    Spacer(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))
}

@Composable
internal fun RecordingFooter(alert: String?, inline: Boolean, attempt: Int, actions: @Composable () -> Unit) {
    if (inline) {
        // On short windows the controls scroll with the form. Two nested vertical
        // scrollers here would leave the editable area smaller than a single field.
        if (alert != null) {
            val errorLocation = remember { BringIntoViewRequester() }
            Text(
                alert,
                color = DialbirdRose,
                modifier = Modifier.bringIntoViewRequester(errorLocation)
                    .semantics { liveRegion = LiveRegionMode.Polite },
            )
            LaunchedEffect(alert, attempt) {
                withFrameNanos { }
                errorLocation.bringIntoView()
            }
        }
        actions()
        return
    }
    // The scaffold measures its footer before the form. Leave room for at least
    // one editable field even when translated labels wrap to several rows.
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val scroll = rememberScrollState()
        LaunchedEffect(alert, attempt) {
            if (alert != null) scroll.scrollTo(0)
        }
        Column(
            modifier = Modifier.fillMaxWidth()
                .heightIn(max = (maxHeight - 72.dp).coerceAtLeast(48.dp))
                .verticalScroll(scroll),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (alert != null) {
                Text(
                    alert,
                    color = DialbirdRose,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            actions()
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RecordDialog(
    channel: ChannelEntity,
    programTitle: String,
    startSec: Long?,
    endSec: Long?,
    zone: TimeZone,
    viewModel: DialbirdStore,
    isEndTimeInferred: Boolean = false,
    onDismiss: () -> Unit,
) {
    val platformUi = LocalDialbirdPlatformUi.current
    val scope = rememberCoroutineScope()
    val uiState by viewModel.uiState.collectAsStateMultiplatform()
    val activeLocale = rememberActiveDialbirdLocale()
    val isTv = uiState.isTvDevice
    val use24Hour = uiState.use24HourTime
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val opened = remember { System.currentTimeMillis() }
    var timed by remember { mutableStateOf(startSec != null && startSec * 1000L > opened) }
    var title by remember { mutableStateOf(programTitle.ifBlank { channel.title }) }
    var startMs by remember {
        mutableLongStateOf(startSec?.times(1000L) ?: snapUpToNextFiveMinutes(opened + 3_600_000L))
    }
    val fromGuide = startSec != null && endSec != null
    val suggestedPostPaddingMin = resolveSuggestedPostPaddingMin(
        defaultPostPaddingMin = uiState.dvrPostPaddingMin,
        fromGuide = fromGuide,
        isEndTimeInferred = isEndTimeInferred,
    )
    var minutes by remember { mutableStateOf("60") }
    var prePaddingMin by remember { mutableIntStateOf(uiState.dvrPrePaddingMin) }
    var postPaddingMin by remember(channel.channelId, startSec, endSec) {
        mutableIntStateOf(suggestedPostPaddingMin)
    }
    var userEditedPostPadding by remember(channel.channelId, startSec, endSec) { mutableStateOf(false) }
    LaunchedEffect(fromGuide, isEndTimeInferred, suggestedPostPaddingMin) {
        if (!userEditedPostPadding && fromGuide && isEndTimeInferred) {
            postPaddingMin = maxOf(postPaddingMin, suggestedPostPaddingMin)
        }
    }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var showDatePicker by remember { mutableStateOf(false) }
    var showTimePicker by remember { mutableStateOf(false) }
    val canServerRecord = remember(channel.channelId, uiState.dispatcharrDvrPrivilegesBySource, uiState.sources) {
        viewModel.canRecordOnDispatcharr(channel)
    }
    // Initialize once per channel and track user interaction so async Dispatcharr capability loading
    // upgrades the default only before the user starts editing or explicitly selects a target.
    var targetLocation by remember(channel.channelId) {
        mutableStateOf(if (canServerRecord) RecordingTarget.DISPATCHARR_SERVER else RecordingTarget.THIS_DEVICE)
    }
    var userChoseTargetLocation by remember(channel.channelId) { mutableStateOf(false) }
    LaunchedEffect(channel.channelId, canServerRecord) {
        targetLocation = resolveRecordTargetLocation(
            current = targetLocation,
            canServerRecord = canServerRecord,
            userChoseTargetLocation = userChoseTargetLocation,
        )
    }
    val targetingServer = canServerRecord && targetLocation == RecordingTarget.DISPATCHARR_SERVER
    val desktop = PlatformSystemInfo.sdkInt == 0
    val canFollow = !targetingServer && !timed && remember(
        channel.channelId, uiState.singlePlayer.activeEngineBackend, uiState.singlePlayer.activeChannelId,
        uiState.singlePlayer.decodedWidth, uiState.singlePlayer.decodedHeight, uiState.singlePlayer.isBuffering,
        uiState.activeProfile.id, uiState.recordings, uiState.smbDvr.enabled, uiState.dvrSafTreeUri,
    ) { viewModel.canRecordAndWatch(channel, desktop) }
    val followUnavailable = stringResource(Res.string.recordings_unavailable_title) + " · " +
        stringResource(Res.string.recordings_play_chase_play)
    var followCapture by remember(channel.channelId, canFollow) { mutableStateOf(false) }
    var confirmPreemption by remember(
        channel.channelId, targetingServer, timed, startMs, minutes, prePaddingMin, postPaddingMin, followCapture,
    ) { mutableStateOf(false) }
    var exact by remember(platformUi) { mutableStateOf(platformUi.hasExactAlarmPermission()) }
    var hasNotificationPermission by remember(platformUi) { mutableStateOf(platformUi.hasNotificationPermission()) }
    var notifyPromptCount by remember { mutableIntStateOf(0) }
    PlatformLifecycleObserver(
        onResume = {
            exact = platformUi.hasExactAlarmPermission()
            hasNotificationPermission = platformUi.hasNotificationPermission()
        },
    )
    PlatformRepeatWhileStarted(platformUi, notifyPromptCount) {
        exact = platformUi.hasExactAlarmPermission()
        hasNotificationPermission = platformUi.hasNotificationPermission()
        if (notifyPromptCount > 0 && !hasNotificationPermission) {
            repeat(15) {
                delay(400L)
                if (platformUi.hasNotificationPermission()) {
                    hasNotificationPermission = true
                    return@PlatformRepeatWhileStarted
                }
            }
        }
    }
    val first = remember { FocusRequester() }
    val primary = remember { FocusRequester() }
    val firstStepperFocus = remember { FocusRequester() }
    val alarmSettingsFallback = stringResource(Res.string.recordings_alarm_settings_fallback)
    val errFutureTime = stringResource(Res.string.recordings_err_future_time)
    val errProgrammeEnded = stringResource(Res.string.recordings_programme_ended)
    val errDurationRange = stringResource(Res.string.recordings_err_duration_range)
    val notRecordable = if (SourceType.playsOnlyInApp(channel.sourceId)) {
        stringResource(Res.string.err_recording_jellyfin_live)
    } else {
        null
    }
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

    val formScroll = rememberScrollState()
    val dateFocus = remember { FocusRequester() }
    val timeFocus = remember { FocusRequester() }
    var returnFocus by remember { mutableStateOf<FocusRequester?>(null) }

    if (showDatePicker) {
        DialbirdDatePickerDialog(
            initialDate = selectedZoned.toLocalDate(),
            onDateSelected = { chosenDate ->
                startMs = resolveLocalPicker(selectedZoned.toLocalDateTime().with(chosenDate))
                userChoseTargetLocation = true
                error = null
                showDatePicker = false
            },
            onDismiss = { showDatePicker = false },
        )
        return
    }
    if (showTimePicker) {
        DialbirdTimePickerDialog(
            initialHour = selectedZoned.hour,
            initialMinute = selectedZoned.minute,
            is24Hour = use24Hour,
            onTimeSelected = { h, m ->
                startMs = resolveLocalPicker(selectedZoned.toLocalDateTime().withHour(h).withMinute(m))
                userChoseTargetLocation = true
                error = null
                showTimePicker = false
            },
            onDismiss = { showTimePicker = false },
        )
        return
    }

    val inlineActions = useInlineRecordingActions()
    var attempt by remember { mutableIntStateOf(0) }
    val controls: @Composable () -> Unit = {
        RecordingFooter(notRecordable ?: error, inlineActions, attempt) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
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
                            confirmPreemption && !followCapture -> Res.string.recordings_stop_and_record
                            timed -> Res.string.recordings_schedule_action
                            followCapture -> Res.string.recordings_watch_capture
                            else -> Res.string.recordings_record_now
                        }
                    ),
                    focusRequester = primary,
                    selected = true,
                    enabled = !busy && notRecordable == null,
                ) {
                    attempt++
                    if (!targetingServer && timed && !exact && PlatformSystemInfo.sdkInt >= 31) {
                        grantExactAlarm()
                        return@DialbirdActionPill
                    }
                    val now = System.currentTimeMillis()
                    val window = validateRecordWindow(
                        fromGuide = fromGuide,
                        timed = timed,
                        nowMs = now,
                        guideStartSec = startSec,
                        guideEndSec = endSec,
                        customStartMs = startMs,
                        durationMinutesText = minutes,
                    )
                    val validWindow = when (window) {
                        is RecordWindowResult.Valid -> window
                        RecordWindowResult.ErrFutureTime -> {
                            error = errFutureTime
                            return@DialbirdActionPill
                        }
                        RecordWindowResult.ErrProgrammeEnded -> {
                            error = errProgrammeEnded
                            return@DialbirdActionPill
                        }
                        RecordWindowResult.ErrDurationRange -> {
                            error = errDurationRange
                            return@DialbirdActionPill
                        }
                    }
                    val ms = validWindow.startMs
                    val until = validWindow.endMs
                    if (followCapture && canFollow && ms <= now) {
                        if (!viewModel.canRecordAndWatch(channel, desktop)) {
                            error = followUnavailable
                            return@DialbirdActionPill
                        }
                        busy = true
                        error = null
                        scope.launch {
                            val failure = try {
                                val priorToast = viewModel.toastState.value
                                val priorRecIds = viewModel.uiState.value.recordings.mapTo(HashSet()) { it.id }
                                viewModel.playback.recordAndWatch(
                                    channel = channel,
                                    title = title.trim(),
                                    startMs = ms,
                                    endMs = until,
                                    postPadding = postPaddingMin,
                                    desktop = desktop,
                                    unavailableMessage = followUnavailable,
                                )
                                val settled = withTimeoutOrNull(1_500L) {
                                    combine(viewModel.uiState, viewModel.toastState) { st, toast -> st to toast }
                                        .first { (st, toast) ->
                                            val hasNewRec = st.recordings.any {
                                                it.id !in priorRecIds && it.channelId == channel.channelId
                                            }
                                            val handedOff = !st.singlePlayer.isSinglePlayerOpen &&
                                                st.activeSection == NavSection.RECORDINGS
                                            hasNewRec || handedOff || (toast != null && toast !== priorToast)
                                        }
                                }
                                val curState = settled?.first ?: viewModel.uiState.value
                                val curToast = settled?.second ?: viewModel.toastState.value
                                val started = curState.recordings.any {
                                    it.id !in priorRecIds && it.channelId == channel.channelId
                                } || (!curState.singlePlayer.isSinglePlayerOpen && curState.activeSection == NavSection.RECORDINGS)
                                when {
                                    started -> null
                                    curToast != null && curToast !== priorToast -> curToast.message
                                    else -> followUnavailable
                                }
                            } catch (c: CancellationException) {
                                throw c
                            } catch (t: Throwable) {
                                t.message?.takeIf { it.isNotBlank() } ?: errRecordFailed
                            } finally {
                                busy = false
                            }
                            if (failure == null) {
                                onDismiss()
                            } else {
                                error = failure
                            }
                        }
                        return@DialbirdActionPill
                    }
                    val localStart = if (timed || fromGuide) maxOf(now, ms - prePaddingMin * 60_000L) else ms
                    if (!targetingServer && localStart <= now && !confirmPreemption && viewModel.recordingWillInterruptViewing(channel)) {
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
                                    startMs = validWindow.dispatcharrStartMs,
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
        }
    }
    val dialogTitle = stringResource(if (timed) Res.string.guide_schedule_recording else Res.string.recordings_dialog_record_live)
    val inlineHeading = inlineActions && useInlineRecordingHeading()
    AdaptiveDialogScaffold(
        title = dialogTitle.takeUnless { inlineHeading },
        onDismissRequest = { if (!busy) onDismiss() },
        maxWidth = 560.dp,
        dismissEnabled = !busy,
        initialFocusRequester = if (confirmPreemption || notRecordable != null) first else returnFocus ?: primary,
        footer = if (inlineActions) null else controls,
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(formScroll),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (inlineHeading) {
                RecordingInlineHeader(
                    title = dialogTitle,
                    dismissEnabled = !busy,
                    onDismiss = { if (!busy) onDismiss() },
                )
            }
            Text(channel.title, color = DialbirdAccentText)
            ClubhouseTextField(
                value = title,
                onValueChange = {
                    title = it
                    userChoseTargetLocation = true
                },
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
                if (isEndTimeInferred) {
                    val calloutShape = RoundedCornerShape(10.dp)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(calloutShape)
                            .background(DialbirdGold.copy(alpha = 0.12f))
                            .border(1.dp, DialbirdGold.copy(alpha = 0.65f), calloutShape)
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = stringResource(Res.string.recordings_inferred_end_warning),
                            color = DialbirdGold,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                        val paddingMeetsSuggestion = postPaddingMin >= INFERRED_END_SUGGESTED_POST_PADDING_MIN
                        DialbirdActionPill(
                            label = stringResource(
                                Res.string.recordings_inferred_end_apply_padding_btn,
                                INFERRED_END_SUGGESTED_POST_PADDING_MIN,
                            ),
                            selected = false,
                            enabled = !paddingMeetsSuggestion,
                            accentTint = DialbirdGold,
                            onClick = {
                                userEditedPostPadding = true
                                postPaddingMin = maxOf(postPaddingMin, INFERRED_END_SUGGESTED_POST_PADDING_MIN)
                                userChoseTargetLocation = true
                            },
                        )
                    }
                }
            } else {
                val nowLaterDownMod = if (isTv && timed) {
                    Modifier.focusProperties { down = firstStepperFocus }
                } else {
                    Modifier
                }
                FlowRow(modifier = Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    DialbirdActionPill(stringResource(Res.string.common_now), selected = !timed, selectable = true, modifier = nowLaterDownMod) {
                        timed = false
                        userChoseTargetLocation = true
                    }
                    DialbirdActionPill(stringResource(Res.string.recordings_dialog_later), selected = timed, selectable = true, modifier = nowLaterDownMod) {
                        timed = true
                        userChoseTargetLocation = true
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
                            RECORDING_TIME_STEPPERS.forEachIndexed { idx, spec ->
                                DialbirdActionPill(
                                    label = stringResource(spec.labelRes),
                                    focusRequester = if (idx == 0) firstStepperFocus else null,
                                ) {
                                    startMs = spec.adjust(selectedZoned).withSecond(0).withNano(0).toInstant().toEpochMilli()
                                    userChoseTargetLocation = true
                                    error = null
                                }
                            }
                        }
                    } else {
                        // UI-P2-05: Dialbird-themed Compose Date/Time pickers instead of legacy Holo dialogs.
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            DialbirdActionPill(dateLabel, focusRequester = dateFocus) {
                                returnFocus = dateFocus
                                showDatePicker = true
                            }
                            DialbirdActionPill(LocaleFormatters.bidiWrap(timeWithZoneLabel, isRtl), focusRequester = timeFocus) {
                                returnFocus = timeFocus
                                showTimePicker = true
                            }
                        }
                        Text(
                            stringResource(Res.string.recordings_local_time_zone, LocaleFormatters.bidiWrap(zone.id, isRtl)),
                            color = DialbirdTextMuted,
                        )
                    }
                }
                ClubhouseTextField(
                    value = minutes,
                    onValueChange = {
                        if (it.length <= 4 && it.all(Char::isDigit)) {
                            minutes = it
                            if (error == errDurationRange) error = null
                            userChoseTargetLocation = true
                        }
                    },
                    label = { Text(stringResource(Res.string.recordings_duration_minutes)) },
                    singleLine = true,
                    forceLtr = true,
                    isError = error == errDurationRange,
                    modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
            }
            if (timed || fromGuide) {
                val prePaddingLabel = stringResource(Res.string.recordings_pre_padding_label)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(prePaddingLabel, color = DialbirdTextMuted, fontSize = 12.sp)
                    FlowRow(modifier = Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        DvrPaddingPolicy.preChoices(uiState.dvrPrePaddingMin).forEach { mins ->
                            val lbl = stringResource(Res.string.common_minutes_label, mins)
                            DialbirdActionPill(
                                lbl,
                                selected = prePaddingMin == mins,
                                selectable = true,
                                accentTint = DialbirdGold,
                                contentDescription = "$prePaddingLabel: $lbl",
                            ) {
                                prePaddingMin = mins
                                userChoseTargetLocation = true
                            }
                        }
                    }
                }
            }
            val postPaddingLabel = stringResource(Res.string.recordings_post_padding_label)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(postPaddingLabel, color = DialbirdTextMuted, fontSize = 12.sp)
                FlowRow(modifier = Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    DvrPaddingPolicy.postChoices(uiState.dvrPostPaddingMin).forEach { mins ->
                        val lbl = stringResource(Res.string.common_minutes_plus_label, mins)
                        DialbirdActionPill(
                            lbl,
                            selected = postPaddingMin == mins,
                            selectable = true,
                            accentTint = DialbirdGold,
                            contentDescription = "$postPaddingLabel: $lbl",
                        ) {
                            userEditedPostPadding = true
                            postPaddingMin = mins
                            userChoseTargetLocation = true
                        }
                    }
                }
            }
            if (canServerRecord) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(Res.string.recordings_target_label), color = DialbirdTextMuted, fontSize = 12.sp)
                    FlowRow(modifier = Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        DialbirdActionPill(
                            label = stringResource(Res.string.recordings_target_dispatcharr),
                            selected = targetingServer,
                            selectable = true,
                            accentTint = DialbirdGold,
                        ) {
                            userChoseTargetLocation = true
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
                            userChoseTargetLocation = true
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
                        onCheckedChange = {
                            followCapture = it
                            userChoseTargetLocation = true
                            confirmPreemption = false
                        },
                    )
                }
                if (confirmPreemption) Text(stringResource(Res.string.recordings_preemption_warning, channel.title), color = DialbirdAccentText)
                else Text(storageSummary, color = DialbirdTextMuted)
                if (PlatformSystemInfo.sdkInt >= 35) {
                    Text(stringResource(Res.string.recordings_android15_limit_note), color = DialbirdTextMuted)
                }
                if (timed && !exact && PlatformSystemInfo.sdkInt >= 31) {
                    Text(stringResource(Res.string.recordings_alarm_permission_prompt), color = DialbirdTextMuted)
                }
                if (PlatformSystemInfo.sdkInt >= 33 && !hasNotificationPermission) {
                    DialbirdActionPill(stringResource(Res.string.recordings_enable_notifications)) {
                        requestNotifyPermission()
                        hasNotificationPermission = platformUi.hasNotificationPermission()
                        notifyPromptCount++
                    }
                }
            }
            if (inlineActions) controls()
        }
        LaunchedEffect(confirmPreemption) {
            if (confirmPreemption) runCatching { first.requestFocus() }
        }
    }

}

@Composable
internal fun RecordingChannelPickerDialog(
    channels: List<ChannelEntity>,
    onSelect: (ChannelEntity) -> Unit,
    onDismiss: () -> Unit,
) {
    var search by remember { mutableStateOf("") }
    val pickerFiltered = rememberDebouncedFilteredChannels(channels = channels, query = search)
    val pickerInitialFocus = remember { FocusRequester() }
    AdaptiveDialogScaffold(
        title = stringResource(Res.string.recordings_choose_channel),
        onDismissRequest = onDismiss,
        maxWidth = 520.dp,
        initialFocusRequester = pickerInitialFocus,
    ) {
        RecordingChannelChoices(
            channels = pickerFiltered,
            query = search,
            onQueryChange = { search = it },
            searchFocus = pickerInitialFocus,
            onSelect = onSelect,
        )
    }
}

// Keep the search box and results in one scroll region. At 200% on a short TV or
// above a phone IME, a fixed search field can otherwise consume the entire list.
@Composable
internal fun ColumnScope.RecordingChannelChoices(
    channels: List<ChannelEntity>,
    query: String,
    onQueryChange: (String) -> Unit,
    searchFocus: FocusRequester,
    onSelect: (ChannelEntity) -> Unit,
) {
    LazyColumn(
        modifier = Modifier.fillMaxWidth().heightIn(max = 480.dp).weight(1f, fill = false),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        item(key = "rec_search", contentType = "rec_picker_search") {
            ClubhouseTextField(
                value = query,
                onValueChange = onQueryChange,
                label = { Text(stringResource(Res.string.recordings_search_channels)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().focusRequester(searchFocus),
            )
        }
        if (channels.isEmpty()) {
            item(key = "rec_empty", contentType = "rec_picker_empty") {
                Text(
                    stringResource(Res.string.browse_no_matching_channels),
                    color = DialbirdTextMuted,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }
        items(channels, key = { "rec_channel_${it.channelId}" }, contentType = { "rec_picker_ch" }) { ch ->
            DialbirdActionPill(ch.title, modifier = Modifier.fillMaxWidth()) { onSelect(ch) }
        }
    }
}
