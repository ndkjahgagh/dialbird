package com.dialbird.app.i18n

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.dialbird.app.R
import com.dialbird.app.data.config.RemoteKeyAction
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDetailCodes
import com.dialbird.app.recording.RecordingScheduler
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.GameFeedOption
import com.dialbird.app.sports.GameScorecardPolicy
import com.dialbird.app.sports.GameStatusCategory
import com.dialbird.app.sports.PrimaryActionKind
import java.util.Locale
import java.util.TimeZone

object DialbirdStringMappers {

    @StringRes
    fun bucketLabelRes(canonicalBucket: String): Int? = when (SmartChannelMapper.bucketResKey(canonicalBucket)) {
        "sports" -> R.string.bucket_sports
        "local_news" -> R.string.bucket_local_news
        "regional_tv" -> R.string.bucket_regional_tv
        "live_events" -> R.string.bucket_live_events
        "news" -> R.string.bucket_news
        "movies" -> R.string.bucket_movies
        "entertainment" -> R.string.bucket_entertainment
        "kids" -> R.string.bucket_kids
        "music" -> R.string.bucket_music
        "documentary" -> R.string.bucket_documentary
        "lifestyle" -> R.string.bucket_lifestyle
        "international" -> R.string.bucket_international
        "other" -> R.string.bucket_other
        "live_tv" -> R.string.bucket_live_tv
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
                .replace(Regex("""^\s*LIVE\s*[·•-]?\s*""", RegexOption.IGNORE_CASE), "")
                .trim()
            if (cleaned.isNotEmpty()) {
                stringResource(R.string.sports_status_live_detail, cleaned)
            } else {
                stringResource(R.string.common_live)
            }
        }
        GameStatusCategory.FINAL -> {
            val det = game.statusDetail.replace("•", "·").trim()
            if (det.equals("Final", ignoreCase = true) || !det.startsWith("Final", ignoreCase = true)) {
                stringResource(R.string.sports_status_final)
            } else {
                val suffix = det.removePrefix("Final").removePrefix("FINAL").removePrefix("final").trim()
                if (suffix.isEmpty()) stringResource(R.string.sports_status_final)
                else "${stringResource(R.string.sports_status_final)} $suffix"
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
                    else -> det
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
    }

    @StringRes
    fun remoteKeyActionLabelRes(action: RemoteKeyAction): Int = when (action) {
        RemoteKeyAction.DEFAULT -> R.string.remote_action_default
        RemoteKeyAction.NONE -> R.string.remote_action_disabled
        RemoteKeyAction.MINI_GUIDE -> R.string.remote_action_mini_guide
        RemoteKeyAction.RECENTS -> R.string.remote_action_recents
        RemoteKeyAction.AUDIO_CAPTIONS -> R.string.remote_action_audio_captions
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
