package com.dialbird.app.i18n

import android.app.Application
import android.content.Context
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.VmPluralKey
import com.dialbird.app.vm.core.VmStringKey
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.dialbird.app.NavSection
import com.dialbird.app.R
import com.dialbird.app.SportsSubTab
import com.dialbird.app.data.config.RemoteKeyAction
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.player.AbrPolicy
import com.dialbird.app.player.AfrMode
import com.dialbird.app.player.AfrScope
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.LiveBufferProfile
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDetailCodes
import com.dialbird.app.recording.RecordingScheduler
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.GameFeedOption
import com.dialbird.app.sports.GameScorecardPolicy
import com.dialbird.app.sports.GameStatusCategory
import com.dialbird.app.sports.PrimaryActionKind
import com.dialbird.app.ui.theme.AppThemeMode
import java.util.Locale
import java.util.TimeZone

object DialbirdStringMappers {

    private val LIVE_PREFIX_RE = Regex("""^\s*LIVE\s*[·•-]?\s*""", RegexOption.IGNORE_CASE)

    /**
     * Maps canonical bucket names to string resources directly so Frame 1 UI rendering
     * never triggers [com.dialbird.app.data.mapping.SmartChannelMapper]'s heavy `<clinit>`.
     */
    @StringRes
    fun bucketLabelRes(canonicalBucket: String): Int? = when (canonicalBucket.trim().lowercase(Locale.US)) {
        "us sports", "sports" -> R.string.bucket_sports
        "local tv", "us local tv", "local news" -> R.string.bucket_local_news
        "regional tv" -> R.string.bucket_regional_tv
        "live events" -> R.string.bucket_live_events
        "us news", "news" -> R.string.bucket_news
        "us movies", "movies" -> R.string.bucket_movies
        "us entertainment", "entertainment" -> R.string.bucket_entertainment
        "us kids", "kids" -> R.string.bucket_kids
        "music" -> R.string.bucket_music
        "us documentaries", "documentary", "documentaries" -> R.string.bucket_documentary
        "lifestyle" -> R.string.bucket_lifestyle
        "international" -> R.string.bucket_international
        "other", "uncategorized" -> R.string.bucket_other
        "live tv" -> R.string.bucket_live_tv
        else -> null
    }

    fun bucketDisplayLabel(context: Context, canonicalBucket: String): String {
        val resId = bucketLabelRes(canonicalBucket) ?: return canonicalBucket
        return AppLocaleContext.wrap(context).getString(resId)
    }

    @Composable
    fun localizedBucketLabel(canonicalBucket: String): String {
        val resId = bucketLabelRes(canonicalBucket) ?: return canonicalBucket
        return stringResource(resId)
    }

    @StringRes
    fun regionLabelRes(region: String): Int? = when (region.trim().lowercase(Locale.US)) {
        "northeast" -> R.string.onboarding_region_northeast
        "southeast" -> R.string.onboarding_region_southeast
        "midwest" -> R.string.onboarding_region_midwest
        "southwest" -> R.string.onboarding_region_southwest
        "west coast" -> R.string.onboarding_region_west_coast
        "mountain" -> R.string.onboarding_region_mountain
        else -> null
    }

    @Composable
    fun localizedRegionLabel(region: String): String {
        val resId = regionLabelRes(region) ?: return region
        return stringResource(resId)
    }

    @StringRes
    fun leagueLabelRes(leagueKey: String): Int? = when (leagueKey.trim().lowercase(Locale.US)) {
        "nfl" -> R.string.sports_league_nfl
        "cfb", "ncaaf" -> R.string.sports_league_cfb
        "nba" -> R.string.sports_league_nba
        "nhl" -> R.string.sports_league_nhl
        "mlb" -> R.string.sports_league_mlb
        "ncaab", "cbb", "ncaam" -> R.string.sports_league_ncaab
        "college-baseball" -> R.string.sports_league_college_baseball
        "ufc", "mma" -> R.string.sports_league_ufc
        "golf", "pga" -> R.string.sports_league_golf
        "f1" -> R.string.sports_league_f1
        "epl" -> R.string.sports_league_epl
        "mls" -> R.string.sports_league_mls
        "ucl" -> R.string.sports_league_ucl
        "provider" -> R.string.sports_league_provider
        else -> null
    }

    fun leagueDisplayLabel(context: Context, leagueKey: String, fallback: String): String {
        val resId = leagueLabelRes(leagueKey) ?: return fallback
        return AppLocaleContext.wrap(context).getString(resId)
    }

    @Composable
    fun localizedLeagueLabel(leagueKey: String, fallback: String): String {
        val resId = leagueLabelRes(leagueKey) ?: return fallback
        return stringResource(resId)
    }

    /** Translates raw sport/league category keys (e.g., "college-baseball" -> "College Baseball") for UI badges (UI-P2-07). */
    @Composable
    fun localizedSportKeyLabel(sportOrLeagueKey: String): String {
        val key = sportOrLeagueKey.trim().lowercase(Locale.US)
        val resId = leagueLabelRes(key) ?: when (key) {
            "football" -> R.string.sports_sport_football
            "basketball" -> R.string.sports_sport_basketball
            "baseball" -> R.string.sports_sport_baseball
            "hockey" -> R.string.sports_sport_hockey
            "soccer" -> R.string.sports_sport_soccer
            "mma", "combat" -> R.string.sports_league_ufc
            "racing", "motorsport" -> R.string.sports_league_f1
            else -> null
        }
        return if (resId != null) stringResource(resId) else sportOrLeagueKey.replace('-', ' ').replace('_', ' ').uppercase(Locale.ROOT)
    }

    /**
     * Translates common ESPN English status fragments (`Halftime`, `End of`, `Final/OT`, `Q1`-`Q4`,
     * `Top`/`Bot`, `Delayed`, `Postponed`, `OT`) into the active locale while keeping numeric scores/clocks crisp (UI-P1-20).
     */
    fun translateEspnStatusTokens(
        raw: String,
        halftimeLabel: String,
        endOfLabel: String,
        finalLabel: String,
        otLabel: String,
        delayedLabel: String,
        topLabel: String,
        botLabel: String,
        midLabel: String,
        quarterPrefix: String,
    ): String {
        if (raw.isBlank()) return ""
        var s = raw.replace("•", "·").trim()
        s = Regex("""\bHalftime\b""", RegexOption.IGNORE_CASE).replace(s, halftimeLabel)
        s = Regex("""\bEnd of\b""", RegexOption.IGNORE_CASE).replace(s, endOfLabel)
        s = Regex("""\bDelayed\b""", RegexOption.IGNORE_CASE).replace(s, delayedLabel)
        s = Regex("""\bFinal/(\d*OT)\b""", RegexOption.IGNORE_CASE).replace(s) { m ->
            val otNum = m.groupValues[1].uppercase(Locale.US).replace("OT", otLabel)
            "$finalLabel/$otNum"
        }
        s = Regex("""\bFinal\b""", RegexOption.IGNORE_CASE).replace(s, finalLabel)
        s = Regex("""\b(\d*)OT\b""").replace(s) { m -> "${m.groupValues[1]}$otLabel" }
        s = Regex("""\bQ([1-4])\b""").replace(s) { m -> "$quarterPrefix${m.groupValues[1]}" }
        s = Regex("""\bTop\b""").replace(s, topLabel)
        s = Regex("""\bBot\b""").replace(s, botLabel)
        s = Regex("""\bMid\b""").replace(s, midLabel)
        return s
    }

    @Composable
    fun localizedEspnStatusDetail(raw: String): String = translateEspnStatusTokens(
        raw = raw,
        halftimeLabel = stringResource(R.string.sports_espn_halftime),
        endOfLabel = stringResource(R.string.sports_espn_end_of),
        finalLabel = stringResource(R.string.sports_status_final),
        otLabel = stringResource(R.string.sports_espn_ot),
        delayedLabel = stringResource(R.string.sports_espn_delayed),
        topLabel = stringResource(R.string.sports_espn_top),
        botLabel = stringResource(R.string.sports_espn_bot),
        midLabel = stringResource(R.string.sports_espn_mid),
        quarterPrefix = stringResource(R.string.sports_espn_quarter_prefix),
    )

    @StringRes
    fun primaryActionLabelRes(kind: PrimaryActionKind): Int = when (kind) {
        PrimaryActionKind.WATCH_LIVE -> R.string.sports_action_watch_live
        PrimaryActionKind.WATCH_REPLAY -> R.string.sports_action_watch_replay
        PrimaryActionKind.TUNE_PREGAME -> R.string.sports_action_open_channel
        PrimaryActionKind.VIEW_BROADCASTS -> R.string.sports_action_broadcasts
        PrimaryActionKind.SET_REMINDER -> R.string.sports_action_set_reminder
        PrimaryActionKind.REMOVE_REMINDER -> R.string.sports_action_remove_reminder
        PrimaryActionKind.NONE -> R.string.sports_action_no_broadcast
    }

    @Composable
    fun localizedSportDisambiguationLabel(raw: String): String {
        val sep = " · "
        val idx = raw.lastIndexOf(sep)
        val sportPart = if (idx >= 0) raw.substring(idx + sep.length) else raw
        val resId = when (sportPart.trim().lowercase(Locale.US)) {
            "football" -> R.string.sports_sport_football
            "men's basketball" -> R.string.sports_sport_mens_basketball
            "women's basketball" -> R.string.sports_sport_womens_basketball
            "basketball" -> R.string.sports_sport_basketball
            "baseball" -> R.string.sports_sport_baseball
            "hockey" -> R.string.sports_sport_hockey
            "sports" -> R.string.sports_sport_generic
            else -> null
        } ?: return raw
        val translatedSport = stringResource(resId)
        return if (idx >= 0) "${raw.substring(0, idx)}$sep$translatedSport" else translatedSport
    }

    @Composable
    fun localizedFeedBadgeLabel(feed: GameFeedOption): String {
        val raw = feed.badge.trim()
        if (raw.isEmpty()) return stringResource(R.string.sports_broadcast_fallback)
        val isAlt = raw.endsWith("• Alt")
        val base = if (isAlt) raw.removeSuffix("• Alt").trim() else raw
        val baseRes = when (base.lowercase(Locale.US)) {
            "verified epg" -> R.string.sports_badge_verified_epg
            "home market (inferred)" -> R.string.sports_badge_home_market
            "network suggestion" -> R.string.sports_badge_network_suggestion
            "provider event" -> R.string.sports_badge_provider_event
            "team feed" -> R.string.sports_badge_team_feed
            "uk/ca sports backup" -> R.string.sports_badge_uk_ca_backup
            "alternate feed" -> R.string.sports_badge_alternate_feed
            else -> null
        }
        val baseLabel = if (baseRes != null) stringResource(baseRes) else base
        return if (isAlt) stringResource(R.string.sports_badge_alt_suffix, baseLabel) else baseLabel
    }

    @Composable
    fun localizedGameTopStatus(
        game: GameEventItem,
        includeDateForScheduled: Boolean,
        timeZone: TimeZone,
        use24Hour: Boolean,
        locale: Locale,
    ): String = when (GameScorecardPolicy.classifyGameStatus(game)) {
        GameStatusCategory.POSTPONED -> stringResource(R.string.sports_status_postponed)
        GameStatusCategory.CANCELED -> stringResource(R.string.sports_status_canceled)
        GameStatusCategory.LIVE -> {
            val cleaned = game.statusDetail
                .replace("•", "·")
                .replace(LIVE_PREFIX_RE, "")
                .trim()
            val translated = localizedEspnStatusDetail(cleaned)
            if (translated.isNotEmpty()) {
                stringResource(R.string.sports_status_live_detail, translated)
            } else {
                stringResource(R.string.common_live)
            }
        }
        GameStatusCategory.FINAL -> {
            val det = game.statusDetail.replace("•", "·").trim()
            if (det.equals("Final", ignoreCase = true) || !det.startsWith("Final", ignoreCase = true)) {
                stringResource(R.string.sports_status_final)
            } else {
                localizedEspnStatusDetail(det)
            }
        }
        GameStatusCategory.SCHEDULED -> {
            if (game.startTs > 0L) {
                GameScorecardPolicy.formatScheduledStartTime(game.startTs, includeDateForScheduled, timeZone, use24Hour, locale)
            } else {
                val det = game.statusDetail.replace("•", "·").trim()
                when {
                    det.isEmpty() -> stringResource(R.string.sports_status_scheduled)
                    det.equals("Provider listing", ignoreCase = true) -> stringResource(R.string.sports_status_provider_listing)
                    else -> localizedEspnStatusDetail(det)
                }
            }
        }
    }

    @StringRes
    fun sourceTypeLabelRes(type: SourceType): Int = when (type) {
        SourceType.STALKER -> R.string.source_type_stalker
        SourceType.XTREAM -> R.string.source_type_xtream
        SourceType.M3U_PLAYLIST -> R.string.source_type_m3u
        SourceType.HDHOMERUN -> R.string.source_type_hdhomerun
        SourceType.DISPATCHARR -> R.string.source_type_dispatcharr
    }

    @StringRes
    fun remoteKeyActionLabelRes(action: RemoteKeyAction): Int = when (action) {
        RemoteKeyAction.DEFAULT -> R.string.remote_action_default
        RemoteKeyAction.NONE -> R.string.remote_action_disabled
        RemoteKeyAction.MINI_GUIDE -> R.string.remote_action_mini_guide
        RemoteKeyAction.RECENTS -> R.string.remote_action_recents
        RemoteKeyAction.AUDIO_CAPTIONS -> R.string.remote_action_audio_captions
        RemoteKeyAction.AUDIO_TRACK -> R.string.remote_action_audio_track
        RemoteKeyAction.SUBTITLE_TRACK -> R.string.remote_action_subtitle_track
        RemoteKeyAction.START_OVER -> R.string.remote_action_start_over
        RemoteKeyAction.RECORD -> R.string.remote_action_record
        RemoteKeyAction.MULTI_VIEW -> R.string.remote_action_multi_view
        RemoteKeyAction.STATS_FOR_NERDS -> R.string.remote_action_stats
        RemoteKeyAction.SLEEP_TIMER -> R.string.remote_action_sleep_timer
        RemoteKeyAction.ASPECT_RATIO -> R.string.remote_action_aspect_ratio
        RemoteKeyAction.LAST_CHANNEL -> R.string.remote_action_last_channel
        RemoteKeyAction.TV_GUIDE -> R.string.remote_action_tv_guide
    }

    @StringRes
    fun recordingStatusLabelRes(item: Recording): Int {
        if (RecordingScheduler.isAfterBoot(item)) return R.string.recordings_status_waiting_resume
        return when (item.status) {
            Recording.SCHEDULED -> R.string.recordings_status_scheduled
            Recording.ACTIVE -> R.string.recordings_status_recording
            Recording.COMPLETE -> R.string.recordings_status_saved
            Recording.PARTIAL -> R.string.recordings_status_partial
            Recording.FAILED -> R.string.recordings_status_failed
            Recording.SKIPPED -> R.string.recordings_status_skipped
            else -> R.string.recordings_status_failed
        }
    }

    @Composable
    fun localizedRecordingDetail(item: Recording): String = when (item.detailCode) {
        RecordingDetailCodes.AFTER_BOOT -> stringResource(R.string.recordings_detail_after_boot)
        RecordingDetailCodes.STOPPED_BY_USER -> item.detail.ifBlank { stringResource(R.string.recordings_detail_stopped_by_user) }
        RecordingDetailCodes.STORAGE_FALLBACK -> item.detail.ifBlank { stringResource(R.string.recordings_detail_storage_fallback) }
        RecordingDetailCodes.STREAM_ERROR -> item.detail.ifBlank { stringResource(R.string.recordings_detail_stream_error) }
        RecordingDetailCodes.NO_SPACE -> item.detail.ifBlank { stringResource(R.string.recordings_detail_no_space) }
        RecordingDetailCodes.COMPLETED -> item.detail
        RecordingDetailCodes.PARTIAL -> item.detail.ifBlank { stringResource(R.string.recordings_detail_partial) }
        RecordingDetailCodes.SCHEDULED, RecordingDetailCodes.ACTIVE -> item.detail
        RecordingDetailCodes.ANDROID_LIMIT -> stringResource(R.string.recordings_detail_android_limit)
        RecordingDetailCodes.MISSED_WINDOW -> item.detail.ifBlank { stringResource(R.string.recordings_detail_missed_window) }
        RecordingDetailCodes.INTERRUPTED -> item.detail.ifBlank { stringResource(R.string.recordings_detail_interrupted) }
        RecordingDetailCodes.SOURCE_DISABLED -> item.detail.ifBlank { stringResource(R.string.recordings_detail_source_disabled) }
        RecordingDetailCodes.PROTECTED_STREAM -> item.detail.ifBlank { stringResource(R.string.recordings_detail_protected_stream) }
        RecordingDetailCodes.FAILOVER_RECOVERED -> item.detail.ifBlank {
            stringResource(R.string.recordings_detail_failover_recovered, item.failoverCount.coerceAtLeast(1))
        }
        else -> item.detail
    }
}

@StringRes
fun NavSection.titleRes(): Int = when (this) {
    NavSection.HOME -> R.string.nav_home
    NavSection.TV_GUIDE -> R.string.nav_tv_guide
    NavSection.SPORTS -> R.string.nav_events
    NavSection.FAVORITES -> R.string.nav_favorites
    NavSection.ALL_CHANNELS -> R.string.nav_all_channels
    NavSection.MULTI_VIEW -> R.string.nav_multi_view
    NavSection.RECORDINGS -> R.string.nav_recordings
    NavSection.VOD_LIBRARY -> R.string.nav_on_demand
    NavSection.SETTINGS -> R.string.nav_settings
}

@StringRes
fun NavSection.shortTitleRes(): Int = when (this) {
    NavSection.TV_GUIDE -> R.string.nav_guide_short
    NavSection.ALL_CHANNELS -> R.string.nav_channels_short
    NavSection.VOD_LIBRARY -> R.string.nav_on_demand_short
    else -> titleRes()
}

@StringRes
fun SportsSubTab.labelRes(): Int = when (this) {
    SportsSubTab.MY_TEAMS -> R.string.nav_sports_my_teams
    SportsSubTab.GAME_HUB -> R.string.nav_sports_event_guide
    SportsSubTab.REPLAYS -> R.string.nav_sports_game_replays
}

@StringRes
fun SportsSubTab.shortLabelRes(): Int = when (this) {
    SportsSubTab.REPLAYS -> R.string.nav_sports_replays_short
    else -> labelRes()
}

@StringRes
fun AppThemeMode.labelRes(): Int = when (this) {
    AppThemeMode.LIGHT -> R.string.theme_clubhouse_light
    AppThemeMode.DARK_OLED -> R.string.theme_dark_oled
    AppThemeMode.DARK_CHARCOAL -> R.string.theme_dark_charcoal
    AppThemeMode.SYSTEM -> R.string.theme_follow_system
    AppThemeMode.SCHEDULED -> R.string.theme_scheduled
}

@StringRes
fun VideoAspectMode.labelRes(): Int = when (this) {
    VideoAspectMode.FIT -> R.string.player_aspect_fit
    VideoAspectMode.FILL -> R.string.player_aspect_fill
    VideoAspectMode.RATIO_16_9 -> R.string.player_aspect_16_9
    VideoAspectMode.RATIO_4_3 -> R.string.player_aspect_4_3
}

@StringRes
fun LiveBufferProfile.labelRes(): Int = when (this) {
    LiveBufferProfile.FAST_ZAP -> R.string.player_buffer_fast_zap
    LiveBufferProfile.NORMAL -> R.string.player_buffer_normal
    LiveBufferProfile.LARGE -> R.string.player_buffer_large
    LiveBufferProfile.EXTRA_LARGE -> R.string.player_buffer_extra_large
}

@StringRes
fun AfrMode.labelRes(): Int = when (this) {
    AfrMode.OFF -> R.string.player_afr_off
    AfrMode.SEAMLESS_ONLY -> R.string.player_afr_seamless_only
    AfrMode.ALWAYS_MATCH -> R.string.player_afr_always_match
}

@StringRes
fun AfrScope.labelRes(): Int = when (this) {
    AfrScope.ALL -> R.string.settings_afr_scope_all
    AfrScope.VOD_ONLY -> R.string.settings_afr_scope_vod_only
    AfrScope.LIVE_ONLY -> R.string.settings_afr_scope_live_only
}

@StringRes
fun AudioOutputMode.labelRes(): Int = when (this) {
    AudioOutputMode.AUTO -> R.string.player_audio_auto
    AudioOutputMode.HDMI_PASSTHROUGH -> R.string.player_audio_hdmi_passthrough
    AudioOutputMode.SOFTWARE_PCM -> R.string.player_audio_software_pcm
}

@StringRes
fun VideoDecoderMode.labelRes(): Int = when (this) {
    VideoDecoderMode.HARDWARE -> R.string.player_decoder_hardware
    VideoDecoderMode.SOFTWARE -> R.string.player_decoder_software
}

@StringRes
fun AbrPolicy.labelRes(): Int = when (this) {
    AbrPolicy.AUTO_ABR -> R.string.player_abr_auto
    AbrPolicy.FORCE_MAX -> R.string.player_abr_force_max
}

@StringRes
fun BroadcastLoudnessMode.labelRes(): Int = when (this) {
    BroadcastLoudnessMode.OFF -> R.string.player_loudness_off
    BroadcastLoudnessMode.STANDARD -> R.string.player_loudness_standard
    BroadcastLoudnessMode.SPEECH -> R.string.player_loudness_speech
    BroadcastLoudnessMode.NIGHT -> R.string.player_loudness_night
}

@StringRes
fun VmStringKey.toAndroidRes(): Int = when (this) {
    VmStringKey.CAST_CAPACITY_BUSY -> R.string.cast_capacity_busy
    VmStringKey.CAST_CONNECTED_TOAST -> R.string.cast_connected_toast
    VmStringKey.CAST_ERR_FORMAT_OR_HEADERS -> R.string.cast_err_format_or_headers
    VmStringKey.CAST_ERR_LOAD_FAILED -> R.string.cast_err_load_failed
    VmStringKey.CAST_ERR_NETWORK -> R.string.cast_err_network
    VmStringKey.CAST_ERR_SESSION_FAILED -> R.string.cast_err_session_failed
    VmStringKey.CAST_PAUSED_FOR_RECORDING -> R.string.cast_paused_for_recording
    VmStringKey.CAST_REJECT_DNS_BLOCKED -> R.string.cast_reject_dns_blocked
    VmStringKey.CAST_REJECT_HDHOMERUN -> R.string.cast_reject_hdhomerun
    VmStringKey.CAST_REJECT_LOCAL_RECORDING -> R.string.cast_reject_local_recording
    VmStringKey.CAST_REJECT_TRANSPORT -> R.string.cast_reject_transport
    VmStringKey.CAST_REJECT_UNSUPPORTED -> R.string.cast_reject_unsupported
    VmStringKey.COMMON_AUTO_GLOBAL -> R.string.common_auto_global
    VmStringKey.COMMON_DONE -> R.string.common_done
    VmStringKey.COMMON_NO_IPTV_SOURCES_CONFIGURED -> R.string.common_no_iptv_sources_configured
    VmStringKey.COMMON_SOURCE_STATUS_PAIR -> R.string.common_source_status_pair
    VmStringKey.COMMON_UNDO -> R.string.common_undo
    VmStringKey.DISPATCHARR_DVR_DELETED_TOAST -> R.string.dispatcharr_dvr_deleted_toast
    VmStringKey.DISPATCHARR_DVR_ERR_ACTION_FAILED -> R.string.dispatcharr_dvr_err_action_failed
    VmStringKey.DISPATCHARR_DVR_ERR_CHANNEL_MATCH -> R.string.dispatcharr_dvr_err_channel_match
    VmStringKey.DISPATCHARR_DVR_ERR_NOT_CONFIGURED -> R.string.dispatcharr_dvr_err_not_configured
    VmStringKey.DISPATCHARR_DVR_ERR_PERMISSION -> R.string.dispatcharr_dvr_err_permission
    VmStringKey.DISPATCHARR_DVR_ERR_SCHEDULE_FAILED -> R.string.dispatcharr_dvr_err_schedule_failed
    VmStringKey.DISPATCHARR_DVR_SCHEDULED_TOAST -> R.string.dispatcharr_dvr_scheduled_toast
    VmStringKey.DISPATCHARR_DVR_STOPPED_TOAST -> R.string.dispatcharr_dvr_stopped_toast
    VmStringKey.ERR_ARCHIVE_UNAVAILABLE -> R.string.err_archive_unavailable
    VmStringKey.ERR_ASPECT_RATIO_SET -> R.string.err_aspect_ratio_set
    VmStringKey.ERR_AUDIO_TRACK_SET -> R.string.err_audio_track_set
    VmStringKey.ERR_BACKUP_ID_COLLISION -> R.string.err_backup_id_collision
    VmStringKey.ERR_BACKUP_INVALID_AUTODVR -> R.string.err_backup_invalid_autodvr
    VmStringKey.ERR_BACKUP_INVALID_EXTRA_EPG_ID -> R.string.err_backup_invalid_extra_epg_id
    VmStringKey.ERR_BACKUP_INVALID_HEADER_NAME -> R.string.err_backup_invalid_header_name
    VmStringKey.ERR_BACKUP_INVALID_JSON -> R.string.err_backup_invalid_json
    VmStringKey.ERR_BACKUP_INVALID_PORTAL_MAC -> R.string.err_backup_invalid_portal_mac
    VmStringKey.ERR_BACKUP_INVALID_PRESET_CHANNEL_ID -> R.string.err_backup_invalid_preset_channel_id
    VmStringKey.ERR_BACKUP_INVALID_PRESET_CHANNELS -> R.string.err_backup_invalid_preset_channels
    VmStringKey.ERR_BACKUP_INVALID_PRESET_ID -> R.string.err_backup_invalid_preset_id
    VmStringKey.ERR_BACKUP_INVALID_SMB_SHARE -> R.string.err_backup_invalid_smb_share
    VmStringKey.ERR_BACKUP_INVALID_SMB_SUBDIR -> R.string.err_backup_invalid_smb_subdir
    VmStringKey.ERR_BACKUP_INVALID_SOURCE_ID -> R.string.err_backup_invalid_source_id
    VmStringKey.ERR_BACKUP_INVALID_TEAM_LEAGUE_ENTRY -> R.string.err_backup_invalid_team_league_entry
    VmStringKey.ERR_BACKUP_INVALID_TEAM_LEAGUES -> R.string.err_backup_invalid_team_leagues
    VmStringKey.ERR_BACKUP_PLAINTEXT_CREDS_BLOCKED -> R.string.err_backup_plaintext_creds_blocked
    VmStringKey.ERR_BACKUP_SANITIZED_AUTH_EPG -> R.string.err_backup_sanitized_auth_epg
    VmStringKey.ERR_BACKUP_SANITIZED_CREDS -> R.string.err_backup_sanitized_creds
    VmStringKey.ERR_BACKUP_SELECT_LOCAL_DOC -> R.string.err_backup_select_local_doc
    VmStringKey.ERR_BACKUP_TOO_LARGE -> R.string.err_backup_too_large
    VmStringKey.ERR_BACKUP_TOO_MANY_AUTODVR -> R.string.err_backup_too_many_autodvr
    VmStringKey.ERR_BACKUP_TOO_MANY_EXTRA_EPG -> R.string.err_backup_too_many_extra_epg
    VmStringKey.ERR_BACKUP_TOO_MANY_PRESETS -> R.string.err_backup_too_many_presets
    VmStringKey.ERR_BACKUP_TOO_MANY_SOURCES -> R.string.err_backup_too_many_sources
    VmStringKey.ERR_BACKUP_TOO_MANY_TEAMS -> R.string.err_backup_too_many_teams
    VmStringKey.ERR_BACKUP_UNSAFE_DISPATCHARR_URL -> R.string.err_backup_unsafe_dispatcharr_url
    VmStringKey.ERR_BACKUP_UNSAFE_EPG_URL -> R.string.err_backup_unsafe_epg_url
    VmStringKey.ERR_BACKUP_UNSAFE_EXTRA_EPG_URL -> R.string.err_backup_unsafe_extra_epg_url
    VmStringKey.ERR_BACKUP_UNSAFE_HDHR_HOST -> R.string.err_backup_unsafe_hdhr_host
    VmStringKey.ERR_BACKUP_UNSAFE_PLAYLIST_URL -> R.string.err_backup_unsafe_playlist_url
    VmStringKey.ERR_BACKUP_UNSAFE_PORTAL_URL -> R.string.err_backup_unsafe_portal_url
    VmStringKey.ERR_BACKUP_UNSAFE_SMB_HOST -> R.string.err_backup_unsafe_smb_host
    VmStringKey.ERR_BACKUP_UNSAFE_TEAM_ENDPOINT -> R.string.err_backup_unsafe_team_endpoint
    VmStringKey.ERR_BACKUP_UNSAFE_XTREAM_BACKUP_URL -> R.string.err_backup_unsafe_xtream_backup_url
    VmStringKey.ERR_BACKUP_UNSAFE_XTREAM_URL -> R.string.err_backup_unsafe_xtream_url
    VmStringKey.ERR_BG_REFRESH_SET -> R.string.err_bg_refresh_set
    VmStringKey.ERR_CAPTIONS_OFF -> R.string.err_captions_off
    VmStringKey.ERR_CAPTIONS_TRACK_SET -> R.string.err_captions_track_set
    VmStringKey.ERR_CATCHUP_EXPIRED -> R.string.err_catchup_expired
    VmStringKey.ERR_CATCHUP_UNAVAILABLE_ON -> R.string.err_catchup_unavailable_on
    VmStringKey.ERR_CHANNEL_AUDIO_OFFSET_GLOBAL -> R.string.err_channel_audio_offset_global
    VmStringKey.ERR_CHANNEL_AUDIO_OFFSET_MS -> R.string.err_channel_audio_offset_ms
    VmStringKey.ERR_CHANNEL_AUDIO_SET -> R.string.err_channel_audio_set
    VmStringKey.ERR_CHANNEL_COULD_NOT_PLAY -> R.string.err_channel_could_not_play
    VmStringKey.ERR_CHANNEL_DECODER_SET -> R.string.err_channel_decoder_set
    VmStringKey.ERR_CHANNEL_EPG_ID_ASSIGNED -> R.string.err_channel_epg_id_assigned
    VmStringKey.ERR_CHANNEL_EPG_ID_RESET -> R.string.err_channel_epg_id_reset
    VmStringKey.ERR_CHANNEL_EPG_OFFSET_SET -> R.string.err_channel_epg_offset_set
    VmStringKey.ERR_CHANNEL_GROUP_ASSIGNED -> R.string.err_channel_group_assigned
    VmStringKey.ERR_CHANNEL_GROUP_RESET -> R.string.err_channel_group_reset
    VmStringKey.ERR_CHANNEL_HID -> R.string.err_channel_hid
    VmStringKey.ERR_CHANNEL_NAME_RESET -> R.string.err_channel_name_reset
    VmStringKey.ERR_CHANNEL_NO_LONGER_AVAILABLE -> R.string.err_channel_no_longer_available
    VmStringKey.ERR_CHANNEL_NUMBER_NOT_FOUND -> R.string.err_channel_number_not_found
    VmStringKey.ERR_CHANNEL_RENAMED -> R.string.err_channel_renamed
    VmStringKey.ERR_CHANNEL_RESTORED -> R.string.err_channel_restored
    VmStringKey.ERR_CHANNEL_UNAVAILABLE -> R.string.err_channel_unavailable
    VmStringKey.ERR_CHANNEL_UNAVAILABLE_REFRESH -> R.string.err_channel_unavailable_refresh
    VmStringKey.ERR_DEFAULT_UA_UPDATED -> R.string.err_default_ua_updated
    VmStringKey.ERR_DVR_EXTERNAL_STORAGE_LABEL -> R.string.err_dvr_external_storage_label
    VmStringKey.ERR_DVR_FOLDER_INVALID -> R.string.err_dvr_folder_invalid
    VmStringKey.ERR_DVR_FOLDER_NOT_WRITABLE -> R.string.err_dvr_folder_not_writable
    VmStringKey.ERR_DVR_FOLDER_SET -> R.string.err_dvr_folder_set
    VmStringKey.ERR_DVR_STORAGE_RESET -> R.string.err_dvr_storage_reset
    VmStringKey.ERR_EPG_URL_INVALID -> R.string.err_epg_url_invalid
    VmStringKey.ERR_EXTERNAL_URL_RESOLVE -> R.string.err_external_url_resolve
    VmStringKey.ERR_EXTRA_EPG_ADDED -> R.string.err_extra_epg_added
    VmStringKey.ERR_EXTRA_EPG_REMOVED -> R.string.err_extra_epg_removed
    VmStringKey.ERR_EXTRA_EPG_SYNC_FAILED -> R.string.err_extra_epg_sync_failed
    VmStringKey.ERR_EXTRA_EPG_WARNING -> R.string.err_extra_epg_warning
    VmStringKey.ERR_FAV_ADDED -> R.string.err_fav_added
    VmStringKey.ERR_FAV_REMOVED -> R.string.err_fav_removed
    VmStringKey.ERR_FAV_RESTORED -> R.string.err_fav_restored
    VmStringKey.ERR_HTTP_NOT_FOUND -> R.string.err_http_not_found
    VmStringKey.ERR_HTTP_RATE_LIMIT -> R.string.err_http_rate_limit
    VmStringKey.ERR_HTTP_REFUSED -> R.string.err_http_refused
    VmStringKey.ERR_HTTP_SERVER -> R.string.err_http_server
    VmStringKey.ERR_KEYSTORE_RECOVERED -> R.string.err_keystore_recovered
    VmStringKey.ERR_LAN_CONNECT_WIFI -> R.string.err_lan_connect_wifi
    VmStringKey.ERR_LAN_PIN_LOCKED_SESSION -> R.string.err_lan_pin_locked_session
    VmStringKey.ERR_LAN_SERVER_OPEN_FAILED -> R.string.err_lan_server_open_failed
    VmStringKey.ERR_LAN_TIMER_EXPIRED -> R.string.err_lan_timer_expired
    VmStringKey.ERR_LIMIT_AUTODVR_RULES -> R.string.err_limit_autodvr_rules
    VmStringKey.ERR_LIMIT_EXTRA_EPG_SOURCES -> R.string.err_limit_extra_epg_sources
    VmStringKey.ERR_LIMIT_MULTIVIEW_PRESETS -> R.string.err_limit_multiview_presets
    VmStringKey.ERR_MULTIVIEW_ACCOUNT_LIMIT -> R.string.err_multiview_account_limit
    VmStringKey.ERR_MULTIVIEW_ADD_BEFORE_PRESET -> R.string.err_multiview_add_before_preset
    VmStringKey.ERR_MULTIVIEW_ALREADY_ON_TILE -> R.string.err_multiview_already_on_tile
    VmStringKey.ERR_MULTIVIEW_BUDGET_ALLOC -> R.string.err_multiview_budget_alloc
    VmStringKey.ERR_MULTIVIEW_DISABLED_SINGLE -> R.string.err_multiview_disabled_single
    VmStringKey.ERR_MULTIVIEW_FEWER_SPORTS -> R.string.err_multiview_fewer_sports
    VmStringKey.ERR_MULTIVIEW_PRESET_EMPTY -> R.string.err_multiview_preset_empty
    VmStringKey.ERR_MULTIVIEW_PRESET_LOADED -> R.string.err_multiview_preset_loaded
    VmStringKey.ERR_MULTIVIEW_PRESET_REMOVED -> R.string.err_multiview_preset_removed
    VmStringKey.ERR_MULTIVIEW_PRESET_SAVED -> R.string.err_multiview_preset_saved
    VmStringKey.ERR_MULTIVIEW_REQUIRES_TWO -> R.string.err_multiview_requires_two
    VmStringKey.ERR_MULTIVIEW_UNAVAILABLE -> R.string.err_multiview_unavailable
    VmStringKey.ERR_NO_BACKUP_FEED -> R.string.err_no_backup_feed
    VmStringKey.ERR_NO_LIVE_OR_REPLAY -> R.string.err_no_live_or_replay
    VmStringKey.ERR_PREV_STREAM_CLOSING -> R.string.err_prev_stream_closing
    VmStringKey.ERR_PROGRAM_OUTSIDE_CATCHUP -> R.string.err_program_outside_catchup
    VmStringKey.ERR_PROVIDER_HTTPS_STREAM -> R.string.err_provider_https_stream
    VmStringKey.ERR_RATE_LIMIT_RETRYING -> R.string.err_rate_limit_retrying
    VmStringKey.ERR_RECORDING_HANDOFF -> R.string.err_recording_handoff
    VmStringKey.ERR_RECORDING_SCHEDULE_FAILED -> R.string.err_recording_schedule_failed
    VmStringKey.ERR_RECORDING_SCHEDULED -> R.string.err_recording_scheduled
    VmStringKey.ERR_RECORDING_STARTED -> R.string.err_recording_started
    VmStringKey.ERR_RECORDING_UNAVAILABLE -> R.string.err_recording_unavailable
    VmStringKey.ERR_REMINDER_REMOVED -> R.string.err_reminder_removed
    VmStringKey.ERR_REMINDER_SET -> R.string.err_reminder_set
    VmStringKey.ERR_REMINDER_TOAST -> R.string.err_reminder_toast
    VmStringKey.ERR_REPLAY_FINISHED -> R.string.err_replay_finished
    VmStringKey.ERR_REPLAY_UNAVAILABLE -> R.string.err_replay_unavailable
    VmStringKey.ERR_SLEEP_TIMER_CLEARED -> R.string.err_sleep_timer_cleared
    VmStringKey.ERR_SLEEP_TIMER_FINISHED -> R.string.err_sleep_timer_finished
    VmStringKey.ERR_SLEEP_TIMER_SET -> R.string.err_sleep_timer_set
    VmStringKey.ERR_SOURCE_CANNOT_READ -> R.string.err_source_cannot_read
    VmStringKey.ERR_SOURCE_CHANGE_FAILED -> R.string.err_source_change_failed
    VmStringKey.ERR_SOURCE_CREDS_UNAVAILABLE -> R.string.err_source_creds_unavailable
    VmStringKey.ERR_SOURCE_DISABLED -> R.string.err_source_disabled
    VmStringKey.ERR_SOURCE_REMOVE_FAILED -> R.string.err_source_remove_failed
    VmStringKey.ERR_SOURCE_REMOVED -> R.string.err_source_removed
    VmStringKey.ERR_SOURCE_SAVE_FAILED -> R.string.err_source_save_failed
    VmStringKey.ERR_SOURCE_SYNCED -> R.string.err_source_synced
    VmStringKey.ERR_START_OVER_NO_PROGRAM -> R.string.err_start_over_no_program
    VmStringKey.ERR_START_OVER_PARENTAL -> R.string.err_start_over_parental
    VmStringKey.ERR_START_OVER_UNSUPPORTED -> R.string.err_start_over_unsupported
    VmStringKey.ERR_STREAM_ENDED -> R.string.err_stream_ended
    VmStringKey.ERR_STREAM_ENDED_REPEATEDLY -> R.string.err_stream_ended_repeatedly
    VmStringKey.ERR_STREAM_FAILOVER -> R.string.err_stream_failover
    VmStringKey.ERR_STREAM_INTERRUPTED_RETRYING -> R.string.err_stream_interrupted_retrying
    VmStringKey.ERR_SWITCHING_BACKUP_DNS -> R.string.err_switching_backup_dns
    VmStringKey.ERR_SYNC_COULD_NOT_FINISH -> R.string.err_sync_could_not_finish
    VmStringKey.ERR_SYNC_ERROR -> R.string.err_sync_error
    VmStringKey.ERR_SYNC_INTERRUPTED -> R.string.err_sync_interrupted
    VmStringKey.ERR_SYNC_WARNING -> R.string.err_sync_warning
    VmStringKey.ERR_SYNCED_EXTRA_EPG -> R.string.err_synced_extra_epg
    VmStringKey.ERR_SYNCING_EXTRA_EPG -> R.string.err_syncing_extra_epg
    VmStringKey.ERR_SYNCING_PLAYLISTS_EPG -> R.string.err_syncing_playlists_epg
    VmStringKey.ERR_SYNCING_SOURCE -> R.string.err_syncing_source
    VmStringKey.ERR_TV_DECODER_LIMIT_FALLBACK -> R.string.err_tv_decoder_limit_fallback
    VmStringKey.ERR_UNABLE_OPEN_CHANNEL -> R.string.err_unable_open_channel
    VmStringKey.ERR_VIDEO_DECODER_SET -> R.string.err_video_decoder_set
    VmStringKey.GUIDE_CTX_BACKUP_CLEARED -> R.string.guide_ctx_backup_cleared
    VmStringKey.GUIDE_CTX_BACKUP_SAVED -> R.string.guide_ctx_backup_saved
    VmStringKey.JELLYFIN_CONNECTED_TOAST -> R.string.jellyfin_connected_toast
    VmStringKey.JELLYFIN_DISCONNECTED_TOAST -> R.string.jellyfin_disconnected_toast
    VmStringKey.JELLYFIN_ERR_AUTH_FAILED -> R.string.jellyfin_err_auth_failed
    VmStringKey.JELLYFIN_ERR_CONNECT_FAILED -> R.string.jellyfin_err_connect_failed
    VmStringKey.JELLYFIN_ERR_INVALID_URL -> R.string.jellyfin_err_invalid_url
    VmStringKey.JELLYFIN_ERR_LOAD_FAILED -> R.string.jellyfin_err_load_failed
    VmStringKey.JELLYFIN_ERR_PLAYBACK_FAILED -> R.string.jellyfin_err_playback_failed
    VmStringKey.JELLYFIN_ERR_QUICK_CONNECT_DISABLED -> R.string.jellyfin_err_quick_connect_disabled
    VmStringKey.JELLYFIN_ERR_QUICK_CONNECT_EXPIRED -> R.string.jellyfin_err_quick_connect_expired
    VmStringKey.JELLYFIN_ERR_USERNAME_REQUIRED -> R.string.jellyfin_err_username_required
    VmStringKey.JELLYFIN_LABEL -> R.string.jellyfin_label
    VmStringKey.JELLYFIN_NOT_CONNECTED -> R.string.jellyfin_not_connected
    VmStringKey.JELLYFIN_TRANSCODE_FALLBACK -> R.string.jellyfin_transcode_fallback
    VmStringKey.MULTIVIEW_DEFAULT_PRESET_NAME -> R.string.multiview_default_preset_name
    VmStringKey.PARENTAL_ACCESS_REQUIRED -> R.string.parental_access_required
    VmStringKey.PARENTAL_ACCESS_REQUIRED_CHANNEL -> R.string.parental_access_required_channel
    VmStringKey.PARENTAL_ALREADY_ENABLED -> R.string.parental_already_enabled
    VmStringKey.PARENTAL_BIOMETRIC_UNAVAILABLE -> R.string.parental_biometric_unavailable
    VmStringKey.PARENTAL_INCORRECT_PIN -> R.string.parental_incorrect_pin
    VmStringKey.PARENTAL_UNLOCK_BEFORE_EXPORT -> R.string.parental_unlock_before_export
    VmStringKey.PARENTAL_UPDATE_FAILED -> R.string.parental_update_failed
    VmStringKey.PLAYER_ASPECT_16_9 -> R.string.player_aspect_16_9
    VmStringKey.PLAYER_ASPECT_4_3 -> R.string.player_aspect_4_3
    VmStringKey.PLAYER_ASPECT_FILL -> R.string.player_aspect_fill
    VmStringKey.PLAYER_ASPECT_FIT -> R.string.player_aspect_fit
    VmStringKey.PLAYER_AUDIO_AUTO -> R.string.player_audio_auto
    VmStringKey.PLAYER_AUDIO_HDMI_PASSTHROUGH -> R.string.player_audio_hdmi_passthrough
    VmStringKey.PLAYER_AUDIO_SOFTWARE_PCM -> R.string.player_audio_software_pcm
    VmStringKey.PLAYER_CATCHUP_SUBTITLE -> R.string.player_catchup_subtitle
    VmStringKey.PLAYER_DECODER_HARDWARE -> R.string.player_decoder_hardware
    VmStringKey.PLAYER_DECODER_SOFTWARE -> R.string.player_decoder_software
    VmStringKey.PLAYER_DETAILS_COPIED -> R.string.player_details_copied
    VmStringKey.PLAYER_REPLAY_SUBTITLE -> R.string.player_replay_subtitle
    VmStringKey.RECORDINGS_ALARM_PERMISSION_PROMPT -> R.string.recordings_alarm_permission_prompt
    VmStringKey.RECORDINGS_DELETE_BLOCKED_ACTIVE -> R.string.recordings_delete_blocked_active
    VmStringKey.RECORDINGS_NAS_SYNC_EMPTY -> R.string.recordings_nas_sync_empty
    VmStringKey.RECORDINGS_NAS_SYNC_FAILED -> R.string.recordings_nas_sync_failed
    VmStringKey.RECORDINGS_NAS_SYNC_NOT_CONFIGURED -> R.string.recordings_nas_sync_not_configured
    VmStringKey.RECORDINGS_NAS_SYNC_UP_TO_DATE -> R.string.recordings_nas_sync_up_to_date
    VmStringKey.SETTINGS_BACKUP_PASSPHRASE_INVALID -> R.string.settings_backup_passphrase_invalid
    VmStringKey.SETTINGS_BACKUP_PASSPHRASE_REQUIRED -> R.string.settings_backup_passphrase_required
    VmStringKey.SETTINGS_BACKUP_RESTORED_WITH_CREDS -> R.string.settings_backup_restored_with_creds
    VmStringKey.SETTINGS_BG_SYNC_DISABLED_TOAST -> R.string.settings_bg_sync_disabled_toast
    VmStringKey.SETTINGS_BG_SYNC_ENABLED_TOAST -> R.string.settings_bg_sync_enabled_toast
    VmStringKey.SETTINGS_BG_SYNC_EPG_DONE -> R.string.settings_bg_sync_epg_done
    VmStringKey.SETTINGS_BG_SYNC_EPG_RUNNING -> R.string.settings_bg_sync_epg_running
    VmStringKey.SETTINGS_DVR_SMB_ERR_INVALID_SHARE -> R.string.settings_dvr_smb_err_invalid_share
    VmStringKey.SETTINGS_DVR_SMB_ERR_INVALID_SUBDIR -> R.string.settings_dvr_smb_err_invalid_subdir
    VmStringKey.SETTINGS_DVR_SMB_ERR_NON_LAN -> R.string.settings_dvr_smb_err_non_lan
    VmStringKey.SETTINGS_DVR_SMB_SAVE_FAILED -> R.string.settings_dvr_smb_save_failed
    VmStringKey.SETTINGS_EXTRA_EPG_DEFAULT_NAME -> R.string.settings_extra_epg_default_name
    VmStringKey.SETTINGS_SMB_SAVED_TOAST -> R.string.settings_smb_saved_toast
    VmStringKey.SETTINGS_STARTUP_CACHE_CLEARED -> R.string.settings_startup_cache_cleared
    VmStringKey.SMB_CONNECTED_ENCRYPTED -> R.string.smb_connected_encrypted
    VmStringKey.SMB_CONNECTED_LAN -> R.string.smb_connected_lan
    VmStringKey.SMB_ERR_ACCESS_DENIED -> R.string.smb_err_access_denied
    VmStringKey.SMB_ERR_AUTH_FAILED -> R.string.smb_err_auth_failed
    VmStringKey.SMB_ERR_ENCRYPTION_REQUIRED -> R.string.smb_err_encryption_required
    VmStringKey.SMB_ERR_GENERIC -> R.string.smb_err_generic
    VmStringKey.SMB_ERR_HOST_UNRESOLVED -> R.string.smb_err_host_unresolved
    VmStringKey.SMB_ERR_SHARE_NOT_FOUND -> R.string.smb_err_share_not_found
    VmStringKey.SMB_ERR_TIMEOUT -> R.string.smb_err_timeout
    VmStringKey.SMB_ERR_UNREACHABLE -> R.string.smb_err_unreachable
    VmStringKey.SOURCE_DISPATCHARR_DVR_ERR_AUTH -> R.string.source_dispatcharr_dvr_err_auth
    VmStringKey.SOURCE_DISPATCHARR_DVR_ERR_UNREACHABLE -> R.string.source_dispatcharr_dvr_err_unreachable
    VmStringKey.SOURCE_GROUPS_FILTER_CLEARED -> R.string.source_groups_filter_cleared
    VmStringKey.SOURCE_LAN_SAVED_SYNC -> R.string.source_lan_saved_sync
    VmStringKey.SPORTS_MULTIVIEW_FULL -> R.string.sports_multiview_full
    VmStringKey.TV_CLONE_ERR_EMPTY -> R.string.tv_clone_err_empty
    VmStringKey.TV_CLONE_ERR_FAILED -> R.string.tv_clone_err_failed
    VmStringKey.TV_CLONE_ERR_FINGERPRINT -> R.string.tv_clone_err_fingerprint
    VmStringKey.TV_CLONE_ERR_HOST -> R.string.tv_clone_err_host
    VmStringKey.TV_CLONE_ERR_MISMATCH -> R.string.tv_clone_err_mismatch
    VmStringKey.TV_CLONE_ERR_NETWORK -> R.string.tv_clone_err_network
    VmStringKey.TV_CLONE_ERR_PIN -> R.string.tv_clone_err_pin
    VmStringKey.TV_CLONE_ERR_PORT -> R.string.tv_clone_err_port
    VmStringKey.TV_CLONE_ERR_TOO_LARGE -> R.string.tv_clone_err_too_large
    VmStringKey.VOD_ERR_LOAD_FAILED -> R.string.vod_err_load_failed
}

@PluralsRes
fun VmPluralKey.toAndroidRes(): Int = when (this) {
    VmPluralKey.CHANNELS -> R.plurals.channels
    VmPluralKey.COMMON_SYNCED_CHANNELS -> R.plurals.common_synced_channels
    VmPluralKey.COMMON_SYNCED_LIVE_CHANNELS -> R.plurals.common_synced_live_channels
    VmPluralKey.FAVORITES -> R.plurals.favorites
    VmPluralKey.MULTIVIEW_LAYOUT_SUPPORTS_TILES -> R.plurals.multiview_layout_supports_tiles
    VmPluralKey.MULTIVIEW_LIMITED_TILES_NOTICE -> R.plurals.multiview_limited_tiles_notice
    VmPluralKey.RECORDINGS_NAS_SYNC_MERGED_PLURAL -> R.plurals.recordings_nas_sync_merged_plural
    VmPluralKey.SETTINGS_BACKUP_RESTORED_SANITIZED -> R.plurals.settings_backup_restored_sanitized
    VmPluralKey.SOURCE_GROUPS_FILTER_SAVED_PLURAL -> R.plurals.source_groups_filter_saved_plural
    VmPluralKey.SOURCES -> R.plurals.sources
}

/** Production [Strings]: resolves typed KMP keys against the in-app language via [AppLocaleContext]. */
class AndroidStrings(private val app: Application) : Strings {
    private fun localizedCtx(): Context = AppLocaleContext.wrap(app)

    override fun str(key: VmStringKey, vararg args: Any): String {
        val id = key.toAndroidRes()
        return if (args.isEmpty()) localizedCtx().getString(id) else localizedCtx().getString(id, *args)
    }

    override fun quantity(key: VmPluralKey, count: Int, vararg args: Any): String {
        val id = key.toAndroidRes()
        return if (args.isEmpty()) localizedCtx().resources.getQuantityString(id, count, count)
        else localizedCtx().resources.getQuantityString(id, count, *args)
    }
}
