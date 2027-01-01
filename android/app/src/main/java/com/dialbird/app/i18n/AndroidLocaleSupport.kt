package com.dialbird.app.i18n

import android.app.Application
import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import android.os.LocaleList
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.edit
import com.dialbird.app.R
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.VmPluralKey
import com.dialbird.app.vm.core.VmStringKey
import java.lang.ref.WeakReference
import java.util.Locale

fun DialbirdLocales.activeLocale(context: Context): Locale {
    AppLocaleContext.resolveOverrideLocale(context)?.let { return it }
    if (AppLocaleContext.pendingTag(context) == "") {
        val system = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.getSystemService(LocaleManager::class.java)?.systemLocales?.get(0)
            } else Resources.getSystem().configuration.locales[0]
        }.getOrNull()
        if (system != null) return resourceLocale(system)
    }
    val configLocale = runCatching {
        val locales = context.resources.configuration.locales
        if (!locales.isEmpty) locales[0] else null
    }.getOrNull()
    return resourceLocale(configLocale ?: Locale.getDefault())
}

object AppLocaleContext {
    const val PREFS_NAME = "dialbird_prefs"
    const val PREF_APP_LANGUAGE_TAG = "app_language_tag"

    private data class CachedOverrideLocale(
        val configLocalesTag: String,
        val storedTag: String,
        val overrideLocale: Locale?,
    )

    private data class CachedWrappedContext(
        val localeTag: String,
        val baseConfig: Configuration,
        val wrappedContext: WeakReference<Context>,
    )

    @Volatile
    private var cachedOverrideLocale: CachedOverrideLocale? = null

    @Volatile
    private var cachedAppWrapped: CachedWrappedContext? = null

    fun invalidateCache() {
        cachedOverrideLocale = null
        cachedAppWrapped = null
    }

    fun readStoredTag(context: Context): String {
        val raw = runCatching {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(PREF_APP_LANGUAGE_TAG, "")
        }.getOrNull().orEmpty()
        return DialbirdLocales.normalizeTag(raw)
    }

    private const val PLATFORM_LOCALE_MIGRATED = "platform_locale_migrated"

    // Only the host's write/apply transaction is pending. Ordinary preference writes never
    // establish an application override or leak it into another context.
    private data class Selection(val owner: Application, val tag: String)
    @Volatile private var selection: Selection? = null

    internal fun pendingTag(context: Context): String? {
        val pending = selection ?: return null
        return pending.tag.takeIf { context === pending.owner || context.applicationContext === pending.owner }
    }

    @Synchronized
    internal fun beginSelection(app: Application, normalizedTag: String) {
        selection = Selection(app, normalizedTag)
        writeStoredTag(app, normalizedTag)
    }

    @Synchronized
    internal fun finishSelection(app: Application, normalizedTag: String) {
        if (selection?.owner === app && selection?.tag == normalizedTag) selection = null
        invalidateCache()
    }

    internal fun choosePlatformTag(platform: String?, stored: String, migrated: Boolean, pending: String? = null): String? =
        when {
            pending != null -> pending
            platform == null -> null // Service unavailable. Use the compatibility path.
            platform.isEmpty() && !migrated -> stored
            else -> platform
        }

    internal fun platformTag(context: Context, migrate: Boolean = false): String? {
        pendingTag(context)?.let { return it }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
        return runCatching {
            val manager = context.getSystemService(LocaleManager::class.java) ?: return null
            val locales = manager.applicationLocales
            val platform = if (locales.isEmpty) "" else DialbirdLocales.normalizeTag(locales[0].toLanguageTag())
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val migrated = prefs.getBoolean(PLATFORM_LOCALE_MIGRATED, false)
            val stored = readStoredTag(context)
            val tag = choosePlatformTag(platform, stored, migrated, pendingTag(context)) ?: return null
            if (migrate && tag != platform) manager.applicationLocales = LocaleList.forLanguageTags(tag)
            // Read-only lookups must never mirror stale platform data over an in-app choice.
            if (migrate && (!migrated || stored != tag)) {
                prefs.edit {
                    putBoolean(PLATFORM_LOCALE_MIGRATED, true)
                    putString(PREF_APP_LANGUAGE_TAG, tag)
                }
                invalidateCache()
            }
            tag
        }.getOrNull()
    }

    @Synchronized
    fun writeStoredTag(context: Context, rawTag: String): String {
        val normalized = DialbirdLocales.normalizeTag(rawTag)
        runCatching {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit { putString(PREF_APP_LANGUAGE_TAG, normalized) }
        }
        invalidateCache()
        return normalized
    }

    fun wrap(context: Context): Context {
        val baseResConfig = context.resources.configuration
        val targetLocale = DialbirdLocales.activeLocale(context)
        if (baseResConfig.locales[0] == targetLocale) return context
        val localeTag = targetLocale.toLanguageTag()
        if (context is Application) {
            val cached = cachedAppWrapped
            if (cached != null && cached.localeTag == localeTag && cached.baseConfig == baseResConfig) {
                cached.wrappedContext.get()?.let { return it }
            }
        }
        val config = Configuration(baseResConfig)
        config.setLocales(LocaleList(targetLocale))
        config.setLayoutDirection(targetLocale)
        val wrapped = context.createConfigurationContext(config)
        if (context is Application) {
            cachedAppWrapped = CachedWrappedContext(
                localeTag = localeTag,
                baseConfig = Configuration(baseResConfig),
                wrappedContext = WeakReference(wrapped),
            )
        }
        return wrapped
    }

    internal fun resolveOverrideLocale(context: Context): Locale? {
        pendingTag(context)?.let { pending ->
            return pending.takeIf { it.isNotEmpty() }?.let(Locale::forLanguageTag)
        }
        val appOrSelf = runCatching { context.applicationContext }.getOrNull() ?: context
        val configLocalesTag = runCatching {
            appOrSelf.resources?.configuration?.locales?.toLanguageTags().orEmpty()
        }.getOrDefault("")
        val storedTag = readStoredTag(context)
        val cached = cachedOverrideLocale
        if (cached != null && cached.configLocalesTag == configLocalesTag && cached.storedTag == storedTag) {
            return cached.overrideLocale
        }
        val platformTag = platformTag(context)
        val platformLocale = platformTag?.takeIf { it.isNotEmpty() }?.let(Locale::forLanguageTag)
        val appCompatLocale = runCatching {
            val locales = AppCompatDelegate.getApplicationLocales()
            if (!locales.isEmpty) locales[0] else null
        }.getOrNull()
        val resolved = if (platformTag == "") null else resolveEffectiveOverrideLocale(
            platformLocale = platformLocale,
            appCompatLocale = appCompatLocale,
            storedTag = storedTag,
        )
        cachedOverrideLocale = CachedOverrideLocale(
            configLocalesTag = configLocalesTag,
            storedTag = storedTag,
            overrideLocale = resolved,
        )
        return resolved
    }

    internal fun resolveEffectiveOverrideLocale(
        platformLocale: Locale?,
        appCompatLocale: Locale?,
        storedTag: String,
    ): Locale? {
        if (platformLocale != null) return platformLocale
        if (appCompatLocale != null) return DialbirdLocales.resourceLocale(appCompatLocale)
        val cleanTag = DialbirdLocales.normalizeTag(storedTag)
        return if (cleanTag.isNotEmpty()) Locale.forLanguageTag(cleanTag) else null
    }
}

object AndroidLocaleStrings {
    @StringRes
    private fun bucketLabelRes(canonicalBucket: String): Int? = when (DialbirdStringMappers.bucketLabel(canonicalBucket)) {
        DialbirdStringMappers.BucketLabel.SPORTS -> R.string.bucket_sports
        DialbirdStringMappers.BucketLabel.LOCAL_NEWS -> R.string.bucket_local_news
        DialbirdStringMappers.BucketLabel.REGIONAL_TV -> R.string.bucket_regional_tv
        DialbirdStringMappers.BucketLabel.LIVE_EVENTS -> R.string.bucket_live_events
        DialbirdStringMappers.BucketLabel.NEWS -> R.string.bucket_news
        DialbirdStringMappers.BucketLabel.MOVIES -> R.string.bucket_movies
        DialbirdStringMappers.BucketLabel.ENTERTAINMENT -> R.string.bucket_entertainment
        DialbirdStringMappers.BucketLabel.KIDS -> R.string.bucket_kids
        DialbirdStringMappers.BucketLabel.MUSIC -> R.string.bucket_music
        DialbirdStringMappers.BucketLabel.DOCUMENTARY -> R.string.bucket_documentary
        DialbirdStringMappers.BucketLabel.LIFESTYLE -> R.string.bucket_lifestyle
        DialbirdStringMappers.BucketLabel.INTERNATIONAL -> R.string.bucket_international
        DialbirdStringMappers.BucketLabel.OTHER -> R.string.bucket_other
        DialbirdStringMappers.BucketLabel.LIVE_TV -> R.string.bucket_live_tv
        null -> null
    }

    fun bucketDisplayLabel(context: Context, canonicalBucket: String): String {
        val resId = bucketLabelRes(canonicalBucket) ?: return canonicalBucket
        return AppLocaleContext.wrap(context).getString(resId)
    }

    @StringRes
    private fun leagueLabelRes(leagueKey: String): Int? = when (DialbirdStringMappers.leagueLabel(leagueKey)) {
        DialbirdStringMappers.LeagueLabel.NFL -> R.string.sports_league_nfl
        DialbirdStringMappers.LeagueLabel.CFB -> R.string.sports_league_cfb
        DialbirdStringMappers.LeagueLabel.NBA -> R.string.sports_league_nba
        DialbirdStringMappers.LeagueLabel.NHL -> R.string.sports_league_nhl
        DialbirdStringMappers.LeagueLabel.MLB -> R.string.sports_league_mlb
        DialbirdStringMappers.LeagueLabel.NCAAB -> R.string.sports_league_ncaab
        DialbirdStringMappers.LeagueLabel.COLLEGE_BASEBALL -> R.string.sports_league_college_baseball
        DialbirdStringMappers.LeagueLabel.UFC -> R.string.sports_league_ufc
        DialbirdStringMappers.LeagueLabel.GOLF -> R.string.sports_league_golf
        DialbirdStringMappers.LeagueLabel.F1 -> R.string.sports_league_f1
        DialbirdStringMappers.LeagueLabel.EPL -> R.string.sports_league_epl
        DialbirdStringMappers.LeagueLabel.MLS -> R.string.sports_league_mls
        DialbirdStringMappers.LeagueLabel.UCL -> R.string.sports_league_ucl
        DialbirdStringMappers.LeagueLabel.PROVIDER -> R.string.sports_league_provider
        null -> null
    }

    fun leagueDisplayLabel(context: Context, leagueKey: String, fallback: String): String {
        val resId = leagueLabelRes(leagueKey) ?: return fallback
        return AppLocaleContext.wrap(context).getString(resId)
    }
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
    VmStringKey.DVR_MY_TEAMS_NONE_ENABLED -> R.string.dvr_my_teams_none_enabled
    VmStringKey.ERR_ARCHIVE_UNAVAILABLE -> R.string.err_archive_unavailable
    VmStringKey.ERR_ASPECT_RATIO_SET -> R.string.err_aspect_ratio_set
    VmStringKey.ERR_AUDIO_TRACK_SET -> R.string.err_audio_track_set
    VmStringKey.ERR_BACKUP_ID_COLLISION -> R.string.err_backup_id_collision
    VmStringKey.ERR_BACKUP_PARTIAL_RESTORE -> R.string.err_backup_partial_restore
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
    VmStringKey.ERR_DATABASE_INTEGRITY_WARNING -> R.string.err_database_integrity_warning
    VmStringKey.ERR_DATABASE_UNAVAILABLE -> R.string.err_database_unavailable
    VmStringKey.ERR_CATCHUP_PROBE_FAILED -> R.string.err_catchup_probe_failed
    VmStringKey.ERR_CHANNEL_DIAGNOSTICS_NO_SAMPLES -> R.string.err_channel_diagnostics_no_samples
    VmStringKey.ERR_DVR_MODULE_DISABLED -> R.string.err_dvr_module_disabled
    VmStringKey.ERR_CHANNEL_AUDIO_OFFSET_GLOBAL -> R.string.err_channel_audio_offset_global
    VmStringKey.ERR_CHANNEL_AUDIO_OFFSET_MS -> R.string.err_channel_audio_offset_ms
    VmStringKey.ERR_CHANNEL_AUDIO_SET -> R.string.err_channel_audio_set
    VmStringKey.ERR_CHANNEL_COULD_NOT_PLAY -> R.string.err_channel_could_not_play
    VmStringKey.ERR_JELLYFIN_OPEN_CHANNEL -> R.string.err_jellyfin_open_channel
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
    VmStringKey.ERR_DRM_UNSUPPORTED -> R.string.err_drm_unsupported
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
    VmStringKey.ERR_MODULE_DISABLED -> R.string.err_module_disabled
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
    VmStringKey.ERR_OFFLINE_DIR_UNAVAILABLE -> R.string.err_offline_dir_unavailable
    VmStringKey.ERR_OFFLINE_DOWNLOAD_NOT_READY -> R.string.err_offline_download_not_ready
    VmStringKey.ERR_OFFLINE_DOWNLOAD_UNAVAILABLE_PROFILE -> R.string.err_offline_download_unavailable_profile
    VmStringKey.ERR_PREV_STREAM_CLOSING -> R.string.err_prev_stream_closing
    VmStringKey.ERR_PLAYER_ENGINE_UNAVAILABLE -> R.string.err_player_engine_unavailable
    VmStringKey.ERR_PROGRAM_OUTSIDE_CATCHUP -> R.string.err_program_outside_catchup
    VmStringKey.ERR_PROVIDER_HTTPS_STREAM -> R.string.err_provider_https_stream
    VmStringKey.ERR_STREAM_TARGET_BLOCKED -> R.string.err_stream_target_blocked
    VmStringKey.ERR_RATE_LIMIT_RETRYING -> R.string.err_rate_limit_retrying
    VmStringKey.ERR_RECORDING_HANDOFF -> R.string.err_recording_handoff
    VmStringKey.ERR_RECORDING_JELLYFIN_LIVE -> R.string.err_recording_jellyfin_live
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
    VmStringKey.ERR_VOD_DOWNLOADS_PARENTAL -> R.string.err_vod_downloads_parental
    VmStringKey.ERR_VOD_PLAYBACK_PARENTAL -> R.string.err_vod_playback_parental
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
    VmStringKey.MODULES_AT_LEAST_ONE_REQUIRED -> R.string.modules_at_least_one_required
    VmStringKey.MULTIVIEW_DEFAULT_PRESET_NAME -> R.string.multiview_default_preset_name
    VmStringKey.OFFLINE_SUBTITLE_MISSING -> R.string.offline_subtitle_missing
    VmStringKey.OFFLINE_SUBTITLES_MISSING -> R.string.offline_subtitles_missing
    VmStringKey.OFFLINE_SUBTITLE_TRACK -> R.string.offline_subtitle_track
    VmStringKey.OFFLINE_SUBTITLE_FORCED -> R.string.offline_subtitle_forced
    VmStringKey.OFFLINE_SUBTITLE_SELECTED -> R.string.offline_subtitle_selected
    VmStringKey.OFFLINE_SUBTITLE_REQUIRED -> R.string.offline_subtitle_required
    VmStringKey.OFFLINE_SUBTITLE_NO_URL -> R.string.offline_subtitle_no_url
    VmStringKey.OFFLINE_SUBTITLE_BLOCKED -> R.string.offline_subtitle_blocked
    VmStringKey.OFFLINE_SUBTITLE_UNSUPPORTED -> R.string.offline_subtitle_unsupported
    VmStringKey.OFFLINE_SUBTITLE_INVALID -> R.string.offline_subtitle_invalid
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
    VmStringKey.PLEX_CONNECTED_TOAST -> R.string.plex_connected_toast
    VmStringKey.PLEX_DISCONNECTED_TOAST -> R.string.plex_disconnected_toast
    VmStringKey.PLEX_ENDPOINT_UNREACHABLE -> R.string.plex_endpoint_unreachable
    VmStringKey.PLEX_ERR_AUTH_FAILED -> R.string.plex_err_auth_failed
    VmStringKey.PLEX_ERR_DIRECT_STREAM_REJECTED -> R.string.plex_err_direct_stream_rejected
    VmStringKey.PLEX_ERR_HOME_SWITCH_FAILED -> R.string.plex_err_home_switch_failed
    VmStringKey.PLEX_ERR_NO_SERVER_FOUND -> R.string.plex_err_no_server_found
    VmStringKey.PLEX_ERR_PIN_EXPIRED -> R.string.plex_err_pin_expired
    VmStringKey.PLEX_ERR_PLAYBACK_FAILED -> R.string.plex_err_playback_failed
    VmStringKey.PLEX_LABEL -> R.string.plex_label
    VmStringKey.PLEX_NOT_CONNECTED -> R.string.plex_not_connected
    VmStringKey.PROFILE_ERR_INCORRECT_PIN -> R.string.profile_err_incorrect_pin
    VmStringKey.PROFILE_ERR_KIDS_EXIT_PIN -> R.string.profile_err_kids_exit_pin
    VmStringKey.PROFILE_ERR_UNLOCK_MANAGE -> R.string.profile_err_unlock_manage
    VmStringKey.RECORDINGS_ALARM_PERMISSION_PROMPT -> R.string.recordings_alarm_permission_prompt
    VmStringKey.RECORDINGS_DELETE_BLOCKED_ACTIVE -> R.string.recordings_delete_blocked_active
    VmStringKey.RECORDINGS_ERR_CONNECTION_OVERLAP -> R.string.recordings_err_connection_overlap
    VmStringKey.RECORDINGS_ERR_DEVICE_LIMIT -> R.string.recordings_err_device_limit
    VmStringKey.RECORDINGS_ERR_DUPLICATE_TIME -> R.string.recordings_err_duplicate_time
    VmStringKey.RECORDINGS_ERR_ENABLE_SOURCE -> R.string.recordings_err_enable_source
    VmStringKey.RECORDINGS_ERR_WINDOW_ENDED -> R.string.recordings_err_window_ended
    VmStringKey.RECORDINGS_NAS_SYNC_EMPTY -> R.string.recordings_nas_sync_empty
    VmStringKey.RECORDINGS_NAS_SYNC_FAILED -> R.string.recordings_nas_sync_failed
    VmStringKey.RECORDINGS_NAS_SYNC_NOT_CONFIGURED -> R.string.recordings_nas_sync_not_configured
    VmStringKey.RECORDINGS_NAS_SYNC_UP_TO_DATE -> R.string.recordings_nas_sync_up_to_date
    VmStringKey.RECURRING_ERR_OVERLAP -> R.string.recurring_err_overlap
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
    VmStringKey.VOD_DOWNLOAD_COMPLETED -> R.string.vod_download_completed
    VmStringKey.PLEX_DOWNLOAD_UNLOCK -> R.string.plex_download_unlock
    VmStringKey.PLEX_DOWNLOAD_RELAY -> R.string.plex_download_relay
    VmStringKey.PLEX_DOWNLOAD_TOKEN_MISSING -> R.string.plex_download_token_missing
    VmStringKey.PLEX_DOWNLOAD_VERSION_MISSING -> R.string.plex_download_version_missing
    VmStringKey.USER_SYNC_PASSPHRASE_SHORT -> R.string.user_sync_passphrase_short
    VmStringKey.USER_SYNC_SAVED -> R.string.user_sync_saved
    VmStringKey.USER_SYNC_UPDATED -> R.string.user_sync_updated
    VmStringKey.USER_SYNC_UNCONFIGURED -> R.string.user_sync_unconfigured
    VmStringKey.USER_SYNC_REACHABLE -> R.string.user_sync_reachable
    VmStringKey.USER_SYNC_UNREACHABLE -> R.string.user_sync_unreachable
    VmStringKey.USER_SYNC_COUNTS -> R.string.user_sync_counts
    VmStringKey.USER_SYNC_RESTART_REQUIRED -> R.string.user_sync_restart_required
    VmStringKey.TMDB_KEY_SAVED -> R.string.tmdb_key_saved
    VmStringKey.TMDB_KEY_CLEARED -> R.string.tmdb_key_cleared
    VmStringKey.VOD_DOWNLOAD_FAILED -> R.string.vod_download_failed
    VmStringKey.VOD_DOWNLOAD_WIFI -> R.string.vod_download_wifi
    VmStringKey.VOD_DOWNLOAD_QUOTA -> R.string.vod_download_quota
    VmStringKey.VOD_DOWNLOAD_STORAGE -> R.string.vod_download_storage
    VmStringKey.VOD_ERR_LOAD_FAILED -> R.string.vod_err_load_failed
    VmStringKey.FOLLOWED_PROGRAMME_TOAST -> R.string.followed_programme_toast
    VmStringKey.SPORTS_STANDINGS_UNAVAILABLE -> R.string.sports_standings_unavailable
    VmStringKey.SPORTS_STANDINGS_FAILED -> R.string.sports_standings_failed
    VmStringKey.SPORTS_BOX_SCORE_UNAVAILABLE -> R.string.sports_box_score_unavailable
    VmStringKey.SPORTS_BOX_SCORE_FAILED -> R.string.sports_box_score_failed
    VmStringKey.SPEED_TEST_NO_RESULT -> R.string.speed_test_no_result
    VmStringKey.SPEED_TEST_FAILED -> R.string.speed_test_failed
    VmStringKey.PLAYER_MANUAL_ARCHIVE_TITLE -> R.string.player_manual_archive_title
    VmStringKey.PLAYER_MANUAL_CATCHUP_SUBTITLE -> R.string.player_manual_catchup_subtitle
    VmStringKey.PLAYER_MANUAL_ARCHIVE_CATEGORY -> R.string.player_manual_archive_category
    VmStringKey.PLAYER_ALTERNATE_STREAM_LABEL -> R.string.player_alternate_stream_label
    VmStringKey.ERR_PLAYBACK_SEEK_UNSUPPORTED -> R.string.err_playback_seek_unsupported
    VmStringKey.USER_SYNC_SMB_PATH_REQUIRED -> R.string.user_sync_smb_path_required
}

@PluralsRes
fun VmPluralKey.toAndroidRes(): Int = when (this) {
    VmPluralKey.CHANNELS -> R.plurals.channels
    VmPluralKey.COMMON_SYNCED_CHANNELS -> R.plurals.common_synced_channels
    VmPluralKey.COMMON_SYNCED_LIVE_CHANNELS -> R.plurals.common_synced_live_channels
    VmPluralKey.FAVORITES -> R.plurals.favorites
    VmPluralKey.MULTIVIEW_LAYOUT_SUPPORTS_TILES -> R.plurals.multiview_layout_supports_tiles
    VmPluralKey.MULTIVIEW_LIMITED_TILES_NOTICE -> R.plurals.multiview_limited_tiles_notice
    VmPluralKey.PARENTAL_TRY_AGAIN_SECONDS -> R.plurals.parental_try_again_seconds
    VmPluralKey.RECORDINGS_NAS_SYNC_MERGED_PLURAL -> R.plurals.recordings_nas_sync_merged_plural
    VmPluralKey.SETTINGS_BACKUP_RESTORED_SANITIZED -> R.plurals.settings_backup_restored_sanitized
    VmPluralKey.SOURCE_GROUPS_FILTER_SAVED_PLURAL -> R.plurals.source_groups_filter_saved_plural
    VmPluralKey.SOURCES -> R.plurals.sources
}

/** Production [Strings]: resolves typed KMP keys against the in-app language via [AppLocaleContext]. */
class AndroidStrings(private val app: Application) : Strings {
    private fun localizedCtx(): Context = AppLocaleContext.wrap(app)

    override fun str(key: VmStringKey, vararg args: Any): String {
        if (key == VmStringKey.RECORDINGS_ERR_DEVICE_LIMIT) {
            val limit = (args.firstOrNull() as? Number)?.toInt() ?: args.firstOrNull()?.toString()?.toIntOrNull()
            if (limit != null) return localizedCtx().resources.getQuantityString(
                R.plurals.recordings_err_device_limit_plural, limit, limit,
            )
        }
        val id = key.toAndroidRes()
        return if (args.isEmpty()) localizedCtx().getString(id) else localizedCtx().getString(id, *args)
    }

    override fun quantity(key: VmPluralKey, count: Int, vararg args: Any): String {
        val id = key.toAndroidRes()
        return if (args.isEmpty()) localizedCtx().resources.getQuantityString(id, count, count)
        else localizedCtx().resources.getQuantityString(id, count, *args)
    }
}
