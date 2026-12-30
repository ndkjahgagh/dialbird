package com.dialbird.app.i18n

import com.dialbird.app.data.ingest.SyncMessageResolver
import com.dialbird.app.data.ingest.SyncStringKey
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.PluralStringResource
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getPluralString
import org.jetbrains.compose.resources.getString
import java.util.concurrent.ConcurrentHashMap

/** Compose resource for each [SyncStringKey] (plural keys map to [toComposePluralResource] instead). */
fun SyncStringKey.toComposeResource(): StringResource? = when (this) {
    SyncStringKey.ERR_CREDS_UNAVAILABLE -> Res.string.err_sync_creds_unavailable
    SyncStringKey.ERR_CREDS_UNLOCK_RETRY -> Res.string.err_sync_creds_unlock_retry
    SyncStringKey.ERR_DISPATCHARR_URL_INVALID -> Res.string.err_sync_dispatcharr_url_invalid
    SyncStringKey.ERR_PORTAL_GUIDE_UNAVAILABLE -> Res.string.err_sync_portal_guide_unavailable
    SyncStringKey.ERR_SOURCE_NOT_FOUND -> Res.string.err_sync_source_not_found
    SyncStringKey.ERR_LOCAL_DOC_UNAVAILABLE -> Res.string.err_sync_local_doc_unavailable
    SyncStringKey.ERR_PLAYLIST_DOC_UNAVAILABLE -> Res.string.err_sync_playlist_doc_unavailable
    SyncStringKey.ERR_EMPTY_PLAYLIST -> Res.string.err_sync_empty_playlist
    SyncStringKey.ERR_AMBIGUOUS_SAVED_CHANNELS -> Res.string.err_sync_ambiguous_saved_channels
    SyncStringKey.ERR_INVALID_PLAYLIST -> Res.string.err_sync_invalid_playlist
    SyncStringKey.ERR_REPLAY_INCOMPLETE -> Res.string.err_sync_replay_incomplete
    SyncStringKey.ERR_PORTAL_REPLAYS_UNAVAILABLE -> Res.string.err_sync_portal_replays_unavailable
    SyncStringKey.ERR_PLAYLIST_URL_BLANK -> Res.string.err_sync_playlist_url_blank
    SyncStringKey.ERR_PLAYLIST_CATALOG_LIMIT -> Res.string.err_sync_playlist_catalog_limit
    SyncStringKey.ERR_PLAYLIST_PARTIAL -> Res.string.err_sync_playlist_partial
    SyncStringKey.ERR_PLAYLIST_SHRANK -> Res.string.err_sync_playlist_shrank
    // Temporary Wave 1 mapping; Wave 3A adds dedicated 7-locale err_sync_guide_shrank
    SyncStringKey.ERR_GUIDE_SHRANK -> Res.string.err_sync_playlist_shrank
    SyncStringKey.ERR_SELECT_DOC_AGAIN -> Res.string.err_sync_select_doc_again
    SyncStringKey.ERR_NO_LIVE_CHANNELS -> Res.string.err_sync_no_live_channels
    SyncStringKey.ERR_EMPTY_XMLTV_RESPONSE -> Res.string.err_sync_empty_xmltv_response
    SyncStringKey.ERR_EMPTY_XMLTV_PRESERVED -> Res.string.err_sync_empty_xmltv_preserved
    SyncStringKey.ERR_EPG_URL_SAFE -> Res.string.err_sync_epg_url_safe
    SyncStringKey.ERR_DISPATCHARR_AUTH -> Res.string.err_sync_dispatcharr_auth
    SyncStringKey.ERR_DISPATCHARR_PROFILE -> Res.string.err_sync_dispatcharr_profile
    SyncStringKey.ERR_JELLYFIN_SIGN_IN -> Res.string.err_sync_jellyfin_sign_in
    SyncStringKey.ERR_JELLYFIN_GUIDE_UNAVAILABLE -> Res.string.err_sync_jellyfin_guide_unavailable
    SyncStringKey.ERR_NOT_DISPATCHARR -> Res.string.source_dispatcharr_err_not_dispatcharr
    SyncStringKey.ERR_PROVIDER_TIMEOUT -> Res.string.err_sync_provider_timeout
    SyncStringKey.ERR_PROVIDER_CONNECT -> Res.string.err_sync_provider_connect
    SyncStringKey.ERR_PROVIDER_HOST -> Res.string.err_sync_provider_host
    SyncStringKey.ERR_PROVIDER_SSL -> Res.string.err_sync_provider_ssl
    SyncStringKey.ERR_GENERIC_FAILED -> Res.string.err_sync_generic_failed
    SyncStringKey.PLURAL_READ_ENTRIES_NONE_SHOWN,
    SyncStringKey.PLURAL_INSECURE_LIVE_ENTRIES -> null
}

fun SyncStringKey.toComposePluralResource(): PluralStringResource? = when (this) {
    SyncStringKey.PLURAL_READ_ENTRIES_NONE_SHOWN -> Res.plurals.source_read_entries_none_shown
    SyncStringKey.PLURAL_INSECURE_LIVE_ENTRIES -> Res.plurals.source_insecure_live_entries
    else -> null
}

/**
 * Desktop [SyncMessageResolver]: resolves sync status/error messages from `:shared-ui`'s 7-locale Compose resources
 * in the app's selected language (the Android build uses `AndroidSyncMessageResolver` over `R.string`). Any lookup
 * failure falls back to the English text the repository passes in.
 */
class ComposeSyncMessageResolver(
    private val languageTagProvider: () -> String = { "" },
) : SyncMessageResolver {

    private val templateCache = ConcurrentHashMap<Pair<String, StringResource>, String>()
    private val pluralTemplateCache = ConcurrentHashMap<Triple<String, PluralStringResource, Int>, String>()

    private fun currentTag(): String = DialbirdLocales.resolveSupportedLocale(languageTagProvider()).tag

    suspend fun prewarm(languageTag: String = currentTag()) {
        val tag = DialbirdLocales.resolveSupportedLocale(languageTag).tag
        val env = ComposeResourceStrings.environmentOrNullForTag(tag)
        for (key in SyncStringKey.entries) {
            val string = key.toComposeResource()
            if (string != null) {
                val cacheKey = tag to string
                if (!templateCache.containsKey(cacheKey)) {
                    templateCache.putIfAbsent(cacheKey, ComposeResourceStrings.fetchStringTemplate(env, string))
                }
                continue
            }
            val plural = key.toComposePluralResource() ?: continue
            for (count in ComposeTemplateFormatter.sampleCounts(tag)) {
                val cacheKey = Triple(tag, plural, ComposeTemplateFormatter.pluralBucketFor(tag, count))
                if (!pluralTemplateCache.containsKey(cacheKey)) {
                    pluralTemplateCache.putIfAbsent(cacheKey, ComposeResourceStrings.fetchPluralTemplate(env, plural, count))
                }
            }
        }
    }

    override fun resolveString(key: SyncStringKey, fallback: String, vararg args: Any): String {
        val res = key.toComposeResource()
            ?: return resolvePlural(key, args.firstOrNull() as? Int ?: 0, fallback, *args)
        val tag = currentTag()
        return runCatching {
            val env = ComposeResourceStrings.environmentOrNullForTag(tag)
            val cacheKey = tag to res
            val template = templateCache[cacheKey] ?: run {
                val resolved = runBlocking { ComposeResourceStrings.fetchStringTemplate(env, res) }
                templateCache.putIfAbsent(cacheKey, resolved) ?: resolved
            }
            if (args.isEmpty()) {
                template
            } else {
                val locale = DialbirdLocales.resolveLocaleForTag(tag)
                ComposeTemplateFormatter.formatIfSimple(template, args, locale) ?: runBlocking {
                    if (env != null) getString(env, res, *args) else getString(res, *args)
                }
            }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: fallback
    }

    override fun resolvePlural(key: SyncStringKey, count: Int, fallback: String, vararg args: Any): String {
        val res = key.toComposePluralResource() ?: return resolveString(key, fallback, *args)
        val effectiveArgs: Array<out Any> = if (args.isEmpty()) arrayOf(count) else args
        val tag = currentTag()
        return runCatching {
            val env = ComposeResourceStrings.environmentOrNullForTag(tag)
            val bucket = ComposeTemplateFormatter.pluralBucketFor(tag, count)
            val cacheKey = Triple(tag, res, bucket)
            val template = pluralTemplateCache[cacheKey] ?: run {
                val resolved = runBlocking { ComposeResourceStrings.fetchPluralTemplate(env, res, count) }
                pluralTemplateCache.putIfAbsent(cacheKey, resolved) ?: resolved
            }
            val locale = DialbirdLocales.resolveLocaleForTag(tag)
            ComposeTemplateFormatter.formatIfSimple(template, effectiveArgs, locale) ?: runBlocking {
                if (env != null) getPluralString(env, res, count, *effectiveArgs) else getPluralString(res, count, *effectiveArgs)
            }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: fallback
    }
}
