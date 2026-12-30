package com.dialbird.app.data.ingest

import android.content.ContentResolver
import android.content.Context
import androidx.core.net.toUri
import com.dialbird.app.R
import com.dialbird.app.reminder.ReminderScheduler
import com.dialbird.app.data.config.AndroidSharedPreferencesStore
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.player.DeviceMemoryTier
import com.dialbird.app.player.DeviceProfile
import okio.BufferedSource
import okio.buffer
import okio.source

private const val EXTRA_EPG_SCOPE_PREFS = "dialbird_extra_epg_scope"

fun SyncRepository(
    db: DialbirdDatabase,
    secretProvider: SourceSecretProvider,
    httpClient: IptvHttpClient = IptvHttpClient(),
    contentResolver: ContentResolver? = null,
    context: Context?,
): SyncRepository {
    val appCtx = context?.applicationContext ?: context
    val docOpener = contentResolver?.let { resolver ->
        object : LocalDocumentOpener {
            override fun hasPersistedReadPermission(uriString: String): Boolean {
                val uri = uriString.toUri()
                return resolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
            }

            override fun openBufferedSource(uriString: String): BufferedSource? =
                resolver.openInputStream(uriString.toUri())?.source()?.buffer()
        }
    }
    val extraEpgPrefs = appCtx?.let { ctx ->
        AndroidSharedPreferencesStore(ctx.getSharedPreferences(EXTRA_EPG_SCOPE_PREFS, Context.MODE_PRIVATE))
    }
    val msgResolver = appCtx?.let(::AndroidSyncMessageResolver)
    return SyncRepository(
        db = db,
        secretProvider = secretProvider,
        httpClient = httpClient,
        localDocumentOpener = docOpener,
        guideHealthStore = appCtx?.let(::GuideHealthStore),
        extraEpgScopePrefs = extraEpgPrefs,
        messageResolver = msgResolver,
        userPrefs = appCtx?.let { AndroidSharedPreferencesStore(it.getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE)) }
            ?: com.dialbird.app.data.config.InMemoryPreferencesStore(),
        replaceReminderAlarms = { changes ->
            if (appCtx != null) {
                val owners = changes.keys.associateWith { ReminderScheduler.readReminderOwnerProfile(appCtx, it) }
                changes.keys.forEach { ReminderScheduler.cancelReminder(appCtx, it) }
                for ((old, row) in changes) {
                    if (row.fired) continue
                    ReminderScheduler.recordReminderOwnerProfile(appCtx, row.reminderId, owners.getValue(old))
                    ReminderScheduler.scheduleReminder(appCtx, row)
                }
            }
        },
        lowMemoryDevice = appCtx != null && DeviceProfile.tier(appCtx) == DeviceMemoryTier.LOW,
    )
}

private class AndroidSyncMessageResolver(context: Context) : SyncMessageResolver {
    private val appCtx = context.applicationContext ?: context

    override fun resolveString(key: SyncStringKey, fallback: String, vararg args: Any): String {
        val wrapped = AppLocaleContext.wrap(appCtx)
        val resId = when (key) {
            SyncStringKey.ERR_CREDS_UNAVAILABLE -> R.string.err_sync_creds_unavailable
            SyncStringKey.ERR_CREDS_UNLOCK_RETRY -> R.string.err_sync_creds_unlock_retry
            SyncStringKey.ERR_DISPATCHARR_URL_INVALID -> R.string.err_sync_dispatcharr_url_invalid
            SyncStringKey.ERR_PORTAL_GUIDE_UNAVAILABLE -> R.string.err_sync_portal_guide_unavailable
            SyncStringKey.ERR_SOURCE_NOT_FOUND -> R.string.err_sync_source_not_found
            SyncStringKey.ERR_LOCAL_DOC_UNAVAILABLE -> R.string.err_sync_local_doc_unavailable
            SyncStringKey.ERR_PLAYLIST_DOC_UNAVAILABLE -> R.string.err_sync_playlist_doc_unavailable
            SyncStringKey.ERR_EMPTY_PLAYLIST -> R.string.err_sync_empty_playlist
            SyncStringKey.ERR_AMBIGUOUS_SAVED_CHANNELS -> R.string.err_sync_ambiguous_saved_channels
            SyncStringKey.ERR_INVALID_PLAYLIST -> R.string.err_sync_invalid_playlist
            SyncStringKey.ERR_REPLAY_INCOMPLETE -> R.string.err_sync_replay_incomplete
            SyncStringKey.ERR_PORTAL_REPLAYS_UNAVAILABLE -> R.string.err_sync_portal_replays_unavailable
            SyncStringKey.ERR_PLAYLIST_URL_BLANK -> R.string.err_sync_playlist_url_blank
            SyncStringKey.ERR_PLAYLIST_CATALOG_LIMIT -> R.string.err_sync_playlist_catalog_limit
            SyncStringKey.ERR_PLAYLIST_PARTIAL -> R.string.err_sync_playlist_partial
            SyncStringKey.ERR_PLAYLIST_SHRANK -> R.string.err_sync_playlist_shrank
            // Temporary Wave 1 mapping; Wave 3A adds dedicated 7-locale err_sync_guide_shrank
            SyncStringKey.ERR_GUIDE_SHRANK -> R.string.err_sync_playlist_shrank
            SyncStringKey.ERR_SELECT_DOC_AGAIN -> R.string.err_sync_select_doc_again
            SyncStringKey.ERR_NO_LIVE_CHANNELS -> R.string.err_sync_no_live_channels
            SyncStringKey.ERR_EMPTY_XMLTV_RESPONSE -> R.string.err_sync_empty_xmltv_response
            SyncStringKey.ERR_EMPTY_XMLTV_PRESERVED -> R.string.err_sync_empty_xmltv_preserved
            SyncStringKey.ERR_EPG_URL_SAFE -> R.string.err_sync_epg_url_safe
            SyncStringKey.ERR_DISPATCHARR_AUTH -> R.string.err_sync_dispatcharr_auth
            SyncStringKey.ERR_DISPATCHARR_PROFILE -> R.string.err_sync_dispatcharr_profile
            SyncStringKey.ERR_JELLYFIN_SIGN_IN -> R.string.err_sync_jellyfin_sign_in
            SyncStringKey.ERR_JELLYFIN_GUIDE_UNAVAILABLE -> R.string.err_sync_jellyfin_guide_unavailable
            SyncStringKey.ERR_NOT_DISPATCHARR -> R.string.source_dispatcharr_err_not_dispatcharr
            SyncStringKey.ERR_PROVIDER_TIMEOUT -> R.string.err_sync_provider_timeout
            SyncStringKey.ERR_PROVIDER_CONNECT -> R.string.err_sync_provider_connect
            SyncStringKey.ERR_PROVIDER_HOST -> R.string.err_sync_provider_host
            SyncStringKey.ERR_PROVIDER_SSL -> R.string.err_sync_provider_ssl
            SyncStringKey.ERR_GENERIC_FAILED -> R.string.err_sync_generic_failed
            SyncStringKey.PLURAL_READ_ENTRIES_NONE_SHOWN,
            SyncStringKey.PLURAL_INSECURE_LIVE_ENTRIES -> return resolvePlural(key, args.firstOrNull() as? Int ?: 0, fallback, *args)
        }
        return if (args.isEmpty()) wrapped.getString(resId) else wrapped.getString(resId, *args)
    }

    override fun resolvePlural(key: SyncStringKey, count: Int, fallback: String, vararg args: Any): String {
        val wrapped = AppLocaleContext.wrap(appCtx)
        val resId = when (key) {
            SyncStringKey.PLURAL_READ_ENTRIES_NONE_SHOWN -> R.plurals.source_read_entries_none_shown
            SyncStringKey.PLURAL_INSECURE_LIVE_ENTRIES -> R.plurals.source_insecure_live_entries
            else -> return resolveString(key, fallback, *args)
        }
        return if (args.isEmpty()) {
            wrapped.resources.getQuantityString(resId, count, count)
        } else {
            wrapped.resources.getQuantityString(resId, count, *args)
        }
    }
}
