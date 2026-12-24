package com.dialbird.app.data.config

import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.DispatcharrUrls
import com.dialbird.app.data.ingest.LanArtworkOriginPolicy
import com.dialbird.app.data.net.DialbirdIpUtils
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.data.net.urlEncodeFormUtf8

/**
 * Pure URL, host, transport, header, and logo security policy helpers extracted from
 * [StreamUrlResolver] (`P0-08`, `P0-09`, `P3-1`).
 */
object UrlSecurityPolicy {
    val PUBLIC_HTTP_HEADERS: Set<String> = setOf(
        "user-agent",
        "accept",
        "accept-encoding",
        "accept-language",
        "range",
        "if-none-match",
        "if-modified-since",
        "icy-metadata",
        "cache-control",
        "pragma",
        "referer",
        "origin",
    )

    val SENSITIVE_AUTH_HEADER_NAMES: Set<String> = setOf(
        "authorization",
        "proxy-authorization",
        "cookie",
        "x-plex-token",
        "x-emby-token",
        "x-emby-authorization",
        "x-mediabrowser-token",
        "x-api-key",
        "api-key",
        "x-auth-token",
        "x-access-token",
    )

    internal val CREDENTIAL_QUERY_PARAMS: Set<String> = setOf(
        "username",
        "user",
        "password",
        "pass",
        "pwd",
        "token",
        "tok",
        "access_token",
        "auth_token",
        "auth",
        "apikey",
        "api_key",
        "key",
        "secret",
        "mac",
        "session",
        "session_id",
        "sessionid",
        "sid",
        "jwt",
        "signature",
        "sig",
        "x-plex-token",
    )

    val GENERIC_NON_XTREAM_FIRST_SEGMENTS: Set<String> = setOf(
        "hls",
        "stream",
        "streams",
        "channel",
        "channels",
        "cdn",
        "media",
        "segment",
        "segments",
        "chunk",
        "chunks",
        "video",
        "audio",
        "play",
        "watch",
        "public",
        "auto",
        "iptv",
        "tv",
        "vod",
    )

    private val LOCAL_LAN_HOST_SUFFIXES: Set<String> = setOf(
        ".local",
        ".lan",
        ".internal",
        ".home.arpa",
        ".home",
        ".localdomain",
        ".corp",
        ".intranet",
        ".ts.net",
    )

    private val RESOLUTION_P_PARAM_RE = Regex("""^\d{3,4}p?$""", RegexOption.IGNORE_CASE)
    internal val OPAQUE_PATH_TOKEN_RE = Regex("""^[A-Fa-f0-9]{16,}$|^(?=.*[A-Za-z])(?=.*\d)[A-Za-z0-9_\-]{16,}$""")
    internal val MAC_ADDR_RE = Regex("""^[0-9a-f]{2}(?::[0-9a-f]{2}){5}$""", RegexOption.IGNORE_CASE)
    internal val RFC7230_HEADER_NAME_RE = Regex("""^[!#$%&'*+\-.^_`|~0-9A-Za-z]+$""")
    private val PIPE_HEADER_SPLIT_RE = Regex(
        """&(?=(?:user-agent|http-user-agent|referer|referrer|http-referrer|cookie|cookies|origin)=)""",
        RegexOption.IGNORE_CASE,
    )
    private val FORBIDDEN_CUSTOM_HEADERS = setOf(
        "host",
        "cookie",
        "cookie2",
        "content-length",
        "transfer-encoding",
        "connection",
        "upgrade",
        "te",
        "trailer",
        "proxy-connection",
        "keep-alive",
    )

    fun isValidMacAddress(mac: String): Boolean = MAC_ADDR_RE.matches(mac)

    fun isValidCustomHeaderName(rawName: String): Boolean {
        val trimmed = rawName.trim()
        if (trimmed.isEmpty() || !RFC7230_HEADER_NAME_RE.matches(trimmed)) return false
        return trimmed.lowercase() !in FORBIDDEN_CUSTOM_HEADERS
    }

    fun sanitizeHeaderValue(rawValue: String): String {
        val sb = StringBuilder(rawValue.length)
        for (ch in rawValue.trim()) {
            val code = ch.code
            if (ch == '\t' || code in 0x20..0x7E) {
                sb.append(ch)
            }
        }
        return sb.toString().trim()
    }

    fun decodePercentPreservingPlus(raw: String): String {
        if ('%' !in raw) return raw
        val buf = ArrayList<Byte>(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '%' && i + 2 < raw.length) {
                val hi = raw[i + 1].digitToIntOrNull(16)
                val lo = raw[i + 2].digitToIntOrNull(16)
                if (hi != null && lo != null) {
                    buf.add(((hi shl 4) or lo).toByte())
                    i += 3
                    continue
                }
            }
            val bytes = c.toString().encodeToByteArray()
            for (b in bytes) buf.add(b)
            i++
        }
        return runCatching { buf.toByteArray().decodeToString() }.getOrDefault(raw)
    }

    fun urlEncodePreservingAt(raw: String): String =
        runCatching {
            urlEncodeFormUtf8(raw)
                .replace("%40", "@")
                .replace("+", "%20")
        }.getOrDefault(raw)

    fun splitUrlAndPipeHeaders(rawUrl: String): ParsedStreamUrlAndHeaders {
        val trimmed = rawUrl.trim()
        val pipeIdx = trimmed.indexOf('|')
        if (pipeIdx <= 0) return ParsedStreamUrlAndHeaders(cleanUrl = trimmed)
        val clean = trimmed.substring(0, pipeIdx).trim()
        val suffix = trimmed.substring(pipeIdx + 1).trim()
        var ua = ""
        var ref = ""
        var cookie = ""
        val extraHeaders = LinkedHashMap<String, String>()
        if (suffix.isNotEmpty()) {
            for (part in suffix.split(PIPE_HEADER_SPLIT_RE)) {
                val eq = part.indexOf('=')
                if (eq <= 0) continue
                val k = part.substring(0, eq).trim().lowercase()
                val vRaw = part.substring(eq + 1).trim()
                val v = sanitizeHeaderValue(decodePercentPreservingPlus(vRaw))
                if (v.isEmpty()) continue
                when (k) {
                    "user-agent", "http-user-agent" -> ua = v
                    "referer", "referrer", "http-referrer" -> ref = v
                    "cookie", "cookies" -> cookie = v
                    "origin" -> extraHeaders["Origin"] = v
                }
            }
        }
        return ParsedStreamUrlAndHeaders(
            cleanUrl = clean,
            userAgent = ua,
            referer = ref,
            cookie = cookie,
            extraHeaders = extraHeaders,
        )
    }

    fun normalizeHost(raw: String): String {
        var host = raw.trim().lowercase()
        while (host.endsWith('.')) host = host.dropLast(1)
        if (host.startsWith("[") && host.endsWith("]") && host.length > 2) {
            host = host.substring(1, host.length - 1)
        }
        while (host.endsWith('.')) host = host.dropLast(1)
        return host
    }

    fun isSafeHostString(rawHost: String): Boolean {
        var host = normalizeHost(rawHost)
        val zoneIdx = host.indexOf('%')
        if (zoneIdx >= 0 && ':' !in host.substring(0, zoneIdx)) return false
        if (zoneIdx >= 0) host = host.substring(0, zoneIdx)
        if (host.isEmpty()) return false
        // Reject whitespace, control characters, and non-ASCII/fullwidth IDN bypass characters (P0-09).
        if (host.any { it.code <= 0x20 || it.code >= 0x7F }) return false
        if (host == "localhost" || host == "localhost.localdomain" || host.endsWith(".localhost") ||
            host == "ip6-localhost" || host == "ip6-loopback" ||
            host == "metadata.google.internal" || host == "metadata.goog" || host == "metadata" ||
            host == "169.254.169.254" || host == "169.254.170.2" || host == "169.254.170.23" ||
            host == "100.100.100.200"
        ) {
            return false
        }

        DialbirdIpUtils.parseFlexibleIpv4Literal(host)?.let { ipv4Bytes ->
            return !DialbirdIpUtils.isBlockedSpecialAddressBytes(ipv4Bytes)
        }
        if (':' in host) {
            val ipv6Bytes = DialbirdIpUtils.parseIpv6Literal(host) ?: return false
            return !DialbirdIpUtils.isBlockedSpecialAddressBytes(ipv6Bytes)
        }
        LanHostAddressPolicy.parsePlexDirectIpBytes(host)?.let { plexIp ->
            if (DialbirdIpUtils.isBlockedSpecialAddressBytes(plexIp)) return false
        }
        return true
    }

    private fun parseSafeHttpUrl(url: String): ParsedHttpUrl? {
        val trimmed = url.trim()
        val low = trimmed.lowercase()
        if (!low.startsWith("http://") && !low.startsWith("https://")) return null
        val authorityAndPath = trimmed.substringBefore('?').substringBefore('#')
        if ('\\' in authorityAndPath) return null
        val parsed = trimmed.toParsedHttpUrlOrNull() ?: return null
        return if (isSafeHostString(parsed.host)) parsed else null
    }

    fun isSafeHttpUrl(url: String): Boolean = parseSafeHttpUrl(url) != null

    fun isLoopbackHttpUrl(parsed: ParsedHttpUrl): Boolean {
        val scheme = parsed.scheme.lowercase()
        if (scheme != "http" && scheme != "https") return false
        var host = normalizeHost(parsed.host)
        val zoneIdx = host.indexOf('%')
        if (zoneIdx >= 0 && ':' !in host.substring(0, zoneIdx)) return false
        if (zoneIdx >= 0) host = host.substring(0, zoneIdx)
        if (host.isEmpty()) return false
        if (host == "localhost" || host == "localhost.localdomain" || host.endsWith(".localhost") ||
            host == "ip6-localhost" || host == "ip6-loopback"
        ) {
            return true
        }
        DialbirdIpUtils.parseFlexibleIpv4Literal(host)?.let { bytes ->
            return (bytes[0].toInt() and 0xFF) == 127
        }
        if (':' in host) {
            val ipv6 = DialbirdIpUtils.parseIpv6Literal(host) ?: return false
            val isIpv6Loopback = (0..14).all { ipv6[it] == 0.toByte() } && ipv6[15] == 1.toByte()
            if (isIpv6Loopback) return true
            val embeddedV4 = DialbirdIpUtils.extractEmbeddedIpv4(ipv6)
            if (embeddedV4 != null && (embeddedV4[0].toInt() and 0xFF) == 127) return true
        }
        return false
    }

    fun isLoopbackHttpUrl(url: String): Boolean =
        url.trim().toParsedHttpUrlOrNull()?.let(::isLoopbackHttpUrl) == true

    fun stripSensitiveAuthHeaders(headers: Map<String, String>): Map<String, String> {
        if (headers.isEmpty()) return headers
        val filtered = LinkedHashMap<String, String>(headers.size)
        for ((k, v) in headers) {
            if (k.trim().lowercase() !in SENSITIVE_AUTH_HEADER_NAMES) {
                filtered[k] = v
            }
        }
        return filtered
    }

    fun formatMpvHttpHeaderFields(headers: List<Pair<String, String>>): String {
        if (headers.isEmpty()) return ""
        val encoded = ArrayList<String>(headers.size)
        for ((rawKey, rawValue) in headers) {
            val k = rawKey.trim()
            if (k.isEmpty() || !RFC7230_HEADER_NAME_RE.matches(k)) continue
            val v = sanitizeHeaderValue(rawValue)
            if (v.isEmpty()) continue
            // H25: http-header-fields is an mpv OPT_STRINGLIST (comma-separated, '\,' escapes literal commas).
            // '%n%' framing is only for key/value lists (demuxer-lavf-o/stream-lavf-o) and corrupts header names here.
            var escaped = "$k: $v".replace(",", "\\,")
            if (escaped.endsWith("\\")) {
                escaped = "$escaped "
            }
            encoded.add(escaped)
        }
        return encoded.joinToString(",")
    }

    fun isPrivateLanHostString(rawHost: String): Boolean {
        var host = normalizeHost(rawHost)
        val zoneIdx = host.indexOf('%')
        if (zoneIdx >= 0 && ':' !in host.substring(0, zoneIdx)) return true
        if (zoneIdx >= 0) host = host.substring(0, zoneIdx)
        if (host.isEmpty()) return true
        if (!isSafeHostString(host)) return true

        DialbirdIpUtils.parseFlexibleIpv4Literal(host)?.let { ipv4Bytes ->
            return DialbirdIpUtils.isBlockedSpecialAddressBytes(ipv4Bytes) ||
                DialbirdIpUtils.isPrivateLanAddressBytes(ipv4Bytes)
        }
        if (':' in host) {
            val ipv6Bytes = DialbirdIpUtils.parseIpv6Literal(host) ?: return true
            return DialbirdIpUtils.isBlockedSpecialAddressBytes(ipv6Bytes) ||
                DialbirdIpUtils.isPrivateLanAddressBytes(ipv6Bytes)
        }
        if ('.' !in host) return true
        if (LOCAL_LAN_HOST_SUFFIXES.any { host.endsWith(it) }) return true
        if (LanHostAddressPolicy.isPlexDirectPrivateHost(host)) return true
        return false
    }

    fun isPublicNonLanHttpUrl(url: String): Boolean {
        val parsed = parseSafeHttpUrl(url) ?: return false
        return !isPrivateLanHostString(parsed.host)
    }

    /**
     * Returns true if the user explicitly configured this source's primary endpoint on a private LAN host
     * (including local HDHomeRun OTA network tuners). Local `.m3u` documents require explicit user opt-in
     * via [SourceSecrets.allowPrivateLanForLocalPlaylist] so downloaded untrusted files cannot access LAN (`P0-08`).
     */
    fun isSourceConfiguredOnPrivateLan(secrets: SourceSecrets): Boolean {
        if (secrets.hdhomerunHost.trim().isNotEmpty()) return true
        if (LocalPlaylistReference.isLocal(secrets.playlistUrl)) {
            return secrets.allowPrivateLanForLocalPlaylist
        }
        val primaryUrls = listOf(
            secrets.xtreamBaseUrl,
            secrets.playlistUrl,
            secrets.portalUrl,
            secrets.dispatcharrUrl,
        ).map { it.trim() }.filter { it.isNotEmpty() }
        return primaryUrls.any { raw ->
            val parsed = raw.toParsedHttpUrlOrNull()
            parsed != null && isSafeHostString(parsed.host) && isPrivateLanHostString(parsed.host)
        }
    }

    fun isSourceConfiguredOnPrivateLan(sourceType: SourceType, secrets: SourceSecrets): Boolean =
        when (sourceType) {
            SourceType.HDHOMERUN -> secrets.hdhomerunHost.trim().isNotEmpty()
            SourceType.M3U_PLAYLIST -> {
                val raw = secrets.playlistUrl.trim()
                if (LocalPlaylistReference.isLocal(raw)) {
                    secrets.allowPrivateLanForLocalPlaylist
                } else {
                    val parsed = raw.toParsedHttpUrlOrNull()
                    parsed != null && isSafeHostString(parsed.host) && isPrivateLanHostString(parsed.host)
                }
            }
            SourceType.XTREAM -> {
                val parsed = secrets.xtreamBaseUrl.trim().toParsedHttpUrlOrNull()
                parsed != null && isSafeHostString(parsed.host) && isPrivateLanHostString(parsed.host)
            }
            SourceType.STALKER -> {
                val parsed = secrets.portalUrl.trim().toParsedHttpUrlOrNull()
                parsed != null && isSafeHostString(parsed.host) && isPrivateLanHostString(parsed.host)
            }
            SourceType.DISPATCHARR -> {
                val parsed = secrets.dispatcharrUrl.trim().toParsedHttpUrlOrNull()
                parsed != null && isSafeHostString(parsed.host) && isPrivateLanHostString(parsed.host)
            }
            SourceType.JELLYFIN_LIVE -> false
        }

    fun hasPrivateHeaders(headers: Map<String, String>): Boolean =
        headers.keys.any { it.trim().lowercase() !in PUBLIC_HTTP_HEADERS }

    internal fun isShortCredentialQueryParam(url: ParsedHttpUrl, index: Int): Boolean {
        val key = url.queryParameterName(index).lowercase()
        if (key in CREDENTIAL_QUERY_PARAMS) return true
        val value = url.queryParameterValue(index)?.trim().orEmpty()
        if (key == "u") {
            return (0 until url.querySize).any { other ->
                val ok = url.queryParameterName(other).lowercase()
                ok == "p" || ok == "pass" || ok == "password" || ok == "pwd"
            }
        }
        if (key == "p") {
            val pairedWithUser = (0 until url.querySize).any { other ->
                val ok = url.queryParameterName(other).lowercase()
                ok == "u" || ok == "user" || ok == "username"
            }
            return pairedWithUser || (value.length >= 4 && !RESOLUTION_P_PARAM_RE.matches(value))
        }
        return false
    }

    data class CompiledSecretMatcher(
        val raw: String,
        val isMac: Boolean,
        val allowSubstring: Boolean,
        val variants: List<String>,
    )

    fun compileSecrets(secrets: Collection<String>): List<CompiledSecretMatcher> {
        if (secrets.isEmpty()) return emptyList()
        val out = ArrayList<CompiledSecretMatcher>(secrets.size)
        for (rawSecret in secrets) {
            val secret = rawSecret.trim()
            if (secret.length < 3) continue
            val isMac = MAC_ADDR_RE.matches(secret)
            out.add(
                CompiledSecretMatcher(
                    raw = secret,
                    isMac = isMac,
                    allowSubstring = secret.length >= 5 || isMac,
                    variants = CredentialRedactor.encodingVariants(secret),
                ),
            )
        }
        return out
    }

    fun containsKnownSecret(url: ParsedHttpUrl, knownSecrets: Collection<String>): Boolean {
        if (knownSecrets.isEmpty()) return false
        val compiled = if (knownSecrets === StreamUrlResolver.activeConfiguredSecrets()) {
            StreamUrlResolver.activeCompiledSecrets()
        } else {
            compileSecrets(knownSecrets)
        }
        return containsKnownSecretCompiled(url, compiled)
    }

    fun containsKnownSecretCompiled(url: ParsedHttpUrl, compiledSecrets: List<CompiledSecretMatcher>): Boolean {
        if (compiledSecrets.isEmpty()) return false
        val rawPath = url.encodedPath
        val rawQuery = url.encodedQuery
        val rawAfterAuthority = if (rawQuery != null) "$rawPath?$rawQuery" else rawPath
        val decodedAfterAuthority = decodePercentPreservingPlus(rawAfterAuthority)
        val decodedQueryPlus = rawQuery?.let { decodePercentPreservingPlus(it.replace('+', ' ')) }.orEmpty()

        val rawSegments = url.encodedPathSegments.filter { it.isNotEmpty() }
        val decSegments = url.pathSegments.filter { it.isNotEmpty() }
        val queryValues = buildList {
            for (i in 0 until url.querySize) {
                url.queryParameterValue(i)?.takeIf { it.isNotEmpty() }?.let(::add)
            }
        }
        val rawQueryValues = rawQuery?.split('&').orEmpty().mapNotNull { pair ->
            val eq = pair.indexOf('=')
            if (eq > 0 && eq + 1 < pair.length) pair.substring(eq + 1) else null
        }

        for (entry in compiledSecrets) {
            val isMac = entry.isMac
            val variants = entry.variants

            fun matchesExact(candidate: String): Boolean {
                if (candidate.isEmpty()) return false
                val stem = candidate.substringBefore('.')
                return variants.any { v ->
                    candidate.equals(v, ignoreCase = isMac) ||
                        (stem.isNotEmpty() && stem.equals(v, ignoreCase = isMac))
                }
            }

            if (rawSegments.any(::matchesExact) || decSegments.any(::matchesExact) ||
                queryValues.any(::matchesExact) || rawQueryValues.any(::matchesExact)
            ) {
                return true
            }

            if (entry.allowSubstring) {
                if (variants.any { v ->
                        rawAfterAuthority.contains(v, ignoreCase = isMac) ||
                            decodedAfterAuthority.contains(v, ignoreCase = isMac) ||
                            (decodedQueryPlus.isNotEmpty() && decodedQueryPlus.contains(v, ignoreCase = isMac))
                    }
                ) {
                    return true
                }
            }
        }
        return false
    }

    fun looksLikeXtreamPath(url: ParsedHttpUrl): Boolean {
        val parts = url.pathSegments.filter { it.isNotEmpty() }
        if (parts.size == 3 &&
            parts[0].lowercase() !in GENERIC_NON_XTREAM_FIRST_SEGMENTS &&
            parts[2].substringBefore('.').let { it.isNotEmpty() && it.all(Char::isDigit) }
        ) {
            return true
        }
        return parts.indices.any { i ->
            val kind = parts[i].lowercase()
            val remaining = parts.size - i
            when (kind) {
                "live", "movie", "series" -> remaining >= 4 &&
                    parts.last().substringBefore('.').let { it.isNotEmpty() && it.all(Char::isDigit) }
                "timeshift" -> remaining >= 6 &&
                    parts.last().substringBefore('.').let { it.isNotEmpty() && it.all(Char::isDigit) }
                else -> false
            }
        }
    }

    fun looksLikePlaintextXtreamPath(raw: String): Boolean {
        val url = raw.toParsedHttpUrlOrNull() ?: return false
        if (url.isHttps) return false
        return looksLikeXtreamPath(url)
    }

    fun isCredentialSafeTransportParsed(
        url: ParsedHttpUrl,
        raw: String,
        credentialed: Boolean = false,
        knownSecrets: Collection<String> = emptyList(),
        isExemptDispatcharrProxy: (ParsedHttpUrl) -> Boolean = StreamUrlResolver::isConfiguredDispatcharrProxyUrl,
        ignoreScheme: Boolean = false,
    ): Boolean {
        if (StreamUrlResolver.containsCredentialPlaceholder(raw)) return false
        if (!ignoreScheme && url.isHttps) return true
        if (credentialed || url.encodedUsername.isNotEmpty() || url.encodedPassword.isNotEmpty()) return false
        if ((0 until url.querySize).any { isShortCredentialQueryParam(url, it) }) {
            return false
        }
        val exemptSegment = if (isExemptDispatcharrProxy(url)) {
            DispatcharrUrls.proxyStreamUuidSegmentIndex(url)
        } else {
            -1
        }
        if (url.pathSegments.withIndex().any { (idx, seg) ->
                val clean = seg.trim()
                idx != exemptSegment &&
                    clean.length >= 16 && '.' !in clean && OPAQUE_PATH_TOKEN_RE.matches(clean)
            }
        ) {
            return false
        }
        if (containsKnownSecret(url, knownSecrets)) {
            return false
        }
        return true
    }

    fun headersContainSensitiveMaterial(
        headers: Iterable<Pair<String, String>>,
        knownSecrets: Collection<String>,
    ): Boolean {
        for ((rawName, rawValue) in headers) {
            val name = rawName.trim().lowercase()
            if (name.isEmpty()) continue
            if (name !in PUBLIC_HTTP_HEADERS) return true
            val value = rawValue.trim()
            if (value.isEmpty()) continue
            if (knownSecrets.any { secret ->
                    val s = secret.trim()
                    if (s.length < 3) return@any false
                    val isMac = MAC_ADDR_RE.matches(s)
                    if (s.length >= 5 || isMac) {
                        value.contains(s, ignoreCase = isMac)
                    } else {
                        value.equals(s, ignoreCase = false)
                    }
                }
            ) {
                return true
            }
            if (name == "referer" || name == "origin") {
                val refUrl = value.toParsedHttpUrlOrNull()
                if (refUrl != null) {
                    val httpProbe = refUrl.newBuilder().scheme("http").build().toString()
                    if (!StreamUrlResolver.isCredentialSafeTransport(httpProbe, credentialed = false, knownSecrets = knownSecrets) ||
                        looksLikePlaintextXtreamPath(httpProbe)
                    ) {
                        return true
                    }
                }
            }
        }
        return false
    }

    fun sanitizePublicLogoUrl(raw: String?, activeSecrets: Collection<String>): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.length > 1024) return ""
        val low = trimmed.lowercase()
        if (!low.startsWith("http://") && !low.startsWith("https://")) return ""
        val authorityAndPath = trimmed.substringBefore('?').substringBefore('#')
        if ('\\' in authorityAndPath) return ""
        if (StreamUrlResolver.extractTokenFromUrl(trimmed).isNotEmpty() ||
            CredentialRedactor.BASIC_AUTH_IN_TEXT_RE.containsMatchIn(trimmed)
        ) {
            return ""
        }
        val parsed = trimmed.toParsedHttpUrlOrNull() ?: return ""
        if (!isSafeHostString(parsed.host) || isPrivateLanHostString(parsed.host)) return ""
        if (looksLikeXtreamPath(parsed)) return ""
        if (ConfigBackupCodec.urlMayContainCredentialsParsed(parsed, trimmed, activeSecrets, checkXtreamPath = false)) return ""
        return trimmed
    }

    fun sanitizeSourceScopedLogoUrl(
        raw: String?,
        lanOrigin: LanArtworkOriginPolicy.Pin?,
        activeSecrets: Collection<String>,
    ): String {
        val trimmed = raw?.trim().orEmpty()
        if (lanOrigin != null && trimmed.isNotEmpty() && trimmed.length <= 1024) {
            val low = trimmed.lowercase()
            val authorityAndPath = trimmed.substringBefore('?').substringBefore('#')
            val parsed = if ((low.startsWith("http://") || low.startsWith("https://")) && '\\' !in authorityAndPath) {
                trimmed.toParsedHttpUrlOrNull()
            } else {
                null
            }
            if (parsed != null &&
                isSafeHostString(parsed.host) &&
                isPrivateLanHostString(parsed.host) &&
                LanArtworkOriginPolicy.pinOf(parsed.host, parsed.port) == lanOrigin
            ) {
                val hasCredentialMaterial = parsed.encodedUsername.isNotEmpty() ||
                    parsed.encodedPassword.isNotEmpty() ||
                    StreamUrlResolver.extractTokenFromUrl(trimmed).isNotEmpty() ||
                    CredentialRedactor.BASIC_AUTH_IN_TEXT_RE.containsMatchIn(trimmed) ||
                    (0 until parsed.querySize).any { isShortCredentialQueryParam(parsed, it) } ||
                    containsKnownSecret(parsed, activeSecrets) ||
                    StreamUrlResolver.containsCredentialPlaceholder(trimmed)
                return if (hasCredentialMaterial) "" else trimmed
            }
        }
        return sanitizePublicLogoUrl(raw, activeSecrets)
    }

    fun hdhomerunProxyOriginPin(rawBase: String): LanArtworkOriginPolicy.Pin? {
        if (rawBase.isBlank()) return null
        val base = LanHostAddressPolicy.hdhomerunNormalizeBase(rawBase)
        if (base.isEmpty() || !LanHostAddressPolicy.hdhomerunIsValidLanBase(base)) return null
        val parsed = "http://$base/".toParsedHttpUrlOrNull() ?: return null
        if (!isPrivateLanHostString(parsed.host)) return null
        return LanArtworkOriginPolicy.pinOf(parsed.host, parsed.port)
    }
}
