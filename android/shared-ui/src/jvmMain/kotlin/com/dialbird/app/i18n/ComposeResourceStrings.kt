package com.dialbird.app.i18n

import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.VmPluralKey
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.DensityQualifier
import org.jetbrains.compose.resources.InternalResourceApi
import org.jetbrains.compose.resources.LanguageQualifier
import org.jetbrains.compose.resources.PluralStringResource
import org.jetbrains.compose.resources.RegionQualifier
import org.jetbrains.compose.resources.ResourceEnvironment
import org.jetbrains.compose.resources.ScriptQualifier
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.ThemeQualifier
import org.jetbrains.compose.resources.getPluralString
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.getSystemResourceEnvironment
import java.lang.reflect.Constructor
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

fun VmStringKey.toComposeResource(): StringResource = when (this) {
    VmStringKey.CAST_CAPACITY_BUSY -> Res.string.cast_capacity_busy
    VmStringKey.CAST_CONNECTED_TOAST -> Res.string.cast_connected_toast
    VmStringKey.CAST_ERR_FORMAT_OR_HEADERS -> Res.string.cast_err_format_or_headers
    VmStringKey.CAST_ERR_LOAD_FAILED -> Res.string.cast_err_load_failed
    VmStringKey.CAST_ERR_NETWORK -> Res.string.cast_err_network
    VmStringKey.CAST_ERR_SESSION_FAILED -> Res.string.cast_err_session_failed
    VmStringKey.CAST_PAUSED_FOR_RECORDING -> Res.string.cast_paused_for_recording
    VmStringKey.CAST_REJECT_DNS_BLOCKED -> Res.string.cast_reject_dns_blocked
    VmStringKey.CAST_REJECT_HDHOMERUN -> Res.string.cast_reject_hdhomerun
    VmStringKey.CAST_REJECT_LOCAL_RECORDING -> Res.string.cast_reject_local_recording
    VmStringKey.CAST_REJECT_TRANSPORT -> Res.string.cast_reject_transport
    VmStringKey.CAST_REJECT_UNSUPPORTED -> Res.string.cast_reject_unsupported
    VmStringKey.COMMON_AUTO_GLOBAL -> Res.string.common_auto_global
    VmStringKey.COMMON_DONE -> Res.string.common_done
    VmStringKey.COMMON_NO_IPTV_SOURCES_CONFIGURED -> Res.string.common_no_iptv_sources_configured
    VmStringKey.COMMON_SOURCE_STATUS_PAIR -> Res.string.common_source_status_pair
    VmStringKey.COMMON_UNDO -> Res.string.common_undo
    VmStringKey.DISPATCHARR_DVR_DELETED_TOAST -> Res.string.dispatcharr_dvr_deleted_toast
    VmStringKey.DISPATCHARR_DVR_ERR_ACTION_FAILED -> Res.string.dispatcharr_dvr_err_action_failed
    VmStringKey.DISPATCHARR_DVR_ERR_CHANNEL_MATCH -> Res.string.dispatcharr_dvr_err_channel_match
    VmStringKey.DISPATCHARR_DVR_ERR_NOT_CONFIGURED -> Res.string.dispatcharr_dvr_err_not_configured
    VmStringKey.DISPATCHARR_DVR_ERR_PERMISSION -> Res.string.dispatcharr_dvr_err_permission
    VmStringKey.DISPATCHARR_DVR_ERR_SCHEDULE_FAILED -> Res.string.dispatcharr_dvr_err_schedule_failed
    VmStringKey.DISPATCHARR_DVR_SCHEDULED_TOAST -> Res.string.dispatcharr_dvr_scheduled_toast
    VmStringKey.DISPATCHARR_DVR_STOPPED_TOAST -> Res.string.dispatcharr_dvr_stopped_toast
    VmStringKey.DVR_MY_TEAMS_NONE_ENABLED -> Res.string.dvr_my_teams_none_enabled
    VmStringKey.ERR_ARCHIVE_UNAVAILABLE -> Res.string.err_archive_unavailable
    VmStringKey.ERR_ASPECT_RATIO_SET -> Res.string.err_aspect_ratio_set
    VmStringKey.ERR_AUDIO_TRACK_SET -> Res.string.err_audio_track_set
    VmStringKey.ERR_BACKUP_ID_COLLISION -> Res.string.err_backup_id_collision
    VmStringKey.ERR_BACKUP_PARTIAL_RESTORE -> Res.string.err_backup_partial_restore
    VmStringKey.ERR_BACKUP_INVALID_AUTODVR -> Res.string.err_backup_invalid_autodvr
    VmStringKey.ERR_BACKUP_INVALID_EXTRA_EPG_ID -> Res.string.err_backup_invalid_extra_epg_id
    VmStringKey.ERR_BACKUP_INVALID_HEADER_NAME -> Res.string.err_backup_invalid_header_name
    VmStringKey.ERR_BACKUP_INVALID_JSON -> Res.string.err_backup_invalid_json
    VmStringKey.ERR_BACKUP_INVALID_PORTAL_MAC -> Res.string.err_backup_invalid_portal_mac
    VmStringKey.ERR_BACKUP_INVALID_PRESET_CHANNEL_ID -> Res.string.err_backup_invalid_preset_channel_id
    VmStringKey.ERR_BACKUP_INVALID_PRESET_CHANNELS -> Res.string.err_backup_invalid_preset_channels
    VmStringKey.ERR_BACKUP_INVALID_PRESET_ID -> Res.string.err_backup_invalid_preset_id
    VmStringKey.ERR_BACKUP_INVALID_SMB_SHARE -> Res.string.err_backup_invalid_smb_share
    VmStringKey.ERR_BACKUP_INVALID_SMB_SUBDIR -> Res.string.err_backup_invalid_smb_subdir
    VmStringKey.ERR_BACKUP_INVALID_SOURCE_ID -> Res.string.err_backup_invalid_source_id
    VmStringKey.ERR_BACKUP_INVALID_TEAM_LEAGUE_ENTRY -> Res.string.err_backup_invalid_team_league_entry
    VmStringKey.ERR_BACKUP_INVALID_TEAM_LEAGUES -> Res.string.err_backup_invalid_team_leagues
    VmStringKey.ERR_BACKUP_PLAINTEXT_CREDS_BLOCKED -> Res.string.err_backup_plaintext_creds_blocked
    VmStringKey.ERR_BACKUP_SANITIZED_AUTH_EPG -> Res.string.err_backup_sanitized_auth_epg
    VmStringKey.ERR_BACKUP_SANITIZED_CREDS -> Res.string.err_backup_sanitized_creds
    VmStringKey.ERR_BACKUP_SELECT_LOCAL_DOC -> Res.string.err_backup_select_local_doc
    VmStringKey.ERR_BACKUP_TOO_LARGE -> Res.string.err_backup_too_large
    VmStringKey.ERR_BACKUP_TOO_MANY_AUTODVR -> Res.string.err_backup_too_many_autodvr
    VmStringKey.ERR_BACKUP_TOO_MANY_EXTRA_EPG -> Res.string.err_backup_too_many_extra_epg
    VmStringKey.ERR_BACKUP_TOO_MANY_PRESETS -> Res.string.err_backup_too_many_presets
    VmStringKey.ERR_BACKUP_TOO_MANY_SOURCES -> Res.string.err_backup_too_many_sources
    VmStringKey.ERR_BACKUP_TOO_MANY_TEAMS -> Res.string.err_backup_too_many_teams
    VmStringKey.ERR_BACKUP_UNSAFE_DISPATCHARR_URL -> Res.string.err_backup_unsafe_dispatcharr_url
    VmStringKey.ERR_BACKUP_UNSAFE_EPG_URL -> Res.string.err_backup_unsafe_epg_url
    VmStringKey.ERR_BACKUP_UNSAFE_EXTRA_EPG_URL -> Res.string.err_backup_unsafe_extra_epg_url
    VmStringKey.ERR_BACKUP_UNSAFE_HDHR_HOST -> Res.string.err_backup_unsafe_hdhr_host
    VmStringKey.ERR_BACKUP_UNSAFE_PLAYLIST_URL -> Res.string.err_backup_unsafe_playlist_url
    VmStringKey.ERR_BACKUP_UNSAFE_PORTAL_URL -> Res.string.err_backup_unsafe_portal_url
    VmStringKey.ERR_BACKUP_UNSAFE_SMB_HOST -> Res.string.err_backup_unsafe_smb_host
    VmStringKey.ERR_BACKUP_UNSAFE_TEAM_ENDPOINT -> Res.string.err_backup_unsafe_team_endpoint
    VmStringKey.ERR_BACKUP_UNSAFE_XTREAM_BACKUP_URL -> Res.string.err_backup_unsafe_xtream_backup_url
    VmStringKey.ERR_BACKUP_UNSAFE_XTREAM_URL -> Res.string.err_backup_unsafe_xtream_url
    VmStringKey.ERR_BG_REFRESH_SET -> Res.string.err_bg_refresh_set
    VmStringKey.ERR_CAPTIONS_OFF -> Res.string.err_captions_off
    VmStringKey.ERR_CAPTIONS_TRACK_SET -> Res.string.err_captions_track_set
    VmStringKey.ERR_CATCHUP_EXPIRED -> Res.string.err_catchup_expired
    VmStringKey.ERR_CATCHUP_UNAVAILABLE_ON -> Res.string.err_catchup_unavailable_on
    VmStringKey.ERR_DATABASE_INTEGRITY_WARNING -> Res.string.err_database_integrity_warning
    VmStringKey.ERR_DATABASE_UNAVAILABLE -> Res.string.err_database_unavailable
    VmStringKey.ERR_CATCHUP_PROBE_FAILED -> Res.string.err_catchup_probe_failed
    VmStringKey.ERR_CHANNEL_DIAGNOSTICS_NO_SAMPLES -> Res.string.err_channel_diagnostics_no_samples
    VmStringKey.ERR_DVR_MODULE_DISABLED -> Res.string.err_dvr_module_disabled
    VmStringKey.ERR_CHANNEL_AUDIO_OFFSET_GLOBAL -> Res.string.err_channel_audio_offset_global
    VmStringKey.ERR_CHANNEL_AUDIO_OFFSET_MS -> Res.string.err_channel_audio_offset_ms
    VmStringKey.ERR_CHANNEL_AUDIO_SET -> Res.string.err_channel_audio_set
    VmStringKey.ERR_CHANNEL_COULD_NOT_PLAY -> Res.string.err_channel_could_not_play
    VmStringKey.ERR_JELLYFIN_OPEN_CHANNEL -> Res.string.err_jellyfin_open_channel
    VmStringKey.ERR_CHANNEL_DECODER_SET -> Res.string.err_channel_decoder_set
    VmStringKey.ERR_CHANNEL_EPG_ID_ASSIGNED -> Res.string.err_channel_epg_id_assigned
    VmStringKey.ERR_CHANNEL_EPG_ID_RESET -> Res.string.err_channel_epg_id_reset
    VmStringKey.ERR_CHANNEL_EPG_OFFSET_SET -> Res.string.err_channel_epg_offset_set
    VmStringKey.ERR_CHANNEL_GROUP_ASSIGNED -> Res.string.err_channel_group_assigned
    VmStringKey.ERR_CHANNEL_GROUP_RESET -> Res.string.err_channel_group_reset
    VmStringKey.ERR_CHANNEL_HID -> Res.string.err_channel_hid
    VmStringKey.ERR_CHANNEL_NAME_RESET -> Res.string.err_channel_name_reset
    VmStringKey.ERR_CHANNEL_NO_LONGER_AVAILABLE -> Res.string.err_channel_no_longer_available
    VmStringKey.ERR_CHANNEL_NUMBER_NOT_FOUND -> Res.string.err_channel_number_not_found
    VmStringKey.ERR_CHANNEL_RENAMED -> Res.string.err_channel_renamed
    VmStringKey.ERR_CHANNEL_RESTORED -> Res.string.err_channel_restored
    VmStringKey.ERR_CHANNEL_UNAVAILABLE -> Res.string.err_channel_unavailable
    VmStringKey.ERR_CHANNEL_UNAVAILABLE_REFRESH -> Res.string.err_channel_unavailable_refresh
    VmStringKey.ERR_DEFAULT_UA_UPDATED -> Res.string.err_default_ua_updated
    VmStringKey.ERR_DRM_UNSUPPORTED -> Res.string.err_drm_unsupported
    VmStringKey.ERR_DVR_EXTERNAL_STORAGE_LABEL -> Res.string.err_dvr_external_storage_label
    VmStringKey.ERR_DVR_FOLDER_INVALID -> Res.string.err_dvr_folder_invalid
    VmStringKey.ERR_DVR_FOLDER_NOT_WRITABLE -> Res.string.err_dvr_folder_not_writable
    VmStringKey.ERR_DVR_FOLDER_SET -> Res.string.err_dvr_folder_set
    VmStringKey.ERR_DVR_STORAGE_RESET -> Res.string.err_dvr_storage_reset
    VmStringKey.ERR_EPG_URL_INVALID -> Res.string.err_epg_url_invalid
    VmStringKey.ERR_EXTERNAL_URL_RESOLVE -> Res.string.err_external_url_resolve
    VmStringKey.ERR_EXTRA_EPG_ADDED -> Res.string.err_extra_epg_added
    VmStringKey.ERR_EXTRA_EPG_REMOVED -> Res.string.err_extra_epg_removed
    VmStringKey.ERR_EXTRA_EPG_SYNC_FAILED -> Res.string.err_extra_epg_sync_failed
    VmStringKey.ERR_EXTRA_EPG_WARNING -> Res.string.err_extra_epg_warning
    VmStringKey.ERR_FAV_ADDED -> Res.string.err_fav_added
    VmStringKey.ERR_FAV_REMOVED -> Res.string.err_fav_removed
    VmStringKey.ERR_FAV_RESTORED -> Res.string.err_fav_restored
    VmStringKey.ERR_HTTP_NOT_FOUND -> Res.string.err_http_not_found
    VmStringKey.ERR_HTTP_RATE_LIMIT -> Res.string.err_http_rate_limit
    VmStringKey.ERR_HTTP_REFUSED -> Res.string.err_http_refused
    VmStringKey.ERR_HTTP_SERVER -> Res.string.err_http_server
    VmStringKey.ERR_KEYSTORE_RECOVERED -> Res.string.err_keystore_recovered
    VmStringKey.ERR_LAN_CONNECT_WIFI -> Res.string.err_lan_connect_wifi
    VmStringKey.ERR_LAN_PIN_LOCKED_SESSION -> Res.string.err_lan_pin_locked_session
    VmStringKey.ERR_LAN_SERVER_OPEN_FAILED -> Res.string.err_lan_server_open_failed
    VmStringKey.ERR_LAN_TIMER_EXPIRED -> Res.string.err_lan_timer_expired
    VmStringKey.ERR_LIMIT_AUTODVR_RULES -> Res.string.err_limit_autodvr_rules
    VmStringKey.ERR_LIMIT_EXTRA_EPG_SOURCES -> Res.string.err_limit_extra_epg_sources
    VmStringKey.ERR_LIMIT_MULTIVIEW_PRESETS -> Res.string.err_limit_multiview_presets
    VmStringKey.ERR_MODULE_DISABLED -> Res.string.err_module_disabled
    VmStringKey.ERR_MULTIVIEW_ACCOUNT_LIMIT -> Res.string.err_multiview_account_limit
    VmStringKey.ERR_MULTIVIEW_ADD_BEFORE_PRESET -> Res.string.err_multiview_add_before_preset
    VmStringKey.ERR_MULTIVIEW_ALREADY_ON_TILE -> Res.string.err_multiview_already_on_tile
    VmStringKey.ERR_MULTIVIEW_BUDGET_ALLOC -> Res.string.err_multiview_budget_alloc
    VmStringKey.ERR_MULTIVIEW_DISABLED_SINGLE -> Res.string.err_multiview_disabled_single
    VmStringKey.ERR_MULTIVIEW_FEWER_SPORTS -> Res.string.err_multiview_fewer_sports
    VmStringKey.ERR_MULTIVIEW_PRESET_EMPTY -> Res.string.err_multiview_preset_empty
    VmStringKey.ERR_MULTIVIEW_PRESET_LOADED -> Res.string.err_multiview_preset_loaded
    VmStringKey.ERR_MULTIVIEW_PRESET_REMOVED -> Res.string.err_multiview_preset_removed
    VmStringKey.ERR_MULTIVIEW_PRESET_SAVED -> Res.string.err_multiview_preset_saved
    VmStringKey.ERR_MULTIVIEW_REQUIRES_TWO -> Res.string.err_multiview_requires_two
    VmStringKey.ERR_MULTIVIEW_UNAVAILABLE -> Res.string.err_multiview_unavailable
    VmStringKey.ERR_NO_BACKUP_FEED -> Res.string.err_no_backup_feed
    VmStringKey.ERR_NO_LIVE_OR_REPLAY -> Res.string.err_no_live_or_replay
    VmStringKey.ERR_OFFLINE_DIR_UNAVAILABLE -> Res.string.err_offline_dir_unavailable
    VmStringKey.ERR_OFFLINE_DOWNLOAD_NOT_READY -> Res.string.err_offline_download_not_ready
    VmStringKey.ERR_OFFLINE_DOWNLOAD_UNAVAILABLE_PROFILE -> Res.string.err_offline_download_unavailable_profile
    VmStringKey.ERR_PREV_STREAM_CLOSING -> Res.string.err_prev_stream_closing
    VmStringKey.ERR_PLAYER_ENGINE_UNAVAILABLE -> Res.string.err_player_engine_unavailable
    VmStringKey.ERR_PROGRAM_OUTSIDE_CATCHUP -> Res.string.err_program_outside_catchup
    VmStringKey.ERR_PROVIDER_HTTPS_STREAM -> Res.string.err_provider_https_stream
    VmStringKey.ERR_STREAM_TARGET_BLOCKED -> Res.string.err_stream_target_blocked
    VmStringKey.ERR_RATE_LIMIT_RETRYING -> Res.string.err_rate_limit_retrying
    VmStringKey.ERR_RECORDING_HANDOFF -> Res.string.err_recording_handoff
    VmStringKey.ERR_RECORDING_JELLYFIN_LIVE -> Res.string.err_recording_jellyfin_live
    VmStringKey.ERR_RECORDING_SCHEDULE_FAILED -> Res.string.err_recording_schedule_failed
    VmStringKey.ERR_RECORDING_SCHEDULED -> Res.string.err_recording_scheduled
    VmStringKey.ERR_RECORDING_STARTED -> Res.string.err_recording_started
    VmStringKey.ERR_RECORDING_UNAVAILABLE -> Res.string.err_recording_unavailable
    VmStringKey.ERR_REMINDER_REMOVED -> Res.string.err_reminder_removed
    VmStringKey.ERR_REMINDER_SET -> Res.string.err_reminder_set
    VmStringKey.ERR_REMINDER_TOAST -> Res.string.err_reminder_toast
    VmStringKey.ERR_REPLAY_FINISHED -> Res.string.err_replay_finished
    VmStringKey.ERR_REPLAY_UNAVAILABLE -> Res.string.err_replay_unavailable
    VmStringKey.ERR_SLEEP_TIMER_CLEARED -> Res.string.err_sleep_timer_cleared
    VmStringKey.ERR_SLEEP_TIMER_FINISHED -> Res.string.err_sleep_timer_finished
    VmStringKey.ERR_SLEEP_TIMER_SET -> Res.string.err_sleep_timer_set
    VmStringKey.ERR_SOURCE_CHANGE_FAILED -> Res.string.err_source_change_failed
    VmStringKey.ERR_SOURCE_CREDS_UNAVAILABLE -> Res.string.err_source_creds_unavailable
    VmStringKey.ERR_SOURCE_DISABLED -> Res.string.err_source_disabled
    VmStringKey.ERR_SOURCE_REMOVE_FAILED -> Res.string.err_source_remove_failed
    VmStringKey.ERR_SOURCE_REMOVED -> Res.string.err_source_removed
    VmStringKey.ERR_SOURCE_SAVE_FAILED -> Res.string.err_source_save_failed
    VmStringKey.ERR_SOURCE_SYNCED -> Res.string.err_source_synced
    VmStringKey.ERR_START_OVER_NO_PROGRAM -> Res.string.err_start_over_no_program
    VmStringKey.ERR_START_OVER_PARENTAL -> Res.string.err_start_over_parental
    VmStringKey.ERR_START_OVER_UNSUPPORTED -> Res.string.err_start_over_unsupported
    VmStringKey.ERR_STREAM_ENDED -> Res.string.err_stream_ended
    VmStringKey.ERR_STREAM_ENDED_REPEATEDLY -> Res.string.err_stream_ended_repeatedly
    VmStringKey.ERR_STREAM_FAILOVER -> Res.string.err_stream_failover
    VmStringKey.ERR_STREAM_INTERRUPTED_RETRYING -> Res.string.err_stream_interrupted_retrying
    VmStringKey.ERR_SWITCHING_BACKUP_DNS -> Res.string.err_switching_backup_dns
    VmStringKey.ERR_SYNC_COULD_NOT_FINISH -> Res.string.err_sync_could_not_finish
    VmStringKey.ERR_SYNC_ERROR -> Res.string.err_sync_error
    VmStringKey.ERR_SYNC_INTERRUPTED -> Res.string.err_sync_interrupted
    VmStringKey.ERR_SYNC_WARNING -> Res.string.err_sync_warning
    VmStringKey.ERR_SYNCED_EXTRA_EPG -> Res.string.err_synced_extra_epg
    VmStringKey.ERR_SYNCING_EXTRA_EPG -> Res.string.err_syncing_extra_epg
    VmStringKey.ERR_SYNCING_PLAYLISTS_EPG -> Res.string.err_syncing_playlists_epg
    VmStringKey.ERR_SYNCING_SOURCE -> Res.string.err_syncing_source
    VmStringKey.ERR_TV_DECODER_LIMIT_FALLBACK -> Res.string.err_tv_decoder_limit_fallback
    VmStringKey.ERR_UNABLE_OPEN_CHANNEL -> Res.string.err_unable_open_channel
    VmStringKey.ERR_VIDEO_DECODER_SET -> Res.string.err_video_decoder_set
    VmStringKey.ERR_VOD_DOWNLOADS_PARENTAL -> Res.string.err_vod_downloads_parental
    VmStringKey.ERR_VOD_PLAYBACK_PARENTAL -> Res.string.err_vod_playback_parental
    VmStringKey.GUIDE_CTX_BACKUP_CLEARED -> Res.string.guide_ctx_backup_cleared
    VmStringKey.GUIDE_CTX_BACKUP_SAVED -> Res.string.guide_ctx_backup_saved
    VmStringKey.JELLYFIN_CONNECTED_TOAST -> Res.string.jellyfin_connected_toast
    VmStringKey.JELLYFIN_DISCONNECTED_TOAST -> Res.string.jellyfin_disconnected_toast
    VmStringKey.JELLYFIN_ERR_AUTH_FAILED -> Res.string.jellyfin_err_auth_failed
    VmStringKey.JELLYFIN_ERR_CONNECT_FAILED -> Res.string.jellyfin_err_connect_failed
    VmStringKey.JELLYFIN_ERR_INVALID_URL -> Res.string.jellyfin_err_invalid_url
    VmStringKey.JELLYFIN_ERR_LOAD_FAILED -> Res.string.jellyfin_err_load_failed
    VmStringKey.JELLYFIN_ERR_PLAYBACK_FAILED -> Res.string.jellyfin_err_playback_failed
    VmStringKey.JELLYFIN_ERR_QUICK_CONNECT_DISABLED -> Res.string.jellyfin_err_quick_connect_disabled
    VmStringKey.JELLYFIN_ERR_QUICK_CONNECT_EXPIRED -> Res.string.jellyfin_err_quick_connect_expired
    VmStringKey.JELLYFIN_ERR_USERNAME_REQUIRED -> Res.string.jellyfin_err_username_required
    VmStringKey.JELLYFIN_LABEL -> Res.string.jellyfin_label
    VmStringKey.JELLYFIN_NOT_CONNECTED -> Res.string.jellyfin_not_connected
    VmStringKey.JELLYFIN_TRANSCODE_FALLBACK -> Res.string.jellyfin_transcode_fallback
    VmStringKey.MODULES_AT_LEAST_ONE_REQUIRED -> Res.string.modules_at_least_one_required
    VmStringKey.MULTIVIEW_DEFAULT_PRESET_NAME -> Res.string.multiview_default_preset_name
    VmStringKey.OFFLINE_SUBTITLE_MISSING -> Res.string.offline_subtitle_missing
    VmStringKey.OFFLINE_SUBTITLES_MISSING -> Res.string.offline_subtitles_missing
    VmStringKey.OFFLINE_SUBTITLE_TRACK -> Res.string.offline_subtitle_track
    VmStringKey.OFFLINE_SUBTITLE_FORCED -> Res.string.offline_subtitle_forced
    VmStringKey.OFFLINE_SUBTITLE_SELECTED -> Res.string.offline_subtitle_selected
    VmStringKey.OFFLINE_SUBTITLE_REQUIRED -> Res.string.offline_subtitle_required
    VmStringKey.OFFLINE_SUBTITLE_NO_URL -> Res.string.offline_subtitle_no_url
    VmStringKey.OFFLINE_SUBTITLE_BLOCKED -> Res.string.offline_subtitle_blocked
    VmStringKey.OFFLINE_SUBTITLE_UNSUPPORTED -> Res.string.offline_subtitle_unsupported
    VmStringKey.OFFLINE_SUBTITLE_INVALID -> Res.string.offline_subtitle_invalid
    VmStringKey.PARENTAL_ACCESS_REQUIRED -> Res.string.parental_access_required
    VmStringKey.PARENTAL_ACCESS_REQUIRED_CHANNEL -> Res.string.parental_access_required_channel
    VmStringKey.PARENTAL_ALREADY_ENABLED -> Res.string.parental_already_enabled
    VmStringKey.PARENTAL_BIOMETRIC_UNAVAILABLE -> Res.string.parental_biometric_unavailable
    VmStringKey.PARENTAL_INCORRECT_PIN -> Res.string.parental_incorrect_pin
    VmStringKey.PARENTAL_UNLOCK_BEFORE_EXPORT -> Res.string.parental_unlock_before_export
    VmStringKey.PARENTAL_UPDATE_FAILED -> Res.string.parental_update_failed
    VmStringKey.PLAYER_ASPECT_16_9 -> Res.string.player_aspect_16_9
    VmStringKey.PLAYER_ASPECT_4_3 -> Res.string.player_aspect_4_3
    VmStringKey.PLAYER_ASPECT_FILL -> Res.string.player_aspect_fill
    VmStringKey.PLAYER_ASPECT_FIT -> Res.string.player_aspect_fit
    VmStringKey.PLAYER_AUDIO_AUTO -> Res.string.player_audio_auto
    VmStringKey.PLAYER_AUDIO_HDMI_PASSTHROUGH -> Res.string.player_audio_hdmi_passthrough
    VmStringKey.PLAYER_AUDIO_SOFTWARE_PCM -> Res.string.player_audio_software_pcm
    VmStringKey.PLAYER_CATCHUP_SUBTITLE -> Res.string.player_catchup_subtitle
    VmStringKey.PLAYER_DECODER_HARDWARE -> Res.string.player_decoder_hardware
    VmStringKey.PLAYER_DECODER_SOFTWARE -> Res.string.player_decoder_software
    VmStringKey.PLAYER_DETAILS_COPIED -> Res.string.player_details_copied
    VmStringKey.PLAYER_REPLAY_SUBTITLE -> Res.string.player_replay_subtitle
    VmStringKey.PLEX_CONNECTED_TOAST -> Res.string.plex_connected_toast
    VmStringKey.PLEX_DISCONNECTED_TOAST -> Res.string.plex_disconnected_toast
    VmStringKey.PLEX_ENDPOINT_UNREACHABLE -> Res.string.plex_endpoint_unreachable
    VmStringKey.PLEX_ERR_AUTH_FAILED -> Res.string.plex_err_auth_failed
    VmStringKey.PLEX_ERR_DIRECT_STREAM_REJECTED -> Res.string.plex_err_direct_stream_rejected
    VmStringKey.PLEX_ERR_HOME_SWITCH_FAILED -> Res.string.plex_err_home_switch_failed
    VmStringKey.PLEX_ERR_NO_SERVER_FOUND -> Res.string.plex_err_no_server_found
    VmStringKey.PLEX_ERR_PIN_EXPIRED -> Res.string.plex_err_pin_expired
    VmStringKey.PLEX_ERR_PLAYBACK_FAILED -> Res.string.plex_err_playback_failed
    VmStringKey.PLEX_LABEL -> Res.string.plex_label
    VmStringKey.PLEX_NOT_CONNECTED -> Res.string.plex_not_connected
    VmStringKey.PROFILE_ERR_INCORRECT_PIN -> Res.string.profile_err_incorrect_pin
    VmStringKey.PROFILE_ERR_KIDS_EXIT_PIN -> Res.string.profile_err_kids_exit_pin
    VmStringKey.PROFILE_ERR_UNLOCK_MANAGE -> Res.string.profile_err_unlock_manage
    VmStringKey.RECORDINGS_ALARM_PERMISSION_PROMPT -> Res.string.recordings_alarm_permission_prompt
    VmStringKey.RECORDINGS_DELETE_BLOCKED_ACTIVE -> Res.string.recordings_delete_blocked_active
    VmStringKey.RECORDINGS_ERR_CONNECTION_OVERLAP -> Res.string.recordings_err_connection_overlap
    VmStringKey.RECORDINGS_ERR_DEVICE_LIMIT -> Res.string.recordings_err_device_limit
    VmStringKey.RECORDINGS_ERR_DUPLICATE_TIME -> Res.string.recordings_err_duplicate_time
    VmStringKey.RECORDINGS_ERR_ENABLE_SOURCE -> Res.string.recordings_err_enable_source
    VmStringKey.RECORDINGS_ERR_WINDOW_ENDED -> Res.string.recordings_err_window_ended
    VmStringKey.RECORDINGS_NAS_SYNC_EMPTY -> Res.string.recordings_nas_sync_empty
    VmStringKey.RECORDINGS_NAS_SYNC_FAILED -> Res.string.recordings_nas_sync_failed
    VmStringKey.RECORDINGS_NAS_SYNC_NOT_CONFIGURED -> Res.string.recordings_nas_sync_not_configured
    VmStringKey.RECORDINGS_NAS_SYNC_UP_TO_DATE -> Res.string.recordings_nas_sync_up_to_date
    VmStringKey.RECURRING_ERR_OVERLAP -> Res.string.recurring_err_overlap
    VmStringKey.SETTINGS_BACKUP_PASSPHRASE_INVALID -> Res.string.settings_backup_passphrase_invalid
    VmStringKey.SETTINGS_BACKUP_PASSPHRASE_REQUIRED -> Res.string.settings_backup_passphrase_required
    VmStringKey.SETTINGS_BACKUP_RESTORED_WITH_CREDS -> Res.string.settings_backup_restored_with_creds
    VmStringKey.SETTINGS_BG_SYNC_DISABLED_TOAST -> Res.string.settings_bg_sync_disabled_toast
    VmStringKey.SETTINGS_BG_SYNC_ENABLED_TOAST -> Res.string.settings_bg_sync_enabled_toast
    VmStringKey.SETTINGS_BG_SYNC_EPG_DONE -> Res.string.settings_bg_sync_epg_done
    VmStringKey.SETTINGS_BG_SYNC_EPG_RUNNING -> Res.string.settings_bg_sync_epg_running
    VmStringKey.SETTINGS_DVR_SMB_ERR_INVALID_SHARE -> Res.string.settings_dvr_smb_err_invalid_share
    VmStringKey.SETTINGS_DVR_SMB_ERR_INVALID_SUBDIR -> Res.string.settings_dvr_smb_err_invalid_subdir
    VmStringKey.SETTINGS_DVR_SMB_ERR_NON_LAN -> Res.string.settings_dvr_smb_err_non_lan
    VmStringKey.SETTINGS_DVR_SMB_SAVE_FAILED -> Res.string.settings_dvr_smb_save_failed
    VmStringKey.SETTINGS_EXTRA_EPG_DEFAULT_NAME -> Res.string.settings_extra_epg_default_name
    VmStringKey.SETTINGS_SMB_SAVED_TOAST -> Res.string.settings_smb_saved_toast
    VmStringKey.SETTINGS_STARTUP_CACHE_CLEARED -> Res.string.settings_startup_cache_cleared
    VmStringKey.SMB_CONNECTED_ENCRYPTED -> Res.string.smb_connected_encrypted
    VmStringKey.SMB_CONNECTED_LAN -> Res.string.smb_connected_lan
    VmStringKey.SMB_ERR_ACCESS_DENIED -> Res.string.smb_err_access_denied
    VmStringKey.SMB_ERR_AUTH_FAILED -> Res.string.smb_err_auth_failed
    VmStringKey.SMB_ERR_ENCRYPTION_REQUIRED -> Res.string.smb_err_encryption_required
    VmStringKey.SMB_ERR_GENERIC -> Res.string.smb_err_generic
    VmStringKey.SMB_ERR_HOST_UNRESOLVED -> Res.string.smb_err_host_unresolved
    VmStringKey.SMB_ERR_SHARE_NOT_FOUND -> Res.string.smb_err_share_not_found
    VmStringKey.SMB_ERR_TIMEOUT -> Res.string.smb_err_timeout
    VmStringKey.SMB_ERR_UNREACHABLE -> Res.string.smb_err_unreachable
    VmStringKey.SOURCE_DISPATCHARR_DVR_ERR_AUTH -> Res.string.source_dispatcharr_dvr_err_auth
    VmStringKey.SOURCE_DISPATCHARR_DVR_ERR_UNREACHABLE -> Res.string.source_dispatcharr_dvr_err_unreachable
    VmStringKey.SOURCE_GROUPS_FILTER_CLEARED -> Res.string.source_groups_filter_cleared
    VmStringKey.SOURCE_LAN_SAVED_SYNC -> Res.string.source_lan_saved_sync
    VmStringKey.SPORTS_MULTIVIEW_FULL -> Res.string.sports_multiview_full
    VmStringKey.TV_CLONE_ERR_EMPTY -> Res.string.tv_clone_err_empty
    VmStringKey.TV_CLONE_ERR_FAILED -> Res.string.tv_clone_err_failed
    VmStringKey.TV_CLONE_ERR_FINGERPRINT -> Res.string.tv_clone_err_fingerprint
    VmStringKey.TV_CLONE_ERR_HOST -> Res.string.tv_clone_err_host
    VmStringKey.TV_CLONE_ERR_MISMATCH -> Res.string.tv_clone_err_mismatch
    VmStringKey.TV_CLONE_ERR_NETWORK -> Res.string.tv_clone_err_network
    VmStringKey.TV_CLONE_ERR_PIN -> Res.string.tv_clone_err_pin
    VmStringKey.TV_CLONE_ERR_PORT -> Res.string.tv_clone_err_port
    VmStringKey.TV_CLONE_ERR_TOO_LARGE -> Res.string.tv_clone_err_too_large
    VmStringKey.VOD_DOWNLOAD_COMPLETED -> Res.string.vod_download_completed
    VmStringKey.PLEX_DOWNLOAD_UNLOCK -> Res.string.plex_download_unlock
    VmStringKey.PLEX_DOWNLOAD_RELAY -> Res.string.plex_download_relay
    VmStringKey.PLEX_DOWNLOAD_TOKEN_MISSING -> Res.string.plex_download_token_missing
    VmStringKey.PLEX_DOWNLOAD_VERSION_MISSING -> Res.string.plex_download_version_missing
    VmStringKey.USER_SYNC_PASSPHRASE_SHORT -> Res.string.user_sync_passphrase_short
    VmStringKey.USER_SYNC_SAVED -> Res.string.user_sync_saved
    VmStringKey.USER_SYNC_UPDATED -> Res.string.user_sync_updated
    VmStringKey.USER_SYNC_UNCONFIGURED -> Res.string.user_sync_unconfigured
    VmStringKey.USER_SYNC_REACHABLE -> Res.string.user_sync_reachable
    VmStringKey.USER_SYNC_UNREACHABLE -> Res.string.user_sync_unreachable
    VmStringKey.USER_SYNC_COUNTS -> Res.string.user_sync_counts
    VmStringKey.USER_SYNC_RESTART_REQUIRED -> Res.string.user_sync_restart_required
    VmStringKey.TMDB_KEY_SAVED -> Res.string.tmdb_key_saved
    VmStringKey.TMDB_KEY_CLEARED -> Res.string.tmdb_key_cleared
    VmStringKey.VOD_DOWNLOAD_FAILED -> Res.string.vod_download_failed
    VmStringKey.VOD_DOWNLOAD_WIFI -> Res.string.vod_download_wifi
    VmStringKey.VOD_DOWNLOAD_QUOTA -> Res.string.vod_download_quota
    VmStringKey.VOD_DOWNLOAD_STORAGE -> Res.string.vod_download_storage
    VmStringKey.VOD_ERR_LOAD_FAILED -> Res.string.vod_err_load_failed
    VmStringKey.FOLLOWED_PROGRAMME_TOAST -> Res.string.followed_programme_toast
    VmStringKey.SPORTS_STANDINGS_UNAVAILABLE -> Res.string.sports_standings_unavailable
    VmStringKey.SPORTS_STANDINGS_FAILED -> Res.string.sports_standings_failed
    VmStringKey.SPORTS_BOX_SCORE_UNAVAILABLE -> Res.string.sports_box_score_unavailable
    VmStringKey.SPORTS_BOX_SCORE_FAILED -> Res.string.sports_box_score_failed
    VmStringKey.SPEED_TEST_NO_RESULT -> Res.string.speed_test_no_result
    VmStringKey.SPEED_TEST_FAILED -> Res.string.speed_test_failed
    VmStringKey.PLAYER_MANUAL_ARCHIVE_TITLE -> Res.string.player_manual_archive_title
    VmStringKey.PLAYER_MANUAL_CATCHUP_SUBTITLE -> Res.string.player_manual_catchup_subtitle
    VmStringKey.PLAYER_MANUAL_ARCHIVE_CATEGORY -> Res.string.player_manual_archive_category
    VmStringKey.PLAYER_ALTERNATE_STREAM_LABEL -> Res.string.player_alternate_stream_label
    VmStringKey.ERR_PLAYBACK_SEEK_UNSUPPORTED -> Res.string.err_playback_seek_unsupported
    VmStringKey.USER_SYNC_SMB_PATH_REQUIRED -> Res.string.user_sync_smb_path_required
}

fun VmPluralKey.toComposeResource(): PluralStringResource = when (this) {
    VmPluralKey.CHANNELS -> Res.plurals.channels
    VmPluralKey.COMMON_SYNCED_CHANNELS -> Res.plurals.common_synced_channels
    VmPluralKey.COMMON_SYNCED_LIVE_CHANNELS -> Res.plurals.common_synced_live_channels
    VmPluralKey.FAVORITES -> Res.plurals.favorites
    VmPluralKey.MULTIVIEW_LAYOUT_SUPPORTS_TILES -> Res.plurals.multiview_layout_supports_tiles
    VmPluralKey.MULTIVIEW_LIMITED_TILES_NOTICE -> Res.plurals.multiview_limited_tiles_notice
    VmPluralKey.PARENTAL_TRY_AGAIN_SECONDS -> Res.plurals.parental_try_again_seconds
    VmPluralKey.RECORDINGS_NAS_SYNC_MERGED_PLURAL -> Res.plurals.recordings_nas_sync_merged_plural
    VmPluralKey.SETTINGS_BACKUP_RESTORED_SANITIZED -> Res.plurals.settings_backup_restored_sanitized
    VmPluralKey.SOURCE_GROUPS_FILTER_SAVED_PLURAL -> Res.plurals.source_groups_filter_saved_plural
    VmPluralKey.SOURCES -> Res.plurals.sources
}

/**
 * Synchronous [Strings] implementation resolving KMP [VmStringKey] / [VmPluralKey] values
 * from `:shared-ui`'s 7-locale Compose Multiplatform XML resources.
 */
class ComposeResourceStrings(
    private val languageTagProvider: () -> String = { "" },
) : Strings, com.dialbird.app.data.config.ParentalControlsMessageResolver {

    val syncMessages = ComposeSyncMessageResolver(languageTagProvider)

    override fun alreadyEnabled(): String = template(Res.string.parental_already_enabled)

    override fun pinDigitRequirement(): String = template(Res.string.parental_pin_digit_requirement)

    private fun template(res: StringResource): String {
        val tag = currentNormalizedTag()
        val key = tag to res
        templateCache[key]?.let { return it }
        val loaded = runBlocking { fetchStringTemplate(environmentOrNullForTag(tag), res) }
        return templateCache.putIfAbsent(key, loaded) ?: loaded
    }


    override fun tryAgainSeconds(seconds: Int): String {
        val tag = currentNormalizedTag()
        return resolvePlural(tag, environmentOrNullForTag(tag), Res.plurals.parental_try_again_seconds, seconds, arrayOf(seconds))
    }

    private val templateCache = ConcurrentHashMap<Pair<String, StringResource>, String>()
    private val pluralTemplateCache = ConcurrentHashMap<Triple<String, PluralStringResource, Int>, String>()

    internal fun currentNormalizedTag(): String = DialbirdLocales.resolveSupportedLocale(languageTagProvider()).tag

    /** Idle sync and PIN validation can run in the same event as the locale switch. */
    suspend fun prewarmLanguageSwitches() {
        for (locale in DialbirdLocales.SUPPORTED) {
            warm(
                locale.tag,
                listOf(Res.string.parental_already_enabled, Res.string.parental_pin_digit_requirement,
                    VmStringKey.COMMON_NO_IPTV_SOURCES_CONFIGURED.toComposeResource(),
                    VmStringKey.COMMON_SOURCE_STATUS_PAIR.toComposeResource()),
                listOf(Res.plurals.parental_try_again_seconds, VmPluralKey.CHANNELS.toComposeResource(),
                    VmPluralKey.SOURCES.toComposeResource()),
            )
        }
    }

    suspend fun prewarm(languageTag: String = currentNormalizedTag()) {
        val tag = DialbirdLocales.resolveSupportedLocale(languageTag).tag
        warm(
            tag,
            VmStringKey.entries.map { it.toComposeResource() } +
                listOf(Res.string.parental_already_enabled, Res.string.parental_pin_digit_requirement),
            VmPluralKey.entries.map { it.toComposeResource() } +
                listOf(Res.plurals.recordings_err_device_limit_plural, Res.plurals.parental_try_again_seconds),
        )
        syncMessages.prewarm(tag)
    }

    private suspend fun warm(tag: String, strings: List<StringResource>, plurals: List<PluralStringResource>) {
        val env = environmentOrNullForTag(tag)
        for (resource in strings) {
            val key = tag to resource
            if (key !in templateCache.keys) templateCache.putIfAbsent(key, fetchStringTemplate(env, resource))
        }
        for (resource in plurals) {
            for (count in ComposeTemplateFormatter.sampleCounts(tag)) {
                val key = Triple(tag, resource, ComposeTemplateFormatter.pluralBucketFor(tag, count))
                if (key !in pluralTemplateCache.keys) pluralTemplateCache.putIfAbsent(key, fetchPluralTemplate(env, resource, count))
            }
        }
    }

    override fun str(key: VmStringKey, vararg args: Any): String {
        val tag = currentNormalizedTag()
        val env = environmentOrNullForTag(tag)
        if (key == VmStringKey.RECORDINGS_ERR_DEVICE_LIMIT) {
            val limit = (args.firstOrNull() as? Number)?.toInt()
                ?: args.firstOrNull()?.toString()?.toIntOrNull()
            if (limit != null) {
                return resolvePlural(tag, env, Res.plurals.recordings_err_device_limit_plural, limit, arrayOf(limit))
            }
        }
        val res = key.toComposeResource()
        val cacheKey = tag to res
        val template = templateCache[cacheKey] ?: run {
            // Resolve off-lock so ConcurrentHashMap bin locks never span runBlocking.
            val resolved = runBlocking { fetchStringTemplate(env, res) }
            templateCache.putIfAbsent(cacheKey, resolved) ?: resolved
        }
        if (args.isEmpty()) return template
        val locale = DialbirdLocales.resolveLocaleForTag(tag)
        ComposeTemplateFormatter.formatIfSimple(template, args, locale)?.let { return it }
        return runBlocking {
            if (env != null) getString(env, res, *args) else getString(res, *args)
        }
    }

    override fun quantity(key: VmPluralKey, count: Int, vararg args: Any): String {
        val tag = currentNormalizedTag()
        val env = environmentOrNullForTag(tag)
        val res = key.toComposeResource()
        val effectiveArgs: Array<out Any> = if (args.isEmpty()) arrayOf(count) else args
        return resolvePlural(tag, env, res, count, effectiveArgs)
    }

    private fun resolvePlural(
        tag: String,
        env: ResourceEnvironment?,
        res: PluralStringResource,
        count: Int,
        effectiveArgs: Array<out Any>,
    ): String {
        val bucket = ComposeTemplateFormatter.pluralBucketFor(tag, count)
        val cacheKey = Triple(tag, res, bucket)
        val template = pluralTemplateCache[cacheKey] ?: run {
            val resolved = runBlocking { fetchPluralTemplate(env, res, count) }
            pluralTemplateCache.putIfAbsent(cacheKey, resolved) ?: resolved
        }
        val locale = DialbirdLocales.resolveLocaleForTag(tag)
        ComposeTemplateFormatter.formatIfSimple(template, effectiveArgs, locale)?.let { return it }
        return runBlocking {
            if (env != null) getPluralString(env, res, count, *effectiveArgs) else getPluralString(res, count, *effectiveArgs)
        }
    }

    companion object {
        private val envCache = ConcurrentHashMap<String, ResourceEnvironment>()

        @OptIn(InternalResourceApi::class)
        private val resourceEnvCtor: Constructor<ResourceEnvironment>? by lazy {
            runCatching {
                ResourceEnvironment::class.java.getDeclaredConstructor(
                    LanguageQualifier::class.java,
                    ScriptQualifier::class.java,
                    RegionQualifier::class.java,
                    ThemeQualifier::class.java,
                    DensityQualifier::class.java,
                ).apply { isAccessible = true }
            }.getOrNull()
        }

        // Mirror Compose's desktop ResourceEnvironment for both UI and background strings.
        @OptIn(InternalResourceApi::class)
        internal fun newEnvironmentOrNull(
            locale: Locale,
            theme: ThemeQualifier,
            density: DensityQualifier,
        ): ResourceEnvironment? = runCatching {
            resourceEnvCtor?.newInstance(
                LanguageQualifier(locale.language),
                ScriptQualifier(locale.script),
                RegionQualifier(locale.country),
                theme,
                density,
            )
        }.getOrNull()

        @OptIn(InternalResourceApi::class)
        internal fun environmentOrNullForTag(normalizedTag: String): ResourceEnvironment? {
            val tag = DialbirdLocales.resolveSupportedLocale(normalizedTag).tag
            envCache[tag]?.let { return it }
            val targetLocale = DialbirdLocales.resolveLocaleForTag(tag)
            val created = newEnvironmentOrNull(
                targetLocale,
                ThemeQualifier.DARK,
                DensityQualifier.MDPI,
            ) ?: return runCatching { getSystemResourceEnvironment() }.getOrNull()
            return envCache.putIfAbsent(tag, created) ?: created
        }

        @OptIn(InternalResourceApi::class)
        fun environmentForTag(normalizedTag: String): ResourceEnvironment =
            environmentOrNullForTag(normalizedTag)
                ?: throw IllegalStateException("Unable to resolve Compose ResourceEnvironment for '$normalizedTag'")

        internal suspend fun fetchStringTemplate(env: ResourceEnvironment?, res: StringResource): String =
            if (env != null) getString(env, res) else getString(res)

        internal suspend fun fetchPluralTemplate(
            env: ResourceEnvironment?,
            res: PluralStringResource,
            count: Int,
        ): String = if (env != null) getPluralString(env, res, count) else getPluralString(res, count)
    }
}

internal object ComposeTemplateFormatter {
    private val PRINTF_SPEC_RE = Regex("""%(?:(\d+)\$)?([#0\-+,]*)(\d*)(?:\.(\d+))?([a-zA-Z%])""")

    fun formatIfSimple(
        template: String,
        args: Array<out Any>,
        locale: Locale = Locale.ROOT,
    ): String? {
        if (args.isEmpty()) return template
        val matches = PRINTF_SPEC_RE.findAll(template).toList()
        if (matches.isEmpty()) return template
        val sb = StringBuilder(template.length + 16)
        var lastEnd = 0
        var nextSequentialIdx = 0
        for (match in matches) {
            sb.append(template, lastEnd, match.range.first)
            lastEnd = match.range.last + 1
            val posStr = match.groupValues[1]
            val flags = match.groupValues[2]
            val width = match.groupValues[3]
            val precision = match.groupValues[4]
            val conv = match.groupValues[5]
            val hasModifiers = flags.isNotEmpty() || width.isNotEmpty() || precision.isNotEmpty()
            when (conv) {
                "%" -> {
                    if (posStr.isNotEmpty() || hasModifiers) return null
                    sb.append('%')
                }
                "n" -> {
                    if (posStr.isNotEmpty() || hasModifiers) return null
                    sb.append('\n')
                }
                "s", "d" -> {
                    val idx = if (posStr.isNotEmpty()) {
                        posStr.toIntOrNull()?.minus(1) ?: return null
                    } else {
                        nextSequentialIdx++
                    }
                    if (idx !in args.indices) {
                        sb.append(match.value)
                    } else if (!hasModifiers) {
                        sb.append(args[idx].toString())
                    } else {
                        val singleSpec = buildSingleSpec(flags, width, precision, conv)
                        val formatted = formatSingleArg(locale, singleSpec, conv, args[idx]) ?: return null
                        sb.append(formatted)
                    }
                }
                "S", "f", "F", "e", "E", "g", "G", "x", "X", "o", "c", "C", "b", "B" -> {
                    val idx = if (posStr.isNotEmpty()) {
                        posStr.toIntOrNull()?.minus(1) ?: return null
                    } else {
                        nextSequentialIdx++
                    }
                    if (idx !in args.indices) {
                        sb.append(match.value)
                    } else {
                        val singleSpec = buildSingleSpec(flags, width, precision, conv)
                        val formatted = formatSingleArg(locale, singleSpec, conv, args[idx]) ?: return null
                        sb.append(formatted)
                    }
                }
                else -> return null
            }
        }
        sb.append(template, lastEnd, template.length)
        return sb.toString()
    }

    private fun buildSingleSpec(flags: String, width: String, precision: String, conv: String): String =
        buildString {
            append('%')
            append(flags)
            append(width)
            if (precision.isNotEmpty()) {
                append('.')
                append(precision)
            }
            append(conv)
        }

    private fun formatSingleArg(locale: Locale, singleSpec: String, conv: String, arg: Any): String? {
        val coerced: Any = when (conv) {
            "f", "F", "e", "E", "g", "G" -> (arg as? Number)?.toDouble() ?: return null
            "d", "x", "X", "o" -> when (arg) {
                is Byte, is Short, is Int, is Long -> arg
                is Number -> arg.toLong()
                else -> return null
            }
            else -> arg
        }
        return runCatching { String.format(locale, singleSpec, coerced) }.getOrNull()
    }

    fun sampleCounts(tag: String): IntArray = when (tag) {
        "ar" -> intArrayOf(0, 1, 2, 3, 11, 100)
        else -> intArrayOf(0, 1, 2, 5, 1_000_000)
    }

    fun pluralBucketFor(normalizedTag: String, count: Int): Int {
        val abs = if (count == Int.MIN_VALUE) Int.MAX_VALUE else kotlin.math.abs(count)
        if (abs <= 2) return abs
        return when (normalizedTag) {
            "ar" -> when (abs % 100) {
                in 3..10 -> 3
                in 11..99 -> 11
                else -> 100
            }
            else -> if (abs >= 1_000_000 && abs % 1_000_000 == 0) 1_000_000 else 5
        }
    }
}
