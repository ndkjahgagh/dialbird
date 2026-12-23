package com.dialbird.app.ui.player

import kotlin.math.roundToInt
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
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
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import com.dialbird.app.ui.theme.CinemaTokens
import com.dialbird.app.ui.theme.LocalDialbirdColors
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.ImageLoader
import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.ActiveSeriesEpisodeOption
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.JellyfinQualityPreset
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.jellyfin.MediaSegmentType
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.PlaybackFailureCategory
import com.dialbird.app.player.PlaybackRecoveryPolicy
import com.dialbird.app.player.PremiumFormatFormatter
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.VerifiedStreamStats
import com.dialbird.app.player.VerifiedStreamStatsFormatter
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.recording.Recording
import com.dialbird.app.sports.EpgSelectionPolicy
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.CastUiDelegate
import com.dialbird.app.ui.DialbirdPauseGlyph
import com.dialbird.app.ui.DialbirdPlayGlyph
import com.dialbird.app.ui.PlatformSystemInfo
import com.dialbird.app.ui.PlatformUiBridge
import com.dialbird.app.ui.collectAsStateMultiplatform
import com.dialbird.app.ui.dialbirdIsCanceled
import com.dialbird.app.ui.dialbirdRepeatCount
import com.dialbird.app.ui.isConfirmKey
import com.dialbird.app.ui.settings.FeedbackEvents
import com.dialbird.app.ui.theme.ChannelBadgeOrLogo
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdFavoritePill
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdShapeControl
import com.dialbird.app.ui.theme.HybridTvPlaybackCapsuleWidth
import com.dialbird.app.ui.theme.LocalMinuteClockEpoch
import com.dialbird.app.ui.theme.LocalMotionEnabled
import com.dialbird.app.ui.theme.LocalVideoOverlaySurface
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.ui.theme.formatEpochClock
import com.dialbird.app.ui.theme.formatEpochMsInZone
import com.dialbird.app.ui.theme.rememberEpgNowBucketSecState
import com.dialbird.app.ui.vod.jellyfinPresetLabel
import com.dialbird.app.ui.vod.plexPlaybackModeLabelRes
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.common_back
import com.dialbird.shared.ui.generated.resources.common_close
import com.dialbird.shared.ui.generated.resources.vod_download
import com.dialbird.shared.ui.generated.resources.common_minutes_short
import com.dialbird.shared.ui.generated.resources.common_options
import com.dialbird.shared.ui.generated.resources.common_pause
import com.dialbird.shared.ui.generated.resources.common_play
import com.dialbird.shared.ui.generated.resources.common_seconds_short
import com.dialbird.shared.ui.generated.resources.common_send_feedback
import com.dialbird.shared.ui.generated.resources.jellyfin_quality_pill
import com.dialbird.shared.ui.generated.resources.nav_guide_short
import com.dialbird.shared.ui.generated.resources.player_audio
import com.dialbird.shared.ui.generated.resources.player_auto_skip_label
import com.dialbird.shared.ui.generated.resources.player_back_to_multiview
import com.dialbird.shared.ui.generated.resources.player_buffer_badge
import com.dialbird.shared.ui.generated.resources.player_captions
import com.dialbird.shared.ui.generated.resources.player_chapters_button
import com.dialbird.shared.ui.generated.resources.player_copy_playback_details
import com.dialbird.shared.ui.generated.resources.player_engine_active_badge
import com.dialbird.shared.ui.generated.resources.player_episodes_adjacent_title
import com.dialbird.shared.ui.generated.resources.player_external_player
import com.dialbird.shared.ui.generated.resources.player_go_back_to
import com.dialbird.shared.ui.generated.resources.player_lock_controls
import com.dialbird.shared.ui.generated.resources.player_next_backup_feed
import com.dialbird.shared.ui.generated.resources.player_next_program
import com.dialbird.shared.ui.generated.resources.player_pip
import com.dialbird.shared.ui.generated.resources.player_playback_options
import com.dialbird.shared.ui.generated.resources.player_previous_episode
import com.dialbird.shared.ui.generated.resources.player_quality_feeds_count
import com.dialbird.shared.ui.generated.resources.player_radio_station_badge
import com.dialbird.shared.ui.generated.resources.player_record
import com.dialbird.shared.ui.generated.resources.player_retry_now
import com.dialbird.shared.ui.generated.resources.player_rotate
import com.dialbird.shared.ui.generated.resources.player_segment_commercial
import com.dialbird.shared.ui.generated.resources.player_segment_credits
import com.dialbird.shared.ui.generated.resources.player_segment_intro
import com.dialbird.shared.ui.generated.resources.player_segment_preview
import com.dialbird.shared.ui.generated.resources.player_segment_recap
import com.dialbird.shared.ui.generated.resources.player_sleep_badge
import com.dialbird.shared.ui.generated.resources.player_sleep_pill_active
import com.dialbird.shared.ui.generated.resources.player_sleep_timer_lower
import com.dialbird.shared.ui.generated.resources.player_stall_prompt
import com.dialbird.shared.ui.generated.resources.player_start_over
import com.dialbird.shared.ui.generated.resources.player_stop_recording
import com.dialbird.shared.ui.generated.resources.player_switch_stream_button
import com.dialbird.shared.ui.generated.resources.player_try_software_decoding
import com.dialbird.shared.ui.generated.resources.player_up_next
import com.dialbird.shared.ui.generated.resources.player_view_recordings
import com.dialbird.shared.ui.generated.resources.player_volume_boost_badge
import com.dialbird.shared.ui.generated.resources.plex_play_mode_label
import com.dialbird.shared.ui.generated.resources.sports_action_broadcasts_count
import com.dialbird.shared.ui.generated.resources.vod_next_episode
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import org.jetbrains.compose.resources.stringResource
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs

private val PLAYER_RESOLUTION_PILLS = setOf("8K", "4K", "1440p", "1080p", "720p")

@Stable
internal class PlayerDiagnosticsState {
    var lockDiag by mutableStateOf<StreamDiagnosticsSnapshot?>(null)
    var popupPills by mutableStateOf<List<String>>(emptyList())
    var showStreamLockPopup by mutableStateOf(false)
    var outputReady by mutableStateOf(false)
    var isRadioStation by mutableStateOf(false)
}

private data class TelemetrySlotProjection(
    val prepGen: Long = 0L,
    val activeEngineBackend: String = "",
    val firstFrameRendered: Boolean = false,
    val isRadio: Boolean = false,
    val channelId: String = "",
    val status: SlotPlaybackStatus = SlotPlaybackStatus.IDLE,
    val isPlaying: Boolean = false,
    val selectedAudioKey: String = "",
)

/**
 * UI-PB-P1-1: Dedicated leaf composable that collects only the minimal slot-0 projection needed
 * for diagnostics/format badges (via `.map { ... }.distinctUntilChanged()`) and runs the 1 Hz
 * `captureCurrentDiagnostics(0)` poller. `PlayerScreen` never reads `diagnosticsState` fields, so
 * root composition never recomposes per-frame or at 1 Hz.
 */
@Composable
internal fun PlayerTelemetryCollectorLeaf(
    viewModel: DialbirdStore,
    playbackSessionKey: String,
    activeChannelId: String,
    isLiveStream: Boolean,
    errorMessage: String?,
    decodedWidth: Int,
    isCasting: Boolean,
    showOsd: Boolean,
    showStatsForNerds: Boolean,
    showFormatBadges: Boolean,
    diagnosticsState: PlayerDiagnosticsState,
) {
    val playerPoolRevision by viewModel.playerPoolRevision.collectAsStateMultiplatform()
    val slotProj by remember(viewModel) {
        viewModel.playbackEngine.slots
            .map { slots ->
                val s = slots[0]
                if (s == null) {
                    TelemetrySlotProjection()
                } else {
                    val selectedAudio = s.audioTracks.firstOrNull { it.isSelected }
                    TelemetrySlotProjection(
                        prepGen = s.prepGen,
                        activeEngineBackend = s.activeEngineBackend,
                        firstFrameRendered = s.firstFrameRendered,
                        isRadio = s.isRadio,
                        channelId = s.channelId,
                        status = s.status,
                        isPlaying = s.isPlaying,
                        selectedAudioKey = selectedAudio?.let {
                            "${it.groupIndex}:${it.trackIndex}:${it.trackId}:${it.label}"
                        }.orEmpty(),
                    )
                }
            }
            .distinctUntilChanged()
    }.collectAsState(initial = TelemetrySlotProjection())

    val isRadioStation = !isCasting && isLiveStream && errorMessage == null &&
        slotProj.isRadio && slotProj.channelId == activeChannelId && !slotProj.firstFrameRendered
    val outputReady = slotProj.firstFrameRendered || isRadioStation
    val streamLockKey = "$playbackSessionKey|${slotProj.prepGen}|${slotProj.activeEngineBackend}"
    var streamLockPopupShown by remember(streamLockKey) { mutableStateOf(false) }

    LaunchedEffect(outputReady, isRadioStation) {
        diagnosticsState.outputReady = outputReady
        diagnosticsState.isRadioStation = isRadioStation
    }

    LaunchedEffect(streamLockKey) {
        diagnosticsState.lockDiag = null
        diagnosticsState.popupPills = emptyList()
        diagnosticsState.showStreamLockPopup = false
    }

    val needSnapshot = !isCasting && (
        showStatsForNerds ||
            (showFormatBadges && (showOsd || diagnosticsState.showStreamLockPopup || !streamLockPopupShown))
        )

    LaunchedEffect(
        streamLockKey,
        slotProj.selectedAudioKey,
        outputReady,
        playerPoolRevision,
        needSnapshot,
        showStatsForNerds,
        slotProj.status,
        slotProj.isPlaying,
    ) {
        diagnosticsState.lockDiag = null
        diagnosticsState.popupPills = emptyList()
        if (!needSnapshot || (!outputReady && !showStatsForNerds)) return@LaunchedEffect
        while (true) {
            val snap = viewModel.captureCurrentDiagnostics(0)
            diagnosticsState.lockDiag = snap
            diagnosticsState.popupPills = if (snap == null) {
                emptyList()
            } else {
                PremiumFormatFormatter.buildPopupBadgePills(
                    hdrFormat = snap.hdrFormat,
                    dolbyVisionProfile = snap.dolbyVisionProfile,
                    audioMime = snap.audioMime,
                    audioCodec = snap.audioMime.substringAfter('/'),
                    audioObjectFormat = snap.audioObjectFormat,
                    isImaxEnhanced = snap.isImaxEnhanced,
                    width = snap.videoWidth,
                    height = snap.videoHeight,
                    audioOutput = snap.audioOutput,
                )
            }
            delay(1_000L)
        }
    }

    val currentPopupPills = diagnosticsState.popupPills
    LaunchedEffect(
        streamLockKey,
        showFormatBadges,
        showStatsForNerds,
        slotProj.firstFrameRendered,
        outputReady,
        decodedWidth,
        currentPopupPills,
    ) {
        if (showFormatBadges && !showStatsForNerds && !streamLockPopupShown &&
            outputReady && currentPopupPills.isNotEmpty()
        ) {
            streamLockPopupShown = true
            diagnosticsState.showStreamLockPopup = true
        }
    }

    val popupVisible = diagnosticsState.showStreamLockPopup
    LaunchedEffect(popupVisible, streamLockKey) {
        if (popupVisible) {
            delay(3_500L)
            diagnosticsState.showStreamLockPopup = false
        }
    }
}

@Composable
internal fun PlayerStatsOverlayHost(
    viewModel: DialbirdStore,
    diagnosticsState: PlayerDiagnosticsState,
    sp: ActivePlaybackState,
    pgsHdrBrightnessPercent: Int,
    useLibassForAss: Boolean,
    modifier: Modifier = Modifier,
) {
    val playerPoolRevision by viewModel.playerPoolRevision.collectAsStateMultiplatform()
    StatsForNerdsOverlay(
        diag = diagnosticsState.lockDiag,
        sp = sp,
        pgsHdrBrightnessPercent = pgsHdrBrightnessPercent,
        useLibassForAss = useLibassForAss,
        playerPoolRevision = playerPoolRevision,
        modifier = modifier,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PlayerStreamLockPopupHost(
    diagnosticsState: PlayerDiagnosticsState,
    showFormatBadges: Boolean,
    showStatsForNerds: Boolean,
    touchLocked: Boolean,
    hasModalOpen: Boolean,
    modifier: Modifier = Modifier,
) {
    val pills = diagnosticsState.popupPills
    AnimatedVisibility(
        visible = diagnosticsState.showStreamLockPopup && showFormatBadges && !showStatsForNerds &&
            !touchLocked && !hasModalOpen && pills.isNotEmpty(),
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier.focusProperties { canFocus = false },
    ) {
        FlowRow(
            modifier = Modifier
                .clip(PlayerHudCardShape)
                .background(CinemaGlassDarkPalette.overlayScrim)
                .border(1.dp, PlayerBorderSubtle, PlayerHudCardShape)
                .padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            pills.forEach { pill ->
                DialbirdMetadataTag(
                    text = pill,
                    tint = PlayerAccent,
                )
            }
        }
    }
}

@Composable
internal fun PlayerOsdFormatBadgesHost(
    diagnosticsState: PlayerDiagnosticsState,
    showFormatBadges: Boolean,
) {
    if (!showFormatBadges) return
    val snap = diagnosticsState.lockDiag
    val popupPills = diagnosticsState.popupPills
    val liveVerifiedBadge = snap?.takeIf { it.videoWidth > 0 && it.videoHeight > 0 }?.let {
        VerifiedStreamStatsFormatter.formatBadge(
            VerifiedStreamStats(
                width = it.videoWidth,
                height = it.videoHeight,
                fps = it.frameRate.roundToInt(),
                // The shared HDR pill below carries the current detected format.
                hdrFormat = "SDR",
                titleHash = 0,
                observedAtMs = 0L,
            ),
        )
    }
    if (!diagnosticsState.isRadioStation && diagnosticsState.outputReady && !liveVerifiedBadge.isNullOrBlank()) {
        DialbirdMetadataTag(liveVerifiedBadge, PlayerLiveGreen)
    }
    if (popupPills.isNotEmpty()) {
        val hudPills = if (!liveVerifiedBadge.isNullOrBlank()) {
            popupPills.dropWhile { it in PLAYER_RESOLUTION_PILLS || it.endsWith("p") }
        } else {
            popupPills
        }
        hudPills.forEach { pill ->
            DialbirdMetadataTag(
                text = pill,
                tint = PlayerAccent,
            )
        }
    }
}

@Composable
internal fun PlayerRadioStationOverlay(
    viewModel: DialbirdStore,
    activeChannel: ChannelEntity?,
    isCasting: Boolean,
    isLiveStream: Boolean,
    errorMessage: String?,
    currentProgramTitle: String,
    subtitle: String,
    isTvDevice: Boolean,
) {
    val activeChannelId = activeChannel?.channelId ?: return
    val showRadio by remember(viewModel, isCasting, isLiveStream, errorMessage, activeChannelId) {
        viewModel.playbackEngine.slots
            .map { slots ->
                val s = slots[0]
                !isCasting && isLiveStream && errorMessage == null && s?.isRadio == true &&
                    s.channelId == activeChannelId && !s.firstFrameRendered
            }
            .distinctUntilChanged()
    }.collectAsState(initial = false)
    if (!showRadio) return
    Box(Modifier.fillMaxSize().background(Color(0xFF0A1016)), contentAlignment = Alignment.Center) {
        Row(
            Modifier.widthIn(max = 480.dp).padding(24.dp),
            horizontalArrangement = Arrangement.spacedBy(20.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ChannelBadgeOrLogo(activeChannel, size = if (isTvDevice) 96.dp else 64.dp)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                DialbirdMetadataTag(stringResource(Res.string.player_radio_station_badge), PlayerAccent)
                Text(
                    activeChannel.title,
                    color = PlayerWhite,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                val title = currentProgramTitle.ifBlank { subtitle }
                if (title.isNotBlank() && title != activeChannel.title) {
                    Text(title, color = PlayerTextMuted, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PlayerTopOsdHeader(
    viewModel: DialbirdStore,
    state: MainUiState,
    sp: ActivePlaybackState,
    activeChannel: ChannelEntity?,
    activeEpgProgs: List<EpgProgramEntity>,
    progressState: PlayerProgressState,
    diagnosticsState: PlayerDiagnosticsState,
    activeTimeZone: TimeZone,
    activeLocale: Locale,
    isRtl: Boolean,
    castUi: CastUiDelegate?,
    showCastPicker: (() -> Unit)?,
    onBumpOsdTimer: () -> Unit,
    onHeightMeasured: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .onGloballyPositioned { coords ->
                onHeightMeasured(coords.size.height)
            }
            .fillMaxWidth()
            .padding(horizontal = if (state.isTvDevice) 12.dp else 16.dp, vertical = 14.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Top,
        ) {
            Row(
                modifier = Modifier.weight(1f).padding(end = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.Top,
            ) {
                if (activeChannel != null) {
                    Box(modifier = Modifier.padding(top = 2.dp)) {
                        ChannelBadgeOrLogo(
                            channel = activeChannel,
                            size = if (state.isTvDevice) 48.dp else 40.dp,
                        )
                    }
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        PlayerLiveStatusTag(
                            sp = sp,
                            progressState = progressState,
                            isRtl = isRtl,
                        )
                        if (sp.isLiveStream && state.liveTimeshiftSec > 0 && sp.isSeekable) {
                            val bufLabel = if (state.liveTimeshiftSec < 60) {
                                stringResource(Res.string.common_seconds_short, state.liveTimeshiftSec)
                            } else {
                                stringResource(Res.string.common_minutes_short, state.liveTimeshiftSec / 60)
                            }
                            DialbirdMetadataTag(stringResource(Res.string.player_buffer_badge, bufLabel), PlayerAccent)
                        }
                        PlayerOsdFormatBadgesHost(
                            diagnosticsState = diagnosticsState,
                            showFormatBadges = state.showFormatBadges,
                        )
                        if (state.showFormatBadges && sp.activeEngineBackend.isNotBlank()) {
                            DialbirdMetadataTag(
                                stringResource(Res.string.player_engine_active_badge, sp.activeEngineBackend),
                                PlayerAccent,
                            )
                        }
                        if (sp.audioGainPercent > PlaybackConstants.MIN_AUDIO_GAIN_PERCENT) {
                            DialbirdMetadataTag(
                                stringResource(Res.string.player_volume_boost_badge, sp.audioGainPercent),
                                PlayerAccent,
                            )
                        }
                        if (!sp.isLiveStream && abs(sp.playbackSpeed - 1.0f) >= 0.02f) {
                            DialbirdMetadataTag(formatPlaybackSpeed(sp.playbackSpeed), PlayerAccent)
                        }
                        SleepTimerBadgeHost(viewModel = viewModel)
                    }
                    Text(
                        text = sp.title,
                        modifier = Modifier.semantics { heading() },
                        color = LocalDialbirdColors.current.overlayText,
                        fontSize = if (state.isTvDevice) 28.sp else 20.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    PlayerTopEpgSection(
                        isLiveStream = sp.isLiveStream,
                        fallbackSubtitle = sp.subtitle,
                        activeEpgProgs = activeEpgProgs,
                        epgSummaryEpochSec = state.epgSummaryEpochSec,
                        isTvDevice = state.isTvDevice,
                        activeTimeZone = activeTimeZone,
                        use24Hour = state.use24HourTime,
                        activeLocale = activeLocale,
                        isRtl = isRtl,
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                if (state.isTvDevice || state.showCornerClock) {
                    PlayerOsdClockPill(
                        activeTimeZone = activeTimeZone,
                        use24Hour = state.use24HourTime,
                        activeLocale = activeLocale,
                    )
                }
                if (!state.isTvDevice && state.cast.isSupported && showCastPicker != null && castUi != null) {
                    castUi.ToolbarBadge(
                        castState = state.cast,
                        onClick = {
                            onBumpOsdTimer()
                            showCastPicker()
                        },
                        modifier = Modifier,
                    )
                }
                if (!state.isTvDevice) {
                    DialbirdActionPill(stringResource(Res.string.common_close), accentTint = PlayerRose) {
                        viewModel.closeSinglePlayer(resumeGuidePreview = true)
                    }
                }
            }
        }
    }
}

@Composable
internal fun PlayerBottomOsdBar(
    viewModel: DialbirdStore,
    state: MainUiState,
    sp: ActivePlaybackState,
    playbackSessionKey: String,
    activeChannel: ChannelEntity?,
    activeEpgProgs: List<EpgProgramEntity>,
    isFavorite: Boolean,
    prevAdjacentEpisode: ActiveSeriesEpisodeOption?,
    nextAdjacentEpisode: ActiveSeriesEpisodeOption?,
    adjacentEpisodeCount: Int,
    progressState: PlayerProgressState,
    isRtl: Boolean,
    canForceOrientation: Boolean,
    seekMinus15Label: String,
    seekPlus15Label: String,
    trickplayImageLoader: ImageLoader?,
    trickplayCacheScope: String,
    tvTimelineFocusRequester: FocusRequester,
    playPauseFocusRequester: FocusRequester,
    osdMiniGuideFocus: FocusRequester,
    osdRecordFocus: FocusRequester,
    osdBroadcastsFocus: FocusRequester,
    osdAudioFocus: FocusRequester,
    osdCaptionsFocus: FocusRequester,
    osdOptionsFocus: FocusRequester,
    osdGoBackFocus: FocusRequester,
    osdEpisodesFocus: FocusRequester,
    osdVariantsFocus: FocusRequester,
    osdChaptersFocus: FocusRequester,
    onBumpOsdTimer: () -> Unit,
    onRememberFocusTarget: (FocusRequester) -> Unit,
    onSeekTo: (Long) -> Unit,
    onSeekRelative: (Long, String?) -> Unit,
    coalescedSeekTargetMs: Long? = null,
    onCoalescedSeekStep: ((deltaMs: Long, isRepeat: Boolean) -> Unit)? = null,
    onCoalescedSeekFlush: (() -> Unit)? = null,
    onJumpToLive: () -> Unit,
    onStartOver: () -> Unit,
    onOpenGoBackTo: () -> Unit,
    onOpenMiniGuide: () -> Unit,
    onOpenRecordDialog: () -> Unit,
    onOpenBroadcastPicker: () -> Unit,
    onOpenEpisodeSwitcher: () -> Unit,
    onOpenStreamVariants: () -> Unit,
    onOpenChapters: () -> Unit,
    onOpenAudioTracks: () -> Unit,
    onOpenCaptionsTracks: () -> Unit,
    onOpenOptions: () -> Unit,
    onRotatePlayback: () -> Unit,
    onLockControls: () -> Unit,
    onEnterPip: () -> Unit,
    onBoundsMeasured: (bottomOsdHeightPx: Int, parentHeightPx: Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = LocalHapticFeedback.current
    val useCapsule = state.isTvDevice && !sp.isLiveStream
    val palette = LocalDialbirdColors.current
    // Live controls stay wide. File and catch-up playback use a centered transport bar.
    Column(
        modifier = modifier
            .onGloballyPositioned { coords ->
                onBoundsMeasured(coords.size.height, coords.parentLayoutCoordinates?.size?.height ?: 0)
            }
            .padding(horizontal = if (state.isTvDevice) 12.dp else 16.dp, vertical = 14.dp)
            .then(if (useCapsule) Modifier.widthIn(max = HybridTvPlaybackCapsuleWidth) else Modifier)
            .fillMaxWidth()
            .then(
                if (useCapsule) {
                    Modifier.clip(PlayerCapsuleShape)
                        .background(palette.overlayCard)
                        .border(1.dp, palette.overlayBorder, PlayerCapsuleShape)
                        .padding(10.dp)
                } else {
                    Modifier
                },
            ),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        val showTvFocusableTimeline by remember(state.isTvDevice, sp.isLiveStream, state.liveTimeshiftSec, sp.isSeekable, progressState) {
            derivedStateOf {
                state.isTvDevice && (
                    (!sp.isLiveStream && progressState.durationMs > 0L) ||
                        (sp.isLiveStream && state.liveTimeshiftSec > 0 && sp.isSeekable)
                    )
            }
        }
        PlayerTimelineSection(
            activeChannelId = playbackSessionKey,
            isTvDevice = state.isTvDevice,
            isLiveStream = sp.isLiveStream,
            isSeekable = sp.isSeekable,
            liveTimeshiftSec = state.liveTimeshiftSec,
            progressState = progressState,
            isRtl = isRtl,
            tvTimelineFocusRequester = tvTimelineFocusRequester,
            playPauseFocusRequester = playPauseFocusRequester,
            seekMinus15Label = seekMinus15Label,
            seekPlus15Label = seekPlus15Label,
            trickplaySpecProvider = { posMs ->
                if (sp.isJellyfinPlayback && sp.jellyfinTrickplay != null) {
                    viewModel.buildActiveJellyfinTrickplayTileSpec(posMs)
                } else if (sp.isPlexPlayback) {
                    viewModel.buildActivePlexSeekPreview(posMs)
                } else {
                    null
                }
            },
            trickplayImageLoader = trickplayImageLoader,
            trickplayCacheScope = trickplayCacheScope,
            onSeekTo = onSeekTo,
            onSeekRelative = { deltaMs, label -> onSeekRelative(deltaMs, label) },
            onInteraction = onBumpOsdTimer,
            coalescedSeekTargetMs = coalescedSeekTargetMs,
            onCoalescedSeekStep = onCoalescedSeekStep,
            onCoalescedSeekFlush = onCoalescedSeekFlush,
        )

        // UI-P1-12: Consolidated primary Bottom OSD actions (transport cluster | tools cluster) + bidirectional scroll fades.
        val osdRowScroll = rememberScrollState()
        Box(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(
                        if (showTvFocusableTimeline) {
                            Modifier.focusProperties { up = tvTimelineFocusRequester }
                        } else {
                            Modifier
                        },
                    )
                    .horizontalScroll(osdRowScroll),
                horizontalArrangement = Arrangement.spacedBy(8.dp, if (useCapsule) Alignment.CenterHorizontally else Alignment.Start),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PlayPausePill(
                    isPaused = sp.isPaused,
                    focusRequester = playPauseFocusRequester,
                    onClick = {
                        onBumpOsdTimer()
                        viewModel.togglePauseSinglePlayer()
                    },
                )

                if (sp.isLiveStream) {
                    PlayerJumpToLivePill(
                        progressState = progressState,
                        onJumpToLive = onJumpToLive,
                    )
                }

                PlayerStartOverPill(
                    canStartOverFlag = sp.canStartOverCurrentProgram,
                    isLiveStream = sp.isLiveStream,
                    activeChannel = activeChannel,
                    activeEpgProgs = activeEpgProgs,
                    epgSummaryEpochSec = state.epgSummaryEpochSec,
                    replaysLocked = state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays,
                    onStartOver = onStartOver,
                )

                if (activeChannel != null && activeChannel.hasCatchup && !(state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays)) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.player_go_back_to),
                        accentTint = playerControlAccent,
                        focusRequester = osdGoBackFocus,
                    ) {
                        onBumpOsdTimer()
                        onRememberFocusTarget(osdGoBackFocus)
                        onOpenGoBackTo()
                    }
                }

                if (state.canReturnToMultiView) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.player_back_to_multiview),
                        selected = true,
                        accentTint = playerControlAccent,
                    ) {
                        onBumpOsdTimer()
                        viewModel.returnToMultiView()
                    }
                }

                if (!sp.isLiveStream || (state.liveTimeshiftSec > 0 && sp.isSeekable)) {
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            DialbirdActionPill(label = seekMinus15Label) {
                                onSeekRelative(-15_000L, null)
                            }
                            DialbirdActionPill(label = seekPlus15Label) {
                                onSeekRelative(15_000L, null)
                            }
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .height(26.dp)
                        .background(PlayerDividerHairline),
                )

                if (sp.isLiveStream) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.nav_guide_short),
                        focusRequester = osdMiniGuideFocus,
                    ) {
                        onBumpOsdTimer()
                        onRememberFocusTarget(osdMiniGuideFocus)
                        onOpenMiniGuide()
                    }
                }

                if (sp.isLiveStream && sp.activeChannelId.isNotBlank()) {
                    // UI-PB-P1-10: Gate Record / Stop Recording actions on !state.isMutationRestricted.
                    if (state.enabledModules.effectiveDvr && !state.isMutationRestricted) {
                        val active = state.recordings.firstOrNull {
                            it.channelId == sp.activeChannelId && it.status == Recording.ACTIVE
                        }
                        DialbirdActionPill(
                            label = stringResource(if (active == null) Res.string.player_record else Res.string.player_stop_recording),
                            selected = active != null,
                            accentTint = PlayerRose,
                            focusRequester = osdRecordFocus,
                        ) {
                            onBumpOsdTimer()
                            if (!state.isTvDevice) {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            }
                            if (active == null) {
                                onRememberFocusTarget(osdRecordFocus)
                                onOpenRecordDialog()
                            } else {
                                viewModel.stopRecording(active)
                            }
                        }
                    }
                    DialbirdFavoritePill(
                        isFavorite = isFavorite,
                        onClick = {
                            onBumpOsdTimer()
                            if (!state.isTvDevice) {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                            viewModel.toggleFavorite(sp.activeChannelId, sp.title)
                        },
                    )
                }

                if (sp.feedOptions.size > 1) {
                    DialbirdActionPill(
                        label = if (sp.gameId != null) {
                            stringResource(Res.string.sports_action_broadcasts_count, sp.feedOptions.size)
                        } else {
                            stringResource(Res.string.player_quality_feeds_count, sp.feedOptions.size)
                        },
                        selected = true,
                        accentTint = playerControlAccent,
                        focusRequester = osdBroadcastsFocus,
                    ) {
                        onBumpOsdTimer()
                        onRememberFocusTarget(osdBroadcastsFocus)
                        onOpenBroadcastPicker()
                    }
                }

                if (prevAdjacentEpisode != null) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.player_previous_episode),
                        accentTint = playerControlAccent,
                    ) {
                        onBumpOsdTimer()
                        viewModel.switchActiveSeriesEpisode(prevAdjacentEpisode)
                    }
                }

                if (sp.hasNextEpisode) {
                    DialbirdActionPill(
                        label = stringResource(if (sp.upNextIsCatchup) Res.string.player_next_program else Res.string.vod_next_episode),
                        selected = true,
                        accentTint = PlayerLiveGreen,
                    ) {
                        onBumpOsdTimer()
                        viewModel.playNextEpisode()
                    }
                } else if (nextAdjacentEpisode != null) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.vod_next_episode),
                        selected = true,
                        accentTint = PlayerLiveGreen,
                    ) {
                        onBumpOsdTimer()
                        viewModel.switchActiveSeriesEpisode(nextAdjacentEpisode)
                    }
                }

                if (adjacentEpisodeCount > 1) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.player_episodes_adjacent_title),
                        accentTint = playerControlAccent,
                        focusRequester = osdEpisodesFocus,
                    ) {
                        onBumpOsdTimer()
                        onRememberFocusTarget(osdEpisodesFocus)
                        onOpenEpisodeSwitcher()
                    }
                }

                if (sp.streamVariants.size > 1) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.player_switch_stream_button),
                        accentTint = playerControlAccent,
                        focusRequester = osdVariantsFocus,
                    ) {
                        onBumpOsdTimer()
                        onRememberFocusTarget(osdVariantsFocus)
                        onOpenStreamVariants()
                    }
                }

                if (sp.jellyfinChapters.isNotEmpty()) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.player_chapters_button),
                        accentTint = playerControlAccent,
                        focusRequester = osdChaptersFocus,
                    ) {
                        onBumpOsdTimer()
                        onRememberFocusTarget(osdChaptersFocus)
                        onOpenChapters()
                    }
                }

                if (sp.isJellyfinPlayback) {
                    val jfPreset = JellyfinQualityPreset.fromBitrateBps(state.jellyfin.maxStreamingBitrateBps)
                    val nextJfPreset = JellyfinQualityPreset.entries[
                        (jfPreset.ordinal + 1) % JellyfinQualityPreset.entries.size
                    ]
                    DialbirdActionPill(
                        label = stringResource(
                            Res.string.jellyfin_quality_pill,
                            jellyfinPresetLabel(jfPreset),
                        ),
                        selected = jfPreset != JellyfinQualityPreset.AUTO_DIRECT,
                        accentTint = playerControlAccent,
                    ) {
                        onBumpOsdTimer()
                        viewModel.setJellyfinMaxBitrateBps(nextJfPreset.maxBitrateBps)
                    }
                }

                if (sp.isPlexPlayback) {
                    val curPlexMode = state.plex.preferredPlaybackMode
                    val nextPlexMode = PlexPlaybackMode.entries[
                        (curPlexMode.ordinal + 1) % PlexPlaybackMode.entries.size
                    ]
                    DialbirdActionPill(
                        label = stringResource(
                            Res.string.plex_play_mode_label,
                            stringResource(plexPlaybackModeLabelRes(curPlexMode)),
                        ),
                        selected = curPlexMode != PlexPlaybackMode.AUTO,
                        accentTint = playerControlAccent,
                    ) {
                        onBumpOsdTimer()
                        applyPlexPlaybackModeInPlayer(viewModel, nextPlexMode)
                    }
                }

                DialbirdActionPill(
                    label = stringResource(Res.string.player_audio),
                    focusRequester = osdAudioFocus,
                ) {
                    onBumpOsdTimer()
                    onRememberFocusTarget(osdAudioFocus)
                    onOpenAudioTracks()
                }

                DialbirdActionPill(
                    label = stringResource(Res.string.player_captions),
                    focusRequester = osdCaptionsFocus,
                ) {
                    onBumpOsdTimer()
                    onRememberFocusTarget(osdCaptionsFocus)
                    onOpenCaptionsTracks()
                }

                DialbirdActionPill(
                    label = stringResource(Res.string.common_options),
                    focusRequester = osdOptionsFocus,
                ) {
                    onBumpOsdTimer()
                    onRememberFocusTarget(osdOptionsFocus)
                    onOpenOptions()
                }

                if (!state.isTvDevice) {
                    // UI-P1-13: Only expose Rotate when orientation changes are actually supported.
                    if (canForceOrientation) {
                        DialbirdActionPill(stringResource(Res.string.player_rotate), onClick = onRotatePlayback)
                    }
                    DialbirdActionPill(stringResource(Res.string.player_lock_controls), onClick = onLockControls)
                }
                if (state.isPipAvailable) {
                    DialbirdActionPill(label = stringResource(Res.string.player_pip), accentTint = PlayerLiveGreen, selected = true) {
                        onEnterPip()
                    }
                }
            }
            if (osdRowScroll.canScrollBackward) {
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .width(28.dp)
                        .height(48.dp)
                        .background(if (isRtl) PlayerOsdFadeRight else PlayerOsdFadeLeft),
                )
            }
            if (osdRowScroll.canScrollForward) {
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .width(28.dp)
                        .height(48.dp)
                        .background(if (isRtl) PlayerOsdFadeLeft else PlayerOsdFadeRight),
                )
            }
        }
    }
}

internal enum class RecoveryActionKind {
    VIEW_RECORDINGS,
    RETRY,
    SOFTWARE_DECODE,
    NEXT_BACKUP_FEED,
    DOWNLOAD_VOD,
}

internal data class RecoveryActionPlan(
    val primary: RecoveryActionKind,
    val fallback: RecoveryActionKind?,
    val overflow: List<RecoveryActionKind>,
)

/**
 * P01: Picks exactly ONE primary recovery action by failure cause, keeps at most ONE viable
 * fallback beside Back and Options, and routes extra actions into the Options dialog.
 */
internal fun resolveRecoveryActionPlan(
    isRecordingHandoff: Boolean,
    failureCategory: PlaybackFailureCategory,
    offerSoftwareDecode: Boolean,
    hasAlternateLiveFeed: Boolean,
    canDownloadVod: Boolean,
): RecoveryActionPlan {
    val available = buildList {
        if (isRecordingHandoff) add(RecoveryActionKind.VIEW_RECORDINGS)
        if (offerSoftwareDecode) add(RecoveryActionKind.SOFTWARE_DECODE)
        if (hasAlternateLiveFeed) add(RecoveryActionKind.NEXT_BACKUP_FEED)
        if (canDownloadVod) add(RecoveryActionKind.DOWNLOAD_VOD)
        add(RecoveryActionKind.RETRY)
    }
    val primary = when {
        isRecordingHandoff -> RecoveryActionKind.VIEW_RECORDINGS
        failureCategory == PlaybackFailureCategory.DECODER && offerSoftwareDecode -> RecoveryActionKind.SOFTWARE_DECODE
        (failureCategory == PlaybackFailureCategory.NOT_FOUND ||
            failureCategory == PlaybackFailureCategory.PROVIDER_BLOCKED ||
            failureCategory == PlaybackFailureCategory.SERVER ||
            failureCategory == PlaybackFailureCategory.NETWORK) && hasAlternateLiveFeed -> RecoveryActionKind.NEXT_BACKUP_FEED
        else -> RecoveryActionKind.RETRY
    }
    val fallbackOrder = when (primary) {
        RecoveryActionKind.VIEW_RECORDINGS -> listOf(
            RecoveryActionKind.RETRY,
            RecoveryActionKind.NEXT_BACKUP_FEED,
            RecoveryActionKind.SOFTWARE_DECODE,
            RecoveryActionKind.DOWNLOAD_VOD,
        )
        RecoveryActionKind.SOFTWARE_DECODE -> listOf(
            RecoveryActionKind.RETRY,
            RecoveryActionKind.NEXT_BACKUP_FEED,
            RecoveryActionKind.DOWNLOAD_VOD,
        )
        RecoveryActionKind.NEXT_BACKUP_FEED -> listOf(
            RecoveryActionKind.RETRY,
            RecoveryActionKind.SOFTWARE_DECODE,
            RecoveryActionKind.DOWNLOAD_VOD,
        )
        RecoveryActionKind.RETRY -> listOf(
            RecoveryActionKind.NEXT_BACKUP_FEED,
            RecoveryActionKind.SOFTWARE_DECODE,
            RecoveryActionKind.DOWNLOAD_VOD,
        )
        RecoveryActionKind.DOWNLOAD_VOD -> listOf(RecoveryActionKind.RETRY)
    }
    val fallback = fallbackOrder.firstOrNull { it in available && it != primary }
    val overflow = available.filter { it != primary && it != fallback }
    return RecoveryActionPlan(primary = primary, fallback = fallback, overflow = overflow)
}

@Composable
private fun RecoveryActionPill(
    kind: RecoveryActionKind,
    isPrimary: Boolean,
    viewModel: DialbirdStore,
    focusRequester: FocusRequester? = null,
    onActionTriggered: () -> Unit = {},
) {
    when (kind) {
        RecoveryActionKind.VIEW_RECORDINGS -> DialbirdActionPill(
            label = stringResource(Res.string.player_view_recordings),
            selected = isPrimary,
            accentTint = playerControlAccent,
            focusRequester = focusRequester,
        ) {
            onActionTriggered()
            viewModel.closeSinglePlayer()
            viewModel.selectSection(NavSection.RECORDINGS)
        }
        RecoveryActionKind.RETRY -> DialbirdActionPill(
            label = stringResource(Res.string.player_retry_now),
            selected = isPrimary,
            accentTint = playerControlAccent,
            focusRequester = focusRequester,
        ) {
            onActionTriggered()
            viewModel.retryCurrentStream(forceSoftwareDecoder = false)
        }
        RecoveryActionKind.SOFTWARE_DECODE -> DialbirdActionPill(
            label = stringResource(Res.string.player_try_software_decoding),
            selected = isPrimary,
            accentTint = PlayerLiveGreen,
            focusRequester = focusRequester,
        ) {
            onActionTriggered()
            viewModel.retryCurrentStream(forceSoftwareDecoder = true)
        }
        RecoveryActionKind.NEXT_BACKUP_FEED -> DialbirdActionPill(
            label = stringResource(Res.string.player_next_backup_feed),
            selected = isPrimary,
            accentTint = PlayerLiveGreen,
            focusRequester = focusRequester,
        ) {
            onActionTriggered()
            viewModel.tryNextBackupFeed()
        }
        RecoveryActionKind.DOWNLOAD_VOD -> DialbirdActionPill(
            label = stringResource(Res.string.vod_download),
            selected = isPrimary,
            accentTint = PlayerLiveGreen,
            focusRequester = focusRequester,
        ) {
            onActionTriggered()
            if (viewModel.downloadActiveIptvVodItem()) {
                viewModel.closeSinglePlayer(resumeGuidePreview = false)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PlayerRecoveryCard(
    viewModel: DialbirdStore,
    state: MainUiState,
    sp: ActivePlaybackState,
    retryFocusRequester: FocusRequester,
    onOpenRecoveryOptions: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isRecordingHandoff = sp.errorCode == PlaybackErrorCode.RECORDING_HANDOFF
    val failureCategory = remember(sp.errorCode, sp.lastFailureHttpCode, sp.isDecoderFailure) {
        PlaybackRecoveryPolicy.classifyFailure(
            errorCode = sp.errorCode,
            httpStatusCode = sp.lastFailureHttpCode,
            isDecoderFailure = sp.isDecoderFailure,
        )
    }
    val offerSwDecode = remember(
        sp.errorCode,
        sp.lastFailureHttpCode,
        sp.isDecoderFailure,
        sp.videoDecoderOverride,
        state.videoDecoderMode,
    ) {
        viewModel.canOfferSoftwareDecodingForCurrentError()
    }
    val hasAlternateLiveFeed = sp.isLiveStream && sp.feedOptions.size > 1
    val canDownloadVod = sp.isIptvVodPlayback && !sp.isOfflinePlayback && sp.errorMessage != null && !state.isMutationRestricted
    val plan = remember(isRecordingHandoff, failureCategory, offerSwDecode, hasAlternateLiveFeed, canDownloadVod) {
        resolveRecoveryActionPlan(
            isRecordingHandoff = isRecordingHandoff,
            failureCategory = failureCategory,
            offerSoftwareDecode = offerSwDecode,
            hasAlternateLiveFeed = hasAlternateLiveFeed,
            canDownloadVod = canDownloadVod,
        )
    }
    val recoveryHint = remember(failureCategory, sp.lastFailureHttpCode) {
        PlaybackRecoveryPolicy.resolveRecoveryHint(
            category = failureCategory,
            httpStatusCode = sp.lastFailureHttpCode,
        )
    }
    val reasonRes = remember(recoveryHint) { resolveRecoveryReasonRes(recoveryHint) }
    val reasonText = reasonRes?.let { stringResource(it) }
    LaunchedEffect(sp.errorMessage, sp.stallDetected) { FeedbackEvents.record(FeedbackEvents.Event.PLAYER_RECOVERY) }
    Column(
        modifier = modifier
            .widthIn(max = 520.dp)
            .clip(PlayerRecoveryCardShape)
            .background(CinemaGlassDarkPalette.overlayPanel)
            .border(1.5.dp, if (sp.errorMessage != null) CinemaGlassDarkPalette.error else CinemaGlassDarkPalette.accent, PlayerRecoveryCardShape)
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // P01: Scrollable message/reason body keeps Back and primary recovery actions pinned and reachable.
        Column(
            modifier = Modifier
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = sp.errorMessage ?: stringResource(Res.string.player_stall_prompt),
                color = PlayerWhite,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
            )
            if (reasonText != null && sp.errorMessage != null) {
                Text(
                    text = reasonText,
                    color = PlayerTextMuted,
                    fontSize = 12.sp,
                )
            }
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            RecoveryActionPill(
                kind = plan.primary,
                isPrimary = true,
                viewModel = viewModel,
                focusRequester = retryFocusRequester,
            )
            plan.fallback?.let { fallbackKind ->
                RecoveryActionPill(
                    kind = fallbackKind,
                    isPrimary = false,
                    viewModel = viewModel,
                )
            }
            DialbirdActionPill(stringResource(Res.string.common_back)) {
                viewModel.closeSinglePlayer(resumeGuidePreview = true)
            }
            DialbirdActionPill(stringResource(Res.string.common_options), onClick = onOpenRecoveryOptions)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PlayerRecoveryOptionsDialog(
    viewModel: DialbirdStore,
    state: MainUiState,
    sp: ActivePlaybackState,
    platformUi: PlatformUiBridge,
    onOpenPlaybackOptions: () -> Unit,
    onOpenFeedback: () -> Unit,
    onRequestExternalPlayer: () -> Unit,
    onDismiss: () -> Unit,
) {
    val isRecordingHandoff = sp.errorCode == PlaybackErrorCode.RECORDING_HANDOFF
    val allowExternal = sp.errorCode != PlaybackErrorCode.TRANSPORT_BLOCKED &&
        !state.effectiveParentRules.restricted && !state.isMutationRestricted
    val failureCategory = remember(sp.errorCode, sp.lastFailureHttpCode, sp.isDecoderFailure) {
        PlaybackRecoveryPolicy.classifyFailure(
            errorCode = sp.errorCode,
            httpStatusCode = sp.lastFailureHttpCode,
            isDecoderFailure = sp.isDecoderFailure,
        )
    }
    val offerSwDecode = remember(
        sp.errorCode,
        sp.lastFailureHttpCode,
        sp.isDecoderFailure,
        sp.videoDecoderOverride,
        state.videoDecoderMode,
    ) {
        viewModel.canOfferSoftwareDecodingForCurrentError()
    }
    val hasAlternateLiveFeed = sp.isLiveStream && sp.feedOptions.size > 1
    val canDownloadVod = sp.isIptvVodPlayback && !sp.isOfflinePlayback && sp.errorMessage != null && !state.isMutationRestricted
    val plan = remember(isRecordingHandoff, failureCategory, offerSwDecode, hasAlternateLiveFeed, canDownloadVod) {
        resolveRecoveryActionPlan(
            isRecordingHandoff = isRecordingHandoff,
            failureCategory = failureCategory,
            offerSoftwareDecode = offerSwDecode,
            hasAlternateLiveFeed = hasAlternateLiveFeed,
            canDownloadVod = canDownloadVod,
        )
    }
    val firstFocus = remember { FocusRequester() }
    CompositionLocalProvider(
        LocalDialbirdColors provides CinemaGlassDarkPalette,
        LocalVideoOverlaySurface provides true,
    ) {
        AdaptiveDialogScaffold(
            title = stringResource(Res.string.common_options),
            onDismissRequest = onDismiss,
            maxWidth = 480.dp,
            initialFocusRequester = firstFocus,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.player_copy_playback_details),
                        focusRequester = firstFocus,
                    ) {
                        platformUi.copyPlaybackDetails(viewModel)
                    }
                    DialbirdActionPill(
                        label = stringResource(Res.string.common_send_feedback),
                        onClick = {
                            onDismiss()
                            onOpenFeedback()
                        },
                    )
                    if (allowExternal) {
                        DialbirdActionPill(
                            label = stringResource(Res.string.player_external_player),
                            onClick = {
                                onDismiss()
                                onRequestExternalPlayer()
                            },
                        )
                    }
                    DialbirdActionPill(
                        label = stringResource(Res.string.player_playback_options),
                        onClick = {
                            onDismiss()
                            onOpenPlaybackOptions()
                        },
                    )
                    plan.overflow.forEach { extraKind ->
                        RecoveryActionPill(
                            kind = extraKind,
                            isPrimary = false,
                            viewModel = viewModel,
                            onActionTriggered = onDismiss,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun PlayPausePill(
    isPaused: Boolean,
    focusRequester: FocusRequester,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val armed = remember { BooleanArray(1) }
    val ink = PlayerInk
    val fill = if (focused) PlayerFocusRing else playerControlAccent
    val outline = if (!focused) playerControlAccent else PlayerWhite
    Row(
        modifier = Modifier
            .focusRequester(focusRequester)
            .heightIn(min = 48.dp)
            .padding(vertical = 3.dp)
            .clip(DialbirdShapeControl)
            .drawWithCache {
                val sw = if (focused) 2.5.dp.toPx() else 1.dp.toPx()
                val stroke = Stroke(width = sw)
                val half = sw / 2f
                val origin = Offset(half, half)
                val bounds = Size((size.width - sw).coerceAtLeast(0f), (size.height - sw).coerceAtLeast(0f))
                val radiusPx = CinemaTokens.RadiusControl.toPx()
                val cr = CornerRadius((radiusPx - half).coerceAtLeast(0f))
                val gapSw = 2.dp.toPx()
                val gapInset = sw + gapSw / 2f
                val gapOrigin = Offset(gapInset, gapInset)
                val gapBounds = Size((size.width - gapInset * 2f).coerceAtLeast(0f), (size.height - gapInset * 2f).coerceAtLeast(0f))
                val gapCr = CornerRadius((radiusPx - gapInset).coerceAtLeast(0f))
                val gapStroke = Stroke(width = gapSw)
                val gapColor = CinemaGlassDarkPalette.overlayCard
                onDrawBehind {
                    drawRoundRect(fill, origin, bounds, cr)
                    if (focused) {
                        drawRoundRect(gapColor, gapOrigin, gapBounds, gapCr, style = gapStroke)
                    }
                    drawRoundRect(outline, origin, bounds, cr, style = stroke)
                }
            }
            .onFocusChanged {
                focused = it.hasFocus
                if (!it.hasFocus) armed[0] = false
            }
            .onKeyEvent { ev ->
                if (!isConfirmKey(ev.key)) return@onKeyEvent false
                when (ev.type) {
                    KeyEventType.KeyDown -> {
                        if (ev.dialbirdRepeatCount == 0) armed[0] = true
                        true
                    }
                    KeyEventType.KeyUp -> {
                        val fire = armed[0] && !ev.dialbirdIsCanceled
                        armed[0] = false
                        if (fire) onClick()
                        true
                    }
                    else -> false
                }
            }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = LocalIndication.current,
                role = Role.Button,
            ) { onClick() }
            .padding(horizontal = 14.dp, vertical = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (isPaused) {
            DialbirdPlayGlyph(tint = ink, size = 14.dp)
            Text(stringResource(Res.string.common_play), color = ink, fontSize = 14.sp, fontWeight = FontWeight.Bold)
        } else {
            DialbirdPauseGlyph(tint = ink, size = 14.dp)
            Text(stringResource(Res.string.common_pause), color = ink, fontSize = 14.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
internal fun PlayerAutoSkipBanner(
    segmentType: MediaSegmentType?,
    visible: Boolean,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = visible && segmentType != null,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier.focusProperties { canFocus = false },
    ) {
        segmentType?.let { segType ->
            val segLabel = stringResource(
                when (segType) {
                    MediaSegmentType.OUTRO -> Res.string.player_segment_credits
                    MediaSegmentType.RECAP -> Res.string.player_segment_recap
                    MediaSegmentType.PREVIEW -> Res.string.player_segment_preview
                    MediaSegmentType.COMMERCIAL -> Res.string.player_segment_commercial
                    else -> Res.string.player_segment_intro
                },
            )
            DialbirdMetadataTag(
                text = stringResource(Res.string.player_auto_skip_label, segLabel),
                tint = PlayerAccent,
            )
        }
    }
}

@Composable
internal fun PlayerScoreAlertPill(
    state: MainUiState,
    touchLocked: Boolean,
    showOsd: Boolean,
    isTabletopMode: Boolean,
    hasModalOpen: Boolean,
    channelNumberBuffer: String,
    topOsdHeightPx: Int,
    bottomOsdHeightPx: Int,
    controlsHeightPx: Int,
    modifier: Modifier = Modifier,
) {
    val overlayDensity = LocalDensity.current
    val measuredTopOsdDp = with(overlayDensity) { topOsdHeightPx.toDp() }
    val measuredBottomOsdDp = with(overlayDensity) { bottomOsdHeightPx.toDp() }
    val cornerClockShown = !touchLocked && !showOsd && !hasModalOpen && state.showCornerClock
    val scoreAlertTopPad: Dp = when {
        showOsd && !isTabletopMode -> maxOf(74.dp, measuredTopOsdDp)
        cornerClockShown -> 58.dp
        else -> 18.dp
    }
    val minScoreAlertClearanceDp = (68f * overlayDensity.fontScale.coerceAtLeast(1f) + 12f).dp
    val scoreAlertFitsBetweenOsd = if (showOsd && !isTabletopMode && controlsHeightPx > 0 && bottomOsdHeightPx > 0) {
        val controlsDp = with(overlayDensity) { controlsHeightPx.toDp() }
        (controlsDp - measuredBottomOsdDp - scoreAlertTopPad) >= minScoreAlertClearanceDp
    } else {
        true
    }
    AnimatedVisibility(
        visible = state.activeScoreAlert != null && !state.isInPictureInPictureMode &&
            !touchLocked && !hasModalOpen && channelNumberBuffer.isEmpty() && scoreAlertFitsBetweenOsd,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier
            .padding(top = scoreAlertTopPad, end = 18.dp)
            .focusProperties { canFocus = false },
    ) {
        state.activeScoreAlert?.let { alert ->
            Column(
                modifier = Modifier
                    .focusProperties { canFocus = false }
                    .widthIn(min = 170.dp, max = 280.dp)
                    .clip(PlayerHudCardShape)
                    .background(Color(0xE6080D0B))
                    .border(1.dp, PlayerLiveGreen, PlayerHudCardShape)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (alert.leagueLabel.isNotBlank()) {
                    Text(
                        text = alert.leagueLabel,
                        color = PlayerLiveGreen,
                        style = TabularTextStyle,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = alert.headline,
                    color = PlayerWhite,
                    style = TabularTextStyle,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (alert.detail.isNotBlank()) {
                    Text(
                        text = alert.detail,
                        color = PlayerTextMuted,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
internal fun PlayerCornerClock(
    activeTimeZone: TimeZone,
    use24Hour: Boolean,
    activeLocale: Locale,
    modifier: Modifier = Modifier,
) {
    val minuteClockSec = LocalMinuteClockEpoch.current / 1000L
    val cornerClock = remember(minuteClockSec, activeTimeZone, use24Hour, activeLocale) {
        formatEpochClock(minuteClockSec, activeTimeZone, use24Hour, activeLocale)
    }
    Box(
        modifier = modifier
            .clip(PlayerClockPillShape)
            .background(CinemaGlassDarkPalette.overlayScrim.copy(alpha = 0.60f))
            .border(1.dp, PlayerBorderSubtle, PlayerClockPillShape)
            .padding(horizontal = 12.dp, vertical = 5.dp),
    ) {
        Text(cornerClock, color = PlayerWhite, style = TabularTextStyle, fontSize = 13.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
internal fun PlayerBufferingArc(
    tint: Color,
    modifier: Modifier = Modifier,
) {
    val motionEnabled = LocalMotionEnabled.current
    val angleState: State<Float>? = if (motionEnabled) {
        val transition = rememberInfiniteTransition(label = "player_buffering_spin")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 900, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "buffering_angle",
        )
    } else {
        null
    }
    Box(
        modifier = modifier
            .size(18.dp)
            .drawWithCache {
                val sw = 2.2.dp.toPx()
                val stroke = Stroke(width = sw, cap = StrokeCap.Round)
                val inset = sw / 2f
                val arcSize = Size((size.width - sw).coerceAtLeast(0f), (size.height - sw).coerceAtLeast(0f))
                val arcTopLeft = Offset(inset, inset)
                val trackColor = tint.copy(alpha = 0.22f)
                onDrawBehind {
                    drawArc(trackColor, startAngle = 0f, sweepAngle = 360f, useCenter = false, topLeft = arcTopLeft, size = arcSize, style = stroke)
                    val startAngle = (angleState?.value ?: -90f)
                    drawArc(tint, startAngle = startAngle, sweepAngle = 220f, useCenter = false, topLeft = arcTopLeft, size = arcSize, style = stroke)
                }
            },
    )
}

@Composable
internal fun PlayerGestureHudOverlay(
    gestureHud: PlayerGestureHudState,
    modifier: Modifier = Modifier,
) {
    val hudText = gestureHud.label ?: return
    val fillColor = PlayerAccent
    Column(
        modifier = modifier
            .width(180.dp)
            .clip(PlayerHudCardShape)
            .background(CinemaGlassDarkPalette.overlayScrim)
            .border(1.dp, fillColor, PlayerHudCardShape)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(hudText, color = PlayerWhite, style = TabularTextStyle, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .drawBehind {
                        val r = size.height / 2f
                        drawRoundRect(Color(0x44FFFFFF), cornerRadius = CornerRadius(r, r))
                        val w = (size.width * gestureHud.fraction.coerceIn(0f, 1f)).coerceAtLeast(0f)
                        if (w > 0f) {
                            drawRoundRect(fillColor, size = Size(w, size.height), cornerRadius = CornerRadius(r, r))
                        }
                    },
            )
        }
    }
}

@Composable
internal fun PlayerOsdClockPill(
    activeTimeZone: TimeZone,
    use24Hour: Boolean,
    activeLocale: Locale,
) {
    val minuteMs = LocalMinuteClockEpoch.current
    val nowClock = remember(minuteMs, activeTimeZone, use24Hour, activeLocale) {
        formatEpochMsInZone(minuteMs, activeTimeZone, use24Hour, activeLocale)
    }
    if (nowClock.isNotBlank()) {
        Box(
            modifier = Modifier
                .clip(PlayerClockPillShape)
                .background(Color(0x990A100D))
                .border(1.dp, PlayerBorderSubtle, PlayerClockPillShape)
                .padding(horizontal = 10.dp, vertical = 5.dp),
        ) {
            Text(nowClock, color = PlayerWhite, style = TabularTextStyle, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
internal fun PlayerTopEpgSection(
    isLiveStream: Boolean,
    fallbackSubtitle: String,
    activeEpgProgs: List<EpgProgramEntity>,
    epgSummaryEpochSec: Long,
    isTvDevice: Boolean,
    activeTimeZone: TimeZone,
    use24Hour: Boolean,
    activeLocale: Locale,
    isRtl: Boolean,
) {
    val nowSecState = if (isLiveStream) rememberEpgNowBucketSecState(epgSummaryEpochSec) else null
    val currentAndNext by remember(isLiveStream, activeEpgProgs, nowSecState) {
        derivedStateOf {
            if (!isLiveStream || nowSecState == null) null to null
            else EpgSelectionPolicy.selectCurrentAndNext(activeEpgProgs, nowSecState.value)
        }
    }
    val liveProg = currentAndNext.first
    val nextProg = currentAndNext.second
    val displaySub = if (isLiveStream) {
        liveProg?.title?.ifBlank { fallbackSubtitle } ?: fallbackSubtitle
    } else {
        fallbackSubtitle
    }
    if (displaySub.isNotBlank()) {
        Text(
            text = displaySub,
            color = PlayerWhite.copy(alpha = 0.88f),
            fontSize = if (isTvDevice) 15.sp else 13.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
    if (isLiveStream && liveProg != null && liveProg.endEpochSec > liveProg.startEpochSec && nowSecState != null) {
        val timeRangeLabel = remember(liveProg.startEpochSec, liveProg.endEpochSec, activeTimeZone, use24Hour, activeLocale, isRtl) {
            LocaleFormatters.bidiWrap(
                "${formatEpochClock(liveProg.startEpochSec, activeTimeZone, use24Hour, activeLocale)} – ${formatEpochClock(liveProg.endEpochSec, activeTimeZone, use24Hour, activeLocale)}",
                isRtl,
            )
        }
        val barFill = playerControlAccent
        Row(
            modifier = Modifier.fillMaxWidth(0.62f).padding(top = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = timeRangeLabel,
                color = PlayerTextSubtle,
                style = TabularTextStyle,
                fontSize = if (isTvDevice) 12.sp else 11.sp,
                maxLines = 1,
            )
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(3.5.dp)
                        .drawBehind {
                            val frac = ((nowSecState.value - liveProg.startEpochSec).toFloat() /
                                (liveProg.endEpochSec - liveProg.startEpochSec).toFloat()).coerceIn(0f, 1f)
                            val r = size.height / 2f
                            drawRoundRect(Color(0x38FFFFFF), cornerRadius = CornerRadius(r, r))
                            val w = (size.width * frac).coerceAtLeast(0f)
                            if (w > 0f) {
                                drawRoundRect(barFill, size = Size(w, size.height), cornerRadius = CornerRadius(r, r))
                            }
                        },
                )
            }
        }
        if (nextProg != null) {
            Text(
                text = stringResource(Res.string.player_up_next, formatEpochClock(nextProg.startEpochSec, activeTimeZone, use24Hour, activeLocale), nextProg.title),
                color = PlayerTextMuted,
                fontSize = if (isTvDevice) 13.sp else 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun PlayerStartOverPill(
    canStartOverFlag: Boolean,
    isLiveStream: Boolean,
    activeChannel: ChannelEntity?,
    activeEpgProgs: List<EpgProgramEntity>,
    epgSummaryEpochSec: Long,
    replaysLocked: Boolean,
    onStartOver: () -> Unit,
) {
    val canStartOver = if (replaysLocked) {
        false
    } else if (canStartOverFlag) {
        true
    } else if (!isLiveStream || activeChannel == null || !activeChannel.hasCatchup) {
        false
    } else {
        val nowSecState = rememberEpgNowBucketSecState(epgSummaryEpochSec)
        val available by remember(activeChannel, activeEpgProgs, nowSecState) {
            derivedStateOf {
                val nowSec = nowSecState.value
                val liveProg = EpgSelectionPolicy.selectCurrentAndNext(activeEpgProgs, nowSec).first
                liveProg != null && StreamUrlResolver.isCatchupAvailable(activeChannel, liveProg, nowSec)
            }
        }
        available
    }
    if (canStartOver) {
        DialbirdActionPill(
            label = stringResource(Res.string.player_start_over),
            accentTint = playerControlAccent,
            onClick = onStartOver,
        )
    }
}

@Composable
internal fun rememberSleepRemainingSec(
    viewModel: DialbirdStore,
    pollIntervalMs: Long,
): Int? {
    val endsAtMs by viewModel.sleepTimerEndsAtMs.collectAsStateMultiplatform()
    var remainingSec by remember(endsAtMs) {
        mutableStateOf(
            endsAtMs?.let { end ->
                val remMs = (end - PlatformSystemInfo.elapsedRealtimeMs()).coerceAtLeast(0L)
                if (remMs > 0L) ((remMs + 999L) / 1000L).toInt() else 0
            },
        )
    }
    LaunchedEffect(endsAtMs) {
        val end = endsAtMs ?: run { remainingSec = null; return@LaunchedEffect }
        while (true) {
            val remMs = (end - PlatformSystemInfo.elapsedRealtimeMs()).coerceAtLeast(0L)
            val rem = if (remMs > 0L) ((remMs + 999L) / 1000L).toInt() else 0
            remainingSec = rem
            if (rem <= 0) break
            delay(pollIntervalMs)
        }
    }
    return remainingSec
}

@Composable
internal fun SleepTimerBadgeHost(
    viewModel: DialbirdStore,
) {
    val remainingSec = rememberSleepRemainingSec(viewModel, pollIntervalMs = 5_000L) ?: return
    if (remainingSec > 0) {
        DialbirdMetadataTag(stringResource(Res.string.player_sleep_badge, (remainingSec + 59) / 60), PlayerAccent)
    }
}

@Composable
internal fun PlayerOptionsSleepPill(
    viewModel: DialbirdStore,
    onSleep: () -> Unit,
) {
    val sleepRemSec = rememberSleepRemainingSec(viewModel, pollIntervalMs = 1_000L)
    val sleepMinutes = sleepRemSec?.takeIf { it > 0 }?.let { (it + 59) / 60 }
    DialbirdActionPill(
        label = sleepMinutes?.let { stringResource(Res.string.player_sleep_pill_active, it) }
            ?: stringResource(Res.string.player_sleep_timer_lower),
        onClick = onSleep,
    )
}
