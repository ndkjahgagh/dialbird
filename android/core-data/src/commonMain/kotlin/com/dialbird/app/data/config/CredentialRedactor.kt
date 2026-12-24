package com.dialbird.app.data.config

import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.data.net.urlEncodeFormUtf8

/**
 * Centralized 4-variant credential & URL log redactor (raw, form-encoded, `%20`-encoded,
 * and `@`-preserving encoded) shared across `StreamUrlResolver`, `SyncRepository`,
 * `UserSyncRepository`, and diagnostics logging (`P1-06`, `P3-1`).
 */
object CredentialRedactor {
    internal val QUERY_SECRET_RE = Regex(
        """([?&](?:token|tok|access_token|auth_token|x-plex-token|x-emby-token|x-mediabrowser-token|x-auth-token|apikey|api_key|pass|password|auth|key|secret|jwt|session|session_id|sessionid|sid|sig|signature)=)([^&#\s]+)""",
        RegexOption.IGNORE_CASE,
    )
    private val QUERY_USERNAME_RE = Regex("""([?&]username=)([^&#\s]+)""", RegexOption.IGNORE_CASE)

    /** Only for logs. [QUERY_SECRET_RE] also finds the token of a playlist address, which a device id is not. */
    private val QUERY_DEVICE_ID_RE = Regex("""([?&](?:sn|device_id2?)=)([^&#\s]+)""", RegexOption.IGNORE_CASE)
    internal val HEADER_SECRET_RE = Regex(
        """((?:X-Plex-Token|X-Emby-Token|X-MediaBrowser-Token|X-Auth-Token|X-Api-Key|Api-Key)\s*[:=]\s*|Bearer\s+|Token=")([^\s",;]+)""",
        RegexOption.IGNORE_CASE,
    )
    internal val BASIC_AUTH_IN_TEXT_RE = Regex("""(https?://)([^/?#\s]+@)""", RegexOption.IGNORE_CASE)
    private val URL_IN_TEXT_RE = Regex("""(https?://)(?:[^/?#\s]+@)?([^/?#\s)]+)([/?#][^\s)]*)?""", RegexOption.IGNORE_CASE)

    private val XTREAM_PATH_CREDENTIALS_RE = Regex("""/(live|movie|series|timeshift)/[^/\s]+/[^/\s]+/""", RegexOption.IGNORE_CASE)

    /**
     * Xtream short live form `scheme://host[:port]/<user>/<pass>/<streamId>[.ext]` (exactly three path segments). The
     * stream id ends at any character that cannot continue a path segment, so ffmpeg/mpv `<url>: <error>`, a URL
     * ending a sentence (`.../123.`) and Kodi pipe headers (`.../123.ts|User-Agent=...`) are covered as well.
     */
    private val XTREAM_ROOT_PATH_CREDENTIALS_RE = Regex(
        """(https?://[^/\s?#"'<>]+)/(?!(?:live|movie|series|timeshift)/)[^/\s?#"'<>|]+/[^/\s?#"'<>|]+/(\d+(?:\.[A-Za-z0-9]{1,5})?)(?![\w/\-]|\.\w)""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Generates all 4 URL/log encoding variants for [secret] (`raw`, `formEncoded`, `%20`-encoded,
     * and `@`-preserving encoded) matching [UrlSecurityPolicy.containsKnownSecret].
     */
    fun encodingVariants(secret: String): List<String> {
        if (secret.isEmpty()) return emptyList()
        val formEncoded = runCatching { urlEncodeFormUtf8(secret) }.getOrDefault(secret)
        val pctEncoded = formEncoded.replace("+", "%20")
        val atEncoded = UrlSecurityPolicy.urlEncodePreservingAt(secret)
        return listOf(secret, formEncoded, pctEncoded, atEncoded)
            .filter { it.isNotEmpty() }
            .distinct()
    }

    /**
     * Redacts all supplied [secrets] (across all 4 encoding variants), Basic Auth userinfo,
     * query credential parameters, sensitive header values, and Xtream path credentials from [text].
     */
    fun redactSecretsForLog(text: String, secrets: Collection<String>): String {
        if (text.isEmpty()) return text
        var out = text
        val sorted = secrets
            .asSequence()
            .map { it.trim() }
            .filter { it.length >= 2 }
            .distinct()
            .sortedByDescending { it.length }
            .toList()
        for (secret in sorted) {
            for (variant in encodingVariants(secret)) {
                if (variant.length >= 2) {
                    out = out.replace(variant, "***")
                }
            }
        }
        out = BASIC_AUTH_IN_TEXT_RE.replace(out) { mr -> "${mr.groupValues[1]}***@" }
        out = QUERY_SECRET_RE.replace(out) { mr -> "${mr.groupValues[1]}***" }
        out = QUERY_DEVICE_ID_RE.replace(out) { mr -> "${mr.groupValues[1]}***" }
        out = QUERY_USERNAME_RE.replace(out) { mr -> "${mr.groupValues[1]}***" }
        out = HEADER_SECRET_RE.replace(out) { mr -> "${mr.groupValues[1]}***" }
        out = XTREAM_PATH_CREDENTIALS_RE.replace(out) { mr -> "/${mr.groupValues[1]}/***/***/" }
        return XTREAM_ROOT_PATH_CREDENTIALS_RE.replace(out) { mr -> "${mr.groupValues[1]}/***/***/${mr.groupValues[2]}" }
    }

    /**
     * Strips any embedded `user:pass@` userinfo, path, query, and fragment from all HTTP(S) URLs
     * inside [text], leaving only `scheme://host[:port]/…` (fixing `SyncRepository.appendRedactedDetail` `P1-06`).
     */
    fun redactUrlsInText(text: String): String {
        if (text.isEmpty()) return text
        return URL_IN_TEXT_RE.replace(text) { mr ->
            val scheme = mr.groupValues[1]
            val hostPort = mr.groupValues[2]
            val suffix = mr.groupValues[3]
            if (suffix.isEmpty()) "$scheme$hostPort" else "$scheme$hostPort/…"
        }
    }

    /** Redacts a single URL to `scheme://host[:port]` (stripping userinfo, path, query, and fragment). */
    fun redactUrlForLog(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return ""
        val parsed = trimmed.toParsedHttpUrlOrNull()
        if (parsed != null) {
            val defaultPort = (parsed.isHttps && parsed.port == 443) || (!parsed.isHttps && parsed.port == 80)
            val hostRendered = if (':' in parsed.host && !parsed.host.startsWith("[")) "[${parsed.host}]" else parsed.host
            return if (defaultPort) "${parsed.scheme}://$hostRendered" else "${parsed.scheme}://$hostRendered:${parsed.port}"
        }
        return redactUrlsInText(trimmed)
    }
}
