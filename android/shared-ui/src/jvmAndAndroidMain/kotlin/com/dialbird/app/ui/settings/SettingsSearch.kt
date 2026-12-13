package com.dialbird.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/** Stable row IDs. Index only resource labels and aliases, never field contents or values. */
internal enum class SettingTarget(val card: Int, val label: StringResource, val aliases: String = "") {
    PlexModule(0, Res.string.onboarding_modules_plex_title),
    LiveModule(0, Res.string.onboarding_modules_iptv_live_title),
    DvrModule(0, Res.string.onboarding_modules_dvr_title, "dvr recordings"),
    JellyfinModule(0, Res.string.onboarding_modules_jellyfin_title),
    VodModule(0, Res.string.onboarding_modules_iptv_vod_title),
    Launch(3, Res.string.settings_sync_on_launch_title, "refresh"),
    Language(4, Res.string.common_language, "locale"),
    Theme(4, Res.string.settings_theme_mode, "appearance light dark"),
    AdSkip(5, Res.string.settings_dvr_ad_skip_title, "dvr commercial"),
    AdJump(5, Res.string.settings_dvr_ad_jump_title, "dvr commercial"),
    PrePad(5, Res.string.settings_dvr_pre_padding_title, "dvr recording start"),
    PostPad(5, Res.string.settings_dvr_post_padding_title, "dvr recording end"),
    Https(10, Res.string.settings_strict_https_title),
    Refresh(11, Res.string.settings_afr_title, "refresh rate"),
    Delay(11, Res.string.settings_afr_delay_title),
    Buffer(11, Res.string.settings_live_buffer_title),
    Timeshift(11, Res.string.settings_timeshift_title, "time shift pause rewind"),
    Decode(11, Res.string.settings_decoder_title, "hardware acceleration"),
    Bitrate(11, Res.string.settings_abr_title, "adaptive bitrate"),
    Autoplay(11, Res.string.settings_auto_play_next_title),
    Stats(11, Res.string.player_stats_for_nerds, "diagnostics"),
    Badges(11, Res.string.player_format_badges_title, "hdr audio premium"),
    Margins(11, Res.string.player_sub_use_margins_title, "captions"),
    SimpleTv(11, Res.string.settings_simple_tv_title),
    Rewind(11, Res.string.settings_rewind_on_resume_title),
    Watched(11, Res.string.settings_watched_threshold_title),
    Controls(11, Res.string.settings_controls_subtitles_title, "remote keys captions"),
    Output(12, Res.string.settings_audio_output_mode, "passthrough audio"),
    Stereo(12, Res.string.settings_stereo_downmix_title),
    Loudness(12, Res.string.player_loudness_title, "normalize volume"),
    AudioLanguage(12, Res.string.settings_preferred_vod_audio_title),
    CaptionLanguage(12, Res.string.settings_preferred_vod_subtitle_title, "captions"),
    Optimize(13, Res.string.settings_title_optimizer_title),
    Preview(14, Res.string.settings_preview_in_guide_title),
    Clock(14, Res.string.settings_corner_clock_title),
    Zap(14, Res.string.settings_invert_zap_title),
    TimeFormat(14, Res.string.settings_use_24h_title),
    TimeZone(14, Res.string.settings_use_device_tz_title, "timezone"),
    Resume(14, Res.string.settings_auto_resume_title),
    Offline(14, Res.string.settings_show_offline_title),
    Scaling(14, Res.string.settings_mv_smart_scaling_title, "multiview"),
    Vod(15, Res.string.settings_iptv_vod_title),
    Mode(16, Res.string.settings_plex_play_mode_title, "plex direct play"),
    Cap(16, Res.string.settings_plex_remote_cap_title, "plex bandwidth"),
    Qsv(16, Res.string.settings_plex_qsv_cap_title, "plex transcode"),
    DolbyVision(16, Res.string.settings_av_dovi_title, "hdr dolby vision"),
    Passthrough(16, Res.string.settings_av_earc_codecs_title, "passthrough atmos dts earc"),
    TrueHd(16, Res.string.settings_av_force_truehd_title, "lossless"),
    Ass(16, Res.string.settings_av_libass_title, "captions"),
    Captions(16, Res.string.settings_av_subtitle_policy_title, "captions subtitles");

    fun available(modules: EnabledAppModules, passthrough: Boolean = false): Boolean = when {
        this == Loudness -> !passthrough
        this == DvrModule -> modules.iptvLive
        card == 5 -> modules.effectiveDvr
        card == 14 || this == Timeshift || this == Buffer -> modules.iptvLive
        this == Mode || this == Cap || this == Qsv -> modules.plex
        this == Vod -> modules.iptvVod
        else -> true
    }

    fun matches(title: String, query: String): Boolean {
        val searchable = "$title $aliases"
        return query.trim().split(' ').all { searchable.contains(it, ignoreCase = true) }
    }
}

internal val LocalSettingRequesters = staticCompositionLocalOf<Map<SettingTarget, FocusRequester>> { emptyMap() }

@Composable
internal fun SettingsSearchDialog(
    modules: EnabledAppModules,
    passthrough: Boolean,
    query: String,
    unavailable: Boolean,
    onQuery: (String) -> Unit,
    onSelect: (SettingTarget) -> Unit,
    onDismiss: () -> Unit,
) {
    val field = remember { FocusRequester() }
    val title = stringResource(Res.string.settings_search_controls)
    AdaptiveDialogScaffold(
        title = title,
        initialFocusRequester = field,
        onDismissRequest = onDismiss,
        maxWidth = 560.dp,
    ) {
        ClubhouseTextField(
            value = query,
            onValueChange = onQuery,
            label = { Text(title) },
            modifier = Modifier.fillMaxWidth().focusRequester(field),
        )
        val results = mutableListOf<Pair<SettingTarget, String>>()
        for (target in SettingTarget.entries) {
            if (!target.available(modules, passthrough)) continue
            val label = stringResource(target.label)
            if (target.matches(label, query)) results.add(target to label)
        }
        if (unavailable) Text(stringResource(Res.string.settings_target_unavailable))
        else if (results.isEmpty()) Text(stringResource(Res.string.settings_no_results))
        LazyColumn(Modifier.heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(results, key = { it.first.name }) { (target, text) ->
                DialbirdActionPill(label = text, modifier = Modifier.fillMaxWidth()) { onSelect(target) }
            }
        }
    }
}
