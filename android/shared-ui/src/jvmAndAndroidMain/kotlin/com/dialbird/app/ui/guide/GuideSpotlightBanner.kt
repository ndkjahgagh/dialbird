package com.dialbird.app.ui.guide

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.data.config.DvrPaddingPolicy
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.data.ingest.DispatcharrRecordingStatus
import com.dialbird.app.data.ingest.DispatcharrServerRecording
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.recording.Recording
import com.dialbird.app.sports.EpgSelectionPolicy
import com.dialbird.app.ui.PlatformVideoSurface
import com.dialbird.app.ui.collectAsStateMultiplatform
import com.dialbird.app.ui.isDpadDownKey
import com.dialbird.app.ui.isDpadUpKey
import com.dialbird.app.ui.theme.ChannelBadgeOrLogo
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.CinemaTokens
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdFavoritePill
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.ui.theme.formatEpochClock
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import org.jetbrains.compose.resources.stringResource
import java.util.TimeZone

internal const val GUIDE_PREVIEW_PENDING_DELAY_MS: Long = 350L

enum class GuideGapState {
    NONE,
    LOADING,
    UNKNOWN,
    UNAVAILABLE,
}

internal enum class GuideFocusOriginType {
    CHANNEL,
    PROGRAM,
    GAP,
}

internal data class GuideFocusRestoreTarget(
    val channelId: String,
    val programStartSec: Long? = null,
    val gapStartSec: Long? = null,
    val originType: GuideFocusOriginType = GuideFocusOriginType.CHANNEL,
)

internal enum class GuidePreviewVisualState {
    IDLE,
    STARTING,
    PENDING,
    PLAYING,
    UNAVAILABLE,
}

internal fun resolveGuidePreviewVisualState(
    targetChannelId: String?,
    slot0: PlayerSlotState?,
    failedChannelId: String?,
    pendingDelayElapsed: Boolean,
): GuidePreviewVisualState {
    if (targetChannelId.isNullOrBlank()) return GuidePreviewVisualState.IDLE
    if (failedChannelId == targetChannelId) return GuidePreviewVisualState.UNAVAILABLE
    if (slot0 != null && slot0.channelId == targetChannelId) {
        if (slot0.status == SlotPlaybackStatus.ERROR) return GuidePreviewVisualState.UNAVAILABLE
        if (slot0.firstFrameRendered) return GuidePreviewVisualState.PLAYING
    }
    return if (pendingDelayElapsed) GuidePreviewVisualState.PENDING else GuidePreviewVisualState.STARTING
}

internal enum class GuideProgramReplayEligibility {
    DIRECT,
    SYNTHETIC,
    EXPIRED,
    LOCKED,
    NONE,
}

internal enum class GuideProgramTimeBand {
    PAST,
    LIVE,
    FUTURE,
}

internal enum class GuideProgramRecordingStatus {
    NONE,
    SCHEDULED,
    RECORDING,
}

internal enum class GuideProgramActionKind {
    WATCH_LIVE,
    TUNE_CHANNEL,
    PLAY_CATCHUP,
    START_OVER,
    PLAY_SYNTHETIC_CATCHUP,
    SAVE_CATCHUP,
    VIEW_RECORDING_STATUS,
    SCHEDULE_RECORDING,
    RECORD_PROGRAM,
    SET_REMINDER,
    CANCEL_REMINDER,
    FOLLOW_PROGRAMME,
    UNFOLLOW_PROGRAMME,
    CHANNEL_OPTIONS,
}

internal data class GuideProgramActionItem(
    val kind: GuideProgramActionKind,
    val isPrimary: Boolean = false,
    val isSecondary: Boolean = false,
    val isInitialFocus: Boolean = false,
)

internal data class GuideProgramActionPlan(
    val timeBand: GuideProgramTimeBand,
    val replayEligibility: GuideProgramReplayEligibility,
    val recordingStatus: GuideProgramRecordingStatus,
    val recordingMatch: GuideRecordingMatch?,
    val existingReminder: ReminderEntity?,
    val actions: List<GuideProgramActionItem>,
) {
    val primaryAction: GuideProgramActionItem?
        get() = actions.firstOrNull { it.isPrimary } ?: actions.firstOrNull()
    val initialFocusAction: GuideProgramActionItem?
        get() = actions.firstOrNull { it.isInitialFocus } ?: primaryAction
}

internal fun isProgramSyntheticCatchupEligible(
    channel: ChannelEntity,
    program: EpgProgramEntity,
    nowSec: Long,
    catchupCapableSourceIds: Set<String>,
): Boolean {
    if (channel.catchupDisabled) return false
    val capable = channel.hasCatchup ||
        channel.catchupDays > 0 ||
        channel.catchupSource.isNotBlank() ||
        channel.catchupType.isNotBlank() ||
        channel.sourceId in catchupCapableSourceIds
    if (!capable) return false
    val startSec = program.providerStartEpochSec()
    if (startSec <= 0L || program.startEpochSec >= nowSec || startSec >= nowSec) return false
    val maxDays = channel.catchupDays.takeIf { it > 0 } ?: 7
    val endSec = program.providerEndEpochSec()
    val effectiveEnd = if (endSec > startSec) endSec else startSec + 3600L
    return (nowSec - effectiveEnd) <= maxDays * 86_400L
}

internal fun resolveGuideProgramReplayEligibility(
    channel: ChannelEntity,
    program: EpgProgramEntity,
    nowSec: Long,
    allowCatchup: Boolean,
    isSyntheticCatchupEligible: Boolean,
): GuideProgramReplayEligibility {
    if (channel.catchupDisabled) return GuideProgramReplayEligibility.NONE
    val directAvailable = StreamUrlResolver.isCatchupAvailable(channel, program, nowSec)
    val isPast = program.endEpochSec <= nowSec
    if (!allowCatchup) {
        return if (directAvailable || (isPast && (isSyntheticCatchupEligible || channel.hasCatchup))) {
            GuideProgramReplayEligibility.LOCKED
        } else {
            GuideProgramReplayEligibility.NONE
        }
    }
    return when {
        directAvailable -> GuideProgramReplayEligibility.DIRECT
        isPast && isSyntheticCatchupEligible -> GuideProgramReplayEligibility.SYNTHETIC
        isPast && channel.hasCatchup -> GuideProgramReplayEligibility.EXPIRED
        else -> GuideProgramReplayEligibility.NONE
    }
}

internal fun findMatchingGuideRecordingStatus(
    channel: ChannelEntity,
    program: EpgProgramEntity,
    recordings: List<Recording>,
    dispatcharrRecordings: List<DispatcharrServerRecording>,
): GuideProgramRecordingStatus =
    findGuideRecording(channel, program, recordings, dispatcharrRecordings)?.status ?: GuideProgramRecordingStatus.NONE

internal data class GuideRecordingMatch(
    val status: GuideProgramRecordingStatus,
    val local: Recording? = null,
    val server: DispatcharrServerRecording? = null,
)

/** Built once for each DVR snapshot, independent of the focused channel or airing. */
internal class GuideRecordingIndex(recordings: List<Recording>, server: List<DispatcharrServerRecording>) {
    val local = recordings.filter { it.status == Recording.ACTIVE || it.status == Recording.SCHEDULED }
        .groupBy { it.channelId }
    val byId = server.groupBy { it.sourceId to it.channelId }
    val byName = server.groupBy { it.sourceId to it.channelName.trim().lowercase() }
        .mapValues { (_, rows) -> rows.map { it.channelId }.distinct().singleOrNull() }
    val compact = byId.keys.associate { (source, id) ->
        (source to com.dialbird.app.data.mapping.SmartChannelMapper.makeDeterministicChannelId(source, "dsp:xc:$id")) to id
    }
}

internal fun findGuideRecording(
    channel: ChannelEntity,
    program: EpgProgramEntity,
    recordings: List<Recording>,
    dispatcharrRecordings: List<DispatcharrServerRecording>,
    index: GuideRecordingIndex = GuideRecordingIndex(recordings, dispatcharrRecordings),
): GuideRecordingMatch? {
    var scheduled: GuideRecordingMatch? = null
    val progStart = program.startEpochSec
    val progEnd = program.endEpochSec
    val midpoint = progStart + (progEnd - progStart) / 2
    for (rec in index.local[channel.channelId].orEmpty()) {
        val recStart = rec.startMs / 1000L + rec.prePaddingMinutes * 60L
        val recEnd = rec.endMs / 1000L - rec.postPaddingMinutes * 60L
        if (recStart >= progEnd || recEnd <= progStart || recEnd <= recStart) continue
        val exact = recStart == progStart && recEnd == progEnd
        val sameTitle = program.title.isNotBlank() && rec.title.trim().equals(program.title.trim(), ignoreCase = true)
        val joinedLive = rec.status == Recording.ACTIVE && recStart >= progStart && recEnd == progEnd
        if (!exact && !(sameTitle && (joinedLive || midpoint in recStart until recEnd))) continue
        when (rec.status) {
            Recording.ACTIVE -> return GuideRecordingMatch(GuideProgramRecordingStatus.RECORDING, local = rec)
            Recording.SCHEDULED -> if (scheduled == null) scheduled = GuideRecordingMatch(GuideProgramRecordingStatus.SCHEDULED, local = rec)
        }
    }
    if (index.byId.isEmpty()) return scheduled
    val streamKey = com.dialbird.app.data.ingest.DispatcharrUrls.channelKeyFromStreamUrl(channel.streamRef)
    val mappedId = streamKey?.takeIf { it.startsWith("xc:") }?.removePrefix("xc:")?.toIntOrNull()
        ?: if (streamKey == null) index.compact[channel.sourceId to channel.channelId] else null
    val serverId = mappedId ?: channel.title.trim().takeIf { it.isNotEmpty() }?.let {
        index.byName[channel.sourceId to it.lowercase()]
    } ?: return scheduled
    // Dispatcharr includes padding in the interval. Mere overlap cannot authorize cancellation.
    index.byId[channel.sourceId to serverId].orEmpty().singleOrNull { rec ->
        rec.matchesGuideAiring(program)
    }?.let { rec ->
        when (rec.status) {
            DispatcharrRecordingStatus.RECORDING -> return GuideRecordingMatch(GuideProgramRecordingStatus.RECORDING, server = rec)
            DispatcharrRecordingStatus.SCHEDULED -> if (scheduled == null) scheduled = GuideRecordingMatch(GuideProgramRecordingStatus.SCHEDULED, server = rec)
            else -> Unit
        }
    }
    return scheduled
}

private fun DispatcharrServerRecording.matchesGuideAiring(program: EpgProgramEntity): Boolean {
    if (status != DispatcharrRecordingStatus.SCHEDULED && status != DispatcharrRecordingStatus.RECORDING) return false
    val start = program.startEpochSec
    val end = program.endEpochSec
    if (start >= end || startEpochSec >= end || endEpochSec < end) return false
    if (startEpochSec == start && endEpochSec == end) return true
    if (program.title.isBlank() || !title.trim().equals(program.title.trim(), ignoreCase = true)) return false

    // A booking made during a show starts near "now". Before a show, the server may
    // shorten pre-padding, but it cannot start a half-hour early for a five-minute pad.
    val maxPreSec = DvrPaddingPolicy.PRE_OPTIONS_MIN.max() * 60L
    if (startEpochSec < start - maxPreSec) return false
    if (startEpochSec > start && status != DispatcharrRecordingStatus.RECORDING) return false
    if (DvrPaddingPolicy.POST_OPTIONS_MIN.none { endEpochSec == end + it * 60L }) return false

    // A long tail can put the midpoint on the next same-title show. Unless the
    // interval ends with this airing and starts inside it, require more than a
    // pre-pad of overlap. Two adjacent rows cannot both pass these bounds.
    if (startEpochSec >= start && endEpochSec == end) return true
    return end - maxOf(start, startEpochSec) > maxPreSec
}

/** Single shared action ordering & eligibility resolver for Spotlight, ProgramDetailDialog, and Search (G01, G03, G11). */
internal fun resolveGuideProgramActionPlan(
    channel: ChannelEntity,
    program: EpgProgramEntity,
    nowSec: Long,
    reminders: List<ReminderEntity>,
    recordings: List<Recording> = emptyList(),
    dispatcharrRecordings: List<DispatcharrServerRecording> = emptyList(),
    allowCatchup: Boolean = true,
    isSyntheticCatchupEligible: Boolean = false,
    canSaveCatchup: Boolean = false,
    canRecord: Boolean = true,
    canManageReminders: Boolean = true,
    canFollowProgramme: Boolean = true,
    isFollowedProgramme: Boolean = false,
    includeSecondaryDialogActions: Boolean = true,
    recordingIndex: GuideRecordingIndex = GuideRecordingIndex(recordings, dispatcharrRecordings),
): GuideProgramActionPlan {
    val timeBand = when {
        nowSec in program.startEpochSec until program.endEpochSec -> GuideProgramTimeBand.LIVE
        program.endEpochSec <= nowSec -> GuideProgramTimeBand.PAST
        else -> GuideProgramTimeBand.FUTURE
    }
    val replayEligibility = resolveGuideProgramReplayEligibility(
        channel = channel,
        program = program,
        nowSec = nowSec,
        allowCatchup = allowCatchup,
        isSyntheticCatchupEligible = isSyntheticCatchupEligible,
    )
    val recordingMatch = if (timeBand == GuideProgramTimeBand.PAST) null else {
        findGuideRecording(channel, program, recordings, dispatcharrRecordings, recordingIndex)
    }
    val recordingStatus = recordingMatch?.status ?: GuideProgramRecordingStatus.NONE
    val existingReminder = reminders.firstOrNull {
        it.channelId == channel.channelId && it.triggerEpochSec == program.startEpochSec
    }
    val actions = buildList {
        when (timeBand) {
            GuideProgramTimeBand.LIVE -> {
                add(GuideProgramActionItem(GuideProgramActionKind.WATCH_LIVE, isPrimary = true, isInitialFocus = true))
                if (replayEligibility == GuideProgramReplayEligibility.DIRECT) {
                    add(GuideProgramActionItem(GuideProgramActionKind.START_OVER, isSecondary = true))
                }
                if (recordingStatus == GuideProgramRecordingStatus.RECORDING) {
                    add(GuideProgramActionItem(GuideProgramActionKind.VIEW_RECORDING_STATUS, isSecondary = true))
                } else if (recordingStatus == GuideProgramRecordingStatus.SCHEDULED) {
                    add(GuideProgramActionItem(GuideProgramActionKind.VIEW_RECORDING_STATUS, isSecondary = true))
                } else if (canRecord) {
                    add(GuideProgramActionItem(GuideProgramActionKind.RECORD_PROGRAM, isSecondary = true))
                }
            }
            GuideProgramTimeBand.PAST -> {
                when (replayEligibility) {
                    GuideProgramReplayEligibility.DIRECT -> {
                        add(GuideProgramActionItem(GuideProgramActionKind.PLAY_CATCHUP, isPrimary = true, isInitialFocus = true))
                        if (includeSecondaryDialogActions && canSaveCatchup) {
                            add(GuideProgramActionItem(GuideProgramActionKind.SAVE_CATCHUP, isSecondary = true))
                        }
                        add(GuideProgramActionItem(GuideProgramActionKind.TUNE_CHANNEL, isSecondary = true))
                    }
                    GuideProgramReplayEligibility.SYNTHETIC -> {
                        add(GuideProgramActionItem(GuideProgramActionKind.PLAY_SYNTHETIC_CATCHUP, isPrimary = true, isInitialFocus = true))
                        add(GuideProgramActionItem(GuideProgramActionKind.TUNE_CHANNEL, isSecondary = true))
                    }
                    else -> {
                        add(GuideProgramActionItem(GuideProgramActionKind.TUNE_CHANNEL, isPrimary = true, isInitialFocus = true))
                    }
                }
            }
            GuideProgramTimeBand.FUTURE -> {
                val reminderKind = if (existingReminder != null) {
                    GuideProgramActionKind.CANCEL_REMINDER
                } else {
                    GuideProgramActionKind.SET_REMINDER
                }
                when {
                    recordingStatus != GuideProgramRecordingStatus.NONE -> {
                        add(GuideProgramActionItem(GuideProgramActionKind.VIEW_RECORDING_STATUS, isPrimary = true, isInitialFocus = true))
                        if (canManageReminders) {
                            add(GuideProgramActionItem(reminderKind, isSecondary = true))
                        }
                        add(GuideProgramActionItem(GuideProgramActionKind.TUNE_CHANNEL, isSecondary = true))
                    }
                    canRecord -> {
                        add(GuideProgramActionItem(GuideProgramActionKind.SCHEDULE_RECORDING, isPrimary = true, isInitialFocus = true))
                        if (canManageReminders) {
                            add(GuideProgramActionItem(reminderKind, isSecondary = true))
                        }
                        add(GuideProgramActionItem(GuideProgramActionKind.TUNE_CHANNEL, isSecondary = true))
                    }
                    canManageReminders -> {
                        add(GuideProgramActionItem(reminderKind, isPrimary = true, isInitialFocus = true))
                        add(GuideProgramActionItem(GuideProgramActionKind.TUNE_CHANNEL, isSecondary = true))
                    }
                    else -> {
                        add(GuideProgramActionItem(GuideProgramActionKind.TUNE_CHANNEL, isPrimary = true, isInitialFocus = true))
                    }
                }
            }
        }
        if (includeSecondaryDialogActions) {
            if (program.title.isNotBlank() && canFollowProgramme) {
                add(
                    GuideProgramActionItem(
                        if (isFollowedProgramme) GuideProgramActionKind.UNFOLLOW_PROGRAMME else GuideProgramActionKind.FOLLOW_PROGRAMME,
                    ),
                )
            }
            add(GuideProgramActionItem(GuideProgramActionKind.CHANNEL_OPTIONS))
        }
    }
    return GuideProgramActionPlan(
        timeBand = timeBand,
        replayEligibility = replayEligibility,
        recordingStatus = recordingStatus,
        recordingMatch = recordingMatch,
        existingReminder = existingReminder,
        actions = actions,
    )
}

internal data class GuideHoverCandidate(
    val channelId: String,
    val programStartSec: Long? = null,
    val gapStartSec: Long? = null,
    val gapEndSec: Long? = null,
    val gapState: GuideGapState = GuideGapState.NONE,
)

@Stable
internal class GuideSpotlightFocusState(
    initialChannelId: String? = null,
    initialProgramStart: Long? = null,
    initialAnchorEpoch: Long = 0L,
) {
    var focusedChannelId by mutableStateOf(initialChannelId)
    var focusedProgramStart by mutableStateOf(initialProgramStart)
    var focusedGapStartSec by mutableStateOf<Long?>(null)
    var focusedGapEndSec by mutableStateOf<Long?>(null)
    var focusedGapState by mutableStateOf(GuideGapState.NONE)

    // Pointer hover preview overlay metadata (N01): never modifies keyboard focus or tuning.
    var pendingHover by mutableStateOf<GuideHoverCandidate?>(null)
    var hoverChannelId by mutableStateOf<String?>(null)
    var hoverProgramStart by mutableStateOf<Long?>(null)
    var hoverGapStartSec by mutableStateOf<Long?>(null)
    var hoverGapEndSec by mutableStateOf<Long?>(null)
    var hoverGapState by mutableStateOf(GuideGapState.NONE)

    // Navigation bookkeeping fields read only in key handlers / vertical jumps (no lazy row recomposition).
    var focusedRowIndex: Int by mutableIntStateOf(0)
    var anchorTimeEpoch: Long = initialAnchorEpoch
    var isVerticalJumping: Boolean = false

    fun clearHover() {
        if (pendingHover != null) {
            pendingHover = null
        }
        if (hoverChannelId != null) {
            hoverChannelId = null
            hoverProgramStart = null
            hoverGapStartSec = null
            hoverGapEndSec = null
            hoverGapState = GuideGapState.NONE
        }
    }
}

internal data class GuidePreviewSlotVisualState(
    val hasSlot: Boolean = false,
    val slotChannelId: String? = null,
    val status: SlotPlaybackStatus = SlotPlaybackStatus.IDLE,
    val firstFrameRendered: Boolean = false,
    val renderedChannelId: String? = null,
)

internal fun mapGuidePreviewSlotVisualState(slot0: PlayerSlotState?): GuidePreviewSlotVisualState =
    GuidePreviewSlotVisualState(
        hasSlot = slot0 != null,
        slotChannelId = slot0?.channelId?.takeIf { it.isNotBlank() },
        status = slot0?.status ?: SlotPlaybackStatus.IDLE,
        firstFrameRendered = slot0?.firstFrameRendered == true,
        renderedChannelId = slot0?.channelId?.takeIf {
            it.isNotBlank() && slot0.status != SlotPlaybackStatus.ERROR && slot0.firstFrameRendered
        },
    )

internal fun shouldShowPinnedGuideSpotlight(
    isPhoneCompact: Boolean,
    previewInGuide: Boolean,
    autoPreviewInGuide: Boolean,
    isCastActive: Boolean,
    guidePreviewChannelId: String?,
): Boolean {
    if (isPhoneCompact) return false
    val pinPermanently = GuideAutoPreviewPolicy.shouldPinSpotlightHeaderPermanently(
        isPhoneCompact = false,
        previewInGuideEnabled = previewInGuide,
        autoPreviewOnScrollEnabled = autoPreviewInGuide,
        isCastActive = isCastActive,
    )
    val hasActivePreview = previewInGuide && !isCastActive && guidePreviewChannelId != null
    return hasActivePreview || pinPermanently
}

@Composable
private fun GuidePreviewSlotHost(
    playbackEngine: PlaybackEngine,
    previewAllowed: Boolean,
    reservePreviewFrame: Boolean,
    guidePreviewChannelId: String?,
    failedPreviewChannelId: String?,
    bannerChannel: ChannelEntity?,
    activePreviewChannel: ChannelEntity? = null,
    isPhoneCompact: Boolean,
) {
    if (isPhoneCompact) return
    val canQuerySlot = previewAllowed && guidePreviewChannelId != null
    val slotVisual = if (canQuerySlot) {
        val initialSlotVisual = remember(playbackEngine) {
            mapGuidePreviewSlotVisualState(playbackEngine.slots.value[0])
        }
        remember(playbackEngine) {
            playbackEngine.slots
                .map { mapGuidePreviewSlotVisualState(it[0]) }
                .distinctUntilChanged()
        }.collectAsStateMultiplatform(initial = initialSlotVisual).value
    } else {
        GuidePreviewSlotVisualState()
    }
    val bannerId = bannerChannel?.channelId
    // Keep slot 0 attached to its live surface even if focus/hover moves while auto-preview is off.
    val previewDiffersFromBanner = previewAllowed && guidePreviewChannelId != null && guidePreviewChannelId != bannerId
    val activeTargetId = when {
        previewAllowed && guidePreviewChannelId != null -> guidePreviewChannelId
        previewAllowed && failedPreviewChannelId != null && failedPreviewChannelId == bannerId -> failedPreviewChannelId
        else -> null
    }
    var pendingDelayElapsed by remember(activeTargetId) { mutableStateOf(false) }
    val slotMatchesTarget = canQuerySlot && activeTargetId != null && slotVisual.slotChannelId == activeTargetId
    val visualState = remember(activeTargetId, slotMatchesTarget, slotVisual, failedPreviewChannelId, pendingDelayElapsed) {
        val slotState = if (slotMatchesTarget) {
            PlayerSlotState(
                slotId = 0,
                channelId = slotVisual.slotChannelId.orEmpty(),
                status = slotVisual.status,
                firstFrameRendered = slotVisual.firstFrameRendered,
            )
        } else null
        resolveGuidePreviewVisualState(
            targetChannelId = activeTargetId,
            slot0 = slotState,
            failedChannelId = failedPreviewChannelId,
            pendingDelayElapsed = pendingDelayElapsed,
        )
    }
    LaunchedEffect(activeTargetId, visualState) {
        if (activeTargetId != null && visualState == GuidePreviewVisualState.STARTING) {
            delay(GUIDE_PREVIEW_PENDING_DELAY_MS)
            pendingDelayElapsed = true
        }
    }
    val previewHasSlot = canQuerySlot && slotVisual.hasSlot
    val palette = LocalDialbirdColors.current
    val overlayColors = CinemaGlassDarkPalette
    if (previewHasSlot || reservePreviewFrame || previewAllowed) {
        val previewW = 192.dp
        val previewH = 108.dp
        val matchingPreview = previewHasSlot && visualState != GuidePreviewVisualState.UNAVAILABLE
        Box(
            modifier = Modifier
                .width(previewW)
                .height(previewH)
                .clip(GuidePreviewShape)
                .border(
                    CinemaTokens.BorderWidthSemantic,
                    if (visualState == GuidePreviewVisualState.UNAVAILABLE) {
                        palette.error.copy(alpha = 0.72f)
                    } else {
                        palette.textMuted.copy(alpha = 0.22f)
                    },
                    GuidePreviewShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (matchingPreview) {
                PlatformVideoSurface(
                    slotId = 0,
                    aspectMode = VideoAspectMode.FILL,
                    // The preview must follow its rounded Compose clip and placeholder.
                    useTextureView = true,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            if (previewDiffersFromBanner && activePreviewChannel != null && visualState == GuidePreviewVisualState.PLAYING) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(4.dp)
                        .clip(GuideTimeHeaderShape)
                        .background(overlayColors.overlayPanel)
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = activePreviewChannel.title,
                        color = overlayColors.overlayText,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (visualState != GuidePreviewVisualState.PLAYING) {
                val placeholderChannel = if (previewDiffersFromBanner && activePreviewChannel != null) {
                    activePreviewChannel
                } else {
                    bannerChannel
                }
                Box(
                    modifier = Modifier
                        .matchParentSize()
                    .background(remember(palette) {
                        Brush.radialGradient(
                            colors = listOf(
                                palette.accent.copy(alpha = if (palette.isDark) 0.16f else 0.12f),
                                palette.card,
                            ),
                        )
                    }),
                    contentAlignment = Alignment.Center,
                ) {
                    if (placeholderChannel != null) ChannelBadgeOrLogo(channel = placeholderChannel, size = 56.dp)
                    when (visualState) {
                        GuidePreviewVisualState.PENDING -> {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .padding(6.dp)
                                    .clip(GuideTimeHeaderShape)
                                    .background(overlayColors.overlayPanel)
                                    .padding(horizontal = 8.dp, vertical = 2.dp)
                                    .semantics { liveRegion = LiveRegionMode.Polite },
                            ) {
                                Text(
                                    text = stringResource(Res.string.common_loading),
                                    color = overlayColors.overlayText,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                )
                            }
                        }
                        GuidePreviewVisualState.UNAVAILABLE -> {
                            Column(
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .padding(4.dp)
                                    .clip(GuideTimeHeaderShape)
                                    .background(overlayColors.overlayPanel)
                                    .padding(horizontal = 8.dp, vertical = 2.dp)
                                    .semantics { liveRegion = LiveRegionMode.Polite },
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Text(
                                    text = stringResource(Res.string.provider_health_unavailable),
                                    color = overlayColors.overlayErrorText,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        else -> Unit
                    }
                }
            }
        }
    } else if (bannerChannel != null) {
        ChannelBadgeOrLogo(channel = bannerChannel, size = 48.dp)
    }
}

@Composable
internal fun GuideSpotlightBanner(
    onRecordProgram: ((ChannelEntity, EpgProgramEntity) -> Unit)?,
    spotlightState: GuideSpotlightFocusState,
    channels: List<ChannelEntity>,
    rowIndexById: Map<String, Int>? = null,
    activePreview: ChannelEntity?,
    previewAllowed: Boolean,
    guidePreviewChannelId: String?,
    failedPreviewChannelId: String? = null,
    autoPreviewEnabled: Boolean,
    reservePreviewFrame: Boolean,
    lazySliceSlot: (String) -> State<LoadedGuideSlice?>,
    epgByChannelId: Map<String, List<EpgProgramEntity>>,
    favoriteChannelIds: Set<String>,
    nowSecState: State<Long>,
    activeTimeZone: TimeZone,
    use24HourTime: Boolean,
    isPhoneCompact: Boolean,
    viewModel: DialbirdStore,
    onToggleFavorite: (ChannelEntity) -> Unit,
    allowCatchup: Boolean = true,
    catchupCapableSourceIds: Set<String> = emptySet(),
    reminders: List<ReminderEntity> = emptyList(),
    recordings: List<Recording> = emptyList(),
    dispatcharrRecordings: List<DispatcharrServerRecording> = emptyList(),
    canManageReminders: Boolean = true,
    onToggleReminder: ((ChannelEntity, EpgProgramEntity, ReminderEntity?) -> Unit)? = null,
    onOpenProgramDetail: ((ChannelEntity, EpgProgramEntity) -> Unit)? = null,
    onStopPreview: (() -> Unit)? = null,
    onRetryPreview: ((ChannelEntity) -> Unit)? = null,
    actionFocusRequester: FocusRequester? = null,
    onNavigateUp: (() -> Boolean)? = null,
    onNavigateDown: (() -> Boolean)? = null,
) {
    val isTv = LocalIsTvDevice.current
    val actionsFirst = isTv && LocalDensity.current.fontScale > 1.4f
    val palette = LocalDialbirdColors.current
    val activeLocale = rememberActiveDialbirdLocale()
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl

    val activeHoverId = spotlightState.hoverChannelId
    val displayChannelId = activeHoverId ?: spotlightState.focusedChannelId
    val displayProgramStart = if (activeHoverId != null) spotlightState.hoverProgramStart else spotlightState.focusedProgramStart
    val displayGapStart = if (activeHoverId != null) spotlightState.hoverGapStartSec else spotlightState.focusedGapStartSec
    val displayGapEnd = if (activeHoverId != null) spotlightState.hoverGapEndSec else spotlightState.focusedGapEndSec
    val displayGapState = if (activeHoverId != null) spotlightState.hoverGapState else spotlightState.focusedGapState
    val focusedRowIdx = spotlightState.focusedRowIndex

    val fallbackChannelsById = remember(channels, rowIndexById) {
        if (rowIndexById != null) {
            null
        } else {
            HashMap<String, ChannelEntity>(channels.size).apply {
                for (ch in channels) put(ch.channelId, ch)
            }
        }
    }
    val explicitFocused = remember(channels, rowIndexById, fallbackChannelsById, displayChannelId, activeHoverId, focusedRowIdx) {
        fun lookup(id: String): ChannelEntity? =
            if (rowIndexById != null) rowIndexById[id]?.let(channels::getOrNull)
            else fallbackChannelsById?.get(id)
        if (displayChannelId == null) {
            null
        } else if (activeHoverId != null) {
            lookup(activeHoverId)
        } else {
            channels.getOrNull(focusedRowIdx)?.takeIf { it.channelId == displayChannelId }
                ?: lookup(displayChannelId)
        }
    }
    val fCh = explicitFocused ?: activePreview ?: channels.firstOrNull()
    val bannerId = fCh?.channelId
    val isInspectingGap = bannerId != null && bannerId == displayChannelId && displayGapStart != null && displayGapEnd != null
    val bannerLazyPrograms = bannerId?.let { remember(lazySliceSlot, it) { lazySliceSlot(it) }.value?.programs }
    val fProg by remember(bannerId, displayChannelId, displayProgramStart, isInspectingGap, bannerLazyPrograms, epgByChannelId[bannerId], nowSecState) {
        derivedStateOf {
            if (isInspectingGap) return@derivedStateOf null
            val id = bannerId ?: return@derivedStateOf null
            val currentPrograms = epgByChannelId[id].orEmpty()
            val explicitStart = displayProgramStart?.takeIf { id == displayChannelId }
            val selected = explicitStart?.let { start ->
                bannerLazyPrograms?.firstOrNull { it.startEpochSec == start }
                    ?: currentPrograms.firstOrNull { it.startEpochSec == start }
            }
            selected
                ?: EpgSelectionPolicy.selectCurrentAndNext(currentPrograms, nowSecState.value).first
                ?: bannerLazyPrograms?.let { EpgSelectionPolicy.selectCurrentAndNext(it, nowSecState.value).first }
        }
    }
    val recordingIndex = remember(recordings, dispatcharrRecordings) {
        GuideRecordingIndex(recordings, dispatcharrRecordings)
    }
    val actionPlan by remember(
        fCh, fProg, nowSecState, reminders, recordings, dispatcharrRecordings,
        allowCatchup, catchupCapableSourceIds, onRecordProgram, canManageReminders,
    ) {
        derivedStateOf {
            val ch = fCh ?: return@derivedStateOf null
            val prog = fProg ?: return@derivedStateOf null
            val curNow = nowSecState.value
            val syntheticEligible = isProgramSyntheticCatchupEligible(ch, prog, curNow, catchupCapableSourceIds)
            resolveGuideProgramActionPlan(
                channel = ch,
                program = prog,
                nowSec = curNow,
                reminders = reminders,
                recordings = recordings,
                dispatcharrRecordings = dispatcharrRecordings,
                recordingIndex = recordingIndex,
                allowCatchup = allowCatchup,
                isSyntheticCatchupEligible = syntheticEligible,
                canRecord = onRecordProgram != null && prog.endEpochSec > curNow,
                canManageReminders = canManageReminders && onToggleReminder != null,
                includeSecondaryDialogActions = false,
            )
        }
    }
    val isLiveProg = actionPlan?.timeBand == GuideProgramTimeBand.LIVE
    val isPastCatchup = actionPlan?.timeBand == GuideProgramTimeBand.PAST &&
        (actionPlan?.replayEligibility == GuideProgramReplayEligibility.DIRECT ||
            actionPlan?.replayEligibility == GuideProgramReplayEligibility.SYNTHETIC)
    val intervalStart = fProg?.startEpochSec ?: displayGapStart?.takeIf { isInspectingGap }
    val intervalEnd = fProg?.endEpochSec ?: displayGapEnd?.takeIf { isInspectingGap }
    val timeRangeText = remember(intervalStart, intervalEnd, activeTimeZone, use24HourTime, activeLocale, isRtl) {
        if (intervalStart == null || intervalEnd == null || intervalEnd <= intervalStart) return@remember ""
        LocaleFormatters.bidiWrap(
            "${formatEpochClock(intervalStart, activeTimeZone, use24HourTime, activeLocale)} – ${formatEpochClock(intervalEnd, activeTimeZone, use24HourTime, activeLocale)}",
            isRtl,
        )
    }
    val showPreviewRetry = previewAllowed && fCh != null && failedPreviewChannelId == fCh.channelId && onRetryPreview != null

    @Composable
    fun Actions() {
        val channel = fCh ?: return
        val program = fProg
        val plan = actionPlan
        val primaryAccent = palette.accent
        val rowKeyMod = if (onNavigateUp != null || onNavigateDown != null) {
            Modifier.onPreviewKeyEvent { ev ->
                if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when {
                    ev.isDpadUpKey() && onNavigateUp?.invoke() == true -> true
                    ev.isDpadDownKey() && onNavigateDown?.invoke() == true -> true
                    else -> false
                }
            }
        } else {
            Modifier
        }
        val actionScroll = rememberScrollState()
        Row(
            modifier = rowKeyMod.guideRowOverflow(actionScroll, palette.canvas).horizontalScroll(actionScroll),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isInspectingGap || program == null || plan == null) {
                DialbirdActionPill(
                    label = stringResource(Res.string.guide_tune_live),
                    selected = true,
                    accentTint = primaryAccent,
                    focusRequester = actionFocusRequester,
                    maxLines = 1,
                ) { viewModel.openChannelInSinglePlayer(channel, guideProgramStartSec = null) }
            } else {
                plan.actions.forEachIndexed { idx, action ->
                    val requester = if (idx == 0) actionFocusRequester else null
                    val tint = if (action.isPrimary) primaryAccent else null
                    when (action.kind) {
                        GuideProgramActionKind.WATCH_LIVE -> {
                            DialbirdActionPill(
                                label = stringResource(Res.string.guide_watch_live),
                                selected = action.isPrimary,
                                accentTint = tint,
                                focusRequester = requester,
                                maxLines = 1,
                            ) { viewModel.openChannelInSinglePlayer(channel, guideProgramStartSec = program.startEpochSec) }
                        }
                        GuideProgramActionKind.TUNE_CHANNEL -> {
                            DialbirdActionPill(
                                label = stringResource(Res.string.guide_tune_channel),
                                selected = action.isPrimary,
                                accentTint = tint,
                                focusRequester = requester,
                                maxLines = 1,
                            ) { viewModel.openChannelInSinglePlayer(channel, guideProgramStartSec = program.startEpochSec) }
                        }
                        GuideProgramActionKind.PLAY_CATCHUP -> {
                            DialbirdActionPill(
                                label = stringResource(Res.string.guide_play_catchup_replay),
                                selected = action.isPrimary,
                                accentTint = tint,
                                focusRequester = requester,
                                maxLines = 1,
                            ) { viewModel.openCatchupProgram(channel, program) }
                        }
                        GuideProgramActionKind.START_OVER -> {
                            DialbirdActionPill(
                                label = stringResource(Res.string.guide_start_over_catchup),
                                selected = false,
                                focusRequester = requester,
                                maxLines = 1,
                            ) { viewModel.openCatchupProgram(channel, program, startOver = true) }
                        }
                        GuideProgramActionKind.PLAY_SYNTHETIC_CATCHUP -> {
                            DialbirdActionPill(
                                label = stringResource(Res.string.guide_synthetic_catchup),
                                selected = action.isPrimary,
                                accentTint = tint,
                                focusRequester = requester,
                                maxLines = 1,
                            ) { viewModel.playSyntheticCatchup(channel, program) }
                        }
                        GuideProgramActionKind.VIEW_RECORDING_STATUS -> {
                            val labelRes = if (plan.recordingStatus == GuideProgramRecordingStatus.RECORDING) {
                                Res.string.recordings_status_recording
                            } else {
                                Res.string.recordings_status_scheduled
                            }
                            DialbirdActionPill(
                                label = stringResource(labelRes),
                                selected = action.isPrimary,
                                accentTint = if (plan.recordingStatus == GuideProgramRecordingStatus.RECORDING) palette.error else tint,
                                focusRequester = requester,
                                maxLines = 1,
                            ) { onOpenProgramDetail?.invoke(channel, program) }
                        }
                        GuideProgramActionKind.SCHEDULE_RECORDING -> {
                            DialbirdActionPill(
                                label = stringResource(Res.string.guide_schedule_recording),
                                selected = action.isPrimary,
                                accentTint = tint,
                                focusRequester = requester,
                                maxLines = 1,
                            ) { onRecordProgram?.invoke(channel, program) }
                        }
                        GuideProgramActionKind.RECORD_PROGRAM -> {
                            DialbirdActionPill(
                                label = stringResource(Res.string.guide_record_program),
                                selected = action.isPrimary,
                                accentTint = tint,
                                focusRequester = requester,
                                maxLines = 1,
                            ) { onRecordProgram?.invoke(channel, program) }
                        }
                        GuideProgramActionKind.SET_REMINDER -> {
                            DialbirdActionPill(
                                label = stringResource(Res.string.guide_set_reminder),
                                selected = action.isPrimary,
                                accentTint = tint,
                                focusRequester = requester,
                                maxLines = 1,
                            ) { onToggleReminder?.invoke(channel, program, null) }
                        }
                        GuideProgramActionKind.CANCEL_REMINDER -> {
                            DialbirdActionPill(
                                label = stringResource(Res.string.guide_cancel_reminder),
                                selected = action.isPrimary,
                                accentTint = tint,
                                focusRequester = requester,
                                maxLines = 1,
                            ) { onToggleReminder?.invoke(channel, program, plan.existingReminder) }
                        }
                        else -> Unit
                    }
                }
            }
            if (showPreviewRetry) {
                DialbirdActionPill(
                    label = stringResource(Res.string.common_retry),
                    maxLines = 1,
                    onClick = { onRetryPreview?.invoke(channel) },
                )
            }
            DialbirdFavoritePill(
                isFavorite = channel.channelId in favoriteChannelIds,
                onClick = { onToggleFavorite(channel) },
            )
            if (!autoPreviewEnabled && guidePreviewChannelId != null) {
                DialbirdActionPill(
                    label = "✕",
                    maxLines = 1,
                    contentDescription = stringResource(Res.string.a11y_stop_preview),
                    onClick = {
                        if (onStopPreview != null) {
                            onStopPreview()
                        } else {
                            viewModel.stopGuidePreview(restoreDirectoryFocus = isTv)
                        }
                    },
                )
            }
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .focusGroup()
            .clip(GuideSpotlightShape)
            .padding(start = 4.dp, end = 12.dp, top = if (isTv) 2.dp else 10.dp, bottom = if (isTv) 2.dp else 10.dp),
        horizontalArrangement = Arrangement.spacedBy(20.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        GuidePreviewSlotHost(
            playbackEngine = viewModel.playbackEngine,
            previewAllowed = previewAllowed,
            reservePreviewFrame = reservePreviewFrame,
            guidePreviewChannelId = guidePreviewChannelId,
            failedPreviewChannelId = failedPreviewChannelId,
            bannerChannel = fCh,
            activePreviewChannel = activePreview,
            isPhoneCompact = isPhoneCompact,
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(if (isTv) 1.dp else 3.dp)) {
            // Keep the primary D-pad target above the fold when metadata wraps at large type.
            if (actionsFirst) Actions()
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                if (fCh != null) {
                    fCh.channelNumber?.let { num ->
                        Text(
                            text = num.toString(),
                            color = DialbirdTextMuted,
                            style = TabularTextStyle,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                        )
                    }
                    Text(
                        text = fCh.title,
                        modifier = Modifier.weight(1f, fill = false),
                        color = palette.textMuted,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                fProg?.let { bannerProg ->
                    if (isLiveProg) DialbirdMetadataTag(stringResource(Res.string.common_live), DialbirdLiveGreen)
                    if (isPastCatchup) DialbirdMetadataTag(stringResource(Res.string.common_catchup), DialbirdAccentText)
                    if (actionPlan?.recordingStatus == GuideProgramRecordingStatus.RECORDING) {
                        DialbirdMetadataTag(stringResource(Res.string.recordings_status_recording), palette.error)
                    } else if (actionPlan?.recordingStatus == GuideProgramRecordingStatus.SCHEDULED) {
                        DialbirdMetadataTag(stringResource(Res.string.recordings_status_scheduled), DialbirdAccentText)
                    }
                    if (bannerProg.isNew) DialbirdMetadataTag(stringResource(Res.string.common_new), DialbirdAccentText)
                }
            }
            val headlineText = when {
                isInspectingGap -> when (displayGapState) {
                    GuideGapState.LOADING -> stringResource(Res.string.common_loading)
                    GuideGapState.UNAVAILABLE -> stringResource(Res.string.guide_schedule_unavailable)
                    else -> stringResource(Res.string.guide_no_schedule_info)
                }
                fProg != null -> fProg?.title?.ifBlank { stringResource(Res.string.guide_no_schedule_info) }.orEmpty()
                else -> stringResource(Res.string.guide_schedule_unavailable)
            }
            Text(
                text = headlineText,
                color = palette.textPrimary,
                fontSize = if (isTv) 21.sp else 24.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val prog = fProg
            if (prog != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = if (isTv && prog.subtitle.isNotBlank()) {
                            "$timeRangeText  ·  ${prog.subtitle}"
                        } else timeRangeText,
                        modifier = Modifier.weight(1f, fill = false),
                        overflow = TextOverflow.Ellipsis,
                        color = DialbirdTextMuted,
                        style = TabularTextStyle,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                    )
                    if (isLiveProg && prog.endEpochSec > prog.startEpochSec) {
                        val trackCol = palette.cardDivider
                        val fillCol = palette.accentText
                        Spacer(
                            modifier = Modifier
                                .width(72.dp)
                                .height(3.dp)
                                .drawBehind {
                                    val dur = (prog.endEpochSec - prog.startEpochSec).coerceAtLeast(1L).toFloat()
                                    val frac = ((nowSecState.value - prog.startEpochSec).toFloat() / dur).coerceIn(0f, 1f)
                                    val r = CornerRadius(size.height / 2f)
                                    drawRoundRect(trackCol, cornerRadius = r)
                                    val fw = size.width * frac
                                    if (fw > 0f) {
                                        // Airing progress fills left-to-right across locales to match PlayerTimeline and preview banners.
                                        drawRoundRect(fillCol, topLeft = Offset.Zero, size = Size(fw, size.height), cornerRadius = r)
                                    }
                                },
                        )
                    }
                }
                if (!isTv && prog.subtitle.isNotBlank()) {
                    Text(prog.subtitle, color = palette.textMuted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (!isTv && prog.description.isNotBlank()) {
                    Text(
                        text = prog.description,
                        color = DialbirdTextMuted,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            } else {
                if (timeRangeText.isNotEmpty()) {
                    Text(
                        text = timeRangeText,
                        color = DialbirdTextMuted,
                        style = TabularTextStyle,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else if (!isTv) {
                    val bucketText = fCh?.bucket?.let { DialbirdStringMappers.localizedBucketLabel(it) }.orEmpty()
                    if (bucketText.isNotBlank()) {
                        Text(
                            text = bucketText,
                            color = DialbirdTextMuted,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            if (!actionsFirst) Actions()
        }
    }
}
