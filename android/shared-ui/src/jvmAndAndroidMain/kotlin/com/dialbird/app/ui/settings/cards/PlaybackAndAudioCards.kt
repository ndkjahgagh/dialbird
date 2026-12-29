package com.dialbird.app.ui.settings.cards

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.data.config.CaptionStylePresets
import com.dialbird.app.data.config.LiveTimeshiftPolicy
import com.dialbird.app.data.config.RemoteKeyAction
import com.dialbird.app.data.config.RemoteKeyBindings
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.i18n.labelRes
import com.dialbird.app.player.AbrPolicy
import com.dialbird.app.player.AfrMode
import com.dialbird.app.player.AfrScope
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.LiveBufferProfile
import com.dialbird.app.player.PlaybackEnginePreference
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.VodTrackMatcher
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.PlatformSystemInfo
import com.dialbird.app.ui.TvFocusRestoreScope
import com.dialbird.app.ui.supportsDisplayAfr
import com.dialbird.app.ui.settings.LocalSettingRequesters
import com.dialbird.app.ui.settings.OptionChipGroup
import com.dialbird.app.ui.settings.SettingTarget
import com.dialbird.app.ui.settings.SettingToggleRow
import com.dialbird.app.ui.settings.SettingsCard
import com.dialbird.app.ui.settings.SettingsCardId
import com.dialbird.app.ui.settings.SettingsInsetShape
import com.dialbird.app.ui.settings.settingTargetAnchor
import com.dialbird.app.ui.settings.showTunneledPlaybackToggle
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import java.util.Locale

private val SETTINGS_AFR_DELAY_OPTIONS_MS = listOf(0, 1000, 2000, 3000)
private val SETTINGS_AUDIO_OFFSET_OPTIONS_MS = listOf(-200, -100, -50, 0, 50, 100, 200)
private val SETTINGS_AUDIO_GAIN_OPTIONS_PCT = listOf(100, 120, 140, 160, 180, 200)
private val SETTINGS_REWIND_ON_RESUME_OPTIONS_SEC = listOf(0, 5, 10, 15)
private val SETTINGS_WATCHED_THRESHOLD_OPTIONS_PCT = listOf(80, 85, 90, 95)
private val SETTINGS_CAPTION_COLOR_OPTIONS = listOf(
    Res.string.caption_color_white to 0xFFFFFFFF.toInt(),
    Res.string.caption_color_yellow to 0xFFFFE066.toInt(),
    Res.string.caption_color_cyan to 0xFF67E8F9.toInt(),
    Res.string.caption_color_mint to 0xFF86EFAC.toInt(),
)
private val SettingsCaptionPreviewChipShape = RoundedCornerShape(4.dp)
private val SettingsCinemaPreviewBrush = Brush.verticalGradient(
    listOf(Color(0xFF61839B), Color(0xFFA9B6B5), Color(0xFF476558)),
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PlaybackSettingsCard(
    state: MainUiState,
    viewModel: DialbirdStore,
    focusRestore: TvFocusRestoreScope,
    cardModifier: Modifier = Modifier,
    onMarkFocus: (key: String, card: SettingsCardId) -> Unit,
    onOpenRemoteKeys: () -> Unit,
    onOpenCaptionStyle: () -> Unit,
    showAutoFrameRateControls: Boolean = supportsDisplayAfr(),
) {
    SettingsCard(
        title = stringResource(Res.string.settings_playback_title),
        subtitle = stringResource(Res.string.settings_playback_subtitle),
        modifier = cardModifier,
    ) {
        if (PlatformSystemInfo.sdkInt > 0) {
            OptionChipGroup(
                focusRequester = LocalSettingRequesters.current[SettingTarget.EngineDefault],
                modifier = Modifier.settingTargetAnchor(SettingTarget.EngineDefault),
                title = stringResource(Res.string.settings_engine_default_title),
                subtitle = stringResource(Res.string.settings_engine_default_subtitle),
            ) {
                PlaybackEnginePreference.entries.forEach { pref ->
                    DialbirdActionPill(
                        label = stringResource(pref.labelRes()),
                        selected = state.playbackEnginePreference == pref,
                        accentTint = DialbirdGold,
                        selectable = true,
                    ) {
                        viewModel.settings.setPlaybackEnginePreference(pref)
                    }
                }
            }
        }
        if (showAutoFrameRateControls) {
            OptionChipGroup(
                focusRequester = LocalSettingRequesters.current[SettingTarget.Refresh],
                modifier = Modifier.settingTargetAnchor(SettingTarget.Refresh),
                title = stringResource(Res.string.settings_afr_title),
                subtitle = stringResource(
                    if (PlatformSystemInfo.sdkInt > 0) Res.string.settings_afr_subtitle
                    else Res.string.settings_afr_subtitle_desktop,
                ),
            ) {
                AfrMode.entries.forEach { mode ->
                    DialbirdActionPill(stringResource(mode.labelRes()), selected = state.afrMode == mode, accentTint = DialbirdGold, selectable = true) {
                        viewModel.settings.setAfrMode(mode)
                    }
                }
            }

            if (state.afrMode != AfrMode.OFF) {
                OptionChipGroup(
                    title = stringResource(Res.string.settings_afr_scope_title),
                    subtitle = stringResource(Res.string.settings_afr_scope_subtitle),
                ) {
                    AfrScope.entries.forEach { scope ->
                        DialbirdActionPill(
                            label = stringResource(scope.labelRes()),
                            selected = state.afrScope == scope,
                            accentTint = DialbirdGold,
                            selectable = true,
                        ) {
                            viewModel.settings.setAfrScope(scope)
                        }
                    }
                }
            }

            OptionChipGroup(
                focusRequester = LocalSettingRequesters.current[SettingTarget.Delay],
                modifier = Modifier.settingTargetAnchor(SettingTarget.Delay),
                title = stringResource(Res.string.settings_afr_delay_title),
                subtitle = stringResource(Res.string.settings_afr_delay_subtitle),
            ) {
                SETTINGS_AFR_DELAY_OPTIONS_MS.forEach { ms ->
                    val label = if (ms == 0) stringResource(Res.string.common_auto) else stringResource(Res.string.common_seconds_short, ms / 1000)
                    DialbirdActionPill(label, selected = state.afrSwitchDelayMs == ms, accentTint = DialbirdGold, selectable = true) {
                        viewModel.settings.setAfrSwitchDelayMs(ms)
                    }
                }
            }
        }

        if (SettingTarget.Buffer.available(state.enabledModules)) OptionChipGroup(
            focusRequester = LocalSettingRequesters.current[SettingTarget.Buffer],
            modifier = Modifier.settingTargetAnchor(SettingTarget.Buffer),
            title = stringResource(Res.string.settings_live_buffer_title),
        ) {
            LiveBufferProfile.entries.forEach { prof ->
                DialbirdActionPill(stringResource(prof.labelRes()), selected = state.liveBufferProfile == prof, accentTint = DialbirdGold, selectable = true) {
                    viewModel.settings.setLiveBufferProfile(prof)
                }
            }
        }

        if (SettingTarget.Timeshift.available(state.enabledModules)) OptionChipGroup(
            focusRequester = LocalSettingRequesters.current[SettingTarget.Timeshift],
            modifier = Modifier.settingTargetAnchor(SettingTarget.Timeshift),
            title = stringResource(Res.string.settings_timeshift_title),
            subtitle = stringResource(Res.string.settings_timeshift_subtitle),
        ) {
            LiveTimeshiftPolicy.OPTIONS_SEC.forEach { sec ->
                val lbl = when {
                    sec == 0 -> stringResource(Res.string.common_off)
                    sec < 60 -> stringResource(Res.string.common_seconds_short, sec)
                    else -> stringResource(Res.string.common_minutes_label, sec / 60)
                }
                DialbirdActionPill(lbl, selected = state.liveTimeshiftSec == sec, accentTint = DialbirdGold, selectable = true) {
                    viewModel.settings.setLiveTimeshiftSeconds(sec)
                }
            }
        }

        OptionChipGroup(
            focusRequester = LocalSettingRequesters.current[SettingTarget.Decode],
            modifier = Modifier.settingTargetAnchor(SettingTarget.Decode),
            title = stringResource(Res.string.settings_decoder_title),
        ) {
            VideoDecoderMode.entries.forEach { mode ->
                DialbirdActionPill(stringResource(mode.labelRes()), selected = state.videoDecoderMode == mode, accentTint = DialbirdGold, selectable = true) {
                    viewModel.settings.setVideoDecoderMode(mode)
                }
            }
        }

        OptionChipGroup(
            focusRequester = LocalSettingRequesters.current[SettingTarget.Bitrate],
            modifier = Modifier.settingTargetAnchor(SettingTarget.Bitrate),
            title = stringResource(Res.string.settings_abr_title),
        ) {
            AbrPolicy.entries.forEach { pol ->
                DialbirdActionPill(stringResource(pol.labelRes()), selected = state.abrPolicy == pol, accentTint = DialbirdGold, selectable = true) {
                    viewModel.settings.setAbrPolicy(pol)
                }
            }
        }

        if (showTunneledPlaybackToggle(PlatformSystemInfo.sdkInt, state.isTvDevice, state.tunneledPlayback)) {
            SettingToggleRow(
                title = stringResource(Res.string.settings_tunneled_title),
                subtitle = stringResource(Res.string.settings_tunneled_subtitle),
                checked = state.tunneledPlayback,
                onCheckedChange = viewModel.settings::setTunneledPlayback,
            )
        }

        SettingToggleRow(
            focusRequester = LocalSettingRequesters.current[SettingTarget.Autoplay],
            modifier = Modifier.settingTargetAnchor(SettingTarget.Autoplay),
            title = stringResource(Res.string.settings_auto_play_next_title),
            subtitle = stringResource(Res.string.settings_auto_play_next_subtitle),
            checked = state.autoPlayNextEpisode,
            onCheckedChange = viewModel.settings::setAutoPlayNextEpisode,
        )

        SettingToggleRow(
            focusRequester = LocalSettingRequesters.current[SettingTarget.Stats],
            modifier = Modifier.settingTargetAnchor(SettingTarget.Stats),
            title = stringResource(Res.string.player_stats_for_nerds),
            subtitle = stringResource(Res.string.settings_stats_subtitle),
            checked = state.showStatsForNerds,
            onCheckedChange = viewModel.settings::setShowStatsForNerds,
        )

        SettingToggleRow(
            focusRequester = LocalSettingRequesters.current[SettingTarget.Badges],
            modifier = Modifier.settingTargetAnchor(SettingTarget.Badges),
            title = stringResource(Res.string.player_format_badges_title),
            subtitle = stringResource(Res.string.player_format_badges_subtitle),
            checked = state.showFormatBadges,
            onCheckedChange = viewModel.uxPersonalization::setShowFormatBadges,
        )

        SettingToggleRow(
            focusRequester = LocalSettingRequesters.current[SettingTarget.Margins],
            modifier = Modifier.settingTargetAnchor(SettingTarget.Margins),
            title = stringResource(Res.string.player_sub_use_margins_title),
            subtitle = stringResource(Res.string.player_sub_use_margins_subtitle),
            checked = state.subUseMargins,
            onCheckedChange = viewModel.uxPersonalization::setSubUseMargins,
        )

        SettingToggleRow(
            focusRequester = LocalSettingRequesters.current[SettingTarget.SimpleTv],
            modifier = Modifier.settingTargetAnchor(SettingTarget.SimpleTv),
            title = stringResource(Res.string.settings_simple_tv_title),
            subtitle = stringResource(Res.string.settings_simple_tv_subtitle),
            checked = state.simpleTvMode,
            onCheckedChange = viewModel.uxPersonalization::setSimpleTvMode,
        )

        OptionChipGroup(
            focusRequester = LocalSettingRequesters.current[SettingTarget.Rewind],
            modifier = Modifier.settingTargetAnchor(SettingTarget.Rewind),
            title = stringResource(Res.string.settings_rewind_on_resume_title),
            subtitle = stringResource(Res.string.settings_rewind_on_resume_subtitle),
        ) {
            SETTINGS_REWIND_ON_RESUME_OPTIONS_SEC.forEach { sec ->
                DialbirdActionPill(
                    label = stringResource(Res.string.common_seconds_short, sec),
                    selected = state.rewindOnResumeSec == sec,
                    accentTint = DialbirdGold,
                    selectable = true,
                ) {
                    viewModel.uxPersonalization.setRewindOnResumeSec(sec)
                }
            }
        }

        OptionChipGroup(
            focusRequester = LocalSettingRequesters.current[SettingTarget.Watched],
            modifier = Modifier.settingTargetAnchor(SettingTarget.Watched),
            title = stringResource(Res.string.settings_watched_threshold_title),
            subtitle = stringResource(Res.string.settings_watched_threshold_subtitle),
        ) {
            SETTINGS_WATCHED_THRESHOLD_OPTIONS_PCT.forEach { pct ->
                DialbirdActionPill(
                    label = stringResource(Res.string.common_percent_value, pct),
                    selected = state.watchedThresholdPercent == pct,
                    accentTint = DialbirdGold,
                    selectable = true,
                ) {
                    viewModel.uxPersonalization.setWatchedThresholdPercent(pct)
                }
            }
        }

        SettingToggleRow(
            focusRequester = LocalSettingRequesters.current[SettingTarget.ScoreAlerts],
            modifier = Modifier.settingTargetAnchor(SettingTarget.ScoreAlerts),
            title = stringResource(Res.string.settings_score_alerts_title),
            subtitle = stringResource(Res.string.settings_score_alerts_subtitle),
            checked = state.scoreAlertsEnabled,
            onCheckedChange = viewModel.sports::setScoreAlertsEnabled,
        )

        if (state.scoreAlertsEnabled) {
            SettingToggleRow(
                title = stringResource(Res.string.settings_score_alerts_spoiler_safe_title),
                subtitle = stringResource(Res.string.settings_score_alerts_spoiler_safe_subtitle),
                checked = state.scoreAlertsSpoilerSafe,
                onCheckedChange = viewModel.sports::setScoreAlertsSpoilerSafe,
            )
        }

        if (!state.isTvDevice) {
            SettingToggleRow(
                focusRequester = LocalSettingRequesters.current[SettingTarget.BackgroundAudio],
                modifier = Modifier.settingTargetAnchor(SettingTarget.BackgroundAudio),
                title = stringResource(Res.string.settings_bg_audio_title),
                subtitle = stringResource(
                    if (PlatformSystemInfo.sdkInt > 0) Res.string.settings_bg_audio_subtitle
                    else Res.string.settings_bg_audio_subtitle_desktop,
                ),
                checked = state.bgAudioEnabled,
                onCheckedChange = viewModel.settings::setBgAudioEnabled,
            )
        }

        OptionChipGroup(
            focusRequester = LocalSettingRequesters.current[SettingTarget.Controls],
            modifier = Modifier.settingTargetAnchor(SettingTarget.Controls),
            title = stringResource(Res.string.settings_controls_subtitles_title),
            subtitle = stringResource(Res.string.settings_controls_subtitles_subtitle),
            isRadioGroup = false,
        ) {
            // P2-15: TV color-button Remote Key Mapping is TV-only; hide on non-TV phones/tablets/Desktop.
            if (state.isTvDevice) {
                DialbirdActionPill(
                    stringResource(Res.string.settings_remote_key_mapping),
                    accentTint = DialbirdGold,
                    focusRequester = focusRestore.rememberRequester("remote_keys"),
                ) {
                    onMarkFocus("remote_keys", SettingsCardId.PLAYBACK)
                    onOpenRemoteKeys()
                }
            }
            DialbirdActionPill(
                stringResource(Res.string.settings_caption_style_pct, state.captionStyle.textScalePercent),
                accentTint = DialbirdGold,
                focusRequester = focusRestore.rememberRequester("caption_style"),
            ) {
                onMarkFocus("caption_style", SettingsCardId.PLAYBACK)
                onOpenCaptionStyle()
            }
        }
    }
}

@Composable
internal fun AudioSettingsCard(
    state: MainUiState,
    viewModel: DialbirdStore,
    cardModifier: Modifier = Modifier,
) {
    SettingsCard(
        title = stringResource(Res.string.settings_audio_title),
        subtitle = stringResource(Res.string.settings_audio_subtitle),
        modifier = cardModifier,
    ) {
        OptionChipGroup(
            focusRequester = LocalSettingRequesters.current[SettingTarget.Output],
            modifier = Modifier.settingTargetAnchor(SettingTarget.Output),
            title = stringResource(Res.string.settings_audio_output_mode),
        ) {
            AudioOutputMode.entries.forEach { mode ->
                DialbirdActionPill(stringResource(mode.labelRes()), selected = state.audioOutputMode == mode, accentTint = DialbirdGold, selectable = true) {
                    viewModel.settings.setAudioOutputMode(mode)
                }
            }
        }
        SettingToggleRow(
            focusRequester = LocalSettingRequesters.current[SettingTarget.Stereo],
            modifier = Modifier.settingTargetAnchor(SettingTarget.Stereo),
            title = stringResource(Res.string.settings_stereo_downmix_title),
            subtitle = stringResource(Res.string.settings_stereo_downmix_subtitle),
            checked = state.stereoDownmix,
            onCheckedChange = viewModel.settings::setStereoDownmix,
        )
        OptionChipGroup(
            focusRequester = LocalSettingRequesters.current[SettingTarget.Loudness],
            modifier = Modifier.settingTargetAnchor(SettingTarget.Loudness),
            title = stringResource(Res.string.player_loudness_title),
            subtitle = stringResource(
                if (state.audioOutputMode == AudioOutputMode.HDMI_PASSTHROUGH) {
                    Res.string.player_loudness_passthrough_hint
                } else {
                    Res.string.settings_loudness_subtitle
                },
            ),
        ) {
            BroadcastLoudnessMode.entries.forEach { mode ->
                DialbirdActionPill(
                    label = stringResource(mode.labelRes()),
                    selected = state.broadcastLoudnessMode == mode,
                    accentTint = DialbirdGold,
                    enabled = state.audioOutputMode != AudioOutputMode.HDMI_PASSTHROUGH,
                    selectable = true,
                ) {
                    viewModel.settings.setBroadcastLoudnessMode(mode)
                }
            }
        }
        OptionChipGroup(title = stringResource(Res.string.settings_global_audio_offset, state.audioSyncOffsetMs)) {
            SETTINGS_AUDIO_OFFSET_OPTIONS_MS.forEach { ms ->
                val lbl = if (ms > 0) stringResource(Res.string.common_ms_plus_short, ms) else stringResource(Res.string.common_ms_short, ms)
                DialbirdActionPill(lbl, selected = state.audioSyncOffsetMs == ms, accentTint = DialbirdGold, selectable = true) {
                    viewModel.settings.setAudioSyncOffsetMs(ms)
                }
            }
        }
        OptionChipGroup(title = stringResource(Res.string.player_volume_boost_label, state.audioGainPercent)) {
            SETTINGS_AUDIO_GAIN_OPTIONS_PCT.forEach { pct ->
                DialbirdActionPill(
                    label = stringResource(Res.string.common_percent_value, pct),
                    selected = state.audioGainPercent == pct,
                    accentTint = DialbirdGold,
                    selectable = true,
                ) {
                    viewModel.settings.setAudioGainPercent(pct)
                }
            }
        }
        OptionChipGroup(
            focusRequester = LocalSettingRequesters.current[SettingTarget.AudioLanguage],
            modifier = Modifier.settingTargetAnchor(SettingTarget.AudioLanguage),
            title = stringResource(Res.string.settings_preferred_vod_audio_title),
            subtitle = stringResource(Res.string.settings_preferred_vod_audio_subtitle),
        ) {
            VodTrackMatcher.SUPPORTED_LANGUAGE_OPTIONS.forEach { code ->
                DialbirdActionPill(
                    label = vodTrackLanguageLabel(code),
                    selected = state.preferredVodAudioLang == code,
                    accentTint = DialbirdGold,
                    selectable = true,
                ) {
                    viewModel.settings.setPreferredVodAudioLang(code)
                }
            }
        }
        OptionChipGroup(
            focusRequester = LocalSettingRequesters.current[SettingTarget.CaptionLanguage],
            modifier = Modifier.settingTargetAnchor(SettingTarget.CaptionLanguage),
            title = stringResource(Res.string.settings_preferred_vod_subtitle_title),
            subtitle = stringResource(Res.string.settings_preferred_vod_subtitle_subtitle),
        ) {
            val subOptions = remember {
                listOf(VodTrackMatcher.PREF_LANG_AUTO, VodTrackMatcher.PREF_LANG_OFF) +
                    VodTrackMatcher.SUPPORTED_LANGUAGE_OPTIONS.filter {
                        it != VodTrackMatcher.PREF_LANG_AUTO && it != VodTrackMatcher.PREF_LANG_OFF
                    }
            }
            subOptions.forEach { code ->
                DialbirdActionPill(
                    label = vodTrackLanguageLabel(code),
                    selected = state.preferredVodSubtitleLang == code,
                    accentTint = DialbirdGold,
                    selectable = true,
                ) {
                    viewModel.settings.setPreferredVodSubtitleLang(code)
                }
            }
        }
    }
}

@Composable
private fun vodTrackLanguageLabel(code: String): String = when (code) {
    VodTrackMatcher.PREF_LANG_AUTO -> stringResource(Res.string.settings_vod_lang_auto)
    VodTrackMatcher.PREF_LANG_OFF -> stringResource(Res.string.common_off)
    else -> {
        val activeLocale = rememberActiveDialbirdLocale()
        remember(code, activeLocale) {
            val loc = Locale.forLanguageTag(code)
            val name = loc.getDisplayLanguage(activeLocale)
                .ifBlank { code.uppercase(Locale.US) }
            name.replaceFirstChar { ch ->
                if (ch.isLowerCase()) ch.titlecase(activeLocale) else ch.toString()
            }
        }
    }
}

private enum class RemoteButtonSlot(val labelRes: StringResource) {
    RED(Res.string.remote_slot_red),
    GREEN(Res.string.remote_slot_green),
    YELLOW(Res.string.remote_slot_yellow),
    BLUE(Res.string.remote_slot_blue),
    OK_LONG(Res.string.remote_slot_ok_long),
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RemoteKeyMappingDialog(
    bindings: RemoteKeyBindings,
    onSave: (RemoteKeyBindings) -> Unit,
    onReset: () -> Unit,
    onDismiss: () -> Unit,
) {
    var selectedSlot by remember { mutableStateOf(RemoteButtonSlot.RED) }
    val firstFocus = remember { FocusRequester() }
    val currentAction = when (selectedSlot) {
        RemoteButtonSlot.RED -> bindings.red
        RemoteButtonSlot.GREEN -> bindings.green
        RemoteButtonSlot.YELLOW -> bindings.yellow
        RemoteButtonSlot.BLUE -> bindings.blue
        RemoteButtonSlot.OK_LONG -> bindings.okLongPress
    }

    AdaptiveDialogScaffold(
        title = stringResource(Res.string.settings_remote_key_mapping),
        onDismissRequest = onDismiss,
        maxWidth = 620.dp,
        initialFocusRequester = firstFocus,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OptionChipGroup(
                title = stringResource(Res.string.remote_step_select_button),
                subtitle = stringResource(Res.string.remote_step_select_button_sub),
            ) {
                RemoteButtonSlot.entries.forEachIndexed { idx, slot ->
                    val assigned = when (slot) {
                        RemoteButtonSlot.RED -> bindings.red
                        RemoteButtonSlot.GREEN -> bindings.green
                        RemoteButtonSlot.YELLOW -> bindings.yellow
                        RemoteButtonSlot.BLUE -> bindings.blue
                        RemoteButtonSlot.OK_LONG -> bindings.okLongPress
                    }
                    DialbirdActionPill(
                        label = stringResource(
                            Res.string.remote_slot_assigned,
                            stringResource(slot.labelRes),
                            stringResource(DialbirdStringMappers.remoteKeyActionLabelRes(assigned)),
                        ),
                        selected = selectedSlot == slot,
                        accentTint = DialbirdGold,
                        selectable = true,
                        focusRequester = if (idx == 0) firstFocus else null,
                        onClick = { selectedSlot = slot },
                    )
                }
            }
            OptionChipGroup(
                title = stringResource(Res.string.remote_step_assign_action, stringResource(selectedSlot.labelRes)),
            ) {
                RemoteKeyAction.entries.forEach { action ->
                    DialbirdActionPill(
                        label = stringResource(DialbirdStringMappers.remoteKeyActionLabelRes(action)),
                        selected = currentAction == action,
                        accentTint = DialbirdGold,
                        selectable = true,
                        onClick = {
                            val next = when (selectedSlot) {
                                RemoteButtonSlot.RED -> bindings.copy(red = action)
                                RemoteButtonSlot.GREEN -> bindings.copy(green = action)
                                RemoteButtonSlot.YELLOW -> bindings.copy(yellow = action)
                                RemoteButtonSlot.BLUE -> bindings.copy(blue = action)
                                RemoteButtonSlot.OK_LONG -> bindings.copy(okLongPress = action)
                            }
                            onSave(next)
                        },
                    )
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DialbirdActionPill(stringResource(Res.string.remote_reset_defaults), onClick = onReset)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CaptionStylePreview(style: CaptionStylePrefs, label: String, modifier: Modifier = Modifier) {
    val norm = style.normalized()
    val density = LocalDensity.current
    val fontSize = 16f * norm.textScalePercent / 100f
    val type = TextStyle(
        fontSize = fontSize.sp,
        lineHeight = (fontSize * 1.25f).sp,
        textAlign = TextAlign.Center,
    )
    // Reserve two lines at the maximum scale. This sample scrolls with its controls on short displays.
    val maxScale = CaptionStylePresets.TEXT_SCALE_PERCENTS.max()
    val reserved = with(density) { (2 * 20f * maxScale / 100f).sp.toDp() } + 8.dp
    Box(
        modifier = modifier.fillMaxWidth()
            .clip(SettingsInsetShape)
            .background(SettingsCinemaPreviewBrush)
            .border(1.dp, DialbirdBorderSubtle, SettingsInsetShape)
            .padding(12.dp)
            .heightIn(min = reserved),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.clip(SettingsCaptionPreviewChipShape)
                .background(Color.Black.copy(alpha = norm.bgAlphaPercent / 100f))
                .padding(horizontal = 8.dp, vertical = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            if (norm.edgeType == 1) {
                Text(
                    text = label,
                    modifier = Modifier.clearAndSetSemantics { },
                    color = Color.Black,
                    style = type.copy(drawStyle = Stroke(width = 3.5f * density.density, join = StrokeJoin.Round)),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val shadow = if (norm.edgeType == 2) with(density) {
                Shadow(Color.Black, Offset(1.5.dp.toPx(), 1.5.dp.toPx()), 3.dp.toPx())
            } else null
            Text(
                text = label,
                color = Color(norm.textColorArgb),
                style = type.copy(shadow = shadow),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun CaptionStyleDialog(
    style: CaptionStylePrefs,
    onSave: (CaptionStylePrefs) -> Unit,
    onReset: () -> Unit,
    onDismiss: () -> Unit,
) {
    val norm = style.normalized()
    val firstFocus = remember { FocusRequester() }
    val offsetLabel = if (norm.offsetMs > 0L) {
        stringResource(Res.string.common_ms_plus_short, norm.offsetMs.toInt())
    } else {
        stringResource(Res.string.common_ms_short, norm.offsetMs.toInt())
    }

    AdaptiveDialogScaffold(
        title = stringResource(Res.string.caption_style_title),
        onDismissRequest = onDismiss,
        maxWidth = 600.dp,
        initialFocusRequester = firstFocus,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            CaptionStylePreview(norm, stringResource(Res.string.caption_live_preview))
            OptionChipGroup(title = stringResource(Res.string.caption_text_size, norm.textScalePercent)) {
                CaptionStylePresets.TEXT_SCALE_PERCENTS.forEachIndexed { idx, pct ->
                    DialbirdActionPill(
                        stringResource(Res.string.common_percent_value, pct),
                        selected = norm.textScalePercent == pct,
                        accentTint = DialbirdGold,
                        selectable = true,
                        focusRequester = if (idx == 0) firstFocus else null,
                    ) {
                        onSave(norm.copy(textScalePercent = pct))
                    }
                }
            }
            OptionChipGroup(title = stringResource(Res.string.caption_text_color)) {
                SETTINGS_CAPTION_COLOR_OPTIONS.forEach { (labelRes, argb) ->
                    val swatchColor = Color(argb)
                    DialbirdActionPill(
                        label = stringResource(labelRes),
                        selected = norm.textColorArgb == argb,
                        accentTint = DialbirdGold,
                        selectable = true,
                        leadingIcon = {
                            Box(
                                modifier = Modifier
                                    .size(12.dp)
                                    .clip(CircleShape)
                                    .background(swatchColor)
                                    .border(1.dp, Color(0x880A1016), CircleShape),
                            )
                        },
                    ) {
                        onSave(norm.copy(textColorArgb = argb))
                    }
                }
            }
            OptionChipGroup(title = stringResource(Res.string.caption_bg_opacity, norm.bgAlphaPercent)) {
                CaptionStylePresets.BG_ALPHA_PERCENTS.forEach { alpha ->
                    DialbirdActionPill(stringResource(Res.string.common_percent_value, alpha), selected = norm.bgAlphaPercent == alpha, accentTint = DialbirdGold, selectable = true) {
                        onSave(norm.copy(bgAlphaPercent = alpha))
                    }
                }
            }
            OptionChipGroup(title = stringResource(Res.string.caption_edge_style)) {
                CaptionStylePresets.EDGE_TYPES.forEach { edge ->
                    val labelRes = when (edge) {
                        0 -> Res.string.caption_edge_none
                        2 -> Res.string.caption_edge_drop_shadow
                        else -> Res.string.caption_edge_outline
                    }
                    DialbirdActionPill(stringResource(labelRes), selected = norm.edgeType == edge, accentTint = DialbirdGold, selectable = true) {
                        onSave(norm.copy(edgeType = edge))
                    }
                }
            }
            OptionChipGroup(
                title = stringResource(Res.string.caption_timing_offset, offsetLabel),
                subtitle = stringResource(Res.string.caption_timing_offset_sub),
                isRadioGroup = false,
            ) {
                CaptionStylePresets.OFFSET_STEP_DELTAS_MS.forEach { delta ->
                    if (delta == 0L) {
                        DialbirdActionPill(stringResource(Res.string.common_ms_short, 0), selected = norm.offsetMs == 0L, accentTint = DialbirdGold) {
                            onSave(norm.copy(offsetMs = 0L))
                        }
                    } else {
                        val lbl = if (delta > 0L) {
                            stringResource(Res.string.common_ms_plus_short, delta.toInt())
                        } else {
                            stringResource(Res.string.common_ms_short, delta.toInt())
                        }
                        DialbirdActionPill(lbl) {
                            onSave(norm.copy(offsetMs = (norm.offsetMs + delta).coerceIn(-10_000L, 10_000L)))
                        }
                    }
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DialbirdActionPill(stringResource(Res.string.common_reset_default), onClick = onReset)
            }
        }
    }
}
