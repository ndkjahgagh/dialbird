package com.dialbird.app.i18n

import androidx.compose.runtime.Composable
import com.dialbird.app.NavSection
import com.dialbird.app.SportsSubTab
import com.dialbird.app.data.config.RemoteKeyAction
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.jellyfin.MediaSegmentType
import com.dialbird.app.player.AbrPolicy
import com.dialbird.app.player.AfrMode
import com.dialbird.app.player.AfrScope
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.LiveBufferProfile
import com.dialbird.app.player.PlaybackEnginePreference
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDetailCodes
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.GameFeedOption
import com.dialbird.app.sports.GameScorecardPolicy
import com.dialbird.app.sports.GameStatusCategory
import com.dialbird.app.sports.PrimaryActionKind
import com.dialbird.app.ui.theme.AppThemeMode
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import java.util.Locale
import java.util.TimeZone

object DialbirdStringMappers {

    private val LIVE_PREFIX_RE = Regex("""^\s*LIVE\s*[·•-]?\s*""", RegexOption.IGNORE_CASE)
    private val ESPN_HALFTIME_RE = Regex("""\bHalftime\b""", RegexOption.IGNORE_CASE)
    private val ESPN_END_OF_RE = Regex("""\bEnd of\b""", RegexOption.IGNORE_CASE)
    private val ESPN_DELAYED_RE = Regex("""\bDelayed\b""", RegexOption.IGNORE_CASE)
    private val ESPN_FINAL_OT_RE = Regex("""\bFinal/(\d*OT)\b""", RegexOption.IGNORE_CASE)
    private val ESPN_FINAL_RE = Regex("""\bFinal\b""", RegexOption.IGNORE_CASE)
    private val ESPN_OT_RE = Regex("""\b(\d*)OT\b""")
    private val ESPN_QUARTER_RE = Regex("""\bQ([1-4])\b""")
    private val ESPN_TOP_RE = Regex("""\bTop\b""")
    private val ESPN_BOT_RE = Regex("""\bBot(?:tom)?\b""", RegexOption.IGNORE_CASE)
    private val ESPN_SEGMENT_RE = Regex("""\b(\d+)(?:st|nd|rd|th)?\s+(period|half|inning)\b""", RegexOption.IGNORE_CASE)
    private val ESPN_INNING_RE = Regex("""\b(Top|Bot(?:tom)?|Mid)\s+(\d+)(?:st|nd|rd|th)\b""", RegexOption.IGNORE_CASE)
    private val ALT_SUFFIX_RE = Regex("""(?:\s*•\s*Alt)+$""", RegexOption.IGNORE_CASE)
    private val ESPN_MID_RE = Regex("""\bMid\b""")

    /**
     * Maps canonical bucket names to string resources directly so Frame 1 UI rendering
     * never triggers [com.dialbird.app.data.mapping.SmartChannelMapper]'s heavy `<clinit>`.
     */
    enum class BucketLabel { SPORTS, LOCAL_NEWS, REGIONAL_TV, LIVE_EVENTS, NEWS, MOVIES, ENTERTAINMENT, KIDS, MUSIC, DOCUMENTARY, LIFESTYLE, INTERNATIONAL, OTHER, LIVE_TV }

    fun bucketLabel(canonicalBucket: String): BucketLabel? = when (canonicalBucket.trim().lowercase(Locale.ROOT)) {
        "us sports", "sports" -> BucketLabel.SPORTS
        "local tv", "us local tv", "local news" -> BucketLabel.LOCAL_NEWS
        "regional tv" -> BucketLabel.REGIONAL_TV
        "live events" -> BucketLabel.LIVE_EVENTS
        "us news", "news" -> BucketLabel.NEWS
        "us movies", "movies" -> BucketLabel.MOVIES
        "us entertainment", "entertainment" -> BucketLabel.ENTERTAINMENT
        "us kids", "kids" -> BucketLabel.KIDS
        "music" -> BucketLabel.MUSIC
        "us documentaries", "documentary", "documentaries" -> BucketLabel.DOCUMENTARY
        "lifestyle" -> BucketLabel.LIFESTYLE
        "international" -> BucketLabel.INTERNATIONAL
        "other", "uncategorized" -> BucketLabel.OTHER
        "live tv" -> BucketLabel.LIVE_TV
        else -> null
    }

    fun bucketLabelRes(canonicalBucket: String): StringResource? = bucketLabel(canonicalBucket)?.let(::bucketResource)

    internal fun bucketResource(label: BucketLabel): StringResource = when (label) {
        BucketLabel.SPORTS -> Res.string.bucket_sports
        BucketLabel.LOCAL_NEWS -> Res.string.bucket_local_news
        BucketLabel.REGIONAL_TV -> Res.string.bucket_regional_tv
        BucketLabel.LIVE_EVENTS -> Res.string.bucket_live_events
        BucketLabel.NEWS -> Res.string.bucket_news
        BucketLabel.MOVIES -> Res.string.bucket_movies
        BucketLabel.ENTERTAINMENT -> Res.string.bucket_entertainment
        BucketLabel.KIDS -> Res.string.bucket_kids
        BucketLabel.MUSIC -> Res.string.bucket_music
        BucketLabel.DOCUMENTARY -> Res.string.bucket_documentary
        BucketLabel.LIFESTYLE -> Res.string.bucket_lifestyle
        BucketLabel.INTERNATIONAL -> Res.string.bucket_international
        BucketLabel.OTHER -> Res.string.bucket_other
        BucketLabel.LIVE_TV -> Res.string.bucket_live_tv
    }

    @Composable
    fun localizedBucketLabel(canonicalBucket: String): String {
        val resId = bucketLabelRes(canonicalBucket) ?: return canonicalBucket
        return stringResource(resId)
    }

    fun regionLabelRes(region: String): StringResource? = when (region.trim().lowercase(Locale.US)) {
        "northeast" -> Res.string.onboarding_region_northeast
        "southeast" -> Res.string.onboarding_region_southeast
        "midwest" -> Res.string.onboarding_region_midwest
        "southwest" -> Res.string.onboarding_region_southwest
        "west coast" -> Res.string.onboarding_region_west_coast
        "mountain" -> Res.string.onboarding_region_mountain
        else -> null
    }

    @Composable
    fun localizedRegionLabel(region: String): String {
        val resId = regionLabelRes(region) ?: return region
        return stringResource(resId)
    }

    enum class LeagueLabel { NFL, CFB, NBA, NHL, MLB, NCAAB, COLLEGE_BASEBALL, UFC, GOLF, F1, EPL, MLS, UCL, PROVIDER }

    fun leagueLabel(leagueKey: String): LeagueLabel? = when (leagueKey.trim().lowercase(Locale.ROOT)) {
        "nfl" -> LeagueLabel.NFL
        "cfb", "ncaaf" -> LeagueLabel.CFB
        "nba" -> LeagueLabel.NBA
        "nhl" -> LeagueLabel.NHL
        "mlb" -> LeagueLabel.MLB
        "ncaab", "cbb", "ncaam" -> LeagueLabel.NCAAB
        "college-baseball" -> LeagueLabel.COLLEGE_BASEBALL
        "ufc", "mma" -> LeagueLabel.UFC
        "golf", "pga" -> LeagueLabel.GOLF
        "f1" -> LeagueLabel.F1
        "epl" -> LeagueLabel.EPL
        "mls" -> LeagueLabel.MLS
        "ucl" -> LeagueLabel.UCL
        "provider" -> LeagueLabel.PROVIDER
        else -> null
    }

    fun leagueLabelRes(leagueKey: String): StringResource? = when (leagueLabel(leagueKey)) {
        LeagueLabel.NFL -> Res.string.sports_league_nfl
        LeagueLabel.CFB -> Res.string.sports_league_cfb
        LeagueLabel.NBA -> Res.string.sports_league_nba
        LeagueLabel.NHL -> Res.string.sports_league_nhl
        LeagueLabel.MLB -> Res.string.sports_league_mlb
        LeagueLabel.NCAAB -> Res.string.sports_league_ncaab
        LeagueLabel.COLLEGE_BASEBALL -> Res.string.sports_league_college_baseball
        LeagueLabel.UFC -> Res.string.sports_league_ufc
        LeagueLabel.GOLF -> Res.string.sports_league_golf
        LeagueLabel.F1 -> Res.string.sports_league_f1
        LeagueLabel.EPL -> Res.string.sports_league_epl
        LeagueLabel.MLS -> Res.string.sports_league_mls
        LeagueLabel.UCL -> Res.string.sports_league_ucl
        LeagueLabel.PROVIDER -> Res.string.sports_league_provider
        null -> null
    }

    @Composable
    fun localizedLeagueLabel(leagueKey: String, fallback: String): String {
        val resId = leagueLabelRes(leagueKey) ?: return fallback
        return stringResource(resId)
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
        quarterPrefix: String = "Q",
        quarterFormat: String = "$quarterPrefix%1\$s",
        otFormat: String = "%1\$s$otLabel",
        periodFormat: String? = null,
        halfFormat: String? = null,
        inningFormat: String? = null,
    ): String {
        if (raw.isBlank()) return ""
        fun formatQuarter(num: String): String = quarterFormat.replace("%1\$s", num)
        fun formatOt(num: String): String = if (num.isEmpty()) otLabel else otFormat.replace("%1\$s", num)
        var s = raw.replace("•", "·").trim()
        s = ESPN_SEGMENT_RE.replace(s) { match ->
            val format = when (match.groupValues[2].lowercase(Locale.ROOT)) {
                "period" -> periodFormat
                "half" -> halfFormat
                else -> inningFormat
            }
            format?.replace("%1\$s", match.groupValues[1]) ?: match.value
        }
        if (inningFormat != null) {
            s = ESPN_INNING_RE.replace(s) { match ->
                match.groupValues[1] + " " + inningFormat.replace("%1\$s", match.groupValues[2])
            }
        }
        s = ESPN_HALFTIME_RE.replace(s, Regex.escapeReplacement(halftimeLabel))
        s = ESPN_END_OF_RE.replace(s, Regex.escapeReplacement(endOfLabel))
        s = ESPN_DELAYED_RE.replace(s, Regex.escapeReplacement(delayedLabel))
        s = ESPN_FINAL_OT_RE.replace(s) { m ->
            val otNum = m.groupValues[1].uppercase(Locale.US).removeSuffix("OT")
            "$finalLabel/${formatOt(otNum)}"
        }
        s = ESPN_FINAL_RE.replace(s, Regex.escapeReplacement(finalLabel))
        s = ESPN_OT_RE.replace(s) { m -> formatOt(m.groupValues[1]) }
        s = ESPN_QUARTER_RE.replace(s) { m -> formatQuarter(m.groupValues[1]) }
        s = ESPN_TOP_RE.replace(s, Regex.escapeReplacement(topLabel))
        s = ESPN_BOT_RE.replace(s, Regex.escapeReplacement(botLabel))
        s = ESPN_MID_RE.replace(s, Regex.escapeReplacement(midLabel))
        return s
    }

    @Composable
    fun localizedEspnStatusDetail(raw: String): String = translateEspnStatusTokens(
        raw = raw,
        halftimeLabel = stringResource(Res.string.sports_espn_halftime),
        endOfLabel = stringResource(Res.string.sports_espn_end_of),
        finalLabel = stringResource(Res.string.sports_status_final),
        otLabel = stringResource(Res.string.sports_espn_ot),
        delayedLabel = stringResource(Res.string.sports_espn_delayed),
        topLabel = stringResource(Res.string.sports_espn_top),
        botLabel = stringResource(Res.string.sports_espn_bot),
        midLabel = stringResource(Res.string.sports_espn_mid),
        periodFormat = stringResource(Res.string.sports_espn_period_fmt),
        halfFormat = stringResource(Res.string.sports_espn_half_fmt),
        inningFormat = stringResource(Res.string.sports_espn_inning_fmt),
        quarterFormat = stringResource(Res.string.sports_espn_quarter_fmt),
        otFormat = stringResource(Res.string.sports_espn_ot_fmt),
    )

    fun primaryActionLabelRes(kind: PrimaryActionKind): StringResource = when (kind) {
        PrimaryActionKind.WATCH_LIVE -> Res.string.guide_watch_live
        PrimaryActionKind.WATCH_REPLAY -> Res.string.sports_action_watch_replay
        PrimaryActionKind.TUNE_PREGAME -> Res.string.sports_action_open_channel
        PrimaryActionKind.VIEW_BROADCASTS -> Res.string.sports_action_broadcasts
        PrimaryActionKind.SET_REMINDER -> Res.string.sports_action_set_reminder
        PrimaryActionKind.REMOVE_REMINDER -> Res.string.sports_action_remove_reminder
        PrimaryActionKind.NONE -> Res.string.sports_action_no_broadcast
    }

    @Composable
    fun localizedSportDisambiguationLabel(raw: String): String {
        val sep = " · "
        val idx = raw.lastIndexOf(sep)
        val sportPart = if (idx >= 0) raw.substring(idx + sep.length) else raw
        val resId = when (sportPart.trim().lowercase(Locale.US)) {
            "football" -> Res.string.sports_sport_football
            "men's basketball" -> Res.string.sports_sport_mens_basketball
            "women's basketball" -> Res.string.sports_sport_womens_basketball
            "basketball" -> Res.string.sports_sport_basketball
            "baseball" -> Res.string.sports_sport_baseball
            "hockey" -> Res.string.sports_sport_hockey
            "sports" -> Res.string.bucket_sports
            else -> null
        } ?: return raw
        val translatedSport = stringResource(resId)
        return if (idx >= 0) "${raw.substring(0, idx)}$sep$translatedSport" else translatedSport
    }

    internal fun feedBadgeBase(raw: String): String = raw.replace(ALT_SUFFIX_RE, "").trim()

    @Composable
    fun localizedFeedBadgeLabel(feed: GameFeedOption): String {
        val raw = feed.badge.trim()
        if (raw.isEmpty()) return stringResource(Res.string.sports_broadcast_fallback)
        val base = feedBadgeBase(raw)
        val isAlt = base != raw
        val baseRes = when (base.lowercase(Locale.US)) {
            "verified epg" -> Res.string.sports_badge_verified_epg
            "home market (inferred)" -> Res.string.sports_badge_home_market
            "network suggestion" -> Res.string.sports_badge_network_suggestion
            "provider event" -> Res.string.sports_badge_provider_event
            "team feed" -> Res.string.sports_badge_team_feed
            "uk/ca sports backup" -> Res.string.sports_badge_uk_ca_backup
            "alternate feed" -> Res.string.sports_badge_alternate_feed
            else -> null
        }
        val baseLabel = if (baseRes != null) stringResource(baseRes) else base
        return if (isAlt) stringResource(Res.string.sports_badge_alt_suffix, baseLabel) else baseLabel
    }

    internal fun scheduledGameLabel(
        startSec: Long, includeDate: Boolean, timeZone: TimeZone, use24Hour: Boolean, locale: Locale,
    ): String {
        val epochMs = startSec * 1_000L
        val zone = timeZone.toZoneId()
        val time = LocaleFormatters.formatTimeWithZone(epochMs, zone, use24Hour, locale)
        val label = if (includeDate) LocaleFormatters.formatDayDate(epochMs, zone, locale) + " · " + time else time
        return LocaleFormatters.bidiWrap(label, DialbirdLocales.isRtlLocale(locale))
    }

    @Composable
    fun localizedGameTopStatus(
        game: GameEventItem,
        includeDateForScheduled: Boolean,
        timeZone: TimeZone,
        use24Hour: Boolean,
        locale: Locale,
    ): String = when (GameScorecardPolicy.classifyGameStatus(game)) {
        GameStatusCategory.POSTPONED -> stringResource(Res.string.sports_status_postponed)
        GameStatusCategory.CANCELED -> stringResource(Res.string.sports_status_canceled)
        GameStatusCategory.LIVE -> {
            val cleaned = game.statusDetail
                .replace("•", "·")
                .replace(LIVE_PREFIX_RE, "")
                .trim()
            val translated = localizedEspnStatusDetail(cleaned)
            if (translated.isNotEmpty()) {
                stringResource(Res.string.sports_status_live_detail, translated)
            } else {
                stringResource(Res.string.common_live)
            }
        }
        GameStatusCategory.FINAL -> {
            val det = game.statusDetail.replace("•", "·").trim()
            if (det.equals("Final", ignoreCase = true) || !det.startsWith("Final", ignoreCase = true)) {
                stringResource(Res.string.sports_status_final)
            } else {
                localizedEspnStatusDetail(det)
            }
        }
        GameStatusCategory.SCHEDULED -> {
            if (game.startTs > 0L) {
                scheduledGameLabel(game.startTs, includeDateForScheduled, timeZone, use24Hour, locale)
            } else {
                val det = game.statusDetail.replace("•", "·").trim()
                when {
                    det.isEmpty() -> stringResource(Res.string.sports_status_scheduled)
                    det.equals("Provider listing", ignoreCase = true) -> stringResource(Res.string.sports_status_provider_listing)
                    else -> localizedEspnStatusDetail(det)
                }
            }
        }
    }

    fun sourceTypeLabelRes(type: SourceType): StringResource = when (type) {
        SourceType.STALKER -> Res.string.source_type_stalker
        SourceType.XTREAM -> Res.string.source_type_xtream
        SourceType.M3U_PLAYLIST -> Res.string.source_type_m3u
        SourceType.HDHOMERUN -> Res.string.source_type_hdhomerun
        SourceType.DISPATCHARR -> Res.string.source_type_dispatcharr
        SourceType.JELLYFIN_LIVE -> Res.string.source_type_jellyfin_live
    }

    fun remoteKeyActionLabelRes(action: RemoteKeyAction): StringResource = when (action) {
        RemoteKeyAction.DEFAULT -> Res.string.common_default
        RemoteKeyAction.NONE -> Res.string.remote_action_disabled
        RemoteKeyAction.MINI_GUIDE -> Res.string.remote_action_mini_guide
        RemoteKeyAction.RECENTS -> Res.string.player_recent_channels
        RemoteKeyAction.AUDIO_CAPTIONS -> Res.string.remote_action_audio_captions
        RemoteKeyAction.AUDIO_TRACK -> Res.string.remote_action_audio_track
        RemoteKeyAction.SUBTITLE_TRACK -> Res.string.remote_action_subtitle_track
        RemoteKeyAction.START_OVER -> Res.string.player_start_over
        RemoteKeyAction.RECORD -> Res.string.player_record
        RemoteKeyAction.MULTI_VIEW -> Res.string.nav_multi_view
        RemoteKeyAction.STATS_FOR_NERDS -> Res.string.player_stats_for_nerds
        RemoteKeyAction.SLEEP_TIMER -> Res.string.player_sleep_timer
        RemoteKeyAction.ASPECT_RATIO -> Res.string.remote_action_aspect_ratio
        RemoteKeyAction.LAST_CHANNEL -> Res.string.remote_action_last_channel
        RemoteKeyAction.TV_GUIDE -> Res.string.nav_tv_guide
        RemoteKeyAction.ALTERNATE_FEEDS -> Res.string.remote_action_feeds
    }

    fun recordingStatusLabelRes(item: Recording): StringResource {
        if (RecordingDetailCodes.isAfterBoot(item)) return Res.string.recordings_status_waiting_resume
        return when (item.status) {
            Recording.SCHEDULED -> Res.string.recordings_status_scheduled
            Recording.ACTIVE -> Res.string.recordings_status_recording
            Recording.COMPLETE -> Res.string.recordings_status_saved
            Recording.PARTIAL -> Res.string.recordings_status_partial
            Recording.FAILED -> Res.string.recordings_status_failed
            Recording.SKIPPED -> Res.string.recordings_status_skipped
            Recording.DELETING -> Res.string.recordings_status_deleting
            else -> Res.string.recordings_status_failed
        }
    }

    @Composable
    fun localizedRecordingDetail(item: Recording): String = when (item.detailCode) {
        RecordingDetailCodes.AFTER_BOOT -> stringResource(Res.string.recordings_detail_after_boot)
        RecordingDetailCodes.STOPPED_BY_USER -> stringResource(Res.string.recordings_detail_stopped_by_user)
        RecordingDetailCodes.STORAGE_FALLBACK -> stringResource(Res.string.recordings_detail_storage_fallback)
        RecordingDetailCodes.STREAM_ERROR -> stringResource(Res.string.recordings_detail_stream_error)
        RecordingDetailCodes.NO_SPACE -> stringResource(Res.string.recordings_detail_no_space)
        RecordingDetailCodes.COMPLETED -> item.detail
        RecordingDetailCodes.PARTIAL -> stringResource(Res.string.recordings_detail_partial)
        RecordingDetailCodes.SCHEDULED, RecordingDetailCodes.ACTIVE -> item.detail
        RecordingDetailCodes.ANDROID_LIMIT -> stringResource(Res.string.recordings_detail_android_limit)
        RecordingDetailCodes.MISSED_WINDOW -> stringResource(Res.string.recordings_detail_missed_window)
        RecordingDetailCodes.INTERRUPTED -> stringResource(Res.string.recordings_detail_interrupted)
        RecordingDetailCodes.INTERRUPTED_RESUMED -> stringResource(Res.string.recordings_detail_interrupted_resumed)
        RecordingDetailCodes.SOURCE_DISABLED -> stringResource(Res.string.recordings_detail_source_disabled)
        RecordingDetailCodes.PROTECTED_STREAM -> stringResource(Res.string.recordings_detail_protected_stream)
        RecordingDetailCodes.FAILOVER_RECOVERED -> {
            val count = item.failoverCount.coerceAtLeast(1)
            pluralStringResource(Res.plurals.recordings_detail_failover_recovered_plural, count, count)
        }
        else -> item.detail
    }

    fun watchlistKindLabelRes(itemKind: String): StringResource? = when (itemKind.trim().lowercase(Locale.US)) {
        "movie", "iptv_movie", "jellyfin_movie" -> Res.string.watchlist_kind_movie
        "series", "show", "iptv_series", "jellyfin_series", "episode", "iptv_episode", "jellyfin_episode" ->
            Res.string.watchlist_kind_series
        "plex_movie" -> Res.string.watchlist_kind_plex_movie
        "plex_show", "plex_series", "plex_episode" -> Res.string.watchlist_kind_plex_show
        else -> null
    }

    @Composable
    fun localizedWatchlistKind(itemKind: String): String {
        val resId = watchlistKindLabelRes(itemKind) ?: return itemKind
        return stringResource(resId)
    }

    fun mediaSegmentTypeRes(type: MediaSegmentType): StringResource = when (type) {
        MediaSegmentType.OUTRO -> Res.string.player_segment_credits
        MediaSegmentType.RECAP -> Res.string.player_segment_recap
        MediaSegmentType.PREVIEW -> Res.string.player_segment_preview
        MediaSegmentType.COMMERCIAL -> Res.string.player_segment_commercial
        MediaSegmentType.INTRO, MediaSegmentType.UNKNOWN -> Res.string.player_segment_intro
    }
}

fun NavSection.titleRes(): StringResource = when (this) {
    NavSection.HOME -> Res.string.plex_tab_home
    NavSection.TV_GUIDE -> Res.string.nav_tv_guide
    NavSection.SPORTS -> Res.string.nav_events
    NavSection.FAVORITES -> Res.string.nav_favorites
    NavSection.ALL_CHANNELS -> Res.string.nav_all_channels
    NavSection.MULTI_VIEW -> Res.string.nav_multi_view
    NavSection.RECORDINGS -> Res.string.nav_recordings
    NavSection.VOD_LIBRARY -> Res.string.nav_on_demand
    NavSection.LOCAL_LIBRARY -> Res.string.nav_local_library
    NavSection.SETTINGS -> Res.string.nav_settings
}

fun NavSection.shortTitleRes(): StringResource = when (this) {
    NavSection.TV_GUIDE -> Res.string.nav_guide_short
    NavSection.ALL_CHANNELS -> Res.string.nav_channels_short
    NavSection.VOD_LIBRARY -> Res.string.nav_on_demand_short
    NavSection.LOCAL_LIBRARY -> Res.string.nav_local_library_short
    else -> titleRes()
}

fun SportsSubTab.labelRes(): StringResource = when (this) {
    SportsSubTab.MY_TEAMS -> Res.string.nav_sports_my_teams
    SportsSubTab.GAME_HUB -> Res.string.nav_sports_event_guide
    SportsSubTab.REPLAYS -> Res.string.nav_sports_game_replays
}

fun SportsSubTab.shortLabelRes(): StringResource = when (this) {
    SportsSubTab.REPLAYS -> Res.string.nav_sports_replays_short
    else -> labelRes()
}

fun AppThemeMode.labelRes(): StringResource = when (this) {
    AppThemeMode.LIGHT -> Res.string.re_ui_light
    AppThemeMode.DARK_OLED -> Res.string.re_ui_dark
    AppThemeMode.SYSTEM -> Res.string.theme_follow_system
    AppThemeMode.SCHEDULED -> Res.string.theme_scheduled
}

fun VideoAspectMode.labelRes(): StringResource = when (this) {
    VideoAspectMode.FIT -> Res.string.player_aspect_fit
    VideoAspectMode.FILL -> Res.string.player_aspect_fill
    VideoAspectMode.RATIO_16_9 -> Res.string.player_aspect_16_9
    VideoAspectMode.RATIO_4_3 -> Res.string.player_aspect_4_3
}

fun LiveBufferProfile.labelRes(): StringResource = when (this) {
    LiveBufferProfile.FAST_ZAP -> Res.string.player_buffer_fast_zap
    LiveBufferProfile.NORMAL -> Res.string.player_buffer_normal
    LiveBufferProfile.LARGE -> Res.string.player_buffer_large
    LiveBufferProfile.EXTRA_LARGE -> Res.string.player_buffer_extra_large
}

fun AfrMode.labelRes(): StringResource = when (this) {
    AfrMode.OFF -> Res.string.common_off
    AfrMode.SEAMLESS_ONLY -> Res.string.player_afr_seamless_only
    AfrMode.ALWAYS_MATCH -> Res.string.player_afr_always_match
}

fun AfrScope.labelRes(): StringResource = when (this) {
    AfrScope.ALL -> Res.string.settings_afr_scope_all
    AfrScope.VOD_ONLY -> Res.string.settings_afr_scope_vod_only
    AfrScope.LIVE_ONLY -> Res.string.settings_afr_scope_live_only
}

fun AudioOutputMode.labelRes(): StringResource = when (this) {
    AudioOutputMode.AUTO -> Res.string.player_audio_auto
    AudioOutputMode.HDMI_PASSTHROUGH -> Res.string.player_audio_hdmi_passthrough
    AudioOutputMode.SOFTWARE_PCM -> Res.string.player_audio_software_pcm
}

fun VideoDecoderMode.labelRes(): StringResource = when (this) {
    VideoDecoderMode.HARDWARE -> Res.string.player_decoder_hardware
    VideoDecoderMode.SOFTWARE -> Res.string.player_decoder_software
}

fun AbrPolicy.labelRes(): StringResource = when (this) {
    AbrPolicy.AUTO_ABR -> Res.string.player_abr_auto
    AbrPolicy.FORCE_MAX -> Res.string.player_abr_force_max
}

fun BroadcastLoudnessMode.labelRes(): StringResource = when (this) {
    BroadcastLoudnessMode.OFF -> Res.string.common_off
    BroadcastLoudnessMode.STANDARD -> Res.string.player_loudness_standard
    BroadcastLoudnessMode.SPEECH -> Res.string.player_loudness_speech
    BroadcastLoudnessMode.NIGHT -> Res.string.player_loudness_night
}

fun PlaybackEnginePreference.labelRes(): StringResource = when (this) {
    PlaybackEnginePreference.AUTO -> Res.string.common_auto
    PlaybackEnginePreference.PRIMARY -> Res.string.player_engine_primary
    PlaybackEnginePreference.COMPATIBILITY -> Res.string.player_engine_compatibility
}
