package com.dialbird.app.ui.recording

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.ingest.DispatcharrDvrPrivilege
import com.dialbird.app.data.ingest.DispatcharrRecordingStatus
import com.dialbird.app.data.ingest.DispatcharrServerRecording
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.recording.CommercialSkipMarkers
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingOrigin
import com.dialbird.app.recording.SmbSharedDvrIndex
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.TvFocusRestoreScope
import com.dialbird.app.ui.theme.*
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource
import java.util.Locale
import java.util.TimeZone

internal val RecordingCardShape = RoundedCornerShape(10.dp)
internal val AutoDvrCardShape = RoundedCornerShape(12.dp)
internal val AutoDvrSwitchRingShape = RoundedCornerShape(20.dp)

@Composable
internal fun mapRecordingStatusAndDetail(item: Recording): Pair<String, String> =
    stringResource(DialbirdStringMappers.recordingStatusLabelRes(item)) to
        DialbirdStringMappers.localizedRecordingDetail(item)


@Composable
private fun RecordingResumeProgress(resumeProgress: PlaybackProgressEntity, isRtl: Boolean) {
    val totalDurMs = resumeProgress.durationMs.coerceAtLeast(0L)
    val progressFraction = if (totalDurMs > 0L) {
        (resumeProgress.positionMs.toFloat() / totalDurMs).coerceIn(0f, 1f)
    } else 0f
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
                        .semantics { progressBarRangeInfo = ProgressBarRangeInfo(progressFraction, 0f..1f) }
                        .drawBehind {
                            val r = size.height / 2f
                            drawRoundRect(barTrack, cornerRadius = CornerRadius(r, r))
                            drawRoundRect(
                                barFill,
                                size = Size(size.width * progressFraction, size.height),
                                cornerRadius = CornerRadius(r, r),
                            )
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DispatcharrRecordingCard(
    rec: DispatcharrServerRecording,
    privilege: DispatcharrDvrPrivilege,
    isMutationRestricted: Boolean,
    replaysLocked: Boolean,
    savedProgress: PlaybackProgressEntity?,
    zone: TimeZone,
    use24HourTime: Boolean,
    activeLocale: Locale,
    isRtl: Boolean,
    focusRestore: TvFocusRestoreScope,
    onPlay: (playFocusKey: String, restart: Boolean) -> Unit,
    onStop: () -> Unit,
    onDelete: (delFocusKey: String) -> Unit,
) {
    val canManage = privilege == DispatcharrDvrPrivilege.MANAGE && !isMutationRestricted
    val statusLabel = stringResource(
        when (rec.status) {
            DispatcharrRecordingStatus.SCHEDULED -> Res.string.recordings_status_scheduled
            DispatcharrRecordingStatus.RECORDING -> Res.string.recordings_status_recording
            DispatcharrRecordingStatus.COMPLETED -> Res.string.recordings_status_saved
            DispatcharrRecordingStatus.FAILED -> Res.string.recordings_status_failed
            DispatcharrRecordingStatus.STOPPED -> Res.string.recordings_status_stopped
            DispatcharrRecordingStatus.UNKNOWN -> Res.string.recordings_status_saved
        },
    )
    val statusTint = when (rec.status) {
        DispatcharrRecordingStatus.RECORDING -> DialbirdRose
        DispatcharrRecordingStatus.COMPLETED -> DialbirdLiveGreen
        DispatcharrRecordingStatus.SCHEDULED -> DialbirdAccentText
        DispatcharrRecordingStatus.FAILED -> DialbirdRose
        else -> DialbirdTextMuted
    }
    val startDateText = remember(rec.startEpochSec, zone, use24HourTime, activeLocale) {
        if (rec.startEpochSec > 0L) {
            readableDateTimeLabel(rec.startEpochSec * 1000L, zone, use24HourTime, activeLocale)
        } else {
            ""
        }
    }
    // A capability refresh may revoke access while an older row is still on screen.
    // Use the current source privilege for both the bookmark and its launch actions.
    val canView = privilege == DispatcharrDvrPrivilege.VIEW || privilege == DispatcharrDvrPrivilege.MANAGE
    val playable = canView && !replaysLocked && rec.fileUrl.isNotBlank() && when (rec.status) {
        DispatcharrRecordingStatus.COMPLETED,
        DispatcharrRecordingStatus.RECORDING,
        DispatcharrRecordingStatus.STOPPED -> true
        else -> false
    }
    val resume = savedProgress.takeIf { playable }
    var cardFocused by remember(rec.sourceId, rec.id) { mutableStateOf(false) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RecordingCardShape)
            .background(if (cardFocused) DialbirdCardSurfaceFocused else DialbirdCardSurface)
            .drawWithCache {
                val railW = 3.dp.toPx()
                val x = if (isRtl) size.width - railW else 0f
                val origin = Offset(x, 0f)
                val railSize = Size(railW, size.height)
                onDrawBehind {
                    drawRect(color = statusTint, topLeft = origin, size = railSize)
                }
            }
            .border(1.dp, if (cardFocused) DialbirdBorderSubtle else DialbirdCardDivider, RecordingCardShape)
            .onFocusChanged { cardFocused = it.hasFocus }
            .padding(start = 15.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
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
            DialbirdMetadataTag(text = stringResource(Res.string.source_type_dispatcharr), tint = DialbirdGold)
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
        resume?.let { RecordingResumeProgress(it, isRtl) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (playable) {
                val playFocusKey = "server_play_${rec.sourceId}_${rec.id}"
                DialbirdActionPill(
                    label = stringResource(if (resume != null) Res.string.common_resume else Res.string.common_play),
                    selected = true,
                    focusRequester = focusRestore.rememberRequester(playFocusKey),
                ) {
                    onPlay(playFocusKey, false)
                }
                if (resume != null) {
                    DialbirdActionPill(stringResource(Res.string.player_start_over)) {
                        // Mark the always-present playFocusKey so TV focus returns to this card even
                        // after the bookmark (and this Start Over pill) disappears.
                        onPlay(playFocusKey, true)
                    }
                }
            }
            if (canManage && rec.status == DispatcharrRecordingStatus.RECORDING) {
                DialbirdActionPill(
                    label = stringResource(Res.string.player_stop_recording),
                    accentTint = DialbirdRose,
                    onClick = onStop,
                )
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
                    onDelete(delFocusKey)
                }
            }
        }
    }
}

internal fun isStaleSharedNasRecording(item: Recording, nowMs: Long): Boolean =
    item.sourceId == Recording.NAS_SHARED_SOURCE_ID &&
        item.status == Recording.ACTIVE &&
        item.endMs > 0L &&
        item.endMs + SmbSharedDvrIndex.STALE_ACTIVE_GRACE_MS < nowMs

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LocalRecordingCard(
    item: Recording,
    isChasePlayReady: Boolean,
    progress: PlaybackProgressEntity?,
    replaysLocked: Boolean,
    mutationRestricted: Boolean,
    canMoveToTrash: Boolean,
    zone: TimeZone,
    use24HourTime: Boolean,
    activeLocale: Locale,
    isRtl: Boolean,
    restoreRequester: FocusRequester?,
    focusRestore: TvFocusRestoreScope,
    onPlay: (restart: Boolean) -> Unit,
    onStop: () -> Unit,
    onMoveToTrash: () -> Unit,
    onDelete: (rmFocusKey: String) -> Unit,
    onOpenMore: (moreFocusKey: String) -> Unit,
) {
    val (displayStatus, displayDetail) = mapRecordingStatusAndDetail(item)
    val resumeProgress = progress.takeUnless { replaysLocked }
    val canResume = resumeProgress != null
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
    val dateLabel = remember(item.startMs, zone, use24HourTime, activeLocale) {
        readableDateTimeLabel(item.startMs, zone, use24HourTime, activeLocale)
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
        // D02: Prioritize recording condition/status, channel, and time; technical origin/storage/ad/device
        // badges are shown on demand inside the secondary More menu alongside permanent deletion.
        DialbirdMetadataTag(
            text = if (item.status == Recording.ACTIVE && isChasePlayReady) {
                stringResource(Res.string.recordings_badge_chase_play)
            } else {
                displayStatus
            },
            tint = statusBadgeTint,
        )
        val metaParts = listOf(item.channelTitle, dateLabel).filter { it.isNotBlank() }
        Text(metaParts.joinToString(" · "), color = DialbirdTextMuted, style = TabularTextStyle, fontSize = 13.sp)
        if (displayDetail.isNotBlank()) Text(displayDetail, color = DialbirdTextMuted, fontSize = 12.sp)
        resumeProgress?.let { RecordingResumeProgress(it, isRtl) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (!replaysLocked && (item.status == Recording.COMPLETE || item.status == Recording.PARTIAL)) {
                DialbirdActionPill(
                    label = stringResource(if (canResume) Res.string.common_resume else Res.string.common_play),
                    selected = true,
                    focusRequester = restoreRequester,
                ) {
                    onPlay(false)
                }
                if (canResume) {
                    DialbirdActionPill(stringResource(Res.string.player_start_over)) {
                        // Do not clear local progress before SavedPlayer opens; SavedPlayer clears
                        // the bookmark only after playback actually starts and advances.
                        onPlay(true)
                    }
                }
            } else if (item.status == Recording.ACTIVE) {
                DialbirdActionPill(
                    label = stringResource(if (isChasePlayReady) Res.string.recordings_play_chase_play else Res.string.recordings_buffering),
                    selected = isChasePlayReady,
                    accentTint = if (isChasePlayReady) DialbirdLiveGreen else null,
                    focusRequester = restoreRequester,
                    enabled = isChasePlayReady && !replaysLocked,
                ) {
                    onPlay(false)
                }
            }
            val isStaleSharedNas = item.status == Recording.ACTIVE && item.sourceId == Recording.NAS_SHARED_SOURCE_ID &&
                isStaleSharedNasRecording(item, LocalMinuteClockEpoch.current)
            if (item.status == Recording.ACTIVE && !isStaleSharedNas) {
                if (!mutationRestricted && item.sourceId != Recording.NAS_SHARED_SOURCE_ID) {
                    DialbirdActionPill(
                        stringResource(Res.string.player_stop_recording),
                        accentTint = DialbirdRose,
                        onClick = onStop,
                    )
                }
            } else if (!mutationRestricted) {
                if (canMoveToTrash) {
                    DialbirdActionPill(
                        stringResource(Res.string.recordings_move_to_trash),
                        onClick = onMoveToTrash,
                    )
                }
                if (item.status == Recording.SCHEDULED) {
                    val rmKey = "rm_${item.id}"
                    DialbirdActionPill(
                        stringResource(Res.string.recordings_cancel_schedule),
                        accentTint = DialbirdRose,
                        focusRequester = focusRestore.rememberRequester(rmKey),
                    ) {
                        onDelete(rmKey)
                    }
                }
            }
            val moreKey = "more_${item.id}"
            DialbirdActionPill(
                label = stringResource(Res.string.common_more),
                focusRequester = focusRestore.rememberRequester(moreKey),
            ) {
                onOpenMore(moreKey)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RecordingDetailsAndActionsDialog(
    item: Recording,
    canDeletePermanently: Boolean,
    zone: TimeZone,
    use24HourTime: Boolean,
    activeLocale: Locale,
    onDeletePermanently: () -> Unit,
    onDismiss: () -> Unit,
) {
    val (_, displayDetail) = mapRecordingStatusAndDetail(item)
    val dateLabel = remember(item.startMs, zone, use24HourTime, activeLocale) {
        readableDateTimeLabel(item.startMs, zone, use24HourTime, activeLocale)
    }
    val adMarkerCount = remember(item.adMarkersJson) { CommercialSkipMarkers.decode(item.adMarkersJson).size }
    val originRes = when (item.origin) {
        RecordingOrigin.SMB_NAS -> Res.string.recordings_origin_smb_nas
        RecordingOrigin.DISPATCHARR_SERVER -> Res.string.source_type_dispatcharr
        RecordingOrigin.THIS_DEVICE -> Res.string.recordings_target_this_device
    }
    AdaptiveDialogScaffold(
        title = item.title,
        onDismissRequest = onDismiss,
        maxWidth = 480.dp,
        autoFocusCloseOnTv = true,
        footer = if (canDeletePermanently) {
            {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.recordings_permanent_delete),
                        accentTint = DialbirdRose,
                        onClick = onDeletePermanently,
                    )
                }
            }
        } else null,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val metaParts = listOf(item.channelTitle, dateLabel).filter { it.isNotBlank() }
            if (metaParts.isNotEmpty()) {
                Text(metaParts.joinToString(" · "), color = DialbirdTextMuted, style = TabularTextStyle, fontSize = 13.sp)
            }
            if (displayDetail.isNotBlank()) {
                Text(displayDetail, color = DialbirdTextMuted, fontSize = 12.sp)
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DialbirdMetadataTag(text = stringResource(originRes), tint = DialbirdAccentText)
                val (storageRes, storageTint) = when {
                    item.isSmbStored -> Res.string.recordings_badge_nas_smb to DialbirdAccentText
                    item.isExternalStorage -> Res.string.recordings_badge_external_saf to DialbirdAccentText
                    else -> Res.string.recordings_badge_internal to DialbirdTextMuted
                }
                DialbirdMetadataTag(text = stringResource(storageRes), tint = storageTint)
                if (adMarkerCount > 0) {
                    DialbirdMetadataTag(
                        text = org.jetbrains.compose.resources.pluralStringResource(Res.plurals.recordings_badge_ad_breaks_plural, adMarkerCount, adMarkerCount),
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
                if (item.prePaddingMinutes > 0) {
                    DialbirdMetadataTag(
                        text = stringResource(Res.string.recordings_pre_pad_tag, item.prePaddingMinutes),
                        tint = DialbirdTextMuted,
                    )
                }
                if (item.postPaddingMinutes > 0) {
                    DialbirdMetadataTag(
                        text = stringResource(Res.string.recordings_overtime_pad_tag, item.postPaddingMinutes),
                        tint = DialbirdTextMuted,
                    )
                }
            }
        }
    }
}
