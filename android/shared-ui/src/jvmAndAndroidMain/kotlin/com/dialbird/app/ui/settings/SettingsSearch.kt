package com.dialbird.app.ui.settings

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/**
 * Typed Settings grid card identifiers in canonical render order.
 * Replaces fragile hardcoded integer indices (`0..18`) across anchor rail and Settings Search (P3-05).
 */
internal enum class SettingsCardId(val gridKey: String) {
    MODULES("card_modules"),
    SOURCES("card_sources"),
    EXTRA_EPG("card_extra_epg"),
    BG_SYNC("card_bg_sync"),
    APPEARANCE("card_appearance"),
    DVR("card_dvr"),
    PARENTAL("card_parental"),
    PROFILES("card_profiles"),
    PERSONALIZATION_BACKUP("card_personalization_backup"),
    USER_SYNC("card_user_sync"),
    HELP_PRIVACY("card_help_privacy"),
    PLAYBACK("card_playback"),
    AUDIO("card_audio"),
    CHANNEL_FILTERS("card_channel_filters"),
    GUIDE_MV("card_guide_mv"),
    ON_DEMAND("card_on_demand"),
    PLEX_AV("card_plex_av"),
    NETWORK_DIAGNOSTICS("card_network_diagnostics"),
    HIDDEN_CHANNELS("card_hidden_channels");

    val gridIndex: Int get() = ordinal
}

/** Stable row IDs. Index only resource labels and aliases, never field contents or values. */
internal enum class SettingTarget(
    val cardId: SettingsCardId,
    val label: StringResource,
    val aliases: String = "",
) {
    PlexModule(SettingsCardId.MODULES, Res.string.onboarding_modules_plex_title),
    LiveModule(SettingsCardId.MODULES, Res.string.onboarding_modules_iptv_live_title),
    DvrModule(SettingsCardId.MODULES, Res.string.onboarding_modules_dvr_title, "dvr recordings"),
    JellyfinModule(SettingsCardId.MODULES, Res.string.jellyfin_label),
    VodModule(SettingsCardId.MODULES, Res.string.onboarding_modules_iptv_vod_title),
    BgSync(SettingsCardId.BG_SYNC, Res.string.settings_bg_sync_enable_title, "background refresh sync"),
    Launch(SettingsCardId.BG_SYNC, Res.string.settings_sync_on_launch_title, "refresh"),
    StartupCache(SettingsCardId.BG_SYNC, Res.string.settings_startup_cache_title, "cache snapshot startup"),
    Storage(SettingsCardId.BG_SYNC, Res.string.settings_storage_title, "storage disk space cache clear compact database"),
    Language(SettingsCardId.APPEARANCE, Res.string.common_language, "locale"),
    Theme(SettingsCardId.APPEARANCE, Res.string.settings_theme_mode, "appearance light dark"),
    SmbDvr(SettingsCardId.DVR, Res.string.settings_dvr_smb_dialog_title, "smb nas storage recording"),
    AdSkip(SettingsCardId.DVR, Res.string.settings_dvr_ad_skip_title, "dvr commercial"),
    AdJump(SettingsCardId.DVR, Res.string.settings_dvr_ad_jump_title, "dvr commercial"),
    PrePad(SettingsCardId.DVR, Res.string.settings_dvr_pre_padding_title, "dvr recording start"),
    PostPad(SettingsCardId.DVR, Res.string.settings_dvr_post_padding_title, "dvr recording end"),
    ParentalPin(SettingsCardId.PARENTAL, Res.string.parental_card_title, "pin lock kids restrictions"),
    HouseholdProfiles(SettingsCardId.PROFILES, Res.string.profiles_card_title, "profiles kids accounts"),
    BackupRestore(SettingsCardId.PERSONALIZATION_BACKUP, Res.string.settings_backup_restore_btn, "backup restore export import"),
    TvClone(SettingsCardId.PERSONALIZATION_BACKUP, Res.string.tv_clone_share_btn, "clone copy transfer tv"),
    UserSync(SettingsCardId.USER_SYNC, Res.string.settings_user_sync_title, "sync webdav smb encrypted"),
    Https(SettingsCardId.HELP_PRIVACY, Res.string.settings_strict_https_title),
    Feedback(SettingsCardId.HELP_PRIVACY, Res.string.common_send_feedback, "bug report support"),
    PrivacyPolicy(SettingsCardId.HELP_PRIVACY, Res.string.common_privacy_policy, "privacy legal"),
    OpenSourceLicenses(SettingsCardId.HELP_PRIVACY, Res.string.settings_licenses_title, "licenses notices oss"),
    EngineDefault(SettingsCardId.PLAYBACK, Res.string.settings_engine_default_title, "media3 mpv engine player"),
    Refresh(SettingsCardId.PLAYBACK, Res.string.settings_afr_title, "refresh rate"),
    Delay(SettingsCardId.PLAYBACK, Res.string.settings_afr_delay_title),
    Buffer(SettingsCardId.PLAYBACK, Res.string.settings_live_buffer_title),
    Timeshift(SettingsCardId.PLAYBACK, Res.string.settings_timeshift_title, "time shift pause rewind"),
    Decode(SettingsCardId.PLAYBACK, Res.string.settings_decoder_title, "hardware acceleration"),
    Bitrate(SettingsCardId.PLAYBACK, Res.string.settings_abr_title, "adaptive bitrate"),
    Autoplay(SettingsCardId.PLAYBACK, Res.string.settings_auto_play_next_title),
    Stats(SettingsCardId.PLAYBACK, Res.string.player_stats_for_nerds, "diagnostics"),
    Badges(SettingsCardId.PLAYBACK, Res.string.player_format_badges_title, "hdr audio premium"),
    Margins(SettingsCardId.PLAYBACK, Res.string.player_sub_use_margins_title, "captions"),
    SimpleTv(SettingsCardId.PLAYBACK, Res.string.settings_simple_tv_title),
    Rewind(SettingsCardId.PLAYBACK, Res.string.settings_rewind_on_resume_title),
    Watched(SettingsCardId.PLAYBACK, Res.string.settings_watched_threshold_title),
    ScoreAlerts(SettingsCardId.PLAYBACK, Res.string.settings_score_alerts_title, "sports score notifications"),
    BackgroundAudio(SettingsCardId.PLAYBACK, Res.string.settings_bg_audio_title, "background live audio playback notification"),
    Controls(SettingsCardId.PLAYBACK, Res.string.settings_controls_subtitles_title, "remote keys captions"),
    Output(SettingsCardId.AUDIO, Res.string.settings_audio_output_mode, "passthrough audio"),
    Stereo(SettingsCardId.AUDIO, Res.string.settings_stereo_downmix_title),
    Loudness(SettingsCardId.AUDIO, Res.string.player_loudness_title, "normalize volume"),
    AudioLanguage(SettingsCardId.AUDIO, Res.string.settings_preferred_vod_audio_title),
    CaptionLanguage(SettingsCardId.AUDIO, Res.string.settings_preferred_vod_subtitle_title, "captions"),
    CountryFilter(SettingsCardId.CHANNEL_FILTERS, Res.string.settings_country_filter_title, "country region filter"),
    Optimize(SettingsCardId.CHANNEL_FILTERS, Res.string.settings_title_optimizer_title),
    Preview(SettingsCardId.GUIDE_MV, Res.string.settings_preview_in_guide_title, "auto preview hover"),
    Clock(SettingsCardId.GUIDE_MV, Res.string.settings_corner_clock_title),
    Zap(SettingsCardId.GUIDE_MV, Res.string.settings_invert_zap_title),
    TimeFormat(SettingsCardId.GUIDE_MV, Res.string.settings_use_24h_title),
    TimeZone(SettingsCardId.GUIDE_MV, Res.string.settings_use_device_tz_title, "timezone"),
    Resume(SettingsCardId.GUIDE_MV, Res.string.settings_auto_resume_title),
    Offline(SettingsCardId.GUIDE_MV, Res.string.settings_show_offline_title),
    Scaling(SettingsCardId.GUIDE_MV, Res.string.settings_mv_smart_scaling_title, "multiview"),
    Vod(SettingsCardId.ON_DEMAND, Res.string.settings_iptv_vod_title),
    JellyfinConnect(SettingsCardId.ON_DEMAND, Res.string.settings_jellyfin_dialog_title, "jellyfin server vod"),
    IntroDb(SettingsCardId.ON_DEMAND, Res.string.settings_introdb_title, "skip intro credits"),
    TmdbToken(SettingsCardId.ON_DEMAND, Res.string.settings_tmdb_title, "tmdb metadata posters"),
    PlexSignIn(SettingsCardId.PLEX_AV, Res.string.settings_plex_sign_in_btn, "plex account login"),
    PlexSmb(SettingsCardId.PLEX_AV, Res.string.settings_plex_smb_title, "plex smb nas direct path"),
    Mode(SettingsCardId.PLEX_AV, Res.string.settings_plex_play_mode_title, "plex direct play"),
    Cap(SettingsCardId.PLEX_AV, Res.string.settings_plex_remote_cap_title, "plex bandwidth"),
    Qsv(SettingsCardId.PLEX_AV, Res.string.settings_plex_qsv_cap_title, "plex transcode"),
    DolbyVision(SettingsCardId.PLEX_AV, Res.string.settings_av_dovi_title, "hdr dolby vision"),
    Passthrough(SettingsCardId.PLEX_AV, Res.string.settings_av_earc_codecs_title, "passthrough atmos dts earc"),
    TrueHd(SettingsCardId.PLEX_AV, Res.string.settings_av_force_truehd_title, "lossless"),
    Ass(SettingsCardId.PLEX_AV, Res.string.settings_av_libass_title, "captions"),
    Captions(SettingsCardId.PLEX_AV, Res.string.settings_av_subtitle_policy_title, "captions subtitles"),
    DnsOverHttps(SettingsCardId.NETWORK_DIAGNOSTICS, Res.string.settings_doh_title, "dns doh cloudflare quad9"),
    SpeedTest(SettingsCardId.NETWORK_DIAGNOSTICS, Res.string.settings_speed_test_title, "speed test network diagnostics"),
    HiddenChannels(SettingsCardId.HIDDEN_CHANNELS, Res.string.settings_hidden_channels_label, "hidden channels restore unhide");

    /** Backwards-compatible grid index derived strictly from [cardId]. */
    val card: Int get() = cardId.gridIndex

    fun available(
        modules: EnabledAppModules,
        passthrough: Boolean = false,
        isAndroidPlatform: Boolean = true,
        hasHiddenChannels: Boolean = false,
        supportsAfr: Boolean = isAndroidPlatform || com.dialbird.app.ui.supportsDisplayAfr(),
        isTvDevice: Boolean = false,
    ): Boolean = when {
        this == HiddenChannels -> hasHiddenChannels
        this == BackgroundAudio -> !isTvDevice
        this == Loudness -> !passthrough
        this == DvrModule -> modules.iptvLive
        this == EngineDefault || this == DolbyVision || this == TrueHd -> isAndroidPlatform
        this == Refresh || this == Delay -> supportsAfr
        cardId == SettingsCardId.DVR -> modules.effectiveDvr
        this == Preview || this == Zap || this == Resume || this == Offline || this == Scaling ||
            this == Timeshift || this == Buffer -> modules.iptvLive
        this == Mode || this == Cap || this == Qsv || this == PlexSignIn || this == PlexSmb || this == Captions -> modules.plex
        this == JellyfinConnect -> modules.jellyfin
        // Vod enables IPTV movies and must be searchable even while the module is off.
        // Global time/clock preferences remain visible even when IPTV Live is disabled (P1-11).
        else -> true
    }

    fun matches(title: String, query: String): Boolean = matches(title, query.trim().split(' '))

    fun matches(title: String, terms: List<String>): Boolean {
        val searchable = "$title $aliases"
        return terms.all { searchable.contains(it, ignoreCase = true) }
    }
}

internal val LocalSettingRequesters = staticCompositionLocalOf<Map<SettingTarget, FocusRequester>> { emptyMap() }

@OptIn(ExperimentalFoundationApi::class)
internal val LocalSettingBringIntoViewRequesters =
    staticCompositionLocalOf<Map<SettingTarget, BringIntoViewRequester>> { emptyMap() }

internal val LocalHighlightedSettingTarget = staticCompositionLocalOf<SettingTarget?> { null }

@Composable
internal fun SettingsSearchDialog(
    modules: EnabledAppModules,
    passthrough: Boolean,
    query: String,
    unavailable: Boolean,
    onQuery: (String) -> Unit,
    onSelect: (SettingTarget) -> Unit,
    onDismiss: () -> Unit,
    isAndroidPlatform: Boolean = true,
    hasHiddenChannels: Boolean = false,
    isTvDevice: Boolean = false,
) {
    val field = remember { FocusRequester() }
    val title = stringResource(Res.string.settings_search_controls)
    AdaptiveDialogScaffold(
        title = title,
        initialFocusRequester = field,
        onDismissRequest = onDismiss,
        maxWidth = 560.dp,
    ) {
        val available = remember(modules, passthrough, isAndroidPlatform, hasHiddenChannels, isTvDevice) {
            SettingTarget.entries.filter {
                it.available(modules, passthrough, isAndroidPlatform, hasHiddenChannels, isTvDevice = isTvDevice)
            }
        }
        val labels = available.map { stringResource(it.label) }
        val results = remember(available, labels, query) {
            val terms = query.trim().split(' ')
            available.mapIndexedNotNull { index, target ->
                val label = labels[index]
                if (target.matches(label, terms)) target to label else null
            }
        }
        ClubhouseTextField(
            value = query,
            onValueChange = onQuery,
            label = { Text(title) },
            onSearch = { results.firstOrNull()?.let { onSelect(it.first) } },
            modifier = Modifier.fillMaxWidth().focusRequester(field),
        )
        if (unavailable) {
            Text(
                text = stringResource(Res.string.settings_target_unavailable),
                color = DialbirdRose,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        } else if (results.isEmpty()) {
            Text(
                text = stringResource(Res.string.settings_no_results),
                color = DialbirdTextMuted,
                fontSize = 13.sp,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        LazyColumn(Modifier.heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(results, key = { it.first.name }) { (target, text) ->
                DialbirdActionPill(label = text, modifier = Modifier.fillMaxWidth()) { onSelect(target) }
            }
        }
    }
}
