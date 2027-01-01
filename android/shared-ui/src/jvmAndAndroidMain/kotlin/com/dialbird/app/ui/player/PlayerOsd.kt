package com.dialbird.app.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.ImageLoader
import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.ActiveSeriesEpisodeOption
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.data.config.JellyfinQualityPreset
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.recording.Recording
import com.dialbird.app.ui.CastUiDelegate
import com.dialbird.app.ui.theme.ChannelBadgeOrLogo
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdFavoritePill
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.HybridTvPlaybackCapsuleWidth
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.vod.jellyfinPresetLabel
import com.dialbird.app.ui.vod.plexPlaybackModeLabelRes
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.common_close
import com.dialbird.shared.ui.generated.resources.common_minutes_short
import com.dialbird.shared.ui.generated.resources.common_more
import com.dialbird.shared.ui.generated.resources.common_options
import com.dialbird.shared.ui.generated.resources.common_seconds_short
import com.dialbird.shared.ui.generated.resources.jellyfin_quality_pill
import com.dialbird.shared.ui.generated.resources.nav_guide_short
import com.dialbird.shared.ui.generated.resources.player_audio
import com.dialbird.shared.ui.generated.resources.nav_multi_view
import com.dialbird.shared.ui.generated.resources.player_back_to_multiview
import com.dialbird.shared.ui.generated.resources.player_buffer_badge
import com.dialbird.shared.ui.generated.resources.player_captions
import com.dialbird.shared.ui.generated.resources.player_chapters_button
import com.dialbird.shared.ui.generated.resources.player_engine_active_badge
import com.dialbird.shared.ui.generated.resources.player_episodes_adjacent_title
import com.dialbird.shared.ui.generated.resources.player_go_back_to
import com.dialbird.shared.ui.generated.resources.player_lock_controls
import com.dialbird.shared.ui.generated.resources.player_next_program
import com.dialbird.shared.ui.generated.resources.player_osd_missing_subtitles_warning
import com.dialbird.shared.ui.generated.resources.player_pip
import com.dialbird.shared.ui.generated.resources.player_previous_episode
import com.dialbird.shared.ui.generated.resources.player_quality_feeds_count
import com.dialbird.shared.ui.generated.resources.player_record
import com.dialbird.shared.ui.generated.resources.player_rotate
import com.dialbird.shared.ui.generated.resources.player_stop_recording
import com.dialbird.shared.ui.generated.resources.player_switch_stream_button
import com.dialbird.shared.ui.generated.resources.player_volume_boost_badge
import com.dialbird.shared.ui.generated.resources.plex_play_mode_label
import com.dialbird.shared.ui.generated.resources.sports_action_broadcasts_count
import com.dialbird.shared.ui.generated.resources.vod_next_episode
import org.jetbrains.compose.resources.stringResource
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs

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
    BoxWithConstraints(
        modifier = modifier
            .onGloballyPositioned { coords ->
                onHeightMeasured(coords.size.height)
            }
            .verticalScroll(rememberScrollState())
            .fillMaxWidth()
            .padding(horizontal = if (state.isTvDevice) 12.dp else 16.dp, vertical = 14.dp),
    ) {
        val narrow = maxWidth < 480.dp * LocalDensity.current.fontScale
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
                if (activeChannel != null && !narrow) {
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
            FlowRow(
                modifier = if (narrow) Modifier.widthIn(max = this@BoxWithConstraints.maxWidth * 0.45f) else Modifier,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (!narrow && (state.isTvDevice || state.showCornerClock)) {
                    PlayerOsdClockPill(
                        activeTimeZone = activeTimeZone,
                        use24Hour = state.use24HourTime,
                        activeLocale = activeLocale,
                    )
                }
                val offerCast = state.cast.isConnectingOrConnected || !SourceType.playsOnlyInApp(sp.activeSourceId)
                if (!state.isTvDevice && state.cast.isSupported && offerCast && showCastPicker != null && castUi != null) {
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

@OptIn(ExperimentalLayoutApi::class)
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
    moreControlsExpanded: Boolean,
    onToggleMore: () -> Unit,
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
    unavailableSubtitleNote: String = "",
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
            .verticalScroll(rememberScrollState())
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
        val trimmedSubWarning = unavailableSubtitleNote.trim()
        if (trimmedSubWarning.isNotEmpty()) {
            val warningPrefix = stringResource(Res.string.player_osd_missing_subtitles_warning)
            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(PlayerScrubBadgeShape)
                    .background(palette.overlayPanel.copy(alpha = 0.90f))
                    .border(1.dp, com.dialbird.app.ui.theme.DialbirdGold.copy(alpha = 0.65f), PlayerScrubBadgeShape)
                    .padding(horizontal = 10.dp, vertical = 6.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite },
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                DialbirdMetadataTag(
                    text = warningPrefix,
                    tint = com.dialbird.app.ui.theme.DialbirdGold,
                )
                Text(
                    text = trimmedSubWarning,
                    color = palette.overlayText,
                    fontSize = 12.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        val showTvFocusableTimeline by remember(
            state.isTvDevice,
            state.cast.isConnected,
            state.cast.allowsCastSeeking,
            sp.isLiveStream,
            state.liveTimeshiftSec,
            sp.isSeekable,
            progressState,
        ) {
            derivedStateOf {
                val canSeek = canSeekInPlayer(
                    isLiveStream = sp.isLiveStream,
                    isSeekable = sp.isSeekable,
                    liveTimeshiftSec = state.liveTimeshiftSec,
                    isCastConnected = state.cast.isConnected,
                    allowsCastSeeking = state.cast.allowsCastSeeking,
                )
                state.isTvDevice && canSeek && !state.cast.isConnected && (
                    (!sp.isLiveStream && progressState.durationMs > 0L) ||
                        (sp.isLiveStream && state.liveTimeshiftSec > 0)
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
            onSeekRelative = { deltaMs, label -> onSeekRelative(deltaMs, label.takeIf { it.isNotEmpty() }) },
            onInteraction = onBumpOsdTimer,
            coalescedSeekTargetMs = coalescedSeekTargetMs,
            onCoalescedSeekStep = onCoalescedSeekStep,
            onCoalescedSeekFlush = onCoalescedSeekFlush,
            isCastConnected = state.cast.isConnected,
            allowsCastSeeking = state.cast.allowsCastSeeking,
            liveSeekableRangeMs = sp.liveSeekableRangeMs,
            confirmedPositionMs = sp.confirmedPositionMs,
        )

        // Keep frequent transport actions together and reveal secondary controls on demand.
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

                if (canSeekInPlayer(
                        isLiveStream = sp.isLiveStream,
                        isSeekable = sp.isSeekable,
                        liveTimeshiftSec = state.liveTimeshiftSec,
                        isCastConnected = state.cast.isConnected,
                        allowsCastSeeking = state.cast.allowsCastSeeking,
                    )
                ) {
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

                if (sp.isLiveStream) {
                    PlayerJumpToLivePill(
                        progressState = progressState,
                        onJumpToLive = onJumpToLive,
                    )
                }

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
                }

                if (sp.hasNextEpisode) {
                    DialbirdActionPill(
                        label = stringResource(if (sp.upNextIsCatchup) Res.string.player_next_program else Res.string.vod_next_episode),
                        selected = true,
                        accentTint = PlayerLiveGreen,
                    ) {
                        onBumpOsdTimer()
                        viewModel.playback.playNextEpisode()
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

                DialbirdActionPill(
                    label = stringResource(Res.string.player_captions),
                    focusRequester = osdCaptionsFocus,
                ) {
                    onBumpOsdTimer()
                    onRememberFocusTarget(osdCaptionsFocus)
                    onOpenCaptionsTracks()
                }

                DialbirdActionPill(
                    label = stringResource(Res.string.common_more),
                    selected = moreControlsExpanded,
                    selectable = true,
                    role = androidx.compose.ui.semantics.Role.Button,
                ) {
                    onBumpOsdTimer()
                    onToggleMore()
                }
            }
            Box(Modifier.matchParentSize()) {
                if (osdRowScroll.canScrollBackward) {
                    Box(
                        Modifier.align(Alignment.CenterStart).width(28.dp).fillMaxHeight()
                            .background(if (isRtl) PlayerOsdFadeRight else PlayerOsdFadeLeft),
                    )
                }
                if (osdRowScroll.canScrollForward) {
                    Box(
                        Modifier.align(Alignment.CenterEnd).width(28.dp).fillMaxHeight()
                            .background(if (isRtl) PlayerOsdFadeLeft else PlayerOsdFadeRight),
                    )
                }
            }
        }
        if (moreControlsExpanded) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, if (useCapsule) Alignment.CenterHorizontally else Alignment.Start),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                DialbirdActionPill(
                    label = stringResource(Res.string.player_audio),
                    focusRequester = osdAudioFocus,
                ) {
                    onBumpOsdTimer()
                    onRememberFocusTarget(osdAudioFocus)
                    onOpenAudioTracks()
                }

                DialbirdActionPill(
                    label = stringResource(Res.string.common_options),
                    focusRequester = osdOptionsFocus,
                ) {
                    onBumpOsdTimer()
                    onRememberFocusTarget(osdOptionsFocus)
                    onOpenOptions()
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
                } else if (sp.isLiveStream && activeChannel != null && state.multiViewBudget.isMultiViewSupported &&
                    !state.cast.isConnectingOrConnected && !state.isInPictureInPictureMode
                ) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.nav_multi_view),
                        accentTint = playerControlAccent,
                        onClick = { viewModel.playback.startLiveMultiView() },
                    )
                }

                if (sp.isLiveStream && sp.activeChannelId.isNotBlank()) {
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

                if (sp.isPlexPlayback && !sp.isOfflinePlayback) {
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
        }
    }
}
