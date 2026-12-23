package com.dialbird.app.ui.player

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.ActiveSeriesEpisodeOption
import com.dialbird.app.CatchupDiagnosticsState
import com.dialbird.app.ChannelDiagnostics30sState
import com.dialbird.app.DialbirdStore
import com.dialbird.app.JellyfinChapterInfo
import com.dialbird.app.StreamVariantOption
import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.data.config.CaptionStylePresets
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.i18n.labelRes
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.PlaybackEnginePreference
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdDoubleRingCard
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.ui.vod.plexPlaybackModeLabelRes
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.player_picture_adjustments_title
import com.dialbird.shared.ui.generated.resources.player_picture_brightness
import com.dialbird.shared.ui.generated.resources.player_picture_compare_original
import com.dialbird.shared.ui.generated.resources.player_picture_contrast
import com.dialbird.shared.ui.generated.resources.player_picture_gamma
import com.dialbird.shared.ui.generated.resources.player_picture_hue
import com.dialbird.shared.ui.generated.resources.player_picture_saturation
import com.dialbird.shared.ui.generated.resources.player_picture_sharpen
import com.dialbird.shared.ui.generated.resources.caption_edge_none
import com.dialbird.shared.ui.generated.resources.caption_edge_outline
import com.dialbird.shared.ui.generated.resources.caption_edge_shadow
import com.dialbird.shared.ui.generated.resources.caption_edge_style
import com.dialbird.shared.ui.generated.resources.caption_timing_offset
import com.dialbird.shared.ui.generated.resources.common_active
import com.dialbird.shared.ui.generated.resources.common_active_title
import com.dialbird.shared.ui.generated.resources.common_dismiss
import com.dialbird.shared.ui.generated.resources.common_global
import com.dialbird.shared.ui.generated.resources.common_minutes_label
import com.dialbird.shared.ui.generated.resources.common_off
import com.dialbird.shared.ui.generated.resources.common_percent_value
import com.dialbird.shared.ui.generated.resources.common_reset
import com.dialbird.shared.ui.generated.resources.guide_column_channel
import com.dialbird.shared.ui.generated.resources.guide_ctx_open_external
import com.dialbird.shared.ui.generated.resources.guide_ctx_per_channel_audio_sync_global
import com.dialbird.shared.ui.generated.resources.guide_ctx_per_channel_audio_sync_ms
import com.dialbird.shared.ui.generated.resources.player_aspect_pill
import com.dialbird.shared.ui.generated.resources.player_audio_sync_inline_title
import com.dialbird.shared.ui.generated.resources.player_audio_sync_label
import com.dialbird.shared.ui.generated.resources.player_audio_tracks
import com.dialbird.shared.ui.generated.resources.player_caption_bg_pct
import com.dialbird.shared.ui.generated.resources.player_caption_style_pct
import com.dialbird.shared.ui.generated.resources.player_captions_off_disable
import com.dialbird.shared.ui.generated.resources.player_captions_subtitles
import com.dialbird.shared.ui.generated.resources.player_catchup_diag_archive_type
import com.dialbird.shared.ui.generated.resources.player_catchup_diag_loading
import com.dialbird.shared.ui.generated.resources.player_catchup_diag_no_url
import com.dialbird.shared.ui.generated.resources.player_catchup_diag_not_probed
import com.dialbird.shared.ui.generated.resources.player_catchup_diag_reachable
import com.dialbird.shared.ui.generated.resources.player_catchup_diag_redacted_url
import com.dialbird.shared.ui.generated.resources.player_catchup_diag_title
import com.dialbird.shared.ui.generated.resources.player_catchup_diag_tz_offset
import com.dialbird.shared.ui.generated.resources.player_catchup_diag_unreachable
import com.dialbird.shared.ui.generated.resources.player_catchup_diag_url_status
import com.dialbird.shared.ui.generated.resources.player_catchup_diag_window_bounds
import com.dialbird.shared.ui.generated.resources.player_ch_down
import com.dialbird.shared.ui.generated.resources.player_ch_up
import com.dialbird.shared.ui.generated.resources.player_chapters_button
import com.dialbird.shared.ui.generated.resources.player_copy_playback_details
import com.dialbird.shared.ui.generated.resources.player_engine_active_badge
import com.dialbird.shared.ui.generated.resources.player_engine_title
import com.dialbird.shared.ui.generated.resources.player_episodes_adjacent_title
import com.dialbird.shared.ui.generated.resources.player_format_badges_subtitle
import com.dialbird.shared.ui.generated.resources.player_format_badges_title
import com.dialbird.shared.ui.generated.resources.player_go_back_to
import com.dialbird.shared.ui.generated.resources.player_go_back_to_subtitle
import com.dialbird.shared.ui.generated.resources.player_go_back_to_title
import com.dialbird.shared.ui.generated.resources.player_last_ch
import com.dialbird.shared.ui.generated.resources.player_lookback_15m
import com.dialbird.shared.ui.generated.resources.player_lookback_1h
import com.dialbird.shared.ui.generated.resources.player_lookback_2h
import com.dialbird.shared.ui.generated.resources.player_lookback_30m
import com.dialbird.shared.ui.generated.resources.player_lookback_3h
import com.dialbird.shared.ui.generated.resources.player_lookback_6h
import com.dialbird.shared.ui.generated.resources.player_loudness_passthrough_hint
import com.dialbird.shared.ui.generated.resources.player_loudness_title
import com.dialbird.shared.ui.generated.resources.player_no_subtitles
import com.dialbird.shared.ui.generated.resources.player_only_default_audio
import com.dialbird.shared.ui.generated.resources.player_playback_options
import com.dialbird.shared.ui.generated.resources.player_playback_speed_label
import com.dialbird.shared.ui.generated.resources.player_previous_episode
import com.dialbird.shared.ui.generated.resources.player_recents
import com.dialbird.shared.ui.generated.resources.player_sleep_auto_stop
import com.dialbird.shared.ui.generated.resources.player_sleep_timer
import com.dialbird.shared.ui.generated.resources.player_stats_for_nerds
import com.dialbird.shared.ui.generated.resources.player_stats_on
import com.dialbird.shared.ui.generated.resources.player_stats_rebuffers_line
import com.dialbird.shared.ui.generated.resources.player_sub_use_margins_subtitle
import com.dialbird.shared.ui.generated.resources.player_sub_use_margins_title
import com.dialbird.shared.ui.generated.resources.player_subtitle_delay_inline_title
import com.dialbird.shared.ui.generated.resources.player_switch_stream_button
import com.dialbird.shared.ui.generated.resources.player_test_catchup
import com.dialbird.shared.ui.generated.resources.player_try_backup_feed
import com.dialbird.shared.ui.generated.resources.player_video_decoder
import com.dialbird.shared.ui.generated.resources.player_volume_boost_label
import com.dialbird.shared.ui.generated.resources.plex_track_forced
import com.dialbird.shared.ui.generated.resources.settings_av_pgs_brightness_title
import com.dialbird.shared.ui.generated.resources.settings_channel_diag_30s_run
import com.dialbird.shared.ui.generated.resources.settings_channel_diag_30s_stop
import com.dialbird.shared.ui.generated.resources.settings_plex_play_mode_title
import com.dialbird.shared.ui.generated.resources.vod_next_episode
import org.jetbrains.compose.resources.stringResource
import java.util.Locale
import kotlin.math.abs

private val PLAYER_SLEEP_MINUTES = listOf(15, 30, 45, 60, 90, 120)
private val PLAYER_SPEED_OPTIONS = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
private val PLAYER_AUDIO_SYNC_OPTIONS = listOf(-200, -100, -50, 0, 50, 100, 200)
private val PLAYER_AUDIO_INLINE_DELTAS = listOf(-100, -50, 0, 50, 100)
private val PLAYER_AUDIO_GAIN_OPTIONS = listOf(100, 120, 140, 160, 180, 200)
private val PLAYER_PGS_HDR_BRIGHTNESS_OPTIONS = listOf(30, 50, 70, 85, 100)

internal enum class PlayerAudioSyncScope {
    CHANNEL,
    GLOBAL,
}

internal data class PlayerAudioSyncUiState(
    val canUseChannelScope: Boolean,
    val scope: PlayerAudioSyncScope,
    val channelOffsetMs: Int,
    val globalOffsetMs: Int,
    val hasChannelOverride: Boolean,
    val effectiveAudioOffsetMs: Int,
) {
    /**
     * Value shown and stepped by the currently selected scope so resetting a channel override to 0ms
     * never snaps the control back to a non-zero global offset or silently mutates global sync.
     */
    val displayedOffsetMs: Int
        get() = if (canUseChannelScope && scope == PlayerAudioSyncScope.CHANNEL) {
            channelOffsetMs
        } else {
            globalOffsetMs
        }
}

internal fun resolveInitialAudioSyncScope(
    canUseChannelScope: Boolean,
    channelOffsetMs: Int,
): PlayerAudioSyncScope =
    if (canUseChannelScope && channelOffsetMs != 0) {
        PlayerAudioSyncScope.CHANNEL
    } else {
        PlayerAudioSyncScope.GLOBAL
    }

internal fun resolveAudioSyncUiState(
    activeChannelId: String,
    isLiveStream: Boolean,
    hasActiveChannel: Boolean,
    isMutationRestricted: Boolean,
    channelPrefOffsetMs: Int,
    globalOffsetMs: Int,
    selectedScope: PlayerAudioSyncScope,
): PlayerAudioSyncUiState {
    val canUseChannel = activeChannelId.isNotBlank() && isLiveStream && hasActiveChannel && !isMutationRestricted
    val clampedChannel = channelPrefOffsetMs.coerceIn(-1000, 1000)
    val clampedGlobal = globalOffsetMs.coerceIn(-1000, 1000)
    val hasOverride = canUseChannel && clampedChannel != 0
    val effectiveScope = if (canUseChannel) selectedScope else PlayerAudioSyncScope.GLOBAL
    val effectiveOffset = if (hasOverride) clampedChannel else clampedGlobal
    return PlayerAudioSyncUiState(
        canUseChannelScope = canUseChannel,
        scope = effectiveScope,
        channelOffsetMs = clampedChannel,
        globalOffsetMs = clampedGlobal,
        hasChannelOverride = hasOverride,
        effectiveAudioOffsetMs = effectiveOffset,
    )
}

internal fun applyAudioSyncAdjustment(
    syncState: PlayerAudioSyncUiState,
    activeChannelId: String,
    nextOffsetMs: Int,
    onSetChannelOffset: (channelId: String, offsetMs: Int) -> Unit,
    onSetGlobalOffset: (offsetMs: Int) -> Unit,
) {
    val clamped = nextOffsetMs.coerceIn(-1000, 1000)
    if (syncState.canUseChannelScope && syncState.scope == PlayerAudioSyncScope.CHANNEL && activeChannelId.isNotBlank()) {
        onSetChannelOffset(activeChannelId, clamped)
    } else {
        onSetGlobalOffset(clamped)
    }
}

private fun mediaTrackStableKey(track: MediaTrackOption): String =
    "${track.trackType}|${track.trackId}|${track.groupIndex}:${track.trackIndex}|${track.streamIndex ?: -1}|${track.isExternal}|${track.label}"

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PlayerAudioSyncScopeHeader(
    syncState: PlayerAudioSyncUiState,
    onSelectScope: (PlayerAudioSyncScope) -> Unit,
) {
    if (!syncState.canUseChannelScope) return
    FlowRow(
        modifier = Modifier.selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        DialbirdActionPill(
            label = stringResource(Res.string.guide_column_channel),
            selected = syncState.scope == PlayerAudioSyncScope.CHANNEL,
            selectable = true,
            accentTint = DialbirdAccentText,
            onClick = { onSelectScope(PlayerAudioSyncScope.CHANNEL) },
        )
        DialbirdActionPill(
            label = stringResource(Res.string.common_global),
            selected = syncState.scope == PlayerAudioSyncScope.GLOBAL,
            selectable = true,
            accentTint = DialbirdAccentText,
            onClick = { onSelectScope(PlayerAudioSyncScope.GLOBAL) },
        )
    }
    if (syncState.scope == PlayerAudioSyncScope.CHANNEL && !syncState.hasChannelOverride && syncState.globalOffsetMs != 0) {
        Text(
            text = "${stringResource(Res.string.guide_ctx_per_channel_audio_sync_global)} (${formatSignedMsLabel(syncState.globalOffsetMs)})",
            color = DialbirdTextMuted,
            fontSize = 11.sp,
        )
    } else if (syncState.scope == PlayerAudioSyncScope.GLOBAL && syncState.hasChannelOverride) {
        Text(
            text = stringResource(Res.string.guide_ctx_per_channel_audio_sync_ms, syncState.channelOffsetMs),
            color = DialbirdTextMuted,
            fontSize = 11.sp,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SleepTimerDialog(
    viewModel: DialbirdStore,
    onSelectMinutes: (Int?) -> Unit,
    onDismiss: () -> Unit,
) {
    // UI-P0-10: Migrated onto AdaptiveDialogScaffold with guaranteed initial TV focus and theme-aware tokens.
    val remainingSec = rememberSleepRemainingSec(viewModel, pollIntervalMs = 1_000L)
    val firstFocus = remember { FocusRequester() }
    AdaptiveDialogScaffold(
        title = stringResource(Res.string.player_sleep_timer),
        onDismissRequest = onDismiss,
        maxWidth = 440.dp,
        initialFocusRequester = firstFocus,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            remainingSec?.let {
                Text(
                    stringResource(Res.string.player_sleep_auto_stop, it / 60, it % 60),
                    color = DialbirdAccentText,
                    style = TabularTextStyle,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            FlowRow(
                modifier = Modifier.selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DialbirdActionPill(
                    label = stringResource(Res.string.common_off),
                    selected = remainingSec == null,
                    selectable = true,
                    focusRequester = firstFocus,
                ) { onSelectMinutes(null) }
                PLAYER_SLEEP_MINUTES.forEach { m ->
                    DialbirdActionPill(
                        label = stringResource(Res.string.common_minutes_label, m),
                        accentTint = DialbirdGold,
                    ) { onSelectMinutes(m) }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PlayerQuickOptionsDialog(
    viewModel: DialbirdStore,
    audioSyncState: PlayerAudioSyncUiState,
    onSelectAudioSyncScope: (PlayerAudioSyncScope) -> Unit,
    audioGainPercent: Int,
    activeEngineBackend: String,
    enginePreference: PlaybackEnginePreference,
    decoderOverride: VideoDecoderMode,
    broadcastLoudnessMode: BroadcastLoudnessMode,
    passthroughActive: Boolean,
    isLive: Boolean,
    isPlexPlayback: Boolean,
    plexPlaybackMode: PlexPlaybackMode,
    pgsHdrBrightnessPercent: Int,
    hasCatchupChannel: Boolean,
    hasChannelDiagnostics: Boolean,
    hasPreviousChannel: Boolean,
    playbackSpeed: Float,
    captionStyle: CaptionStylePrefs,
    statsForNerdsEnabled: Boolean,
    showFormatBadges: Boolean,
    subUseMargins: Boolean,
    allowExternalPlayer: Boolean,
    aspectLabel: String,
    pictureAdjustments: com.dialbird.app.player.PictureAdjustments = com.dialbird.app.player.PictureAdjustments.DEFAULT,
    pictureCompareOriginal: Boolean = false,
    onUpdatePictureAdjustments: (com.dialbird.app.player.PictureAdjustments) -> Unit = {},
    onTogglePictureCompareOriginal: (Boolean) -> Unit = {},
    onResetPictureAdjustments: () -> Unit = {},
    onZapChannel: (Int) -> Unit,
    onOpenRecents: () -> Unit,
    onLastChannel: () -> Unit,
    onCycleAspect: () -> Unit,
    onSleep: () -> Unit,
    onToggleStats: () -> Unit,
    onRunChannelDiagnostics30s: (() -> Unit)? = null,
    onToggleFormatBadges: () -> Unit,
    onToggleSubUseMargins: () -> Unit,
    onOpenEdgeSyncBar: () -> Unit,
    onAdjustVodCaptionOffsetMs: (Long) -> Unit,
    onSelectSpeed: (Float) -> Unit,
    onSelectAudioGainPercent: (Int) -> Unit,
    onSelectEnginePreference: (PlaybackEnginePreference) -> Unit,
    onSelectPlexPlaybackMode: (PlexPlaybackMode) -> Unit,
    onSelectPgsHdrBrightnessPercent: (Int) -> Unit,
    onOpenGoBackTo: () -> Unit,
    onRunCatchupDiagnostics: () -> Unit,
    onSelectLoudnessMode: (BroadcastLoudnessMode) -> Unit,
    onUpdateCaptionStyle: (CaptionStylePrefs) -> Unit,
    onAdjustAudioSync: (Int) -> Unit,
    onSwitchDecoder: (VideoDecoderMode) -> Unit,
    onTryBackupFeed: () -> Unit,
    onOpenExternal: () -> Unit,
    onDismiss: () -> Unit,
) {
    // UI-P0-10 & UI-P1-11: AdaptiveDialogScaffold + initial TV focus + shared CaptionStylePresets.
    val firstFocus = remember { FocusRequester() }
    val normCaption = remember(captionStyle) { captionStyle.normalized() }
    val offsetLabel = formatSignedMsLabel(normCaption.offsetMs)
    val displayedAudioOffsetMs = audioSyncState.displayedOffsetMs
    AdaptiveDialogScaffold(
        title = stringResource(Res.string.player_playback_options),
        onDismissRequest = onDismiss,
        maxWidth = 520.dp,
        initialFocusRequester = firstFocus,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.player_aspect_pill, aspectLabel),
                        focusRequester = firstFocus,
                        onClick = onCycleAspect,
                    )
                    PlayerOptionsSleepPill(viewModel = viewModel, onSleep = onSleep)
                    DialbirdActionPill(
                        label = stringResource(if (statsForNerdsEnabled) Res.string.player_stats_on else Res.string.player_stats_for_nerds),
                        selected = statsForNerdsEnabled,
                        accentTint = DialbirdGold,
                        onClick = onToggleStats,
                    )
                    if (onRunChannelDiagnostics30s != null) {
                        DialbirdActionPill(
                            label = stringResource(Res.string.settings_channel_diag_30s_run),
                            accentTint = DialbirdAccentText,
                            onClick = onRunChannelDiagnostics30s,
                        )
                    }
                    DialbirdActionPill(
                        label = stringResource(Res.string.player_format_badges_title),
                        selected = showFormatBadges,
                        accentTint = DialbirdAccentText,
                        onClick = onToggleFormatBadges,
                    )
                    DialbirdActionPill(
                        label = stringResource(Res.string.player_sub_use_margins_title),
                        selected = subUseMargins,
                        accentTint = DialbirdAccentText,
                        onClick = onToggleSubUseMargins,
                    )
                }
                Text(
                    text = "${stringResource(Res.string.player_format_badges_subtitle)} · ${stringResource(Res.string.player_sub_use_margins_subtitle)}",
                    color = DialbirdTextMuted,
                    fontSize = 11.sp,
                )
                if (isLive) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        DialbirdActionPill(label = stringResource(Res.string.player_ch_down)) { onZapChannel(-1) }
                        DialbirdActionPill(label = stringResource(Res.string.player_ch_up)) { onZapChannel(1) }
                        DialbirdActionPill(label = stringResource(Res.string.player_recents), onClick = onOpenRecents)
                        if (hasPreviousChannel) {
                            DialbirdActionPill(label = stringResource(Res.string.player_last_ch), onClick = onLastChannel)
                        }
                    }
                }
                if (!isLive) {
                    Text(
                        stringResource(Res.string.player_playback_speed_label, formatPlaybackSpeed(playbackSpeed)),
                        color = DialbirdTextMuted,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    FlowRow(
                        modifier = Modifier.selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        PLAYER_SPEED_OPTIONS.forEach { speed ->
                            DialbirdActionPill(
                                label = formatPlaybackSpeed(speed),
                                selected = abs(playbackSpeed - speed) < 0.02f,
                                selectable = true,
                                accentTint = DialbirdGold,
                            ) { onSelectSpeed(speed) }
                        }
                    }
                }
                Text(
                    stringResource(Res.string.player_audio_sync_label, displayedAudioOffsetMs),
                    color = DialbirdTextMuted,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                PlayerAudioSyncScopeHeader(
                    syncState = audioSyncState,
                    onSelectScope = onSelectAudioSyncScope,
                )
                FlowRow(
                    modifier = Modifier.selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    PLAYER_AUDIO_SYNC_OPTIONS.forEach { v ->
                        DialbirdActionPill(
                            formatSignedMsLabel(v),
                            selected = displayedAudioOffsetMs == v,
                            selectable = true,
                            accentTint = DialbirdGold,
                        ) { onAdjustAudioSync(v) }
                    }
                }
                Text(
                    stringResource(Res.string.player_volume_boost_label, audioGainPercent),
                    color = DialbirdTextMuted,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                FlowRow(
                    modifier = Modifier.selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    PLAYER_AUDIO_GAIN_OPTIONS.forEach { pct ->
                        DialbirdActionPill(
                            label = stringResource(Res.string.common_percent_value, pct),
                            selected = audioGainPercent == pct,
                            selectable = true,
                            accentTint = DialbirdGold,
                        ) { onSelectAudioGainPercent(pct) }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    stringResource(Res.string.player_caption_style_pct, normCaption.textScalePercent),
                    color = DialbirdTextMuted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                FlowRow(
                    modifier = Modifier.selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    CaptionStylePresets.TEXT_SCALE_PERCENTS.forEach { pct ->
                        DialbirdActionPill(
                            stringResource(Res.string.common_percent_value, pct),
                            selected = normCaption.textScalePercent == pct,
                            selectable = true,
                            accentTint = DialbirdGold,
                        ) {
                            onUpdateCaptionStyle(normCaption.copy(textScalePercent = pct))
                        }
                    }
                }
                Text(
                    stringResource(Res.string.player_caption_bg_pct, normCaption.bgAlphaPercent),
                    color = DialbirdTextMuted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                FlowRow(
                    modifier = Modifier.selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    CaptionStylePresets.BG_ALPHA_PERCENTS.forEach { alpha ->
                        val lbl = if (alpha == 0) stringResource(Res.string.common_off) else stringResource(Res.string.common_percent_value, alpha)
                        DialbirdActionPill(
                            lbl,
                            selected = normCaption.bgAlphaPercent == alpha,
                            selectable = true,
                            accentTint = DialbirdGold,
                        ) {
                            onUpdateCaptionStyle(normCaption.copy(bgAlphaPercent = alpha))
                        }
                    }
                }
                Text(
                    stringResource(Res.string.caption_edge_style),
                    color = DialbirdTextMuted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                FlowRow(
                    modifier = Modifier.selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    CaptionStylePresets.EDGE_TYPES.forEach { edge ->
                        val lblRes = when (edge) {
                            0 -> Res.string.caption_edge_none
                            2 -> Res.string.caption_edge_shadow
                            else -> Res.string.caption_edge_outline
                        }
                        DialbirdActionPill(
                            stringResource(lblRes),
                            selected = normCaption.edgeType == edge,
                            selectable = true,
                            accentTint = DialbirdGold,
                        ) {
                            onUpdateCaptionStyle(normCaption.copy(edgeType = edge))
                        }
                    }
                }
                Text(
                    stringResource(Res.string.caption_timing_offset, offsetLabel),
                    color = DialbirdTextMuted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                SubtitleSyncControls(
                    offsetMs = normCaption.offsetMs,
                    onAdjustOffset = onAdjustVodCaptionOffsetMs,
                    resetAccentTint = DialbirdLiveGreen,
                    onOpenEdgeSyncBar = onOpenEdgeSyncBar,
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    stringResource(Res.string.player_loudness_title),
                    color = DialbirdTextMuted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                if (passthroughActive) {
                    Text(
                        stringResource(Res.string.player_loudness_passthrough_hint),
                        color = DialbirdTextMuted,
                        fontSize = 11.sp,
                    )
                }
                FlowRow(
                    modifier = Modifier.selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    BroadcastLoudnessMode.entries.forEach { mode ->
                        DialbirdActionPill(
                            label = stringResource(mode.labelRes()),
                            selected = broadcastLoudnessMode == mode,
                            accentTint = DialbirdGold,
                            enabled = !passthroughActive,
                            selectable = true,
                        ) {
                            onSelectLoudnessMode(mode)
                        }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = if (activeEngineBackend.isNotBlank()) {
                        "${stringResource(Res.string.player_engine_title)} · ${stringResource(Res.string.player_engine_active_badge, activeEngineBackend)}"
                    } else {
                        stringResource(Res.string.player_engine_title)
                    },
                    color = DialbirdTextMuted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                FlowRow(
                    modifier = Modifier.selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    PlaybackEnginePreference.entries.forEach { pref ->
                        DialbirdActionPill(
                            label = stringResource(pref.labelRes()),
                            selected = enginePreference == pref,
                            accentTint = DialbirdGold,
                            selectable = true,
                        ) {
                            onSelectEnginePreference(pref)
                        }
                    }
                }
            }

            if (isPlexPlayback) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = stringResource(Res.string.settings_plex_play_mode_title),
                        color = DialbirdTextMuted,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    FlowRow(
                        modifier = Modifier.selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        PlexPlaybackMode.entries.forEach { mode ->
                            DialbirdActionPill(
                                label = stringResource(plexPlaybackModeLabelRes(mode)),
                                selected = plexPlaybackMode == mode,
                                accentTint = DialbirdGold,
                                selectable = true,
                            ) {
                                onSelectPlexPlaybackMode(mode)
                            }
                        }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stringResource(Res.string.settings_av_pgs_brightness_title, pgsHdrBrightnessPercent),
                    color = DialbirdTextMuted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                FlowRow(
                    modifier = Modifier.selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    PLAYER_PGS_HDR_BRIGHTNESS_OPTIONS.forEach { pct ->
                        DialbirdActionPill(
                            label = stringResource(Res.string.common_percent_value, pct),
                            selected = pgsHdrBrightnessPercent == pct,
                            accentTint = DialbirdGold,
                            selectable = true,
                        ) {
                            onSelectPgsHdrBrightnessPercent(pct)
                        }
                    }
                }
            }

            if (activeEngineBackend.equals("libmpv", ignoreCase = true)) {
                val isTv = com.dialbird.app.ui.theme.LocalIsTvDevice.current
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(Res.string.player_picture_adjustments_title),
                            color = DialbirdTextMuted,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            DialbirdActionPill(
                                label = stringResource(Res.string.player_picture_compare_original),
                                selected = pictureCompareOriginal,
                                accentTint = DialbirdGold,
                                selectable = true,
                            ) {
                                onTogglePictureCompareOriginal(!pictureCompareOriginal)
                            }
                            DialbirdActionPill(
                                label = stringResource(Res.string.common_reset),
                            ) {
                                onResetPictureAdjustments()
                            }
                        }
                    }
                    val intRows = listOf<Triple<org.jetbrains.compose.resources.StringResource, Int, (Int) -> Unit>>(
                        Triple(
                            Res.string.player_picture_contrast,
                            pictureAdjustments.contrast,
                        ) { v: Int -> onUpdatePictureAdjustments(pictureAdjustments.copy(contrast = v)) },
                        Triple(
                            Res.string.player_picture_brightness,
                            pictureAdjustments.brightness,
                        ) { v: Int -> onUpdatePictureAdjustments(pictureAdjustments.copy(brightness = v)) },
                        Triple(
                            Res.string.player_picture_saturation,
                            pictureAdjustments.saturation,
                        ) { v: Int -> onUpdatePictureAdjustments(pictureAdjustments.copy(saturation = v)) },
                        Triple(
                            Res.string.player_picture_gamma,
                            pictureAdjustments.gamma,
                        ) { v: Int -> onUpdatePictureAdjustments(pictureAdjustments.copy(gamma = v)) },
                        Triple(
                            Res.string.player_picture_hue,
                            pictureAdjustments.hue,
                        ) { v: Int -> onUpdatePictureAdjustments(pictureAdjustments.copy(hue = v)) },
                    )
                    intRows.forEach { (labelRes, value, onChange) ->
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("${stringResource(labelRes)}: $value", color = DialbirdWhite, fontSize = 12.sp)
                                if (isTv) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        DialbirdActionPill("-10") { onChange((value - 10).coerceIn(-100, 100)) }
                                        DialbirdActionPill("0") { onChange(0) }
                                        DialbirdActionPill("+10") { onChange((value + 10).coerceIn(-100, 100)) }
                                    }
                                }
                            }
                            if (!isTv) {
                                androidx.compose.material3.Slider(
                                    value = value.toFloat(),
                                    onValueChange = { onChange(it.toInt().coerceIn(-100, 100)) },
                                    valueRange = -100f..100f,
                                )
                            }
                        }
                    }
                    val sharpLabel = "${kotlin.math.round(pictureAdjustments.sharpen * 100f) / 100f}"
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("${stringResource(Res.string.player_picture_sharpen)}: $sharpLabel", color = DialbirdWhite, fontSize = 12.sp)
                            if (isTv) {
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    DialbirdActionPill("-0.25") {
                                        onUpdatePictureAdjustments(pictureAdjustments.copy(sharpen = (pictureAdjustments.sharpen - 0.25f).coerceIn(0f, 2f)))
                                    }
                                    DialbirdActionPill("0") {
                                        onUpdatePictureAdjustments(pictureAdjustments.copy(sharpen = 0f))
                                    }
                                    DialbirdActionPill("+0.25") {
                                        onUpdatePictureAdjustments(pictureAdjustments.copy(sharpen = (pictureAdjustments.sharpen + 0.25f).coerceIn(0f, 2f)))
                                    }
                                }
                            }
                        }
                        if (!isTv) {
                            androidx.compose.material3.Slider(
                                value = pictureAdjustments.sharpen,
                                onValueChange = {
                                    onUpdatePictureAdjustments(pictureAdjustments.copy(sharpen = it.coerceIn(0f, 2f)))
                                },
                                valueRange = 0f..2f,
                            )
                        }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    stringResource(Res.string.player_video_decoder),
                    color = DialbirdTextMuted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(modifier = Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DialbirdActionPill(
                        stringResource(VideoDecoderMode.HARDWARE.labelRes()),
                        selected = decoderOverride == VideoDecoderMode.HARDWARE,
                        selectable = true,
                    ) {
                        onSwitchDecoder(VideoDecoderMode.HARDWARE)
                    }
                    DialbirdActionPill(
                        stringResource(VideoDecoderMode.SOFTWARE.labelRes()),
                        selected = decoderOverride == VideoDecoderMode.SOFTWARE,
                        selectable = true,
                    ) {
                        onSwitchDecoder(VideoDecoderMode.SOFTWARE)
                    }
                }
            }

            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (hasCatchupChannel) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.player_go_back_to),
                        selected = true,
                        accentTint = DialbirdAccentText,
                        onClick = onOpenGoBackTo,
                    )
                }
                if (hasChannelDiagnostics) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.player_test_catchup),
                        accentTint = DialbirdGold,
                        onClick = onRunCatchupDiagnostics,
                    )
                }
                if (isLive) {
                    DialbirdActionPill(
                        stringResource(Res.string.player_try_backup_feed),
                        selected = true,
                        accentTint = DialbirdLiveGreen,
                        onClick = onTryBackupFeed,
                    )
                }
                if (allowExternalPlayer) {
                    DialbirdActionPill(
                        stringResource(Res.string.guide_ctx_open_external),
                        selected = true,
                        accentTint = DialbirdGold,
                        onClick = onOpenExternal,
                    )
                }
                val optionsPlatformUi = LocalDialbirdPlatformUi.current
                DialbirdActionPill(
                    label = stringResource(Res.string.player_copy_playback_details),
                    onClick = { optionsPlatformUi.copyPlaybackDetails(viewModel) },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun GoBackToCatchupDialog(
    channelTitle: String,
    nowEpochSecProvider: () -> Long = { System.currentTimeMillis() / 1000L },
    onSelectLookback: (startEpochSec: Long, durationMinutes: Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val firstFocus = remember { FocusRequester() }
    val presetLabels = listOf(
        15 to Res.string.player_lookback_15m,
        30 to Res.string.player_lookback_30m,
        60 to Res.string.player_lookback_1h,
        120 to Res.string.player_lookback_2h,
        180 to Res.string.player_lookback_3h,
        360 to Res.string.player_lookback_6h,
    )
    AdaptiveDialogScaffold(
        title = "${stringResource(Res.string.player_go_back_to_title)} · $channelTitle",
        onDismissRequest = onDismiss,
        maxWidth = 460.dp,
        initialFocusRequester = firstFocus,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(Res.string.player_go_back_to_subtitle),
                color = PlayerTextMuted,
                fontSize = 13.sp,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                presetLabels.forEachIndexed { idx, (mins, resId) ->
                    DialbirdActionPill(
                        label = stringResource(resId),
                        selected = mins == 60,
                        accentTint = PlayerAccent,
                        focusRequester = if (idx == 0) firstFocus else null,
                    ) {
                        val nowSec = nowEpochSecProvider()
                        val startSec = (nowSec - mins.toLong() * 60L).coerceAtLeast(1L)
                        onSelectLookback(startSec, mins)
                    }
                }
            }
        }
    }
}

@Composable
internal fun CatchupDiagnosticsDialog(
    diagnostics: CatchupDiagnosticsState,
    activeTimeZoneId: String,
    sourceOffsetMinutes: Int,
    onDismiss: () -> Unit,
) {
    val closeFocus = remember { FocusRequester() }
    AdaptiveDialogScaffold(
        title = if (diagnostics.channelTitle.isNotBlank()) {
            "${stringResource(Res.string.player_catchup_diag_title)} · ${diagnostics.channelTitle}"
        } else {
            stringResource(Res.string.player_catchup_diag_title)
        },
        onDismissRequest = onDismiss,
        maxWidth = 540.dp,
        closeFocusRequester = closeFocus,
        autoFocusCloseOnTv = true,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            when {
                diagnostics.isLoading -> {
                    Text(
                        text = stringResource(Res.string.player_catchup_diag_loading),
                        color = PlayerAccent,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                diagnostics.error != null -> {
                    Text(
                        text = diagnostics.error.orEmpty(),
                        color = PlayerRose,
                        fontSize = 13.sp,
                    )
                }
                diagnostics.report != null -> {
                    val rep = diagnostics.report!!
                    val templateLabel = stringResource(if (rep.templatePresent) Res.string.common_active_title else Res.string.common_off)
                    val probeStatus = when {
                        !rep.urlConstructed -> stringResource(Res.string.player_catchup_diag_no_url)
                        !rep.probeAttempted -> stringResource(Res.string.player_catchup_diag_not_probed)
                        rep.probeReachable -> stringResource(Res.string.player_catchup_diag_reachable, rep.httpStatusCode ?: 200)
                        else -> stringResource(Res.string.player_catchup_diag_unreachable)
                    }
                    Text(
                        text = stringResource(Res.string.player_catchup_diag_archive_type, rep.catchupType.ifBlank { "default" }),
                        color = PlayerWhite,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = stringResource(Res.string.player_catchup_diag_window_bounds, rep.catchupDays, templateLabel),
                        color = PlayerTextMuted,
                        fontSize = 13.sp,
                    )
                    Text(
                        text = stringResource(Res.string.player_catchup_diag_tz_offset, activeTimeZoneId, sourceOffsetMinutes),
                        color = PlayerTextMuted,
                        fontSize = 13.sp,
                    )
                    Text(
                        text = stringResource(Res.string.player_catchup_diag_url_status, probeStatus),
                        color = if (rep.probeReachable) PlayerLiveGreen else PlayerAccent,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (rep.resolvedSampleUrlRedacted.isNotBlank()) {
                        Text(
                            text = stringResource(Res.string.player_catchup_diag_redacted_url, rep.resolvedSampleUrlRedacted),
                            color = PlayerTextSubtle,
                            fontSize = 12.sp,
                        )
                    }
                    if (rep.detail.isNotBlank()) {
                        Text(
                            text = rep.detail,
                            color = PlayerTextMuted,
                            fontSize = 12.sp,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun ChannelDiagnostics30sDialog(
    diag: ChannelDiagnostics30sState,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
) {
    val closeFocus = remember { FocusRequester() }
    AdaptiveDialogScaffold(
        title = if (diag.channelTitle.isNotBlank()) {
            "${stringResource(Res.string.settings_channel_diag_30s_run)} · ${diag.channelTitle}"
        } else {
            stringResource(Res.string.settings_channel_diag_30s_run)
        },
        onDismissRequest = onDismiss,
        maxWidth = 520.dp,
        closeFocusRequester = closeFocus,
        autoFocusCloseOnTv = true,
        footer = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                if (diag.isRunning) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.settings_channel_diag_30s_stop),
                        accentTint = DialbirdRose,
                        onClick = onCancel,
                    )
                }
                DialbirdActionPill(
                    label = stringResource(Res.string.common_dismiss),
                    selected = true,
                    accentTint = DialbirdGold,
                    focusRequester = closeFocus,
                    onClick = onDismiss,
                )
            }
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (diag.isRunning) {
                val latest = diag.samples.lastOrNull()
                val liveLine = if (latest != null) {
                    val fpsText = String.format(Locale.ROOT, "%.1f", latest.fps)
                    "${diag.elapsedSec}/${diag.totalDurationSec}s · ${latest.bitrateKbps} kbps · ${fpsText} fps"
                } else {
                    "${diag.elapsedSec}/${diag.totalDurationSec}s"
                }
                Text(
                    text = liveLine,
                    color = DialbirdAccentText,
                    style = TabularTextStyle,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            diag.error?.takeIf { it.isNotBlank() }?.let { err ->
                Text(
                    text = err,
                    color = DialbirdRose,
                    fontSize = 13.sp,
                )
            }
            diag.report?.let { report ->
                val avgFpsText = String.format(Locale.ROOT, "%.1f", report.avgFps)
                Text(
                    text = "${report.avgBitrateKbps} kbps (${report.minBitrateKbps}–${report.maxBitrateKbps}) · ${avgFpsText} fps · ${report.bufferStabilityScore}/100",
                    color = DialbirdLiveGreen,
                    style = TabularTextStyle,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = stringResource(Res.string.player_stats_rebuffers_line, report.totalRebuffers, report.totalAudioUnderruns),
                    color = DialbirdTextMuted,
                    style = TabularTextStyle,
                    fontSize = 12.sp,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TrackSelectionDialog(
    findSubtitles: @Composable () -> Unit,
    mode: TrackPickerMode,
    tracks: List<MediaTrackOption>,
    audioSyncState: PlayerAudioSyncUiState,
    onSelectAudioSyncScope: (PlayerAudioSyncScope) -> Unit,
    captionOffsetMs: Long,
    onAdjustAudioSync: (Int) -> Unit,
    onAdjustCaptionOffset: (Long) -> Unit,
    onOpenEdgeSyncBar: () -> Unit,
    onSelect: (MediaTrackOption?) -> Unit,
    onDismiss: () -> Unit,
) {
    val firstFocus = remember { FocusRequester() }
    val uniqueTracks = remember(tracks) { tracks.distinctBy(::mediaTrackStableKey) }
    val audioEmptyFocusFallback = mode == TrackPickerMode.AUDIO && uniqueTracks.isEmpty()
    val displayedAudioOffsetMs = audioSyncState.displayedOffsetMs
    AdaptiveDialogScaffold(
        title = stringResource(if (mode == TrackPickerMode.AUDIO) Res.string.player_audio_tracks else Res.string.player_captions_subtitles),
        onDismissRequest = onDismiss,
        maxWidth = 500.dp,
        initialFocusRequester = firstFocus,
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (mode == TrackPickerMode.CAPTIONS) {
                item(key = "caption_off") {
                    val noneSelected = uniqueTracks.none { it.isSelected }
                    DialbirdDoubleRingCard(
                        modifier = Modifier.fillMaxWidth().focusRequester(firstFocus),
                        onClick = { onSelect(null) },
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                stringResource(Res.string.player_captions_off_disable),
                                color = DialbirdWhite,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            if (noneSelected) DialbirdMetadataTag(stringResource(Res.string.common_active), DialbirdLiveGreen)
                        }
                    }
                }
                item(key = "find_subtitles") { findSubtitles() }
            }
            if (uniqueTracks.isEmpty()) {
                item(key = "empty") {
                    Text(
                        text = stringResource(if (mode == TrackPickerMode.AUDIO) Res.string.player_only_default_audio else Res.string.player_no_subtitles),
                        color = DialbirdTextMuted,
                        fontSize = 13.sp,
                    )
                }
            } else {
                itemsIndexed(uniqueTracks, key = { _, t -> mediaTrackStableKey(t) }, contentType = { _, _ -> "track_opt" }) { idx, opt ->
                    DialbirdDoubleRingCard(
                        modifier = Modifier.fillMaxWidth().let {
                            if (mode == TrackPickerMode.AUDIO && idx == 0) it.focusRequester(firstFocus) else it
                        },
                        onClick = { onSelect(opt) },
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.Start),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val forced = stringResource(Res.string.plex_track_forced)
                            val trackLabel = buildList {
                                add(opt.label)
                                if (mode == TrackPickerMode.CAPTIONS) {
                                    if (opt.isForced && !opt.label.contains(forced, ignoreCase = true)) add(forced)
                                    if (opt.isHearingImpaired && !opt.label.contains("SDH", ignoreCase = true)) add("SDH")
                                }
                            }.joinToString(" · ")
                            Text(
                                trackLabel,
                                color = DialbirdWhite,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if (opt.isSelected) DialbirdMetadataTag(stringResource(Res.string.common_active), DialbirdLiveGreen)
                        }
                    }
                }
            }
            item(key = "track_sync") {
                androidx.compose.foundation.layout.Column {
                    // Inline 2-click Audio Sync / Subtitle Delay controls directly inside the track picker.
                    Spacer(Modifier.height(6.dp))
                    if (mode == TrackPickerMode.AUDIO) {
                        Text(
                            text = stringResource(Res.string.player_audio_sync_inline_title, formatSignedMsLabel(displayedAudioOffsetMs)),
                            color = DialbirdTextMuted,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        PlayerAudioSyncScopeHeader(
                            syncState = audioSyncState,
                            onSelectScope = onSelectAudioSyncScope,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            PLAYER_AUDIO_INLINE_DELTAS.forEach { delta ->
                                val lbl = if (delta == 0) {
                                    stringResource(Res.string.common_reset)
                                } else {
                                    formatSignedMsLabel(delta)
                                }
                                DialbirdActionPill(
                                    label = lbl,
                                    selected = delta == 0 && displayedAudioOffsetMs == 0,
                                    accentTint = DialbirdGold,
                                    focusRequester = if (audioEmptyFocusFallback && delta == 0) firstFocus else null,
                                    onClick = {
                                        val next = if (delta == 0) 0 else (displayedAudioOffsetMs + delta).coerceIn(-1000, 1000)
                                        onAdjustAudioSync(next)
                                    },
                                )
                            }
                        }
                    } else {
                        Text(
                            text = stringResource(Res.string.player_subtitle_delay_inline_title, formatSignedMsLabel(captionOffsetMs)),
                            color = DialbirdTextMuted,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        SubtitleSyncControls(
                            offsetMs = captionOffsetMs,
                            onAdjustOffset = onAdjustCaptionOffset,
                            resetAccentTint = DialbirdGold,
                            onOpenEdgeSyncBar = onOpenEdgeSyncBar,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun EpisodeSwitcherDialog(
    episodes: List<ActiveSeriesEpisodeOption>,
    prevEpisode: ActiveSeriesEpisodeOption? = null,
    nextEpisode: ActiveSeriesEpisodeOption? = null,
    onSelectEpisode: (ActiveSeriesEpisodeOption) -> Unit,
    onDismiss: () -> Unit,
) {
    val firstFocus = remember { FocusRequester() }
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val uniqueEpisodes = remember(episodes) {
        episodes.distinctBy { ep -> ep.episodeId.ifBlank { "${ep.seasonNumber}_${ep.episodeNumber}_${ep.title}" } }
    }
    AdaptiveDialogScaffold(
        title = stringResource(Res.string.player_episodes_adjacent_title),
        onDismissRequest = onDismiss,
        maxWidth = 500.dp,
        initialFocusRequester = firstFocus,
    ) {
        if (prevEpisode != null || nextEpisode != null) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (prevEpisode != null) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.player_previous_episode),
                        accentTint = DialbirdAccentText,
                        onClick = { onSelectEpisode(prevEpisode) },
                    )
                }
                if (nextEpisode != null) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.vod_next_episode),
                        selected = true,
                        accentTint = DialbirdLiveGreen,
                        onClick = { onSelectEpisode(nextEpisode) },
                    )
                }
            }
        }
        val currentIndex = uniqueEpisodes.indexOfFirst { it.isCurrent }.coerceAtLeast(0)
        val episodeList = androidx.compose.foundation.lazy.rememberLazyListState(initialFirstVisibleItemIndex = currentIndex)
        LazyColumn(
            state = episodeList,
            modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            itemsIndexed(
                uniqueEpisodes,
                key = { _, ep -> ep.episodeId.ifBlank { "${ep.seasonNumber}_${ep.episodeNumber}_${ep.title}" } },
            ) { idx, ep ->
                val epCode = if (ep.seasonNumber > 0 || ep.episodeNumber > 0) {
                    val code = "S${ep.seasonNumber.toString().padStart(2, '0')}E${ep.episodeNumber.toString().padStart(2, '0')}"
                    "${LocaleFormatters.bidiWrap(code, isRtl)} · "
                } else {
                    ""
                }
                DialbirdDoubleRingCard(
                    modifier = Modifier.fillMaxWidth().let {
                        if (idx == currentIndex) it.focusRequester(firstFocus) else it
                    },
                    onClick = { onSelectEpisode(ep) },
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "$epCode${ep.title}",
                            color = PlayerWhite,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (ep.isCurrent) {
                            DialbirdMetadataTag(stringResource(Res.string.common_active), PlayerLiveGreen)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun StreamVariantsDialog(
    variants: List<StreamVariantOption>,
    activeVariantId: String?,
    activeChannelId: String,
    onSelectVariant: (StreamVariantOption) -> Unit,
    onDismiss: () -> Unit,
) {
    val firstFocus = remember { FocusRequester() }
    val uniqueVariants = remember(variants) {
        variants.distinctBy { v -> v.variantId.ifBlank { "${v.channelId}_${v.streamUrl}" } }
    }
    AdaptiveDialogScaffold(
        title = stringResource(Res.string.player_switch_stream_button),
        onDismissRequest = onDismiss,
        maxWidth = 500.dp,
        initialFocusRequester = firstFocus,
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth().heightIn(max = 340.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            itemsIndexed(
                uniqueVariants,
                key = { _, v -> v.variantId.ifBlank { "${v.channelId}_${v.streamUrl}" } },
            ) { idx, variant ->
                val isActive = if (!activeVariantId.isNullOrBlank()) {
                    variant.variantId == activeVariantId
                } else {
                    variant.channelId == activeChannelId
                }
                DialbirdDoubleRingCard(
                    modifier = Modifier.fillMaxWidth().let {
                        if (idx == 0) it.focusRequester(firstFocus) else it
                    },
                    onClick = { onSelectVariant(variant) },
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = variant.label,
                            color = PlayerWhite,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (isActive) {
                            DialbirdMetadataTag(stringResource(Res.string.common_active), PlayerLiveGreen)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun PlayerChaptersModal(
    chapters: List<JellyfinChapterInfo>,
    progressState: PlayerProgressState,
    isRtl: Boolean,
    onSelectChapter: (JellyfinChapterInfo) -> Unit,
    onDismiss: () -> Unit,
) {
    JellyfinChaptersDialog(
        chapters = chapters,
        currentPosMs = progressState.positionMs,
        isRtl = isRtl,
        onSelectChapter = onSelectChapter,
        onDismiss = onDismiss,
    )
}

@Composable
internal fun JellyfinChaptersDialog(
    chapters: List<JellyfinChapterInfo>,
    currentPosMs: Long,
    isRtl: Boolean,
    onSelectChapter: (JellyfinChapterInfo) -> Unit,
    onDismiss: () -> Unit,
) {
    val firstFocus = remember { FocusRequester() }
    val uniqueChapters = remember(chapters) {
        chapters.distinctBy { ch -> "${ch.index}_${ch.startMs}_${ch.name}" }
    }
    val activeChapterIdx = remember(uniqueChapters, currentPosMs) {
        uniqueChapters.indexOfLast { it.startMs <= currentPosMs }
    }
    AdaptiveDialogScaffold(
        title = stringResource(Res.string.player_chapters_button),
        onDismissRequest = onDismiss,
        maxWidth = 500.dp,
        initialFocusRequester = firstFocus,
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            itemsIndexed(
                uniqueChapters,
                key = { _, ch -> "${ch.index}_${ch.startMs}_${ch.name}" },
            ) { idx, ch ->
                val isCurrent = idx == activeChapterIdx
                DialbirdDoubleRingCard(
                    modifier = Modifier.fillMaxWidth().let {
                        if (idx == 0) it.focusRequester(firstFocus) else it
                    },
                    onClick = { onSelectChapter(ch) },
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = LocaleFormatters.formatDuration(ch.startMs, isRtl = isRtl),
                            color = PlayerAccent,
                            style = TabularTextStyle,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = ch.name.ifBlank { "${stringResource(Res.string.player_chapters_button)} ${ch.index + 1}" },
                            color = PlayerWhite,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (isCurrent) {
                            DialbirdMetadataTag(stringResource(Res.string.common_active), PlayerLiveGreen)
                        }
                    }
                }
            }
        }
    }
}
