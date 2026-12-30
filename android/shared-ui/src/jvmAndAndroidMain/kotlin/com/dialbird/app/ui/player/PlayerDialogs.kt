package com.dialbird.app.ui.player

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import com.dialbird.app.ui.theme.dialbirdSliderColors
import androidx.compose.runtime.Composable
import com.dialbird.app.ui.PlatformSystemInfo
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.runtime.getValue
import com.dialbird.app.ui.collectAsStateMultiplatform
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.data.config.CaptionStylePresets
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.i18n.labelRes
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.PictureAdjustments
import com.dialbird.app.player.PlaybackEnginePreference
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.ui.vod.plexPlaybackModeLabelRes
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.caption_edge_none
import com.dialbird.shared.ui.generated.resources.caption_edge_outline
import com.dialbird.shared.ui.generated.resources.caption_edge_shadow
import com.dialbird.shared.ui.generated.resources.caption_edge_style
import com.dialbird.shared.ui.generated.resources.caption_timing_offset
import com.dialbird.shared.ui.generated.resources.common_minutes_label
import com.dialbird.shared.ui.generated.resources.common_off
import com.dialbird.shared.ui.generated.resources.common_percent_value
import com.dialbird.shared.ui.generated.resources.common_reset
import com.dialbird.shared.ui.generated.resources.guide_ctx_open_external
import com.dialbird.shared.ui.generated.resources.player_aspect_pill
import com.dialbird.shared.ui.generated.resources.player_audio_sync_label
import com.dialbird.shared.ui.generated.resources.player_caption_bg_pct
import com.dialbird.shared.ui.generated.resources.player_caption_style_pct
import com.dialbird.shared.ui.generated.resources.player_ch_down
import com.dialbird.shared.ui.generated.resources.player_ch_up
import com.dialbird.shared.ui.generated.resources.player_copy_playback_details
import com.dialbird.shared.ui.generated.resources.player_engine_active_badge
import com.dialbird.shared.ui.generated.resources.player_engine_title
import com.dialbird.shared.ui.generated.resources.player_format_badges_subtitle
import com.dialbird.shared.ui.generated.resources.player_format_badges_title
import com.dialbird.shared.ui.generated.resources.player_go_back_to
import com.dialbird.shared.ui.generated.resources.player_last_ch
import com.dialbird.shared.ui.generated.resources.player_loudness_passthrough_hint
import com.dialbird.shared.ui.generated.resources.player_loudness_title
import com.dialbird.shared.ui.generated.resources.player_picture_adjustments_title
import com.dialbird.shared.ui.generated.resources.player_picture_brightness
import com.dialbird.shared.ui.generated.resources.player_picture_compare_original
import com.dialbird.shared.ui.generated.resources.player_picture_contrast
import com.dialbird.shared.ui.generated.resources.player_picture_gamma
import com.dialbird.shared.ui.generated.resources.player_picture_hue
import com.dialbird.shared.ui.generated.resources.player_picture_saturation
import com.dialbird.shared.ui.generated.resources.player_picture_sharpen
import com.dialbird.shared.ui.generated.resources.player_playback_options
import com.dialbird.shared.ui.generated.resources.player_playback_speed_label
import com.dialbird.shared.ui.generated.resources.player_recents
import com.dialbird.shared.ui.generated.resources.player_sleep_auto_stop
import com.dialbird.shared.ui.generated.resources.player_sleep_timer
import com.dialbird.shared.ui.generated.resources.player_stats_for_nerds
import com.dialbird.shared.ui.generated.resources.player_stats_on
import com.dialbird.shared.ui.generated.resources.player_sub_use_margins_subtitle
import com.dialbird.shared.ui.generated.resources.player_sub_use_margins_title
import com.dialbird.shared.ui.generated.resources.player_test_catchup
import com.dialbird.shared.ui.generated.resources.player_try_backup_feed
import com.dialbird.shared.ui.generated.resources.player_video_decoder
import com.dialbird.shared.ui.generated.resources.player_volume_boost_label
import com.dialbird.shared.ui.generated.resources.settings_av_pgs_brightness_title
import com.dialbird.shared.ui.generated.resources.settings_channel_diag_30s_run
import com.dialbird.shared.ui.generated.resources.settings_plex_play_mode_title
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import kotlin.math.abs
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.app.i18n.LocaleFormatters

private val PLAYER_SLEEP_MINUTES = listOf(15, 30, 45, 60, 90, 120)
private val PLAYER_SPEED_OPTIONS = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
private val PLAYER_AUDIO_SYNC_OPTIONS = listOf(-200, -100, -50, 0, 50, 100, 200)
private val PLAYER_AUDIO_GAIN_OPTIONS = listOf(100, 120, 140, 160, 180, 200)
private val PLAYER_PGS_HDR_BRIGHTNESS_OPTIONS = listOf(30, 50, 70, 85, 100)

@Composable
private fun SleepCountdown(viewModel: DialbirdStore) {
    val remainingSec = rememberSleepRemainingSec(viewModel, pollIntervalMs = 1_000L)
    remainingSec?.let {
        Text(
            stringResource(Res.string.player_sleep_auto_stop, it / 60, it % 60),
            color = DialbirdAccentText,
            style = TabularTextStyle,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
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
    val endsAtMs by viewModel.sleepTimerEndsAtMs.collectAsStateMultiplatform()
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
            SleepCountdown(viewModel)
            FlowRow(
                modifier = Modifier.selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DialbirdActionPill(
                    label = stringResource(Res.string.common_off),
                    selected = endsAtMs == null,
                    selectable = true,
                    focusRequester = firstFocus,
                ) { onSelectMinutes(null) }
                PLAYER_SLEEP_MINUTES.forEach { m ->
                    DialbirdActionPill(
                        label = stringResource(Res.string.common_minutes_label, m),
                        selectable = true,
                        accentTint = DialbirdGold,
                    ) { onSelectMinutes(m) }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PlayerEngineOptions(
    activeEngineBackend: String,
    enginePreference: PlaybackEnginePreference,
    canEdit: Boolean,
    sdkInt: Int = PlatformSystemInfo.sdkInt,
    onSelectEnginePreference: (PlaybackEnginePreference) -> Unit,
) {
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
        if (sdkInt > 0) FlowRow(
            modifier = Modifier.selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            PlaybackEnginePreference.entries.forEach { pref ->
                DialbirdActionPill(
                    label = stringResource(pref.labelRes()),
                    enabled = canEdit,
                    selected = enginePreference == pref,
                    accentTint = DialbirdGold,
                    selectable = true,
                ) {
                    onSelectEnginePreference(pref)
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
    pictureAdjustments: PictureAdjustments = PictureAdjustments.DEFAULT,
    pictureCompareOriginal: Boolean = false,
    onUpdatePictureAdjustments: (PictureAdjustments) -> Unit = {},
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
                            enabled = audioSyncState.canEdit,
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

            PlayerEngineOptions(
                activeEngineBackend = activeEngineBackend,
                enginePreference = enginePreference,
                canEdit = audioSyncState.canEdit,
                onSelectEnginePreference = onSelectEnginePreference,
            )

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
                val isTv = LocalIsTvDevice.current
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
                    val pictureLocale = rememberActiveDialbirdLocale()
                    val numberFormat = remember(pictureLocale) {
                        java.text.NumberFormat.getNumberInstance(LocaleFormatters.westernDigitLocale(pictureLocale)).apply {
                            maximumFractionDigits = 2
                            isGroupingUsed = false
                        }
                    }
                    val intRows = listOf<Triple<StringResource, Int, (Int) -> Unit>>(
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
                        val label = stringResource(labelRes)
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("$label: ${numberFormat.format(value)}", color = DialbirdWhite, style = TabularTextStyle, fontSize = 12.sp)
                                if (isTv) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        DialbirdActionPill("-10") { onChange((value - 10).coerceIn(-100, 100)) }
                                        DialbirdActionPill("0") { onChange(0) }
                                        DialbirdActionPill("+10") { onChange((value + 10).coerceIn(-100, 100)) }
                                    }
                                }
                            }
                            if (!isTv) {
                                Slider(
                                    modifier = Modifier.semantics {
                                        contentDescription = label
                                        stateDescription = numberFormat.format(value)
                                    },
                                    colors = dialbirdSliderColors(),
                                    value = value.toFloat(),
                                    onValueChange = { onChange(it.toInt().coerceIn(-100, 100)) },
                                    valueRange = -100f..100f,
                                )
                            }
                        }
                    }
                    val sharpTitle = stringResource(Res.string.player_picture_sharpen)
                    val sharpLabel = numberFormat.format(pictureAdjustments.sharpen)
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("$sharpTitle: $sharpLabel", color = DialbirdWhite, style = TabularTextStyle, fontSize = 12.sp)
                            if (isTv) {
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    DialbirdActionPill(numberFormat.format(-0.25)) {
                                        onUpdatePictureAdjustments(pictureAdjustments.copy(sharpen = (pictureAdjustments.sharpen - 0.25f).coerceIn(0f, 2f)))
                                    }
                                    DialbirdActionPill("0") {
                                        onUpdatePictureAdjustments(pictureAdjustments.copy(sharpen = 0f))
                                    }
                                    DialbirdActionPill("+" + numberFormat.format(0.25)) {
                                        onUpdatePictureAdjustments(pictureAdjustments.copy(sharpen = (pictureAdjustments.sharpen + 0.25f).coerceIn(0f, 2f)))
                                    }
                                }
                            }
                        }
                        if (!isTv) {
                            Slider(
                                modifier = Modifier.semantics {
                                    contentDescription = sharpTitle
                                    stateDescription = sharpLabel
                                },
                                colors = dialbirdSliderColors(),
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
