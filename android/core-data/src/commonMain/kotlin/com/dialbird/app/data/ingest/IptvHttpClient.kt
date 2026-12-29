package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.UxPreferenceKeys
import com.dialbird.app.data.net.DialbirdIpUtils
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.data.net.urlEncodeFormUtf8
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import okio.BufferedSource
import okio.Closeable
import okio.IOException
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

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

/** A 301/302/303 would have replayed a [HttpRequestSpec.rejectMethodRewrite] request as a bodyless GET. */
class HttpMethodRewriteException(val statusCode: Int) :
    IOException("HTTP $statusCode redirect would change the request method")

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
    val contentRangeHeader: String? = null,
    val etagHeader: String? = null,
    val lastModifiedHeader: String? = null,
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
    /** Fail with [HttpMethodRewriteException] instead of following a redirect that turns this request into a GET. */
    val rejectMethodRewrite: Boolean = false,
    /** Text-only callers need no retained raw payload or error page. */
    val successTextOnly: Boolean = false,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is HttpRequestSpec) return false
        return url == other.url &&
            method == other.method &&
            headers == other.headers &&
            userAgent == other.userAgent &&
            formBody == other.formBody &&
            (if (rawBody != null) other.rawBody != null && rawBody.contentEquals(other.rawBody) else other.rawBody == null) &&
            contentType == other.contentType &&
            zonePolicy == other.zonePolicy &&
            allowPrivateLan == other.allowPrivateLan &&
            lanOnly == other.lanOnly &&
            rootOriginHost == other.rootOriginHost &&
            connectTimeoutMs == other.connectTimeoutMs &&
            readTimeoutMs == other.readTimeoutMs &&
            callTimeoutMs == other.callTimeoutMs &&
            maxResponseBytes == other.maxResponseBytes &&
            registerWithSyncRequests == other.registerWithSyncRequests &&
            forceCloseConnection == other.forceCloseConnection &&
            cookieHeader == other.cookieHeader &&
            rejectMethodRewrite == other.rejectMethodRewrite &&
            successTextOnly == other.successTextOnly
    }

    override fun hashCode(): Int {
        var result = url.hashCode()
        result = 31 * result + method.hashCode()
        result = 31 * result + headers.hashCode()
        result = 31 * result + (userAgent?.hashCode() ?: 0)
        result = 31 * result + (formBody?.hashCode() ?: 0)
        result = 31 * result + (rawBody?.contentHashCode() ?: 0)
        result = 31 * result + (contentType?.hashCode() ?: 0)
        result = 31 * result + (zonePolicy?.hashCode() ?: 0)
        result = 31 * result + allowPrivateLan.hashCode()
        result = 31 * result + lanOnly.hashCode()
        result = 31 * result + (rootOriginHost?.hashCode() ?: 0)
        result = 31 * result + (connectTimeoutMs?.hashCode() ?: 0)
        result = 31 * result + (readTimeoutMs?.hashCode() ?: 0)
        result = 31 * result + (callTimeoutMs?.hashCode() ?: 0)
        result = 31 * result + maxResponseBytes.hashCode()
        result = 31 * result + registerWithSyncRequests.hashCode()
        result = 31 * result + forceCloseConnection.hashCode()
        result = 31 * result + (cookieHeader?.hashCode() ?: 0)
        result = 31 * result + rejectMethodRewrite.hashCode()
        result = 31 * result + successTextOnly.hashCode()
        return result
    }
}

class HttpRawResponse(
    val code: Int,
    val finalUrl: String,
    val bodyBytes: ByteArray,
    bodyText: String? = null,
    val headers: Map<String, List<String>> = emptyMap(),
    val contentType: String? = null,
) {
    private val precomputedBodyText: String? = bodyText

    val bodyText: String by lazy(LazyThreadSafetyMode.PUBLICATION) {
        precomputedBodyText ?: bodyBytes.decodeToString()
    }
}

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

object IptvHttpSecurity {
    const val COIL_ACCEPT_HEADER = "image/jpeg,image/png,image/webp,image/*;q=0.8"
    const val MAX_REDIRECTS = 5
    val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
    val SAFE_CROSS_ORIGIN_REDIRECT_HEADERS = setOf(
        "user-agent",
        "accept",
        "accept-encoding",
        "accept-language",
        "range",
        "if-none-match",
        "if-modified-since",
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

    fun normalizeHost(raw: String): String = StreamUrlResolver.normalizeHost(raw)

    fun isLoopbackHttpUrl(parsed: ParsedHttpUrl): Boolean = StreamUrlResolver.isLoopbackHttpUrl(parsed)

    fun stripSensitiveAuthHeaders(headers: Map<String, String>): Map<String, String> =
        StreamUrlResolver.stripSensitiveAuthHeaders(headers)

    fun formatMpvHttpHeaderFields(headers: List<Pair<String, String>>): String =
        StreamUrlResolver.formatMpvHttpHeaderFields(headers)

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
            // Pin LAN Jellyfin artwork strictly to the configured origin's port key (P1-05),
            // matching LanArtworkOriginPolicy.Pin so a LAN server cannot pivot across local ports.
            if (StreamUrlResolver.isPrivateLanHostString(allowedOrigin.host) ||
                LanHostAddressPolicy.isAllowedLanHostString(allowedOrigin.host)
            ) {
                return LanArtworkOriginPolicy.portKey(candidate.port) == LanArtworkOriginPolicy.portKey(allowedOrigin.port)
            }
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

    fun containsJsonCredentialKeys(
        rawBody: ByteArray?,
        activeSecrets: Collection<String>,
    ): Boolean {
        if (rawBody == null || rawBody.isEmpty()) return false
        // Fail closed for payloads exceeding 64 KiB (P1-05) so padded/large JSON bodies cannot bypass strict HTTPS.
        if (rawBody.size > 65_536) return true
        val text = rawBody.decodeToString()
        if (activeSecrets.any { s -> s.length >= 3 && text.contains(s, ignoreCase = false) }) return true
        val low = text.lowercase()
        return CRED_FORM_KEYS.any { k -> "\"$k\"" in low }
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
            val safeEtag = StreamUrlResolver.sanitizeHeaderValue(etag)
            if (safeEtag.isNotEmpty()) out["If-None-Match"] = safeEtag
        }
        if (lastModified.isNotBlank()) {
            val safeLastModified = StreamUrlResolver.sanitizeHeaderValue(lastModified)
            if (safeLastModified.isNotEmpty()) out["If-Modified-Since"] = safeLastModified
        }
        for ((k, v) in headers) {
            // H12: Preserve already-origin-scoped Cookie headers from M3U entries for recordings & downloads;
            // user-entered custom headers remain guarded separately by StreamUrlResolver.safeCustomHeadersForUrl.
            if (k.trim().equals("cookie", ignoreCase = true) || StreamUrlResolver.isValidCustomHeaderName(k)) {
                val safeV = StreamUrlResolver.sanitizeHeaderValue(v)
                if (safeV.isNotEmpty()) {
                    val cleanKey = k.trim()
                    val existingKey = out.keys.firstOrNull { it.equals(cleanKey, ignoreCase = true) }
                    if (existingKey != null && existingKey != cleanKey) {
                        out.remove(existingKey)
                    }
                    out[cleanKey] = safeV
                }
            }
        }
        return out
    }
}

enum class DohProvider(
    val id: String,
    val displayName: String,
    val endpointUrl: String,
    val usesWireFormat: Boolean,
) {
    CLOUDFLARE(
        id = "cloudflare",
        displayName = "Cloudflare",
        endpointUrl = "https://cloudflare-dns.com/dns-query",
        usesWireFormat = false,
    ),
    QUAD9(
        id = "quad9",
        displayName = "Quad9",
        endpointUrl = "https://dns.quad9.net/dns-query",
        usesWireFormat = true,
    ),
    GOOGLE(
        id = "google",
        displayName = "Google",
        endpointUrl = "https://dns.google/resolve",
        usesWireFormat = false,
    ),
    ;

    companion object {
        fun fromId(raw: String?): DohProvider {
            val clean = raw?.trim()?.lowercase().orEmpty()
            return entries.firstOrNull { it.id == clean } ?: CLOUDFLARE
        }
    }
}

/**
 * Pure-Kotlin DNS-over-HTTPS (DoH) safety policy, DNS-JSON parser, and RFC 8484 wireformat codec.
 * Strictly bypasses DoH for RFC1918, CGNAT, ULA, link-local, loopback, `.local`/LAN suffixes,
 * single-label hostnames, numeric IP literals, and DoH provider hostnames themselves.
 */
object PublicDohPolicy {
    private val DOH_ENDPOINT_HOSTS = setOf(
        "cloudflare-dns.com",
        "dns.quad9.net",
        "dns.google",
    )
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun shouldBypassDoh(rawHost: String): Boolean {
        var host = StreamUrlResolver.normalizeHost(rawHost)
        val zoneIdx = host.indexOf('%')
        if (zoneIdx >= 0) host = host.substring(0, zoneIdx)
        if (host.isEmpty()) return true
        if (host in DOH_ENDPOINT_HOSTS) return true
        if (DialbirdIpUtils.parseIpLiteralBytes(host) != null) return true
        if ('.' !in host) return true
        if (StreamUrlResolver.isPrivateLanHostString(host) ||
            LanHostAddressPolicy.isAllowedLanHostString(host)
        ) return true
        return false
    }

    @OptIn(ExperimentalEncodingApi::class)
    fun buildDohQueryUrl(provider: DohProvider, hostname: String, recordType: String = "A"): String {
        val cleanHost = hostname.trim().trimEnd('.')
        return if (provider.usesWireFormat) {
            val qType = if (recordType.equals("AAAA", ignoreCase = true)) 28 else 1
            val wire = encodeDnsWireQuery(cleanHost, qType)
            val b64 = Base64.UrlSafe.encode(wire).trimEnd('=')
            "${provider.endpointUrl}?dns=$b64"
        } else {
            val rType = if (recordType.equals("AAAA", ignoreCase = true)) "AAAA" else "A"
            "${provider.endpointUrl}?name=${urlEncodeFormUtf8(cleanHost)}&type=$rType"
        }
    }

    fun acceptHeaderFor(provider: DohProvider): String =
        if (provider.usesWireFormat) "application/dns-message" else "application/dns-json"

    internal fun isNegativeReply(provider: DohProvider, body: ByteArray): Boolean {
        if (provider.usesWireFormat) {
            if (body.size < 12 || (body[2].toInt() and 0x82) != 0x80) return false
            val code = body[3].toInt() and 0x0f
            return code == 3 || (code == 0 && body[6].toInt() == 0 && body[7].toInt() == 0)
        }
        val root = runCatching { json.parseToJsonElement(body.decodeToString()) as? JsonObject }.getOrNull() ?: return false
        val status = (root["Status"] as? JsonPrimitive)?.intOrNull
        return status == 3 || (status == 0 && (root["Answer"] == null || (root["Answer"] as? JsonArray)?.isEmpty() == true))
    }

    fun parseDohResponse(provider: DohProvider, body: ByteArray): List<ByteArray> =
        if (provider.usesWireFormat) {
            parseDnsWireAddresses(body)
        } else {
            parseDohJsonAddresses(body.decodeToString())
        }

    fun parseDohJsonAddresses(rawJson: String): List<ByteArray> {
        val root = runCatching { json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull() ?: return emptyList()
        val status = (root["Status"] as? JsonPrimitive)?.intOrNull ?: return emptyList()
        if (status != 0) return emptyList()
        val answers = root["Answer"] as? JsonArray ?: return emptyList()
        val out = ArrayList<ByteArray>(answers.size)
        for (el in answers) {
            val obj = el as? JsonObject ?: continue
            val rrType = (obj["type"] as? JsonPrimitive)?.intOrNull ?: continue
            val data = (obj["data"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (data.isEmpty()) continue
            val bytes = when (rrType) {
                1 -> DialbirdIpUtils.parseFlexibleIpv4Literal(data)
                28 -> DialbirdIpUtils.parseIpv6Literal(data)
                else -> null
            } ?: continue
            if (!DialbirdIpUtils.isBlockedSpecialAddressBytes(bytes) &&
                !DialbirdIpUtils.isPrivateLanAddressBytes(bytes)
            ) {
                out.add(bytes)
            }
        }
        return out.sortedBy { if (it.size == 4) 0 else 1 }
    }

    fun encodeDnsWireQuery(hostname: String, recordType: Int = 1): ByteArray {
        val clean = hostname.trim().trimEnd('.')
        require(clean.isNotEmpty()) { "DNS hostname must not be empty" }
        val labels = clean.split('.')
        val encodedLabels = ArrayList<ByteArray>(labels.size)
        var wireNameLen = 1 // trailing root label 0x00
        for (label in labels) {
            require(label.isNotEmpty()) { "DNS hostname contains empty label: $hostname" }
            val bytes = label.encodeToByteArray()
            require(bytes.size in 1..63) { "DNS label exceeds 63 bytes: $label" }
            for (b in bytes) {
                val u = b.toInt() and 0xFF
                require(u in 0x21..0x7E) { "DNS label contains non-ASCII or control character" }
            }
            wireNameLen += 1 + bytes.size
            require(wireNameLen <= 255) { "DNS wire name exceeds 255 bytes" }
            encodedLabels.add(bytes)
        }
        val out = ArrayList<Byte>(12 + wireNameLen + 4)
        // Header: ID=0 (RFC 8484 §4.1), Flags=0x0100 (RD=1), QDCOUNT=1, AN/NS/AR=0
        out.add(0); out.add(0)
        out.add(0x01); out.add(0x00)
        out.add(0); out.add(1)
        out.add(0); out.add(0)
        out.add(0); out.add(0)
        out.add(0); out.add(0)
        for (bytes in encodedLabels) {
            out.add(bytes.size.toByte())
            for (b in bytes) out.add(b)
        }
        out.add(0) // Root label
        out.add(((recordType ushr 8) and 0xFF).toByte())
        out.add((recordType and 0xFF).toByte())
        // Class IN = 1
        out.add(0); out.add(1)
        return out.toByteArray()
    }

    fun parseDnsWireAddresses(packet: ByteArray): List<ByteArray> {
        if (packet.size < 12) return emptyList()
        fun u8(idx: Int): Int = packet[idx].toInt() and 0xFF
        fun u16(idx: Int): Int = (u8(idx) shl 8) or u8(idx + 1)

        val flags = u16(2)
        // Require QR=1 (response) and TC=0 (not truncated) per RFC 1035 / P2-25.
        if ((flags and 0x8200) != 0x8000) return emptyList()
        val rcode = flags and 0x0F
        if (rcode != 0) return emptyList()
        val qdCount = u16(4)
        val anCount = u16(6)
        if (qdCount > 32 || anCount <= 0) return emptyList()

        fun skipName(startIdx: Int): Int {
            var pos = startIdx
            var steps = 0
            while (pos < packet.size && steps < 128) {
                steps++
                val len = u8(pos)
                if (len == 0) return pos + 1
                if ((len and 0xC0) == 0xC0) {
                    return if (pos + 1 < packet.size) pos + 2 else -1
                }
                if ((len and 0xC0) != 0) return -1
                pos += 1 + len
            }
            return -1
        }

        var cursor = 12
        for (q in 0 until qdCount) {
            cursor = skipName(cursor)
            if (cursor < 0 || cursor + 4 > packet.size) return emptyList()
            cursor += 4 // QTYPE + QCLASS
        }

        val boundedAnCount = minOf(anCount, 256)
        val out = ArrayList<ByteArray>(minOf(boundedAnCount, 32))
        for (a in 0 until boundedAnCount) {
            cursor = skipName(cursor)
            if (cursor < 0 || cursor + 10 > packet.size) break
            val rrType = u16(cursor)
            val rrClass = u16(cursor + 2)
            val rdLength = u16(cursor + 8)
            cursor += 10
            if (cursor + rdLength > packet.size) break
            if (rrClass == 1) {
                val bytes = when {
                    rrType == 1 && rdLength == 4 -> packet.copyOfRange(cursor, cursor + 4)
                    rrType == 28 && rdLength == 16 -> packet.copyOfRange(cursor, cursor + 16)
                    else -> null
                }
                if (bytes != null &&
                    !DialbirdIpUtils.isBlockedSpecialAddressBytes(bytes) &&
                    !DialbirdIpUtils.isPrivateLanAddressBytes(bytes)
                ) {
                    out.add(bytes)
                }
            }
            cursor += rdLength
        }
        return out.sortedBy { if (it.size == 4) 0 else 1 }
    }
}

object PublicDohResolver {
    private val enabledRef = atomic(false)
    private val providerRef = atomic(DohProvider.CLOUDFLARE)

    fun configure(enabled: Boolean, providerId: String = "cloudflare") {
        enabledRef.value = enabled
        providerRef.value = DohProvider.fromId(providerId)
    }

    fun isEnabled(): Boolean = enabledRef.value

    fun currentProvider(): DohProvider = providerRef.value

    fun hydrateFromPrefs(prefs: PreferencesStore) {
        val enabled = runCatching { prefs.getBoolean(UxPreferenceKeys.KEY_DOH_ENABLED, false) }.getOrDefault(false)
        val provider = runCatching {
            prefs.getString(UxPreferenceKeys.KEY_DOH_PROVIDER, "cloudflare")
        }.getOrNull()
        configure(enabled = enabled, providerId = provider ?: "cloudflare")
    }

    suspend fun resolveHostSuspend(
        hostname: String,
        fetcher: suspend (url: String, acceptHeader: String) -> ByteArray?,
    ): List<ByteArray> {
        if (!isEnabled() || PublicDohPolicy.shouldBypassDoh(hostname)) return emptyList()
        val provider = currentProvider()
        val accept = PublicDohPolicy.acceptHeaderFor(provider)
        // Issue A and AAAA DoH queries concurrently to halve cold DNS latency (P2-25).
        return coroutineScope {
            val aDeferred = async {
                val body = runSuspendCatching {
                    val url = PublicDohPolicy.buildDohQueryUrl(provider, hostname, "A")
                    fetcher(url, accept)
                }.getOrNull() ?: return@async emptyList()
                PublicDohPolicy.parseDohResponse(provider, body)
            }
            val aaaaDeferred = async {
                val body = runSuspendCatching {
                    val url = PublicDohPolicy.buildDohQueryUrl(provider, hostname, "AAAA")
                    fetcher(url, accept)
                }.getOrNull() ?: return@async emptyList()
                PublicDohPolicy.parseDohResponse(provider, body)
            }
            (aDeferred.await() + aaaaDeferred.await()).sortedBy { if (it.size == 4) 0 else 1 }
        }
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
        unboundedBodyTimeout: Boolean = false,
    ): HttpBufferedResponse

    suspend fun openStreamConditionalBufferedAsync(
        url: String,
        userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
        headers: Map<String, String> = emptyMap(),
        etag: String = "",
        lastModified: String = "",
        longGuideImport: Boolean = false,
        allowPrivateLan: Boolean = false,
        zonePolicy: OriginZonePolicy? = null,
    ): ConditionalBufferedResult

    suspend fun fetchTextAsync(
        url: String,
        userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
        headers: Map<String, String> = emptyMap(),
        maxBytes: Int = 16 * 1024 * 1024,
        allowPrivateLan: Boolean = false,
    ): String

    suspend fun executeRawAsync(spec: HttpRequestSpec): HttpRawResponse

    suspend fun openRawStreamAsync(spec: HttpRequestSpec): HttpBufferedResponse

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
        fun clearPlexArtworkAuth()
        fun setPlexArtworkAuth(originUrl: String?, token: String?)
        fun resolvePlexArtworkToken(candidateUrl: String): String?
        fun clearNegativeDnsCache()

        /** Drops resolved and failed lookups alike; addresses learned on one network may be wrong on the next. */
        fun clearDnsCaches()
        fun sameOrigin(aUrl: String, bUrl: String): Boolean
        fun isTrustedJellyfinAuthOrigin(candidateUrl: String, allowedOriginUrl: String): Boolean
        fun isAllowedJellyfinArtworkUrl(
            candidateUrl: String,
            allowedOriginUrl: String,
            strictHttps: Boolean = StreamUrlResolver.isStrictHttpsCredentialsEnabled(),
        ): Boolean
        fun isRetryableStaleStreamIo(e: IOException): Boolean
        fun configureDoh(enabled: Boolean, providerId: String = "cloudflare")
        fun isDohEnabled(): Boolean
        fun currentDohProvider(): DohProvider
        fun hydrateDohPrefs(prefs: PreferencesStore)
    }
}
