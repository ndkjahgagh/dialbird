package com.dialbird.app.i18n

import android.content.Context
import androidx.annotation.StringRes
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
