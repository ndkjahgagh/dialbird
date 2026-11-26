package com.dialbird.app.data.config

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.SportsReplayEntity
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicReference

data class ResolvedPlaybackRequest(
    val url: String,
    val userAgent: String,
    val headers: Map<String, String> = emptyMap(),
    val resolvePortalLink: (() -> ResolvedPlaybackRequest)? = null,
    val quota: com.dialbird.app.recording.ProviderQuota? = null,
) {
    /** Call on an IO dispatcher for providers that issue a fresh URL for each tune. */
    fun materialize(): ResolvedPlaybackRequest = resolvePortalLink?.invoke() ?: this
}

data class UrlRedactionContext(
    val sourceId: String,
    val playlistToken: String = "",
    val xtreamUsername: String = "",
    val xtreamPassword: String = "",
)

data class ParsedStreamUrlAndHeaders(
    val cleanUrl: String,
    val userAgent: String = "",
    val referer: String = "",
)

object StreamUrlResolver {
    const val PLACEHOLDER_TOKEN = "{M3U_TOKEN}"
    const val PLACEHOLDER_XTREAM_USER = "{XU}"
    const val PLACEHOLDER_XTREAM_PASS = "{XP}"
    const val PLACEHOLDER_BASIC_AUTH = "{BASIC_AUTH}"
    const val DEFAULT_USER_AGENT = "Dialbird/2.5 (Android)"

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

    private val CREDENTIAL_QUERY_PARAMS: Set<String> = setOf(
        "password",
        "pass",
        "pwd",
        "token",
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
        "jwt",
        "signature",
    )

    private val GENERIC_NON_XTREAM_FIRST_SEGMENTS: Set<String> = setOf(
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

    private val MAC_ADDR_RE = Regex("""^[0-9a-f]{2}(?::[0-9a-f]{2}){5}$""", RegexOption.IGNORE_CASE)
    private val activeConfiguredSecretsRef = AtomicReference<Set<String>>(emptySet())
    private val httpsOnlyConfiguredSecretsRef = AtomicReference<Set<String>>(emptySet())

    private val QUERY_SECRET_RE = Regex(
        """(?i)([?&](?:token|apikey|api_key|pass|password|auth|key)=)([^&#]+)""",
    )
    private val QUERY_USER_RE = Regex("""(?i)([?&](?:username|user|u)=)([^&#]+)""")
    private val QUERY_PASS_RE = Regex("""(?i)([?&](?:password|pass|p)=)([^&#]+)""")
    private val QUERY_PARAM_PAIR_RE = Regex("""([?&])([^=&#]+)=([^&#]+)""")
    private val PIPE_HEADER_SPLIT_RE = Regex("""(?i)&(?=(?:user-agent|http-user-agent|referer|referrer|http-referrer|cookie|origin)=)""")
    private val BASIC_AUTH_PREFIX_RE = Regex("""^(https?://)([^/\s]+)@(.+)$""", RegexOption.IGNORE_CASE)
    private val BASIC_AUTH_IN_TEXT_RE = Regex("""(https?://)([^/@\s]+@)""", RegexOption.IGNORE_CASE)
    private val XTREAM_PATH_RE = Regex(
        """^(https?://[^/]+)/(?:(live|movie|series|timeshift)/)?([^/]+)/([^/]+)/([A-Za-z0-9_.:/-]+(?:\?[^#\s]*)?)$""",
        RegexOption.IGNORE_CASE,
    )
    private val NUMERIC_TZ_RE = Regex("""^(?:UTC|GMT)?\s*([+-])\s*(\d{1,2})(?::?(\d{2}))?$""", RegexOption.IGNORE_CASE)
    private val RFC7230_HEADER_NAME_RE = Regex("""^[!#$%&'*+\-.^_`|~0-9A-Za-z]+$""")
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

    fun extractTokenFromUrl(url: String): String {
        val m = QUERY_SECRET_RE.find(url)
        return m?.groupValues?.getOrNull(2).orEmpty()
    }

    fun isValidCustomHeaderName(rawName: String): Boolean {
        val trimmed = rawName.trim()
        if (trimmed.isEmpty() || !RFC7230_HEADER_NAME_RE.matches(trimmed)) return false
        return trimmed.lowercase(Locale.US) !in FORBIDDEN_CUSTOM_HEADERS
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
        val out = ByteArrayOutputStream(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '%' && i + 2 < raw.length) {
                val hi = raw[i + 1].digitToIntOrNull(16)
                val lo = raw[i + 2].digitToIntOrNull(16)
                if (hi != null && lo != null) {
                    out.write((hi shl 4) or lo)
                    i += 3
                    continue
                }
            }
            val bytes = c.toString().toByteArray(Charsets.UTF_8)
            out.write(bytes)
            i++
        }
        return runCatching { out.toString("UTF-8") }.getOrDefault(raw)
    }

    /**
     * Parses Kodi/IPTV pipe suffixes such as `http://host/live.ts|User-Agent=VLC&Referer=http://x`
     * into a clean URL and sanitized HTTP headers while preserving `+` and `Referer` query `&` params.
     */
    fun splitUrlAndPipeHeaders(rawUrl: String): ParsedStreamUrlAndHeaders {
        val trimmed = rawUrl.trim()
        val pipeIdx = trimmed.indexOf('|')
        if (pipeIdx <= 0) return ParsedStreamUrlAndHeaders(cleanUrl = trimmed)
        val clean = trimmed.substring(0, pipeIdx).trim()
        val tail = trimmed.substring(pipeIdx + 1)
        var ua = ""
        var ref = ""
        for (segment in tail.split('|')) {
            for (part in segment.split(PIPE_HEADER_SPLIT_RE)) {
                val eq = part.indexOf('=')
                if (eq <= 0) continue
                val k = part.substring(0, eq).trim().lowercase(Locale.US)
                val vRaw = part.substring(eq + 1).trim()
                val v = sanitizeHeaderValue(decodePercentPreservingPlus(vRaw))
                when (k) {
                    "user-agent", "http-user-agent" -> if (v.isNotEmpty()) ua = v
                    "referer", "referrer", "http-referrer" -> if (v.isNotEmpty()) ref = v
                }
            }
        }
        return ParsedStreamUrlAndHeaders(cleanUrl = clean, userAgent = ua, referer = ref)
    }

    fun buildRedactionContext(sourceId: String, secrets: SourceSecrets): UrlRedactionContext {
        var user = secrets.xtreamUsername.trim()
        var pass = secrets.xtreamPassword.trim()
        if (user.isEmpty() || pass.isEmpty()) {
            val basicCreds = extractBasicAuth(secrets.playlistUrl) ?: extractBasicAuth(secrets.epgUrl)
            if (basicCreds != null) {
                if (user.isEmpty()) user = basicCreds.first
                if (pass.isEmpty()) pass = basicCreds.second
            }
        }
        if (user.isEmpty()) {
            val uM = QUERY_USER_RE.find(secrets.playlistUrl) ?: QUERY_USER_RE.find(secrets.epgUrl)
            if (uM != null) user = decodePercentPreservingPlus(uM.groupValues[2])
        }
        if (pass.isEmpty()) {
            val pM = QUERY_PASS_RE.find(secrets.playlistUrl) ?: QUERY_PASS_RE.find(secrets.epgUrl)
            if (pM != null) pass = decodePercentPreservingPlus(pM.groupValues[2])
        }
        val tok = decodePercentPreservingPlus(extractTokenFromUrl(secrets.playlistUrl))
            .ifBlank { decodePercentPreservingPlus(extractTokenFromUrl(secrets.epgUrl)) }
            .ifBlank { secrets.exportHeaderValue.trim() }
        return UrlRedactionContext(
            sourceId = sourceId,
            playlistToken = tok,
            xtreamUsername = user,
            xtreamPassword = pass,
        )
    }

    private fun extractBasicAuth(url: String): Pair<String, String>? {
        val m = BASIC_AUTH_PREFIX_RE.matchEntire(url.trim()) ?: return null
        val userInfo = m.groupValues[2]
        val colonIdx = userInfo.indexOf(':')
        if (colonIdx <= 0) return null
        val u = decodePercentPreservingPlus(userInfo.substring(0, colonIdx))
        val p = decodePercentPreservingPlus(userInfo.substring(colonIdx + 1))
        return u to p
    }

    /**
     * Strips ONLY credentials/tokens matching the configured source context before persisting in Room.
     * Per-channel third-party CDN tokens and Basic Auth credentials are left intact so playback works
     * without leaking source master secrets across origins.
     */
    fun tokenizeUrlForStorage(rawUrl: String, ctx: UrlRedactionContext): String {
        var masked = rawUrl.trim()
        if (masked.isEmpty()) return ""

        // 1. Replace HTTP Basic Auth ONLY when it matches configured source credentials
        BASIC_AUTH_PREFIX_RE.matchEntire(masked)?.let { m ->
            val userInfo = m.groupValues[2]
            val colonIdx = userInfo.indexOf(':')
            if (colonIdx > 0 && ctx.xtreamUsername.isNotEmpty() && ctx.xtreamPassword.isNotEmpty()) {
                val decUser = decodePercentPreservingPlus(userInfo.substring(0, colonIdx))
                val decPass = decodePercentPreservingPlus(userInfo.substring(colonIdx + 1))
                if (decUser == ctx.xtreamUsername && decPass == ctx.xtreamPassword) {
                    masked = "${m.groupValues[1]}$PLACEHOLDER_BASIC_AUTH@${m.groupValues[3]}"
                }
            }
        }

        // 2. Match Xtream path segments BEFORE query-token replacement so username+password match together
        var xtreamPathMatched = false
        val mXtream = XTREAM_PATH_RE.matchEntire(masked)
        if (mXtream != null && ctx.xtreamUsername.isNotEmpty() && ctx.xtreamPassword.isNotEmpty()) {
            val base = mXtream.groupValues[1]
            val kind = mXtream.groupValues[2].takeIf { it.isNotEmpty() }?.let { "$it/" }.orEmpty()
            val userSeg = mXtream.groupValues[3]
            val passSeg = mXtream.groupValues[4]
            val fileSeg = mXtream.groupValues[5]
            val decUser = decodePercentPreservingPlus(userSeg)
            val decPass = decodePercentPreservingPlus(passSeg)
            if ((userSeg == ctx.xtreamUsername || decUser == ctx.xtreamUsername) &&
                (passSeg == ctx.xtreamPassword || decPass == ctx.xtreamPassword)
            ) {
                masked = "$base/$kind$PLACEHOLDER_XTREAM_USER/$PLACEHOLDER_XTREAM_PASS/$fileSeg"
                xtreamPathMatched = true
            }
        }

        // 3. Fallback URL path segment replacement for non-standard M3U credential paths
        if (!xtreamPathMatched && ctx.xtreamPassword.isNotEmpty()) {
            val encPass = urlEncodePreservingAt(ctx.xtreamPassword)
            val before = masked
            masked = masked.replace("/${ctx.xtreamPassword}/", "/$PLACEHOLDER_XTREAM_PASS/")
            if (encPass != ctx.xtreamPassword) {
                masked = masked.replace("/$encPass/", "/$PLACEHOLDER_XTREAM_PASS/")
            }
            if (masked != before && ctx.xtreamUsername.isNotEmpty()) {
                val encUser = urlEncodePreservingAt(ctx.xtreamUsername)
                masked = masked.replace("/${ctx.xtreamUsername}/", "/$PLACEHOLDER_XTREAM_USER/")
                if (encUser != ctx.xtreamUsername) {
                    masked = masked.replace("/$encUser/", "/$PLACEHOLDER_XTREAM_USER/")
                }
            }
        }

        // 4. Match-only query parameter substitution (never overwrite third-party CDN tokens or ?p=1080)
        masked = QUERY_PARAM_PAIR_RE.replace(masked) { mr ->
            val sep = mr.groupValues[1]
            val key = mr.groupValues[2]
            val rawVal = mr.groupValues[3]
            val keyLow = key.lowercase(Locale.US)
            val decVal = decodePercentPreservingPlus(rawVal)
            val replaced = when {
                ctx.playlistToken.isNotEmpty() &&
                    keyLow in setOf("token", "apikey", "api_key", "pass", "password", "auth", "key") &&
                    (rawVal == ctx.playlistToken || decVal == ctx.playlistToken) -> PLACEHOLDER_TOKEN
                ctx.xtreamPassword.isNotEmpty() &&
                    keyLow in setOf("password", "pass", "p") &&
                    (rawVal == ctx.xtreamPassword || decVal == ctx.xtreamPassword) -> PLACEHOLDER_XTREAM_PASS
                ctx.xtreamUsername.isNotEmpty() &&
                    keyLow in setOf("username", "user", "u") &&
                    (rawVal == ctx.xtreamUsername || decVal == ctx.xtreamUsername) -> PLACEHOLDER_XTREAM_USER
                else -> rawVal
            }
            "$sep$key=$replaced"
        }

        // 5. Fallback non-empty strong token replacement inside path/query only (skip scheme & authority)
        if (ctx.playlistToken.length >= 6 && PLACEHOLDER_TOKEN !in masked && PLACEHOLDER_XTREAM_PASS !in masked) {
            val schemeEnd = masked.indexOf("://")
            val pathStart = if (schemeEnd >= 0) masked.indexOf('/', schemeEnd + 3) else -1
            if (pathStart > 0) {
                val head = masked.substring(0, pathStart)
                var tail = masked.substring(pathStart)
                tail = tail.replace(ctx.playlistToken, PLACEHOLDER_TOKEN)
                val encTok = runCatching { URLEncoder.encode(ctx.playlistToken, "UTF-8") }.getOrDefault("")
                if (encTok.length >= 6 && encTok != ctx.playlistToken) {
                    tail = tail.replace(encTok, PLACEHOLDER_TOKEN)
                }
                masked = head + tail
            }
        }
        return masked
    }

    fun redactSecretsForLog(text: String, secrets: SourceSecrets): String {
        var out = text
        val ctx = buildRedactionContext("", secrets)
        val candidates = listOfNotNull(
            ctx.xtreamPassword.takeIf { it.length >= 2 },
            ctx.xtreamUsername.takeIf { it.length >= 2 },
            secrets.xtreamPassword.takeIf { it.length >= 2 },
            secrets.xtreamUsername.takeIf { it.length >= 2 },
            secrets.portalPassword.takeIf { it.length >= 2 },
            secrets.portalUser.takeIf { it.length >= 2 },
            secrets.portalMac.takeIf { it.length >= 6 },
            secrets.exportHeaderValue.takeIf { it.length >= 3 },
            ctx.playlistToken.takeIf { it.length >= 3 },
        ).distinct()
        for (secret in candidates) {
            out = out.replace(secret, "***")
            val enc = runCatching { URLEncoder.encode(secret, "UTF-8") }.getOrNull()
            if (!enc.isNullOrBlank() && enc != secret) {
                out = out.replace(enc, "***")
            }
        }
        out = BASIC_AUTH_IN_TEXT_RE.replace(out) { mr -> "${mr.groupValues[1]}***@" }
        out = QUERY_SECRET_RE.replace(out) { mr -> "${mr.groupValues[1]}***" }
        return out
    }

    fun normalizeXtreamBaseUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        return trimmed
            .replace(Regex("""/(?:player_api|get|xmltv)\.php$""", RegexOption.IGNORE_CASE), "")
            .trimEnd('/')
    }

    /**
     * Validates HTTP(S) URLs while blocking loopback, link-local / cloud metadata, unspecified,
     * multicast, IPv4-mapped IPv6 bypasses, trailing dots, and integer/hex/octal literal bypasses.
     * Deliberately permits explicit RFC1918 LAN IPs (e.g. local HDHomeRun / LAN tuners).
     */
    fun isSafeHttpUrl(url: String): Boolean {
        val trimmed = url.trim()
        val low = trimmed.lowercase(Locale.US)
        if (!low.startsWith("http://") && !low.startsWith("https://")) return false
        val parsed = trimmed.toHttpUrlOrNull() ?: return false
        return isSafeHostString(parsed.host)
    }

    fun isSafeHostString(rawHost: String): Boolean {
        var host = rawHost.trim().lowercase(Locale.US)
        while (host.endsWith('.')) host = host.dropLast(1)
        if (host.startsWith("[") && host.endsWith("]") && host.length > 2) {
            host = host.substring(1, host.length - 1)
        }
        val zoneIdx = host.indexOf('%')
        if (zoneIdx >= 0) host = host.substring(0, zoneIdx)
        if (host.isEmpty()) return false
        if (host == "localhost" || host == "localhost.localdomain" ||
            host == "metadata.google.internal" || host == "metadata" ||
            host == "169.254.169.254" || host == "100.100.100.200"
        ) {
            return false
        }

        // Check numeric/dotted IPv4 literals (including decimal/hex/octal like 2852039166 or 0xa9fea9fe)
        parseFlexibleIpv4Literal(host)?.let { ipv4Bytes ->
            val addr = runCatching { InetAddress.getByAddress(ipv4Bytes) }.getOrNull() ?: return false
            return !isBlockedSpecialAddress(addr)
        }

        // Check IPv6 literal (colon present -> InetAddress.getByName never performs DNS lookup on numeric IPv6)
        if (':' in host) {
            val addr = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return false
            return !isBlockedSpecialAddress(addr)
        }
        return true
    }

    fun isBlockedSpecialAddress(addr: InetAddress): Boolean {
        if (addr.isLoopbackAddress || addr.isAnyLocalAddress || addr.isLinkLocalAddress || addr.isMulticastAddress) {
            return true
        }
        if (addr is Inet6Address) {
            val bytes = addr.address
            // Check IPv4-mapped IPv6 (::ffff:a.b.c.d) and IPv4-compatible (::a.b.c.d)
            val isV4Mapped = bytes.size == 16 && (0..9).all { bytes[it] == 0.toByte() } &&
                ((bytes[10] == 0xff.toByte() && bytes[11] == 0xff.toByte()) || (bytes[10] == 0.toByte() && bytes[11] == 0.toByte()))
            if (isV4Mapped) {
                val v4 = byteArrayOf(bytes[12], bytes[13], bytes[14], bytes[15])
                val v4Addr = runCatching { InetAddress.getByAddress(v4) }.getOrNull() ?: return true
                if (isBlockedSpecialAddress(v4Addr)) return true
            }
            // Check AWS IPv6 EC2 metadata endpoint fd00:ec2::254
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            val b2 = bytes[2].toInt() and 0xFF
            val b3 = bytes[3].toInt() and 0xFF
            if (b0 == 0xFD && b1 == 0x00 && b2 == 0x0E && b3 == 0xC2) {
                return true
            }
        }
        if (addr is Inet4Address) {
            val bytes = addr.address
            val a = bytes[0].toInt() and 0xFF
            val b = bytes[1].toInt() and 0xFF
            // 0.0.0.0/8 ("this network"), 127.0.0.0/8, 169.254.0.0/16, 100.100.100.200 (Alibaba metadata)
            if (a == 0 || a == 127 || (a == 169 && b == 254)) return true
            if (a == 100 && b == 100 && (bytes[2].toInt() and 0xFF) == 100 && (bytes[3].toInt() and 0xFF) == 200) return true
        }
        return false
    }

    /**
     * Returns true if [addr] belongs to a private LAN or CGNAT range (RFC 1918 IPv4,
     * deprecated FEC0::/10, RFC 4193 IPv6 ULA fc00::/7, IPv4-mapped LAN IPv6, or RFC 6598 CGNAT).
     */
    fun isPrivateLanAddress(addr: InetAddress): Boolean {
        if (addr.isSiteLocalAddress) return true
        if (addr is Inet6Address) {
            val bytes = addr.address
            if (bytes.size == 16) {
                if ((bytes[0].toInt() and 0xFE) == 0xFC) return true
                val isV4Mapped = (0..9).all { bytes[it] == 0.toByte() } &&
                    ((bytes[10] == 0xff.toByte() && bytes[11] == 0xff.toByte()) ||
                        (bytes[10] == 0.toByte() && bytes[11] == 0.toByte()))
                if (isV4Mapped) {
                    val v4 = byteArrayOf(bytes[12], bytes[13], bytes[14], bytes[15])
                    val v4Addr = runCatching { InetAddress.getByAddress(v4) }.getOrNull() ?: return true
                    if (isPrivateLanAddress(v4Addr)) return true
                }
            }
        }
        if (addr is Inet4Address) {
            val bytes = addr.address
            val a = bytes[0].toInt() and 0xFF
            val b = bytes[1].toInt() and 0xFF
            if (a == 100 && b in 64..127) return true
        }
        return false
    }

    private fun parseFlexibleIpv4Literal(host: String): ByteArray? {
        val parts = host.split('.')
        if (parts.isEmpty() || parts.size > 4 || parts.any { it.isEmpty() }) return null
        val nums = LongArray(parts.size)
        for (i in parts.indices) {
            val p = parts[i]
            val parsed = when {
                p.startsWith("0x", ignoreCase = true) -> p.substring(2).takeIf { it.isNotEmpty() }?.toLongOrNull(16)
                p.length > 1 && p.startsWith("0") -> p.toLongOrNull(8)
                else -> p.toLongOrNull(10)
            } ?: return null
            if (parsed < 0L || parsed > 0xFFFFFFFFL) return null
            nums[i] = parsed
        }
        val combined = when (nums.size) {
            1 -> nums[0]
            2 -> {
                if (nums[0] > 0xFF || nums[1] > 0xFFFFFF) return null
                (nums[0] shl 24) or nums[1]
            }
            3 -> {
                if (nums[0] > 0xFF || nums[1] > 0xFF || nums[2] > 0xFFFF) return null
                (nums[0] shl 24) or (nums[1] shl 16) or nums[2]
            }
            4 -> {
                if (nums.any { it > 0xFF }) return null
                (nums[0] shl 24) or (nums[1] shl 16) or (nums[2] shl 8) or nums[3]
            }
            else -> return null
        }
        return byteArrayOf(
            ((combined ushr 24) and 0xFF).toByte(),
            ((combined ushr 16) and 0xFF).toByte(),
            ((combined ushr 8) and 0xFF).toByte(),
            (combined and 0xFF).toByte(),
        )
    }

    fun hasPrivateHeaders(headers: Map<String, String>): Boolean =
        headers.keys.any { it.trim().lowercase(Locale.ROOT) !in PUBLIC_HTTP_HEADERS }

    fun extractKnownSecrets(secrets: SourceSecrets): Set<String> {
        val ctx = buildRedactionContext("", secrets)
        val out = LinkedHashSet<String>()
        fun addIfSignificant(raw: String?) {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.length >= 3) out.add(trimmed)
        }
        addIfSignificant(ctx.xtreamUsername)
        addIfSignificant(ctx.xtreamPassword)
        addIfSignificant(ctx.playlistToken)
        addIfSignificant(secrets.xtreamUsername)
        addIfSignificant(secrets.xtreamPassword)
        addIfSignificant(secrets.portalUser)
        addIfSignificant(secrets.portalPassword)
        addIfSignificant(secrets.portalMac)
        addIfSignificant(secrets.exportHeaderValue)
        for (rawUrl in listOf(secrets.playlistUrl, secrets.epgUrl)) {
            val parsed = rawUrl.trim().toHttpUrlOrNull() ?: continue
            addIfSignificant(parsed.username)
            addIfSignificant(parsed.password)
            for (i in 0 until parsed.querySize) {
                val key = parsed.queryParameterName(i).lowercase(Locale.ROOT)
                if (key in CREDENTIAL_QUERY_PARAMS) {
                    addIfSignificant(parsed.queryParameterValue(i))
                }
            }
        }
        return out
    }

    /** Returns true if the user explicitly configured this source with an http:// endpoint. */
    fun isSourceConfiguredOverHttp(secrets: SourceSecrets): Boolean =
        listOf(
            secrets.xtreamBaseUrl,
            secrets.xtreamBackupBaseUrl,
            secrets.playlistUrl,
            secrets.epgUrl,
        ).any { it.trim().startsWith("http://", ignoreCase = true) }

    fun updateActiveConfiguredSecrets(allSecrets: Collection<SourceSecrets>) {
        val combined = LinkedHashSet<String>()
        val httpSecrets = LinkedHashSet<String>()
        val httpsSecrets = LinkedHashSet<String>()
        for (s in allSecrets) {
            val extracted = extractKnownSecrets(s)
            combined.addAll(extracted)
            if (isSourceConfiguredOverHttp(s)) {
                httpSecrets.addAll(extracted)
            } else {
                httpsSecrets.addAll(extracted)
            }
        }
        httpsSecrets.removeAll(httpSecrets)
        activeConfiguredSecretsRef.set(combined)
        httpsOnlyConfiguredSecretsRef.set(httpsSecrets)
    }

    fun activeConfiguredSecrets(): Set<String> = activeConfiguredSecretsRef.get()

    fun httpsOnlyConfiguredSecrets(): Set<String> = httpsOnlyConfiguredSecretsRef.get()

    /**
     * Validates an explicit user-configured playback or provider URL:
     * - Always requires a safe http:// or https:// non-SSRF URL.
     * - Always allows https://.
     * - Allows explicit http:// providers while still blocking unexpanded credential placeholders
     *   and preventing secrets from HTTPS-only sources from leaking over cleartext HTTP.
     */
    fun isSafePlaybackOrProviderTransport(
        raw: String,
        httpsOnlySecrets: Collection<String> = httpsOnlyConfiguredSecrets(),
    ): Boolean {
        if (!isSafeHttpUrl(raw)) return false
        val url = raw.toHttpUrlOrNull() ?: return false
        if (url.isHttps) return true
        if (PLACEHOLDER_TOKEN in raw || PLACEHOLDER_XTREAM_USER in raw ||
            PLACEHOLDER_XTREAM_PASS in raw || PLACEHOLDER_BASIC_AUTH in raw
        ) {
            return false
        }
        if (containsKnownSecret(url, httpsOnlySecrets)) {
            return false
        }
        return true
    }

    fun containsKnownSecret(url: HttpUrl, knownSecrets: Collection<String>): Boolean {
        if (knownSecrets.isEmpty()) return false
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

        for (rawSecret in knownSecrets) {
            val secret = rawSecret.trim()
            if (secret.length < 3) continue
            val isMac = MAC_ADDR_RE.matches(secret)
            val formEncoded = runCatching { URLEncoder.encode(secret, "UTF-8") }.getOrDefault(secret)
            val pctEncoded = formEncoded.replace("+", "%20")
            val atEncoded = urlEncodePreservingAt(secret)
            val variants = listOf(secret, formEncoded, pctEncoded, atEncoded).distinct()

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

            if (secret.length >= 5 || isMac) {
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

    /**
     * Non-blocking heuristic warning helper that identifies cleartext HTTP URLs shaped like
     * plaintext Xtream credential paths (`/<user>/<pass>/<id>.ts` or `/live/<user>/<pass>/<id>.ts`).
     */
    fun looksLikePlaintextXtreamPath(raw: String): Boolean {
        val url = raw.toHttpUrlOrNull() ?: return false
        if (url.isHttps) return false
        val parts = url.pathSegments.filter { it.isNotEmpty() }
        if (parts.size == 3 &&
            parts[0].lowercase(Locale.ROOT) !in GENERIC_NON_XTREAM_FIRST_SEGMENTS &&
            parts[2].substringBefore('.').let { it.isNotEmpty() && it.all(Char::isDigit) }
        ) {
            return true
        }
        return parts.indices.any { i ->
            val kind = parts[i].lowercase(Locale.ROOT)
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

    /** Allow plain HTTP only for public provider resources with no authentication material. */
    fun isCredentialSafeTransport(
        raw: String,
        credentialed: Boolean = false,
        knownSecrets: Collection<String> = emptyList(),
    ): Boolean {
        val url = raw.toHttpUrlOrNull() ?: return false
        if (url.isHttps) return true
        if (credentialed || url.encodedUsername.isNotEmpty() || url.encodedPassword.isNotEmpty()) return false
        if (PLACEHOLDER_TOKEN in raw || PLACEHOLDER_XTREAM_USER in raw ||
            PLACEHOLDER_XTREAM_PASS in raw || PLACEHOLDER_BASIC_AUTH in raw
        ) {
            return false
        }
        if (url.queryParameterNames.any { it.lowercase(Locale.ROOT) in CREDENTIAL_QUERY_PARAMS }) {
            return false
        }
        if (containsKnownSecret(url, knownSecrets)) {
            return false
        }
        return true
    }

    fun shouldAttachCustomHeadersForUrl(targetUrl: String, secrets: SourceSecrets): Boolean {
        val target = targetUrl.toHttpUrlOrNull() ?: return false
        val trustedUrls = listOfNotNull(
            secrets.playlistUrl.takeIf { it.isNotBlank() },
            secrets.epgUrl.takeIf { it.isNotBlank() },
            normalizeXtreamBaseUrl(secrets.xtreamBaseUrl).takeIf { it.isNotBlank() },
            normalizeXtreamBaseUrl(secrets.xtreamBackupBaseUrl).takeIf { it.isNotBlank() },
        ).mapNotNull { it.toHttpUrlOrNull() }
        if (trustedUrls.isEmpty()) return false
        return trustedUrls.any { trusted ->
            trusted.scheme == target.scheme && trusted.host == target.host && trusted.port == target.port
        }
    }

    fun safeCustomHeadersForUrl(targetUrl: String, secrets: SourceSecrets): Map<String, String> {
        val hName = secrets.exportHeaderName.trim()
        val hVal = sanitizeHeaderValue(secrets.exportHeaderValue)
        if (!isValidCustomHeaderName(hName) || hVal.isEmpty()) return emptyMap()
        if (!shouldAttachCustomHeadersForUrl(targetUrl, secrets)) return emptyMap()
        return mapOf(hName to hVal)
    }

    fun resolveXtreamApiUrl(secrets: SourceSecrets, useBackupDns: Boolean = false): String {
        val base = resolveEffectiveXtreamBase(secrets, useBackupDns)
        return "$base/player_api.php"
    }

    fun resolveEffectiveXtreamBase(secrets: SourceSecrets, useBackupDns: Boolean = false): String {
        val raw = if (useBackupDns && secrets.xtreamBackupBaseUrl.isNotBlank()) {
            secrets.xtreamBackupBaseUrl
        } else {
            secrets.xtreamBaseUrl
        }
        return normalizeXtreamBaseUrl(raw)
    }

    fun resolveEffectiveEpgUrl(
        source: PlaylistSourceEntity,
        secrets: SourceSecrets,
        useBackupDns: Boolean = false,
    ): String {
        val explicit = secrets.epgUrl.trim()
        if (explicit.isNotEmpty()) {
            return if (useBackupDns && secrets.xtreamBackupBaseUrl.isNotBlank()) {
                swapHostIfMatching(explicit, secrets.xtreamBaseUrl, secrets.xtreamBackupBaseUrl)
            } else {
                explicit
            }
        }
        return when (SourceType.fromString(source.sourceType)) {
            SourceType.XTREAM -> {
                val base = resolveEffectiveXtreamBase(secrets, useBackupDns)
                if (base.isBlank() || secrets.xtreamUsername.isBlank()) {
                    ""
                } else {
                    val u = URLEncoder.encode(secrets.xtreamUsername, "UTF-8")
                    val p = URLEncoder.encode(secrets.xtreamPassword, "UTF-8")
                    "$base/xmltv.php?username=$u&password=$p"
                }
            }
            SourceType.STALKER, SourceType.HDHOMERUN -> ""
            SourceType.M3U_PLAYLIST -> secrets.discoveredEpgUrls.firstOrNull { isSafeHttpUrl(it) }.orEmpty()
        }
    }

    fun resolveAllEffectiveEpgUrls(
        source: PlaylistSourceEntity,
        secrets: SourceSecrets,
        discoveredThisSync: List<String> = emptyList(),
        useBackupDns: Boolean = false,
    ): List<String> {
        val explicit = secrets.epgUrl.trim()
        if (explicit.isNotEmpty()) {
            val url = resolveEffectiveEpgUrl(source, secrets, useBackupDns)
            return if (isSafeHttpUrl(url)) listOf(url) else emptyList()
        }
        if (SourceType.fromString(source.sourceType) == SourceType.XTREAM) {
            val xtUrl = resolveEffectiveEpgUrl(source, secrets, useBackupDns)
            return if (isSafeHttpUrl(xtUrl)) listOf(xtUrl) else emptyList()
        }
        val pool = if (discoveredThisSync.isNotEmpty()) discoveredThisSync else secrets.discoveredEpgUrls
        return pool.asSequence().map { it.trim() }.filter { isSafeHttpUrl(it) }.distinct().take(4).toList()
    }

    fun resolveLivePlayback(
        channel: ChannelEntity,
        source: PlaylistSourceEntity?,
        secrets: SourceSecrets,
        globalDefaultUserAgent: String = DEFAULT_USER_AGENT,
        useBackupDns: Boolean = false,
    ): ResolvedPlaybackRequest {
        val ua = sanitizeHeaderValue(
            channel.streamUserAgent.ifBlank {
                source?.userAgent?.ifBlank { globalDefaultUserAgent } ?: globalDefaultUserAgent
            },
        ).ifBlank { DEFAULT_USER_AGENT }
        if (source?.sourceType == SourceType.STALKER.name) {
            return ResolvedPlaybackRequest("stalker:${channel.channelId}", ua, resolvePortalLink = {
                val command = StreamFieldCipher.open(channel.streamRef, secrets)
                com.dialbird.app.data.ingest.StalkerPortal(secrets, ua).connect().tune(command)
            })
        }
        val url = resolveStreamRef(channel.streamRef, secrets, useBackupDns)
        val headers = LinkedHashMap<String, String>()
        val ref = sanitizeHeaderValue(StreamFieldCipher.open(channel.streamReferer, secrets))
        if (ref.isNotEmpty()) {
            headers["Referer"] = ref
        }
        headers.putAll(safeCustomHeadersForUrl(url, secrets))
        return ResolvedPlaybackRequest(url = url, userAgent = ua, headers = headers)
    }

    fun resolveSportsReplayPlayback(
        replay: SportsReplayEntity,
        source: PlaylistSourceEntity?,
        secrets: SourceSecrets,
        globalDefaultUserAgent: String = DEFAULT_USER_AGENT,
        useBackupDns: Boolean = false,
    ): ResolvedPlaybackRequest {
        val ua = sanitizeHeaderValue(
            source?.userAgent?.ifBlank { globalDefaultUserAgent } ?: globalDefaultUserAgent,
        ).ifBlank { DEFAULT_USER_AGENT }
        if (source?.sourceType == SourceType.STALKER.name) {
            return ResolvedPlaybackRequest("stalker:${replay.replayId}", ua, resolvePortalLink = {
                com.dialbird.app.data.ingest.StalkerPortal(secrets, ua).connect().tune(StreamFieldCipher.open(replay.streamRef, secrets), replay = true)
            })
        }
        val url = resolveStreamRef(replay.streamRef, secrets, useBackupDns)
        val headers = LinkedHashMap<String, String>()
        headers.putAll(safeCustomHeadersForUrl(url, secrets))
        return ResolvedPlaybackRequest(url = url, userAgent = ua, headers = headers)
    }

    fun isCatchupAvailable(channel: ChannelEntity, program: EpgProgramEntity, nowSec: Long): Boolean =
        channel.hasCatchup && program.providerStartEpochSec() > 0 && program.endEpochSec > program.startEpochSec &&
            program.startEpochSec < nowSec && program.providerStartEpochSec() < nowSec &&
            (channel.catchupDays <= 0 || nowSec - program.providerEndEpochSec() <= channel.catchupDays * 86_400L)

    fun resolveCatchupPlayback(
        channel: ChannelEntity,
        program: EpgProgramEntity,
        source: PlaylistSourceEntity?,
        secrets: SourceSecrets,
        globalDefaultUserAgent: String = DEFAULT_USER_AGENT,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L,
        useBackupDns: Boolean = false,
    ): ResolvedPlaybackRequest? {
        if (!isCatchupAvailable(channel, program, nowEpochSec)) return null
        val startSec = program.providerStartEpochSec()
        val rawEndSec = program.providerEndEpochSec()
        val endSec = if (startSec < nowEpochSec && rawEndSec > nowEpochSec) nowEpochSec else rawEndSec
        val durationSec = (endSec - startSec).coerceAtLeast(60L)
        val durationMin = ((durationSec + 59L) / 60L).coerceAtLeast(1L)

        val baseLiveUrl = resolveStreamRef(channel.streamRef, secrets, useBackupDns = useBackupDns)
        val ua = sanitizeHeaderValue(
            channel.streamUserAgent.ifBlank {
                source?.userAgent?.ifBlank { globalDefaultUserAgent } ?: globalDefaultUserAgent
            },
        ).ifBlank { DEFAULT_USER_AGENT }
        val cType = channel.catchupType.trim().lowercase(Locale.US)
        val rawTemplate = StreamFieldCipher.open(channel.catchupSource, secrets).trim()
        val tz = resolveServerTimeZone(source?.serverTimezone)

        val finalUrl = when {
            rawTemplate.isNotBlank() -> {
                val expandedTime = applyCatchupTemplate(rawTemplate, startSec, endSec, durationSec, durationMin, nowEpochSec, tz)
                val resolved = when {
                    cType == "append" -> appendUrlSuffix(baseLiveUrl, expandedTime)
                    !expandedTime.startsWith("http://", true) && !expandedTime.startsWith("https://", true) ->
                        resolveRelativeCatchupUrl(baseLiveUrl, expandedTime)
                    else -> expandedTime
                }
                val hostResolved = if (useBackupDns && secrets.xtreamBackupBaseUrl.isNotBlank()) {
                    swapHostIfMatching(resolved, secrets.xtreamBaseUrl, secrets.xtreamBackupBaseUrl)
                } else {
                    resolved
                }
                expandTokens(hostResolved, secrets)
            }
            cType == "xc" || (channel.streamRef.startsWith("xtream:live:") && secrets.xtreamBaseUrl.isNotBlank()) -> {
                if (channel.streamRef.startsWith("xtream:live:") && secrets.xtreamBaseUrl.isNotBlank()) {
                    val base = resolveEffectiveXtreamBase(secrets, useBackupDns = useBackupDns)
                    val streamIdPart = channel.streamRef.removePrefix("xtream:live:").substringBefore('.')
                    val u = urlEncodePreservingAt(secrets.xtreamUsername)
                    val p = urlEncodePreservingAt(secrets.xtreamPassword)
                    val formattedStart = formatInZone(startSec, "yyyy-MM-dd:HH-mm", tz)
                    "$base/timeshift/$u/$p/$durationMin/$formattedStart/$streamIdPart.ts"
                } else {
                    val mXc = XTREAM_PATH_RE.matchEntire(baseLiveUrl)
                    if (mXc != null) {
                        val base = mXc.groupValues[1]
                        val u = mXc.groupValues[3]
                        val p = mXc.groupValues[4]
                        val tail = mXc.groupValues[5]
                        val idPart = tail.substringBefore('?').substringBefore('.')
                        val query = tail.substringAfter('?', "").let { if (it.isNotEmpty()) "?$it" else "" }
                        val formattedStart = formatInZone(startSec, "yyyy-MM-dd:HH-mm", tz)
                        "$base/timeshift/$u/$p/$durationMin/$formattedStart/$idPart.ts$query"
                    } else {
                        appendUrlSuffix(baseLiveUrl, "utc=$startSec&lutc=$nowEpochSec")
                    }
                }
            }
            cType == "flussonic" || cType == "fs" -> {
                val pathEnd = baseLiveUrl.indexOf('?').let { if (it >= 0) it else baseLiveUrl.length }
                val pathOnlyLow = baseLiveUrl.substring(0, pathEnd).lowercase(Locale.US)
                if ("playlist.m3u8" in pathOnlyLow || "mono.m3u8" in pathOnlyLow) {
                    val idx = baseLiveUrl.lastIndexOf('/', startIndex = pathEnd - 1)
                    if (idx > 8) {
                        val dir = baseLiveUrl.substring(0, idx)
                        val query = baseLiveUrl.substringAfter('?', "").let { if (it.isNotEmpty()) "?$it" else "" }
                        "$dir/archive-$startSec-$durationSec.m3u8$query"
                    } else {
                        appendUrlSuffix(baseLiveUrl, "utc=$startSec&lutc=$nowEpochSec")
                    }
                } else {
                    appendUrlSuffix(baseLiveUrl, "utc=$startSec&lutc=$nowEpochSec")
                }
            }
            else -> {
                appendUrlSuffix(baseLiveUrl, "utc=$startSec&lutc=$nowEpochSec")
            }
        }
        val headers = LinkedHashMap<String, String>()
        val ref = sanitizeHeaderValue(StreamFieldCipher.open(channel.streamReferer, secrets))
        if (ref.isNotEmpty()) {
            headers["Referer"] = ref
        }
        headers.putAll(safeCustomHeadersForUrl(finalUrl, secrets))
        return ResolvedPlaybackRequest(url = finalUrl, userAgent = ua, headers = headers)
    }

    internal fun resolveStreamRef(
        streamRef: String,
        secrets: SourceSecrets,
        useBackupDns: Boolean,
    ): String {
        val ref = StreamFieldCipher.open(streamRef, secrets).trim()
        if (ref.startsWith("xtream:live:")) {
            val file = ref.removePrefix("xtream:live:")
            val base = resolveEffectiveXtreamBase(secrets, useBackupDns)
            val u = urlEncodePreservingAt(secrets.xtreamUsername)
            val p = urlEncodePreservingAt(secrets.xtreamPassword)
            return "$base/live/$u/$p/$file"
        }
        if (ref.startsWith("xtream:vod:")) {
            val file = ref.removePrefix("xtream:vod:")
            val base = resolveEffectiveXtreamBase(secrets, useBackupDns)
            val u = urlEncodePreservingAt(secrets.xtreamUsername)
            val p = urlEncodePreservingAt(secrets.xtreamPassword)
            return "$base/movie/$u/$p/$file"
        }
        var url = expandTokens(ref, secrets)
        if (useBackupDns && secrets.xtreamBackupBaseUrl.isNotBlank()) {
            url = swapHostIfMatching(url, secrets.xtreamBaseUrl, secrets.xtreamBackupBaseUrl)
        }
        return url
    }

    private fun expandTokens(raw: String, secrets: SourceSecrets): String {
        if (raw.isEmpty()) return raw
        val hasSecretPlaceholder = PLACEHOLDER_TOKEN in raw ||
            PLACEHOLDER_XTREAM_USER in raw ||
            PLACEHOLDER_XTREAM_PASS in raw ||
            PLACEHOLDER_BASIC_AUTH in raw
        // Never interpolate secrets from an HTTPS-configured source into a non-HTTPS URL; leave
        // placeholders intact so transport enforcement rejects silent cleartext leaks cleanly.
        if (hasSecretPlaceholder &&
            !raw.trimStart().startsWith("https://", ignoreCase = true) &&
            !isSourceConfiguredOverHttp(secrets)
        ) {
            return raw
        }
        var out = raw
        val ctx = buildRedactionContext("", secrets)
        if (PLACEHOLDER_TOKEN in out) {
            out = out.replace(PLACEHOLDER_TOKEN, urlEncodePreservingAt(ctx.playlistToken))
        }
        if (PLACEHOLDER_XTREAM_USER in out) {
            out = out.replace(PLACEHOLDER_XTREAM_USER, urlEncodePreservingAt(ctx.xtreamUsername))
        }
        if (PLACEHOLDER_XTREAM_PASS in out) {
            out = out.replace(PLACEHOLDER_XTREAM_PASS, urlEncodePreservingAt(ctx.xtreamPassword))
        }
        if (PLACEHOLDER_BASIC_AUTH in out && ctx.xtreamUsername.isNotEmpty()) {
            out = out.replace(
                PLACEHOLDER_BASIC_AUTH,
                "${urlEncodePreservingAt(ctx.xtreamUsername)}:${urlEncodePreservingAt(ctx.xtreamPassword)}",
            )
        }
        return out
    }

    private fun resolveRelativeCatchupUrl(baseLiveUrl: String, relative: String): String {
        if (relative.startsWith("?")) {
            val cleanBase = baseLiveUrl.substringBefore('?')
            return "$cleanBase$relative"
        }
        val sentinelPairs = listOf(
            PLACEHOLDER_TOKEN to "__DB_PH_TOK__",
            PLACEHOLDER_XTREAM_USER to "__DB_PH_XU__",
            PLACEHOLDER_XTREAM_PASS to "__DB_PH_XP__",
            PLACEHOLDER_BASIC_AUTH to "__DB_PH_BA__",
        )
        fun shield(s: String): String = sentinelPairs.fold(s) { acc, (ph, tok) -> acc.replace(ph, tok) }
        fun unshield(s: String): String = sentinelPairs.fold(s) { acc, (ph, tok) -> acc.replace(tok, ph) }
        return runCatching {
            val resolved = URI(shield(baseLiveUrl)).resolve(shield(relative)).toString()
            unshield(resolved)
        }.getOrDefault(appendUrlSuffix(baseLiveUrl, relative))
    }

    private fun swapHostIfMatching(url: String, primaryBase: String, backupBase: String): String {
        val u = url.toHttpUrlOrNull() ?: return url
        val p = normalizeXtreamBaseUrl(primaryBase).toHttpUrlOrNull() ?: return url
        val b = normalizeXtreamBaseUrl(backupBase).toHttpUrlOrNull() ?: return url
        if (u.scheme != p.scheme || u.host != p.host || u.port != p.port) return url
        return u.newBuilder()
            .scheme(b.scheme)
            .host(b.host)
            .port(b.port)
            .build()
            .toString()
    }

    internal fun resolveServerTimeZone(rawTz: String?): TimeZone {
        val clean = rawTz?.trim().orEmpty()
        if (clean.isEmpty()) return TimeZone.getTimeZone("UTC")
        NUMERIC_TZ_RE.matchEntire(clean)?.let { m ->
            val sign = m.groupValues[1]
            val h = m.groupValues[2].toIntOrNull()?.coerceIn(0, 14) ?: 0
            val min = m.groupValues[3].toIntOrNull()?.coerceIn(0, 59) ?: 0
            val gmtId = String.format(Locale.US, "GMT%s%02d:%02d", sign, h, min)
            return TimeZone.getTimeZone(gmtId)
        }
        return TimeZone.getTimeZone(clean)
    }

    private fun applyCatchupTemplate(
        template: String,
        startSec: Long,
        endSec: Long,
        durationSec: Long,
        durationMin: Long,
        nowSec: Long,
        tz: TimeZone,
    ): String {
        val yr = formatInZone(startSec, "yyyy", tz)
        val mo = formatInZone(startSec, "MM", tz)
        val dy = formatInZone(startSec, "dd", tz)
        val hr = formatInZone(startSec, "HH", tz)
        val mn = formatInZone(startSec, "mm", tz)
        val sc = formatInZone(startSec, "ss", tz)
        val yrEnd = formatInZone(endSec, "yyyy", tz)
        val moEnd = formatInZone(endSec, "MM", tz)
        val dyEnd = formatInZone(endSec, "dd", tz)
        val hrEnd = formatInZone(endSec, "HH", tz)
        val mnEnd = formatInZone(endSec, "mm", tz)
        val scEnd = formatInZone(endSec, "ss", tz)
        val offsetSec = (nowSec - startSec).coerceAtLeast(0L)

        return template
            .replace("\${start}", startSec.toString())
            .replace("\${timestamp}", startSec.toString())
            .replace("\${end}", endSec.toString())
            .replace("\${duration}", durationSec.toString())
            .replace("\${offset}", offsetSec.toString())
            .replace("{offset}", offsetSec.toString())
            .replace("{utc}", startSec.toString())
            .replace("{start}", startSec.toString())
            .replace("{utcend}", endSec.toString())
            .replace("{end}", endSec.toString())
            .replace("{lutc}", nowSec.toString())
            .replace("{duration}", durationSec.toString())
            .replace("{duration_minutes}", durationMin.toString())
            .replace("{(b)yyyy}", yr)
            .replace("{(b)MM}", mo)
            .replace("{(b)dd}", dy)
            .replace("{(b)HH}", hr)
            .replace("{(b)mm}", mn)
            .replace("{(b)ss}", sc)
            .replace("{Y}", yr)
            .replace("{m}", mo)
            .replace("{d}", dy)
            .replace("{H}", hr)
            .replace("{M}", mn)
            .replace("{S}", sc)
            .replace("{Ye}", yrEnd)
            .replace("{me}", moEnd)
            .replace("{de}", dyEnd)
            .replace("{He}", hrEnd)
            .replace("{Me}", mnEnd)
            .replace("{Se}", scEnd)
    }

    private fun appendUrlSuffix(base: String, suffix: String): String {
        val cleanSuffix = suffix.trimStart('?', '&')
        if (cleanSuffix.isEmpty()) return base
        val sep = if ('?' in base) "&" else "?"
        return "$base$sep$cleanSuffix"
    }

    private fun formatInZone(epochSec: Long, pattern: String, tz: TimeZone): String {
        val fmt = SimpleDateFormat(pattern, Locale.US).apply {
            timeZone = tz
        }
        return fmt.format(Date(epochSec * 1000L))
    }

    private fun urlEncodePreservingAt(raw: String): String {
        return runCatching {
            URLEncoder.encode(raw, "UTF-8")
                .replace("%40", "@")
                .replace("+", "%20")
        }.getOrDefault(raw)
    }
}
