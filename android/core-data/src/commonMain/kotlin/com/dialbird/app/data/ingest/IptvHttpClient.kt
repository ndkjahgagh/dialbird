package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import okio.BufferedSource
import okio.Closeable
import okio.IOException

class CredentialTransportException(downgraded: Boolean) : IOException(
    if (downgraded) "Provider redirected to HTTP with credentials. Ask for an HTTPS stream URL."
    else "This provider request requires HTTPS to protect credentials",
) {
    companion object {
        fun find(cause: Throwable): CredentialTransportException? =
            generateSequence(cause) { it.cause }.filterIsInstance<CredentialTransportException>().firstOrNull()
    }
}

/**
 * SSRF guard refusal: a public-looking host resolved to a private-LAN address and the request was not LAN-scoped.
 * Thrown as a plain [IOException] (its class name is surfaced in editor probe results), recognised by message.
 */
object PrivateLanResolutionBlocked {
    const val MESSAGE: String = "Blocked public-origin request resolving to private LAN IP"

    fun exception(): IOException = IOException(MESSAGE)

    fun isIn(cause: Throwable): Boolean =
        generateSequence(cause) { it.cause }.any { it is IOException && it.message == MESSAGE }
}

class NonImageArtworkResponseException(
    val mimeType: String,
) : IOException("Unexpected non-image artwork response ($mimeType)")

class HttpBufferedResponse(
    val source: BufferedSource,
    val code: Int,
    val finalUrl: String,
    val contentType: String? = null,
    val charsetName: String? = null,
    val contentLength: Long = -1L,
    private val closeAction: () -> Unit = {},
) : Closeable {
    override fun close() {
        var firstErr: Throwable? = null
        try {
            source.close()
        } catch (t: Throwable) {
            firstErr = t
        }
        try {
            closeAction()
        } catch (t: Throwable) {
            if (firstErr == null) firstErr = t
        }
        if (firstErr != null) throw firstErr
    }
}

sealed class ConditionalBufferedResult {
    data object NotModified : ConditionalBufferedResult()
    data class Modified(
        val response: HttpBufferedResponse,
        val etag: String,
        val lastModified: String,
    ) : ConditionalBufferedResult()
}

data class HttpRequestSpec(
    val url: String,
    val method: String = "GET",
    val headers: Map<String, String> = emptyMap(),
    val userAgent: String? = StreamUrlResolver.DEFAULT_USER_AGENT,
    val formBody: List<Pair<String, String>>? = null,
    val rawBody: ByteArray? = null,
    val contentType: String? = null,
    val zonePolicy: IptvHttpClient.OriginZonePolicy? = null,
    val allowPrivateLan: Boolean = zonePolicy?.allowPrivateLan ?: false,
    val lanOnly: Boolean = zonePolicy?.lanOnly ?: false,
    val rootOriginHost: String? = zonePolicy?.rootOriginHost,
    val connectTimeoutMs: Long? = null,
    val readTimeoutMs: Long? = null,
    val callTimeoutMs: Long? = null,
    val maxResponseBytes: Long = 16L * 1024L * 1024L,
    val registerWithSyncRequests: Boolean = true,
    val forceCloseConnection: Boolean = false,
    val cookieHeader: String? = null,
)

class HttpRawResponse(
    val code: Int,
    val finalUrl: String,
    val bodyBytes: ByteArray,
    val bodyText: String,
    val headers: Map<String, List<String>> = emptyMap(),
    val contentType: String? = null,
)

fun extractCharsetNameFromContentType(contentType: String?): String? {
    val raw = contentType?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    for (part in raw.split(';').drop(1)) {
        val trimmed = part.trim()
        val eqIdx = trimmed.indexOf('=')
        if (eqIdx <= 0) continue
        val key = trimmed.substring(0, eqIdx).trim().lowercase()
        if (key == "charset") {
            return trimmed.substring(eqIdx + 1)
                .trim()
                .trim('"', '\'')
                .takeIf { it.isNotEmpty() }
        }
    }
    return null
}

internal object IptvHttpSecurity {
    const val COIL_ACCEPT_HEADER = "image/jpeg,image/png,image/webp,image/*;q=0.8"
    const val MAX_REDIRECTS = 5
    val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
    val SAFE_CROSS_ORIGIN_REDIRECT_HEADERS = setOf(
        "user-agent",
        "accept",
        "accept-encoding",
        "accept-language",
        "range",
    )
    private val CRED_FORM_KEYS = setOf(
        "password",
        "pass",
        "pwd",
        "login",
        "username",
        "user",
        "token",
        "auth",
        "apikey",
        "api_key",
        "key",
        "secret",
    )
    private val GENERIC_MEDIA_SEGMENTS = setOf(
        "hls",
        "live",
        "vod",
        "dash",
        "media",
        "video",
        "audio",
        "stream",
        "streams",
        "channel",
        "channels",
        "playlist",
        "playlist.m3u8",
        "index",
        "index.m3u8",
        "master",
        "master.m3u8",
        "mono.m3u8",
        "manifest",
        "manifest.mpd",
        "chunklist",
        "chunklist.m3u8",
        "segments",
        "segment",
        "chunks",
        "chunk",
        "archive",
        "timeshift",
        "movie",
        "movies",
        "series",
        "play",
        "watch",
        "public",
        "free",
        "open",
        "auto",
        "iptv",
        "cdn",
        "edge",
        "origin",
        "content",
        "assets",
        "files",
        "feed",
        "feeds",
        "xmltv",
        "xmltv.xml",
        "epg.xml",
        "epg.xml.gz",
        "guide",
        "guide.xml",
        "1080p",
        "720p",
        "480p",
        "2160p",
    )
    private val GENERIC_MEDIA_PREFIXES = listOf(
        "index.",
        "playlist.",
        "master.",
        "chunklist",
        "manifest.",
        "mono.",
    )

    fun sameOrigin(a: ParsedHttpUrl, b: ParsedHttpUrl): Boolean =
        a.scheme.equals(b.scheme, ignoreCase = true) &&
            a.host.equals(b.host, ignoreCase = true) &&
            a.port == b.port

    fun sameOriginUrl(aUrl: String, bUrl: String): Boolean {
        val a = aUrl.toParsedHttpUrlOrNull() ?: return false
        val b = bUrl.toParsedHttpUrlOrNull() ?: return false
        return sameOrigin(a, b)
    }

    fun isTrustedJellyfinAuthOrigin(candidate: ParsedHttpUrl, allowedOrigin: ParsedHttpUrl): Boolean =
        sameOrigin(candidate, allowedOrigin)

    fun isTrustedJellyfinAuthOriginUrl(candidateUrl: String, allowedOriginUrl: String): Boolean =
        sameOriginUrl(candidateUrl, allowedOriginUrl)

    fun isAllowedJellyfinArtworkUrl(
        candidate: ParsedHttpUrl,
        allowedOrigin: ParsedHttpUrl,
        strictHttps: Boolean = StreamUrlResolver.isStrictHttpsCredentialsEnabled(),
    ): Boolean {
        if (!StreamUrlResolver.isSafeHttpUrl(candidate.toString())) return false
        if (sameOrigin(candidate, allowedOrigin)) return true
        if (strictHttps && allowedOrigin.isHttps && !candidate.isHttps) return false
        if (candidate.host.equals(allowedOrigin.host, ignoreCase = true)) {
            return true
        }
        return StreamUrlResolver.isPublicNonLanHttpUrl(candidate.toString())
    }

    fun isAllowedJellyfinArtworkUrlString(
        candidateUrl: String,
        allowedOriginUrl: String,
        strictHttps: Boolean = StreamUrlResolver.isStrictHttpsCredentialsEnabled(),
    ): Boolean {
        val candidate = candidateUrl.toParsedHttpUrlOrNull() ?: return false
        val allowed = allowedOriginUrl.toParsedHttpUrlOrNull() ?: return false
        return isAllowedJellyfinArtworkUrl(candidate, allowed, strictHttps)
    }

    fun hasCredentialFormPairs(
        formBody: List<Pair<String, String>>?,
        activeSecrets: Collection<String>,
    ): Boolean {
        if (formBody.isNullOrEmpty()) return false
        for ((rawName, rawValue) in formBody) {
            val name = rawName.trim().lowercase()
            val value = rawValue.trim()
            if (value.isEmpty()) continue
            if (name in CRED_FORM_KEYS) return true
            if (activeSecrets.any { s -> s.length >= 3 && value.contains(s, ignoreCase = false) }) return true
        }
        return false
    }

    fun checkTransport(
        url: ParsedHttpUrl,
        headers: Iterable<Pair<String, String>>,
        hasCredFormBody: Boolean,
        activeSecrets: Collection<String>,
        httpsOnlySecrets: Collection<String>,
        downgraded: Boolean = false,
        blockHttpsToHttpDowngrade: Boolean = false,
    ) {
        if (url.isHttps) return
        val urlStr = url.toString()
        val hasPrivateHeaders = StreamUrlResolver.headersContainSensitiveMaterial(headers, activeSecrets)
        if (blockHttpsToHttpDowngrade) {
            if (hasPrivateHeaders ||
                hasCredFormBody ||
                !StreamUrlResolver.isCredentialSafeTransport(urlStr, hasPrivateHeaders, activeSecrets) ||
                !StreamUrlResolver.isSafePlaybackOrProviderTransport(
                    raw = urlStr,
                    httpsOnlySecrets = httpsOnlySecrets,
                    enforceHttpsOnlySecrets = true,
                    hasPrivateHeaders = hasPrivateHeaders,
                )
            ) {
                throw CredentialTransportException(downgraded = downgraded)
            }
            return
        }
        if (!StreamUrlResolver.isSafePlaybackOrProviderTransport(
                raw = urlStr,
                httpsOnlySecrets = httpsOnlySecrets,
                enforceHttpsOnlySecrets = false,
            )
        ) {
            throw CredentialTransportException(downgraded = false)
        }
    }

    fun reusesNonTrivialHttpsSegments(httpsOrigins: List<ParsedHttpUrl>, httpTarget: ParsedHttpUrl): Boolean {
        if (httpsOrigins.isEmpty()) return false
        val originTokens = HashSet<String>()
        for (origin in httpsOrigins) {
            collectNonTrivialTokens(origin, originTokens)
        }
        if (originTokens.isEmpty()) return false
        val targetTokens = HashSet<String>()
        collectNonTrivialTokens(httpTarget, targetTokens)
        return targetTokens.any { it in originTokens }
    }

    private fun collectNonTrivialTokens(url: ParsedHttpUrl, out: MutableSet<String>) {
        for (seg in url.pathSegments) {
            val clean = seg.trim()
            if (isNonTrivialToken(clean)) {
                out.add(clean)
                val decoded = StreamUrlResolver.decodePercentPreservingPlus(clean).trim()
                if (isNonTrivialToken(decoded)) out.add(decoded)
            }
        }
        for (i in 0 until url.querySize) {
            val rawVal = url.queryParameterValue(i)?.trim().orEmpty()
            if (isNonTrivialToken(rawVal)) {
                out.add(rawVal)
            }
        }
    }

    private fun isNonTrivialToken(token: String): Boolean {
        if (token.length < 4) return false
        val low = token.lowercase()
        if (low in GENERIC_MEDIA_SEGMENTS) return false
        if (GENERIC_MEDIA_PREFIXES.any { low.startsWith(it) }) return false
        return true
    }

    fun sanitizeRequestHeaders(
        userAgent: String?,
        headers: Map<String, String>,
        etag: String = "",
        lastModified: String = "",
    ): MutableMap<String, String> {
        val out = LinkedHashMap<String, String>()
        if (userAgent != null) {
            val safeUa = StreamUrlResolver.sanitizeHeaderValue(userAgent)
                .ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
            out["User-Agent"] = safeUa
        }
        out["Accept"] = "*/*"
        if (etag.isNotBlank()) {
            out["If-None-Match"] = StreamUrlResolver.sanitizeHeaderValue(etag)
        }
        if (lastModified.isNotBlank()) {
            out["If-Modified-Since"] = StreamUrlResolver.sanitizeHeaderValue(lastModified)
        }
        for ((k, v) in headers) {
            if (StreamUrlResolver.isValidCustomHeaderName(k)) {
                val safeV = StreamUrlResolver.sanitizeHeaderValue(v)
                if (safeV.isNotEmpty()) {
                    out[k.trim()] = safeV
                }
            }
        }
        return out
    }
}

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
expect class IptvHttpClient() {
    suspend fun openStreamBufferedAsync(
        url: String,
        userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
        headers: Map<String, String> = emptyMap(),
        longCatalogImport: Boolean = false,
        allowPrivateLan: Boolean = false,
    ): HttpBufferedResponse

    suspend fun openStreamConditionalBufferedAsync(
        url: String,
        userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
        headers: Map<String, String> = emptyMap(),
        etag: String = "",
        lastModified: String = "",
        longGuideImport: Boolean = false,
        allowPrivateLan: Boolean = false,
    ): ConditionalBufferedResult

    suspend fun fetchTextAsync(
        url: String,
        userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
        headers: Map<String, String> = emptyMap(),
        maxBytes: Int = 16 * 1024 * 1024,
        allowPrivateLan: Boolean = false,
    ): String

    suspend fun executeRawAsync(spec: HttpRequestSpec): HttpRawResponse

    class OriginZonePolicy(
        allowPrivateLan: Boolean = true,
        lanOnly: Boolean = false,
        rootOriginHost: String? = null,
    ) {
        val allowPrivateLan: Boolean
        val lanOnly: Boolean
        val rootOriginHost: String?
    }

    companion object {
        val COIL_ACCEPT_HEADER: String
        fun clearJellyfinArtworkAuth()
        fun setJellyfinArtworkAuth(originUrl: String?, authHeader: String?)
        fun resolveJellyfinArtworkAuthHeader(allowedOriginUrl: String): String?
        fun clearNegativeDnsCache()
        fun sameOrigin(aUrl: String, bUrl: String): Boolean
        fun isTrustedJellyfinAuthOrigin(candidateUrl: String, allowedOriginUrl: String): Boolean
        fun isAllowedJellyfinArtworkUrl(
            candidateUrl: String,
            allowedOriginUrl: String,
            strictHttps: Boolean = StreamUrlResolver.isStrictHttpsCredentialsEnabled(),
        ): Boolean
        fun isRetryableStaleStreamIo(e: IOException): Boolean
    }
}
