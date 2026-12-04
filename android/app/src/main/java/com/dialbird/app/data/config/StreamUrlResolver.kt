package com.dialbird.app.data.config

import android.content.Context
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
    val allowPrivateLan: Boolean = true,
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
    )
    private val RESOLUTION_P_PARAM_RE = Regex("""^\d{3,4}p?$""", RegexOption.IGNORE_CASE)
    private val OPAQUE_PATH_TOKEN_RE = Regex("""^[A-Fa-f0-9]{16,}$|^(?=.*[A-Za-z])(?=.*\d)[A-Za-z0-9_\-]{16,}$""")

    internal val GENERIC_NON_XTREAM_FIRST_SEGMENTS: Set<String> = setOf(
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

    const val PREF_STRICT_HTTPS_CREDENTIALS = "strict_https_credentials"
    private val MAC_ADDR_RE = Regex("""^[0-9a-f]{2}(?::[0-9a-f]{2}){5}$""", RegexOption.IGNORE_CASE)
    fun isValidMacAddress(mac: String): Boolean = MAC_ADDR_RE.matches(mac)
    private val activeConfiguredSecretsRef = AtomicReference<Set<String>>(emptySet())
    // Origins (host + port key) of configured Dispatcharr servers; see [isConfiguredDispatcharrProxyUrl].
    private val dispatcharrOriginsRef = AtomicReference<Set<com.dialbird.app.data.ingest.LanArtworkOriginPolicy.Pin>>(emptySet())
    private val httpsOnlyConfiguredSecretsRef = AtomicReference<Set<String>>(emptySet())
    private val configuredSecretsInitialized = java.util.concurrent.atomic.AtomicBoolean(false)
    private val strictHttpsCredentialsRef = java.util.concurrent.atomic.AtomicBoolean(false)
    private val AWS_IPV6_METADATA_BYTES = byteArrayOf(
        0xFD.toByte(), 0x00, 0x0E, 0xC2.toByte(),
        0x00, 0x00, 0x00, 0x00,
        0x00, 0x00, 0x00, 0x00,
        0x00, 0x00, 0x02, 0x54,
    )

    fun isStrictHttpsCredentialsEnabled(): Boolean = strictHttpsCredentialsRef.get()

    fun setStrictHttpsCredentialsEnabled(enabled: Boolean) {
        strictHttpsCredentialsRef.set(enabled)
    }

    fun hydrateStrictHttpsPref(context: Context): Boolean {
        val enabled = runCatching {
            context.applicationContext
                .getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE)
                .getBoolean(PREF_STRICT_HTTPS_CREDENTIALS, false)
        }.getOrDefault(false)
        strictHttpsCredentialsRef.set(enabled)
        return enabled
    }

    private val QUERY_SECRET_RE = Regex(
        """(?i)([?&](?:token|apikey|api_key|pass|password|auth|key)=)([^&#]+)""",
    )
    private val QUERY_USER_RE = Regex("""(?i)([?&](?:username|user|u)=)([^&#]+)""")
    private val QUERY_PASS_RE = Regex("""(?i)([?&](?:password|pass|p)=)([^&#]+)""")
    private val QUERY_PARAM_PAIR_RE = Regex("""([?&])([^=&#]+)=([^&#]+)""")
    private val PIPE_HEADER_SPLIT_RE = Regex("""(?i)&(?=(?:user-agent|http-user-agent|referer|referrer|http-referrer|cookie|origin)=)""")
    private val BASIC_AUTH_PREFIX_RE = Regex("""^(https?://)([^/\s]+)@(.+)$""", RegexOption.IGNORE_CASE)
    private val BASIC_AUTH_IN_TEXT_RE = Regex("""(https?://)([^/@\s]+@)""", RegexOption.IGNORE_CASE)
    private val XTREAM_PREFIXED_PATH_RE = Regex(
        """^(https?://[^/]+(?:/[^/]+)*)/(live|movie|series|timeshift)/([^/]+)/([^/]+)/([A-Za-z0-9_.:/-]+(?:\?[^#\s]*)?)$""",
        RegexOption.IGNORE_CASE,
    )
    private val XTREAM_ROOT_3SEG_PATH_RE = Regex(
        """^(https?://[^/]+)/([^/]+)/([^/]+)/([^/?#]+(?:\?[^#\s]*)?)$""",
        RegexOption.IGNORE_CASE,
    )

    private data class XtreamPathParts(
        val base: String,
        val kind: String,
        val user: String,
        val pass: String,
        val tail: String,
    )

    private fun parseXtreamPath(raw: String): XtreamPathParts? {
        XTREAM_PREFIXED_PATH_RE.matchEntire(raw)?.let { m ->
            return XtreamPathParts(
                base = m.groupValues[1],
                kind = m.groupValues[2],
                user = m.groupValues[3],
                pass = m.groupValues[4],
                tail = m.groupValues[5],
            )
        }
        XTREAM_ROOT_3SEG_PATH_RE.matchEntire(raw)?.let { m ->
            return XtreamPathParts(
                base = m.groupValues[1],
                kind = "",
                user = m.groupValues[2],
                pass = m.groupValues[3],
                tail = m.groupValues[4],
            )
        }
        return null
    }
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
        val mXtream = parseXtreamPath(masked)
        if (mXtream != null && ctx.xtreamUsername.isNotEmpty() && ctx.xtreamPassword.isNotEmpty()) {
            val base = mXtream.base
            val kind = mXtream.kind.takeIf { it.isNotEmpty() }?.let { "$it/" }.orEmpty()
            val userSeg = mXtream.user
            val passSeg = mXtream.pass
            val fileSeg = mXtream.tail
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
        val authorityAndPath = trimmed.substringBefore('?').substringBefore('#')
        if ('\\' in authorityAndPath) return false
        val parsed = trimmed.toHttpUrlOrNull() ?: return false
        return isSafeHostString(parsed.host)
    }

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

    /**
     * Returns true if [rawHost] refers to a private LAN, CGNAT, ULA, link-local/loopback,
     * single-label local hostname, or mDNS/local-domain suffix.
     */
    fun isPrivateLanHostString(rawHost: String): Boolean {
        var host = rawHost.trim().lowercase(Locale.US)
        while (host.endsWith('.')) host = host.dropLast(1)
        if (host.startsWith("[") && host.endsWith("]") && host.length > 2) {
            host = host.substring(1, host.length - 1)
        }
        val zoneIdx = host.indexOf('%')
        if (zoneIdx >= 0) host = host.substring(0, zoneIdx)
        if (host.isEmpty()) return true
        if (!isSafeHostString(host)) return true

        parseFlexibleIpv4Literal(host)?.let { ipv4Bytes ->
            val addr = runCatching { InetAddress.getByAddress(ipv4Bytes) }.getOrNull() ?: return true
            return isBlockedSpecialAddress(addr) || isPrivateLanAddress(addr)
        }
        if (':' in host) {
            val addr = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return true
            return isBlockedSpecialAddress(addr) || isPrivateLanAddress(addr)
        }
        if ('.' !in host) return true
        if (LOCAL_LAN_HOST_SUFFIXES.any { host.endsWith(it) }) return true
        return false
    }

    /**
     * Strict public-Internet HTTP(S) check rejecting loopback/metadata AND private LAN, CGNAT,
     * ULA, single-label, and `.local`/`.lan`/`.internal`/`.home.arpa` hosts.
     */
    fun isPublicNonLanHttpUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (!isSafeHttpUrl(trimmed)) return false
        val parsed = trimmed.toHttpUrlOrNull() ?: return false
        return !isPrivateLanHostString(parsed.host)
    }

    /**
     * Returns true if the user explicitly configured this source's primary endpoint on a private LAN host
     * (including local HDHomeRun OTA network tuners).
     */
    fun isSourceConfiguredOnPrivateLan(secrets: SourceSecrets): Boolean {
        if (secrets.hdhomerunHost.trim().isNotEmpty()) return true
        if (secrets.playlistUrl.trim().startsWith("content://", ignoreCase = true)) return true
        val primaryUrls = listOf(
            secrets.xtreamBaseUrl,
            secrets.playlistUrl,
            secrets.portalUrl,
            secrets.dispatcharrUrl,
        ).map { it.trim() }.filter { it.isNotEmpty() }
        return primaryUrls.any { raw ->
            val parsed = raw.toHttpUrlOrNull()
            parsed != null && isSafeHostString(parsed.host) && isPrivateLanHostString(parsed.host)
        }
    }

    /**
     * Source-type-aware LAN capability check: derives private-LAN trust strictly from the active
     * source type's primary endpoint so leftover cross-type fields cannot elevate a public source.
     */
    fun isSourceConfiguredOnPrivateLan(sourceType: SourceType, secrets: SourceSecrets): Boolean =
        when (sourceType) {
            SourceType.HDHOMERUN -> secrets.hdhomerunHost.trim().isNotEmpty()
            SourceType.M3U_PLAYLIST -> {
                val raw = secrets.playlistUrl.trim()
                if (raw.startsWith("content://", ignoreCase = true)) {
                    true
                } else {
                    val parsed = raw.toHttpUrlOrNull()
                    parsed != null && isSafeHostString(parsed.host) && isPrivateLanHostString(parsed.host)
                }
            }
            SourceType.XTREAM -> {
                val parsed = secrets.xtreamBaseUrl.trim().toHttpUrlOrNull()
                parsed != null && isSafeHostString(parsed.host) && isPrivateLanHostString(parsed.host)
            }
            SourceType.STALKER -> {
                val parsed = secrets.portalUrl.trim().toHttpUrlOrNull()
                parsed != null && isSafeHostString(parsed.host) && isPrivateLanHostString(parsed.host)
            }
            SourceType.DISPATCHARR -> {
                val parsed = secrets.dispatcharrUrl.trim().toHttpUrlOrNull()
                parsed != null && isSafeHostString(parsed.host) && isPrivateLanHostString(parsed.host)
            }
        }

    /** Strips irrelevant cross-type credential fields so imported/saved sources carry only their type's endpoints. */
    fun sanitizeSecretsForSourceType(sourceType: SourceType, secrets: SourceSecrets): SourceSecrets =
        when (sourceType) {
            SourceType.M3U_PLAYLIST -> secrets.copy(
                xtreamBaseUrl = "",
                xtreamBackupBaseUrl = "",
                xtreamUsername = "",
                xtreamPassword = "",
                portalUrl = "",
                portalMac = "",
                portalUser = "",
                portalPassword = "",
                hdhomerunHost = "",
                dispatcharrUrl = "",
                dispatcharrProfile = "",
                dispatcharrApiUsername = "",
                dispatcharrApiPassword = "",
                dispatcharrApiToken = "",
            )
            SourceType.XTREAM -> secrets.copy(
                playlistUrl = "",
                portalUrl = "",
                portalMac = "",
                portalUser = "",
                portalPassword = "",
                hdhomerunHost = "",
                dispatcharrUrl = "",
                dispatcharrProfile = "",
                dispatcharrApiUsername = "",
                dispatcharrApiPassword = "",
                dispatcharrApiToken = "",
            )
            SourceType.STALKER -> secrets.copy(
                playlistUrl = "",
                xtreamBaseUrl = "",
                xtreamBackupBaseUrl = "",
                xtreamUsername = "",
                xtreamPassword = "",
                hdhomerunHost = "",
                dispatcharrUrl = "",
                dispatcharrProfile = "",
                dispatcharrApiUsername = "",
                dispatcharrApiPassword = "",
                dispatcharrApiToken = "",
            )
            SourceType.HDHOMERUN -> secrets.copy(
                playlistUrl = "",
                xtreamBaseUrl = "",
                xtreamBackupBaseUrl = "",
                xtreamUsername = "",
                xtreamPassword = "",
                portalUrl = "",
                portalMac = "",
                portalUser = "",
                portalPassword = "",
                dispatcharrUrl = "",
                dispatcharrProfile = "",
                dispatcharrApiUsername = "",
                dispatcharrApiPassword = "",
                dispatcharrApiToken = "",
            )
            // Dispatcharr derives playlist/EPG URLs from its base URL; keep only its own fields + XC/DVR creds.
            SourceType.DISPATCHARR -> SourceSecrets(
                xtreamUsername = secrets.xtreamUsername,
                xtreamPassword = secrets.xtreamPassword,
                streamStorageKey = secrets.streamStorageKey,
                sharedConnectionAccount = secrets.sharedConnectionAccount,
                configuredMaxConnections = secrets.configuredMaxConnections,
                epgCacheScope = secrets.epgCacheScope,
                dispatcharrUrl = secrets.dispatcharrUrl,
                dispatcharrProfile = secrets.dispatcharrProfile,
                dispatcharrApiUsername = secrets.dispatcharrApiUsername,
                dispatcharrApiPassword = secrets.dispatcharrApiPassword,
                dispatcharrApiToken = secrets.dispatcharrApiToken,
            )
        }

    /**
     * Sanitizes a channel/program logo URL so only safe, public non-LAN, credential-free HTTP(S) URLs
     * are stored in plaintext catalog tables, startup cache snapshots, or sent as Cast artwork.
     */
    fun sanitizePublicLogoUrl(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.length > 1024) return ""
        val low = trimmed.lowercase(Locale.US)
        if (!low.startsWith("http://") && !low.startsWith("https://")) return ""
        val authorityAndPath = trimmed.substringBefore('?').substringBefore('#')
        if ('\\' in authorityAndPath) return ""
        if (extractTokenFromUrl(trimmed).isNotEmpty() || BASIC_AUTH_IN_TEXT_RE.containsMatchIn(trimmed)) return ""
        val parsed = trimmed.toHttpUrlOrNull() ?: return ""
        if (!isSafeHostString(parsed.host) || isPrivateLanHostString(parsed.host)) return ""
        val httpEquivalent = if (parsed.isHttps) parsed.newBuilder().scheme("http").build().toString() else trimmed
        if (looksLikePlaintextXtreamPath(httpEquivalent)) return ""
        if (ConfigBackupCodec.urlMayContainCredentialsParsed(parsed, trimmed, activeConfiguredSecrets())) return ""
        return trimmed
    }

    /**
     * Logo sanitizer scoped to ONE configured private-LAN source origin (e.g. a LAN Dispatcharr's
     * `/api/channels/logos/<id>/cache/`). A private-LAN logo is kept only when its host + port key equals
     * [lanOrigin] and it carries no token, basic auth, userinfo or credential query; everything else goes
     * through [sanitizePublicLogoUrl] (public-only).
     */
    fun sanitizeSourceScopedLogoUrl(
        raw: String?,
        lanOrigin: com.dialbird.app.data.ingest.LanArtworkOriginPolicy.Pin?,
    ): String {
        val trimmed = raw?.trim().orEmpty()
        if (lanOrigin != null && trimmed.isNotEmpty() && trimmed.length <= 1024) {
            val low = trimmed.lowercase(Locale.US)
            val authorityAndPath = trimmed.substringBefore('?').substringBefore('#')
            val parsed = if ((low.startsWith("http://") || low.startsWith("https://")) && '\\' !in authorityAndPath) {
                trimmed.toHttpUrlOrNull()
            } else {
                null
            }
            if (parsed != null &&
                isSafeHostString(parsed.host) &&
                isPrivateLanHostString(parsed.host) &&
                com.dialbird.app.data.ingest.LanArtworkOriginPolicy.pinOf(parsed.host, parsed.port) == lanOrigin
            ) {
                val hasCredentialMaterial = parsed.encodedUsername.isNotEmpty() ||
                    parsed.encodedPassword.isNotEmpty() ||
                    extractTokenFromUrl(trimmed).isNotEmpty() ||
                    BASIC_AUTH_IN_TEXT_RE.containsMatchIn(trimmed) ||
                    (0 until parsed.querySize).any { isShortCredentialQueryParam(parsed, it) } ||
                    containsKnownSecret(parsed, activeConfiguredSecrets()) ||
                    hasUnexpandedCredentialPlaceholder(trimmed)
                return if (hasCredentialMaterial) "" else trimmed
            }
        }
        return sanitizePublicLogoUrl(raw)
    }

    /**
     * True when [url] is a `<prefix>/proxy/ts/stream/<uuid>` channel URL on the origin (host + port key)
     * of a configured Dispatcharr source (registry refreshed in [updateActiveConfiguredSecrets]).
     */
    /** Origin pin of a configured HDHomeRun base ("host[:port][/path]") when it is a valid private-LAN base. */
    internal fun hdhomerunProxyOriginPin(rawBase: String): com.dialbird.app.data.ingest.LanArtworkOriginPolicy.Pin? {
        if (rawBase.isBlank()) return null
        val base = com.dialbird.app.data.ingest.HdHomeRunClient.normalizeBase(rawBase)
        if (base.isEmpty() || !com.dialbird.app.data.ingest.HdHomeRunClient.isValidLanBase(base)) return null
        val parsed = "http://$base/".toHttpUrlOrNull() ?: return null
        if (!isPrivateLanHostString(parsed.host)) return null
        return com.dialbird.app.data.ingest.LanArtworkOriginPolicy.pinOf(parsed.host, parsed.port)
    }

    fun isConfiguredDispatcharrProxyUrl(url: HttpUrl): Boolean {
        val origins = dispatcharrOriginsRef.get()
        if (origins.isEmpty()) return false
        val pin = com.dialbird.app.data.ingest.LanArtworkOriginPolicy.pinOf(url.host, url.port)
        return pin in origins && com.dialbird.app.data.ingest.DispatcharrUrls.isDispatcharrProxyStreamPath(url)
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

    private fun isWellKnownNat64Prefix(bytes: ByteArray): Boolean =
        bytes.size == 16 &&
            (bytes[0].toInt() and 0xFF) == 0x00 &&
            (bytes[1].toInt() and 0xFF) == 0x64 &&
            (bytes[2].toInt() and 0xFF) == 0xFF &&
            (bytes[3].toInt() and 0xFF) == 0x9B &&
            !isLocalUseNat64Prefix(bytes)

    private fun isLocalUseNat64Prefix(bytes: ByteArray): Boolean =
        bytes.size == 16 &&
            (bytes[0].toInt() and 0xFF) == 0x00 &&
            (bytes[1].toInt() and 0xFF) == 0x64 &&
            (bytes[2].toInt() and 0xFF) == 0xFF &&
            (bytes[3].toInt() and 0xFF) == 0x9B &&
            (bytes[4].toInt() and 0xFF) == 0x00 &&
            (bytes[5].toInt() and 0xFF) == 0x01

    private fun extractEmbeddedIpv4(bytes: ByteArray): ByteArray? {
        if (bytes.size != 16) return null
        fun b(i: Int): Int = bytes[i].toInt() and 0xFF
        // IPv4-mapped (::ffff:0:0/96) and IPv4-compatible (::/96)
        if ((0..9).all { bytes[it] == 0.toByte() } &&
            ((b(10) == 0xFF && b(11) == 0xFF) || (b(10) == 0x00 && b(11) == 0x00))
        ) {
            return byteArrayOf(bytes[12], bytes[13], bytes[14], bytes[15])
        }
        // RFC 2765 IPv4-translated (::ffff:0:0:0/96)
        if ((0..7).all { bytes[it] == 0.toByte() } &&
            b(8) == 0xFF && b(9) == 0xFF && b(10) == 0x00 && b(11) == 0x00
        ) {
            return byteArrayOf(bytes[12], bytes[13], bytes[14], bytes[15])
        }
        // RFC 6052 Well-Known NAT64 (64:ff9b::/96)
        if (isWellKnownNat64Prefix(bytes) && (4..11).all { bytes[it] == 0.toByte() }) {
            return byteArrayOf(bytes[12], bytes[13], bytes[14], bytes[15])
        }
        // RFC 8215 Local-Use NAT64 /96 with arbitrary 16-bit subnet (64:ff9b:1:xxxx::/96)
        if (isLocalUseNat64Prefix(bytes) && (8..11).all { bytes[it] == 0.toByte() }) {
            return byteArrayOf(bytes[12], bytes[13], bytes[14], bytes[15])
        }
        // RFC 5214 ISATAP (interface identifier ::0000:5efe:w.x.y.z / ::0200:5efe:w.x.y.z)
        if ((b(8) and 0xFC) == 0x00 && b(9) == 0x00 && b(10) == 0x5E && b(11) == 0xFE) {
            return byteArrayOf(bytes[12], bytes[13], bytes[14], bytes[15])
        }
        // RFC 3056 6to4 (2002::/16 -> IPv4 in bytes 2..5)
        if (b(0) == 0x20 && b(1) == 0x02) {
            return byteArrayOf(bytes[2], bytes[3], bytes[4], bytes[5])
        }
        // RFC 4380 Teredo (2001:0000::/32 -> bitwise-inverted IPv4 in bytes 12..15)
        if (b(0) == 0x20 && b(1) == 0x01 && b(2) == 0x00 && b(3) == 0x00) {
            return byteArrayOf(
                (bytes[12].toInt() xor 0xFF).toByte(),
                (bytes[13].toInt() xor 0xFF).toByte(),
                (bytes[14].toInt() xor 0xFF).toByte(),
                (bytes[15].toInt() xor 0xFF).toByte(),
            )
        }
        return null
    }

    /**
     * Returns true for IPv6 addresses embedding an IPv4 address (IPv4-mapped, IPv4-compatible,
     * IPv4-translated, RFC 6052/8215 NAT64/DNS64, ISATAP, 6to4, or Teredo).
     */
    fun isEmbeddedIpv4Address(addr: InetAddress): Boolean {
        if (addr !is Inet6Address) return false
        val bytes = addr.address
        return isWellKnownNat64Prefix(bytes) || isLocalUseNat64Prefix(bytes) || extractEmbeddedIpv4(bytes) != null
    }

    fun isBlockedSpecialAddress(addr: InetAddress): Boolean {
        if (addr.isLoopbackAddress || addr.isAnyLocalAddress || addr.isLinkLocalAddress || addr.isMulticastAddress) {
            return true
        }
        if (addr is Inet6Address) {
            val bytes = addr.address
            // Fail closed on non-/96 RFC 6052/8215 NAT64 suffixes where IPv4 bits can sit in bytes 4..11.
            if (isWellKnownNat64Prefix(bytes) && (4..11).any { bytes[it] != 0.toByte() }) {
                return true
            }
            if (isLocalUseNat64Prefix(bytes) && (8..11).any { bytes[it] != 0.toByte() }) {
                return true
            }
            extractEmbeddedIpv4(bytes)?.let { v4 ->
                val v4Addr = runCatching { InetAddress.getByAddress(v4) }.getOrNull() ?: return true
                if (isBlockedSpecialAddress(v4Addr)) return true
            }
            // Check AWS IPv6 EC2 metadata endpoint fd00:ec2::254 (/128 exact match, not fd00:ec2::/32)
            if (bytes.contentEquals(AWS_IPV6_METADATA_BYTES)) {
                return true
            }
        }
        if (addr is Inet4Address) {
            val bytes = addr.address
            val a = bytes[0].toInt() and 0xFF
            val b = bytes[1].toInt() and 0xFF
            // 0.0.0.0/8 ("this network"), 127.0.0.0/8, 169.254.0.0/16, 240.0.0.0/4 (Class E / 255.255.255.255),
            // and 100.100.100.200 (Alibaba metadata)
            if (a == 0 || a == 127 || (a == 169 && b == 254) || a >= 240) return true
            if (a == 100 && b == 100 && (bytes[2].toInt() and 0xFF) == 100 && (bytes[3].toInt() and 0xFF) == 200) return true
        }
        return false
    }

    /**
     * Returns true if [addr] belongs to a private LAN or CGNAT range (RFC 1918 IPv4,
     * deprecated FEC0::/10, RFC 4193 IPv6 ULA fc00::/7, RFC 8215 Local-Use NAT64 64:ff9b:1::/48,
     * NAT64/6to4/Teredo/IPv4-mapped LAN IPv6, or RFC 6598 CGNAT).
     */
    fun isPrivateLanAddress(addr: InetAddress): Boolean {
        if (addr.isSiteLocalAddress) return true
        if (addr is Inet6Address) {
            val bytes = addr.address
            if (bytes.size == 16) {
                if ((bytes[0].toInt() and 0xFE) == 0xFC) return true
                if (isLocalUseNat64Prefix(bytes)) return true
                extractEmbeddedIpv4(bytes)?.let { v4 ->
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
        addIfSignificant(secrets.dispatcharrApiUsername)
        addIfSignificant(secrets.dispatcharrApiPassword)
        addIfSignificant(secrets.dispatcharrApiToken)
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

    /** Returns true if the user explicitly configured this source's primary endpoint over http://. */
    fun isSourceConfiguredOverHttp(secrets: SourceSecrets): Boolean {
        val primaryUrls = listOf(
            secrets.xtreamBaseUrl,
            secrets.playlistUrl,
            secrets.dispatcharrUrl,
        ).map { it.trim() }.filter { it.isNotEmpty() }
        if (primaryUrls.isNotEmpty()) {
            return primaryUrls.any { it.startsWith("http://", ignoreCase = true) }
        }
        return listOf(secrets.xtreamBackupBaseUrl, secrets.epgUrl)
            .any { it.trim().startsWith("http://", ignoreCase = true) }
    }

    private fun isShortCredentialQueryParam(url: HttpUrl, index: Int): Boolean {
        val key = url.queryParameterName(index).lowercase(Locale.ROOT)
        if (key in CREDENTIAL_QUERY_PARAMS) return true
        val value = url.queryParameterValue(index)?.trim().orEmpty()
        if (key == "u") {
            return (0 until url.querySize).any { other ->
                val ok = url.queryParameterName(other).lowercase(Locale.ROOT)
                ok == "p" || ok == "pass" || ok == "password" || ok == "pwd"
            }
        }
        if (key == "p") {
            val pairedWithUser = (0 until url.querySize).any { other ->
                val ok = url.queryParameterName(other).lowercase(Locale.ROOT)
                ok == "u" || ok == "user" || ok == "username"
            }
            return pairedWithUser || (value.length >= 4 && !RESOLUTION_P_PARAM_RE.matches(value))
        }
        return false
    }

    internal fun extractUrlSecrets(rawUrl: String): Set<String> {
        val out = LinkedHashSet<String>()
        fun addSig(v: String?) {
            val t = v?.trim().orEmpty()
            if (t.length >= 3) out.add(t)
        }
        val parsed = rawUrl.trim().toHttpUrlOrNull() ?: return out
        addSig(parsed.username)
        addSig(parsed.password)
        for (i in 0 until parsed.querySize) {
            if (isShortCredentialQueryParam(parsed, i)) addSig(parsed.queryParameterValue(i))
        }
        parseXtreamPath(parsed.toString())?.let { parts ->
            val httpEquivalent = parsed.newBuilder().scheme("http").build().toString()
            if (parts.kind.isNotEmpty() || looksLikePlaintextXtreamPath(httpEquivalent)) {
                addSig(decodePercentPreservingPlus(parts.user))
                addSig(decodePercentPreservingPlus(parts.pass))
            }
        }
        for (seg in parsed.pathSegments) {
            val clean = seg.trim()
            if (clean.length >= 16 && '.' !in clean && OPAQUE_PATH_TOKEN_RE.matches(clean)) {
                addSig(clean)
            }
        }
        return out
    }

    fun updateActiveConfiguredSecrets(
        allSecrets: Collection<SourceSecrets>,
        extraEpgUrls: Collection<String> = emptyList(),
        smbDvrConfig: SmbDvrConfig? = null,
        jellyfinConfig: JellyfinConfig? = null,
    ) {
        val combined = LinkedHashSet<String>()
        val primaryHttpSecrets = LinkedHashSet<String>()
        val primaryHttpsSecrets = LinkedHashSet<String>()
        val epgHttpsSecrets = LinkedHashSet<String>()
        for (s in allSecrets) {
            val extracted = extractKnownSecrets(s)
            combined.addAll(extracted)
            // Scope explicit HTTP allowance strictly to primary endpoints so an http:// backup/EPG URL
            // or secondary http:// source NEVER downgrades credentials protecting an https:// primary URL.
            val xtreamPrimary = s.xtreamBaseUrl.trim()
            if (xtreamPrimary.isNotEmpty()) {
                val xCreds = listOf(s.xtreamUsername, s.xtreamPassword)
                    .map { it.trim() }.filter { it.length >= 3 }
                if (xtreamPrimary.startsWith("http://", ignoreCase = true)) {
                    primaryHttpSecrets.addAll(xCreds)
                } else {
                    primaryHttpsSecrets.addAll(xCreds)
                }
            }
            val playlistPrimary = s.playlistUrl.trim()
            if (playlistPrimary.isNotEmpty()) {
                val pCreds = extractUrlSecrets(playlistPrimary) +
                    listOfNotNull(s.exportHeaderValue.trim().takeIf { it.length >= 3 })
                combined.addAll(pCreds)
                if (playlistPrimary.startsWith("http://", ignoreCase = true)) {
                    primaryHttpSecrets.addAll(pCreds)
                } else {
                    primaryHttpsSecrets.addAll(pCreds)
                }
            }
            val epgUrl = s.epgUrl.trim()
            if (epgUrl.isNotEmpty()) {
                val epgCreds = extractUrlSecrets(epgUrl)
                combined.addAll(epgCreds)
                if (!epgUrl.startsWith("http://", ignoreCase = true)) {
                    epgHttpsSecrets.addAll(epgCreds)
                }
            }
            // Dispatcharr XC + REST DVR credentials scope by the Dispatcharr base URL scheme.
            val dispatcharrPrimary = s.dispatcharrUrl.trim()
            if (dispatcharrPrimary.isNotEmpty() && xtreamPrimary.isEmpty()) {
                val dCreds = listOf(
                    s.xtreamUsername,
                    s.xtreamPassword,
                    s.dispatcharrApiUsername,
                    s.dispatcharrApiPassword,
                    s.dispatcharrApiToken,
                ).map { it.trim() }.filter { it.length >= 3 }
                if (dispatcharrPrimary.startsWith("http://", ignoreCase = true)) {
                    primaryHttpSecrets.addAll(dCreds)
                } else {
                    primaryHttpsSecrets.addAll(dCreds)
                }
            }
            // Stalker credentials always require HTTPS.
            val stalkerCreds = listOf(s.portalUser, s.portalPassword, s.portalMac)
                .map { it.trim() }.filter { it.length >= 3 }
            primaryHttpsSecrets.addAll(stalkerCreds)
        }
        for (rawExtra in extraEpgUrls) {
            val extraUrl = rawExtra.trim()
            if (extraUrl.isNotEmpty()) {
                val extraCreds = extractUrlSecrets(extraUrl)
                combined.addAll(extraCreds)
                if (!extraUrl.startsWith("http://", ignoreCase = true)) {
                    epgHttpsSecrets.addAll(extraCreds)
                }
            }
        }
        smbDvrConfig?.password?.trim()?.takeIf { it.length >= 3 }?.let { smbPass ->
            combined.add(smbPass)
            primaryHttpsSecrets.add(smbPass)
        }
        jellyfinConfig?.accessToken?.trim()?.takeIf { it.length >= 3 }?.let { jfToken ->
            combined.add(jfToken)
            val jfUrl = jellyfinConfig.serverUrl.trim()
            if (!jfUrl.startsWith("http://", ignoreCase = true) || isStrictHttpsCredentialsEnabled()) {
                primaryHttpsSecrets.add(jfToken)
            }
        }
        val httpsSecrets = LinkedHashSet<String>(primaryHttpsSecrets.size + epgHttpsSecrets.size).apply {
            addAll(primaryHttpsSecrets)
            for (sec in epgHttpsSecrets) {
                if (sec !in primaryHttpSecrets) add(sec)
            }
        }
        activeConfiguredSecretsRef.set(combined)
        httpsOnlyConfiguredSecretsRef.set(httpsSecrets)
        // Private-LAN artwork (e.g. a LAN Dispatcharr's own logo cache) is allowed only for hosts of
        // user-configured private-LAN sources; keep that registry in step with the configured sources.
        com.dialbird.app.data.ingest.LanArtworkOriginPolicy.updateFromSecrets(allSecrets)
        dispatcharrOriginsRef.set(
            LinkedHashSet<com.dialbird.app.data.ingest.LanArtworkOriginPolicy.Pin>().apply {
                for (s in allSecrets) {
                    com.dialbird.app.data.ingest.DispatcharrUrls.originPinOfBaseUrl(s.dispatcharrUrl)?.let { add(it) }
                    // Plex-style HDHomeRun path to Dispatcharr ("host:9191/hdhr"): its lineup streams are the same
                    // credential-free /proxy/ts/stream/<uuid> URLs, so its (private-LAN) origin gets the same
                    // shape-limited strict-HTTPS exemption. A real tuner's /auto/v<n> URLs never match that path.
                    hdhomerunProxyOriginPin(s.hdhomerunHost)?.let { add(it) }
                }
            },
        )
        configuredSecretsInitialized.set(true)
    }

    internal fun resetConfiguredSecretsForTest() {
        activeConfiguredSecretsRef.set(emptySet())
        httpsOnlyConfiguredSecretsRef.set(emptySet())
        com.dialbird.app.data.ingest.LanArtworkOriginPolicy.clear()
        dispatcharrOriginsRef.set(emptySet())
        configuredSecretsInitialized.set(false)
        strictHttpsCredentialsRef.set(false)
    }

    fun areConfiguredSecretsInitialized(): Boolean = configuredSecretsInitialized.get()

    fun activeConfiguredSecrets(): Set<String> = activeConfiguredSecretsRef.get()

    fun httpsOnlyConfiguredSecrets(): Set<String> = httpsOnlyConfiguredSecretsRef.get()

    /**
     * Validates an explicit user-configured playback or provider URL:
     * - Always requires a safe http:// or https:// non-SSRF URL.
     * - Always allows https://.
     * - Always blocks unexpanded credential placeholders (`{M3U_TOKEN}`, `{XU}`, `{XP}`, `{BASIC_AUTH}`).
     * - Allows real-world IPTV http:// providers, http:// backup DNS mirrors, and http:// edge stream
     *   redirects issued by https:// panels (Xtream/XUI/Flussonic/Cloudflare) by default.
     * - When [enforceHttpsOnlySecrets] is explicitly enabled, fails closed on cold processes and blocks
     *   secrets from HTTPS-only sources on cleartext HTTP URLs.
     */
    internal fun containsCredentialPlaceholder(raw: String): Boolean =
        hasUnexpandedCredentialPlaceholder(raw)

    private fun hasUnexpandedCredentialPlaceholder(raw: String): Boolean {
        fun containsAny(s: String): Boolean =
            PLACEHOLDER_TOKEN in s || PLACEHOLDER_XTREAM_USER in s ||
                PLACEHOLDER_XTREAM_PASS in s || PLACEHOLDER_BASIC_AUTH in s
        if (containsAny(raw)) return true
        return '%' in raw && containsAny(decodePercentPreservingPlus(raw))
    }

    fun isSafePlaybackOrProviderTransport(
        raw: String,
        httpsOnlySecrets: Collection<String> = httpsOnlyConfiguredSecrets(),
        requireInitializedSecrets: Boolean = true,
        enforceHttpsOnlySecrets: Boolean = strictHttpsCredentialsRef.get(),
        hasPrivateHeaders: Boolean = false,
    ): Boolean {
        if (!isSafeHttpUrl(raw)) return false
        if (hasUnexpandedCredentialPlaceholder(raw)) return false
        val url = raw.toHttpUrlOrNull() ?: return false
        if (url.isHttps) return true
        if (enforceHttpsOnlySecrets) {
            if (hasPrivateHeaders) return false
            val allKnown = if (httpsOnlySecrets.isNotEmpty()) {
                LinkedHashSet<String>(httpsOnlySecrets.size + activeConfiguredSecretsRef.get().size).apply {
                    addAll(httpsOnlySecrets)
                    addAll(activeConfiguredSecretsRef.get())
                }
            } else {
                activeConfiguredSecretsRef.get()
            }
            if (requireInitializedSecrets && !configuredSecretsInitialized.get() && allKnown.isEmpty()) {
                // Cold process before secret store hydration: fail closed on credential-carrying HTTP URLs.
                if (!isCredentialSafeTransport(raw, credentialed = true, knownSecrets = emptySet()) ||
                    looksLikePlaintextXtreamPath(raw)
                ) {
                    return false
                }
            }
            if (!isCredentialSafeTransport(raw, credentialed = false, knownSecrets = allKnown) ||
                looksLikePlaintextXtreamPath(raw) ||
                containsKnownSecret(url, allKnown)
            ) {
                return false
            }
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
        return isCredentialSafeTransportParsed(url, raw, credentialed, knownSecrets)
    }

    internal fun isCredentialSafeTransportParsed(
        url: HttpUrl,
        raw: String,
        credentialed: Boolean = false,
        knownSecrets: Collection<String> = emptyList(),
    ): Boolean {
        if (hasUnexpandedCredentialPlaceholder(raw)) return false
        if (url.isHttps) return true
        if (credentialed || url.encodedUsername.isNotEmpty() || url.encodedPassword.isNotEmpty()) return false
        if ((0 until url.querySize).any { isShortCredentialQueryParam(url, it) }) {
            return false
        }
        // A configured Dispatcharr server publishes stable per-channel proxy URLs whose last segment is a
        // channel UUID (not a credential). Exempt ONLY that segment, ONLY on a configured Dispatcharr origin;
        // userinfo and credential queries were rejected above and the known-secret check below still applies.
        val exemptSegment = if (isConfiguredDispatcharrProxyUrl(url)) {
            com.dialbird.app.data.ingest.DispatcharrUrls.proxyStreamUuidSegmentIndex(url)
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

    /**
     * Returns true if any header has a non-public name, contains a configured secret value, or
     * carries a credentialed URL inside `Referer` / `Origin` (e.g. `?token=...` or opaque path token).
     */
    fun headersContainSensitiveMaterial(
        headers: Iterable<Pair<String, String>>,
        knownSecrets: Collection<String> = activeConfiguredSecrets(),
    ): Boolean {
        for ((rawName, rawValue) in headers) {
            val name = rawName.trim().lowercase(Locale.ROOT)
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
                val refUrl = value.toHttpUrlOrNull()
                if (refUrl != null) {
                    val httpProbe = refUrl.newBuilder().scheme("http").build().toString()
                    if (!isCredentialSafeTransport(httpProbe, credentialed = false, knownSecrets = knownSecrets) ||
                        looksLikePlaintextXtreamPath(httpProbe)
                    ) {
                        return true
                    }
                }
            }
        }
        return false
    }

    fun headersContainSensitiveMaterial(
        headers: Map<String, String>,
        knownSecrets: Collection<String> = activeConfiguredSecrets(),
    ): Boolean = headersContainSensitiveMaterial(headers.entries.map { it.key to it.value }, knownSecrets)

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
        if (SourceType.fromString(source.sourceType) == SourceType.DISPATCHARR) {
            // Always derived from the Dispatcharr base URL; explicit/discovered EPG URLs are ignored.
            return com.dialbird.app.data.ingest.DispatcharrConfig.fromSecrets(secrets)
                ?.let(com.dialbird.app.data.ingest.DispatcharrUrls::epgUrl)
                .orEmpty()
        }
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
            SourceType.DISPATCHARR -> ""
            SourceType.M3U_PLAYLIST -> {
                val allowLan = isSourceConfiguredOnPrivateLan(SourceType.M3U_PLAYLIST, secrets)
                secrets.discoveredEpgUrls.firstOrNull {
                    if (allowLan) isSafeHttpUrl(it) else isPublicNonLanHttpUrl(it)
                }.orEmpty()
            }
        }
    }

    fun resolveAllEffectiveEpgUrls(
        source: PlaylistSourceEntity,
        secrets: SourceSecrets,
        discoveredThisSync: List<String> = emptyList(),
        useBackupDns: Boolean = false,
    ): List<String> {
        if (SourceType.fromString(source.sourceType) == SourceType.DISPATCHARR) {
            val dspUrl = resolveEffectiveEpgUrl(source, secrets, useBackupDns)
            return if (isSafeHttpUrl(dspUrl)) listOf(dspUrl) else emptyList()
        }
        val explicit = secrets.epgUrl.trim()
        if (explicit.isNotEmpty()) {
            val url = resolveEffectiveEpgUrl(source, secrets, useBackupDns)
            return if (isSafeHttpUrl(url)) listOf(url) else emptyList()
        }
        val parsedType = SourceType.fromString(source.sourceType)
        if (parsedType == SourceType.XTREAM) {
            val xtUrl = resolveEffectiveEpgUrl(source, secrets, useBackupDns)
            return if (isSafeHttpUrl(xtUrl)) listOf(xtUrl) else emptyList()
        }
        val allowLan = isSourceConfiguredOnPrivateLan(parsedType, secrets)
        val pool = if (discoveredThisSync.isNotEmpty()) discoveredThisSync else secrets.discoveredEpgUrls
        return pool.asSequence().map { it.trim() }
            .filter { if (allowLan) isSafeHttpUrl(it) else isPublicNonLanHttpUrl(it) }
            .distinct().take(4).toList()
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
        val allowPrivateLan = source?.sourceType == SourceType.HDHOMERUN.name ||
            (source?.let { isSourceConfiguredOnPrivateLan(SourceType.fromString(it.sourceType), secrets) }
                ?: isSourceConfiguredOnPrivateLan(secrets))
        if (source?.sourceType == SourceType.STALKER.name) {
            return ResolvedPlaybackRequest("stalker:${channel.channelId}", ua, resolvePortalLink = {
                val command = StreamFieldCipher.open(channel.streamRef, secrets)
                com.dialbird.app.data.ingest.StalkerPortal(secrets, ua).connect().tune(command)
            }, allowPrivateLan = allowPrivateLan)
        }
        val url = resolveStreamRef(channel.streamRef, secrets, useBackupDns)
        val headers = LinkedHashMap<String, String>()
        val ref = sanitizeHeaderValue(StreamFieldCipher.open(channel.streamReferer, secrets))
        if (ref.isNotEmpty()) {
            headers["Referer"] = ref
        }
        headers.putAll(safeCustomHeadersForUrl(url, secrets))
        return ResolvedPlaybackRequest(url = url, userAgent = ua, headers = headers, allowPrivateLan = allowPrivateLan)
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
        val allowPrivateLan = source?.sourceType == SourceType.HDHOMERUN.name ||
            (source?.let { isSourceConfiguredOnPrivateLan(SourceType.fromString(it.sourceType), secrets) }
                ?: isSourceConfiguredOnPrivateLan(secrets))
        if (source?.sourceType == SourceType.STALKER.name) {
            return ResolvedPlaybackRequest("stalker:${replay.replayId}", ua, resolvePortalLink = {
                com.dialbird.app.data.ingest.StalkerPortal(secrets, ua).connect().tune(StreamFieldCipher.open(replay.streamRef, secrets), replay = true)
            }, allowPrivateLan = allowPrivateLan)
        }
        val url = resolveStreamRef(replay.streamRef, secrets, useBackupDns)
        val headers = LinkedHashMap<String, String>()
        headers.putAll(safeCustomHeadersForUrl(url, secrets))
        return ResolvedPlaybackRequest(url = url, userAgent = ua, headers = headers, allowPrivateLan = allowPrivateLan)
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
        catchupOffsetMinutes: Int = 0,
    ): ResolvedPlaybackRequest? {
        if (!isCatchupAvailable(channel, program, nowEpochSec)) return null
        val archiveShiftSec = catchupOffsetMinutes.coerceIn(-720, 720).toLong() * 60L
        val startSec = (program.providerStartEpochSec() + archiveShiftSec).coerceAtLeast(0L)
        val rawEndSec = (program.providerEndEpochSec() + archiveShiftSec).coerceAtLeast(startSec + 60L)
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

        val openedStreamRef = StreamFieldCipher.open(channel.streamRef, secrets).trim()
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
            cType == "xc" || (openedStreamRef.startsWith("xtream:live:") && secrets.xtreamBaseUrl.isNotBlank()) -> {
                if (openedStreamRef.startsWith("xtream:live:") && secrets.xtreamBaseUrl.isNotBlank()) {
                    val base = resolveEffectiveXtreamBase(secrets, useBackupDns = useBackupDns)
                    val streamIdPart = openedStreamRef.removePrefix("xtream:live:").substringBefore('.')
                    val u = urlEncodePreservingAt(secrets.xtreamUsername)
                    val p = urlEncodePreservingAt(secrets.xtreamPassword)
                    val formattedStart = formatInZone(startSec, "yyyy-MM-dd:HH-mm", tz)
                    "$base/timeshift/$u/$p/$durationMin/$formattedStart/$streamIdPart.ts"
                } else {
                    val mXc = parseXtreamPath(baseLiveUrl)
                    if (mXc != null) {
                        val base = mXc.base
                        val u = mXc.user
                        val p = mXc.pass
                        val tail = mXc.tail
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
        val allowPrivateLan = source?.sourceType == SourceType.HDHOMERUN.name ||
            (source?.let { isSourceConfiguredOnPrivateLan(SourceType.fromString(it.sourceType), secrets) }
                ?: isSourceConfiguredOnPrivateLan(secrets))
        return ResolvedPlaybackRequest(url = finalUrl, userAgent = ua, headers = headers, allowPrivateLan = allowPrivateLan)
    }

    /** Flips an Xtream live URL between `.ts` and `.m3u8` for automatic format failover on panels whose active stream output differs. */
    fun alternateXtreamLiveUrl(url: String): String? {
        val m = XTREAM_PREFIXED_PATH_RE.matchEntire(url.trim()) ?: return null
        if (!m.groupValues[2].equals("live", ignoreCase = true)) return null
        val tail = m.groupValues[5]
        val qIdx = tail.indexOf('?')
        val pathPart = if (qIdx >= 0) tail.substring(0, qIdx) else tail
        val queryPart = if (qIdx >= 0) tail.substring(qIdx) else ""
        val swappedPath = when {
            pathPart.endsWith(".ts", ignoreCase = true) -> pathPart.dropLast(3) + ".m3u8"
            pathPart.endsWith(".m3u8", ignoreCase = true) -> pathPart.dropLast(5) + ".ts"
            else -> return null
        }
        return "${m.groupValues[1]}/${m.groupValues[2]}/${m.groupValues[3]}/${m.groupValues[4]}/$swappedPath$queryPart"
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
        if (ref.startsWith("xtream:series:")) {
            val file = ref.removePrefix("xtream:series:")
            val base = resolveEffectiveXtreamBase(secrets, useBackupDns)
            val u = urlEncodePreservingAt(secrets.xtreamUsername)
            val p = urlEncodePreservingAt(secrets.xtreamPassword)
            return "$base/series/$u/$p/$file"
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
        val parsedTargetHost = out.trim().toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT)
        val playlistHost = secrets.playlistUrl.trim().toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT)
        val xtreamHost = secrets.xtreamBaseUrl.trim().toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT)
        val xtreamBackupHost = secrets.xtreamBackupBaseUrl.trim().toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT)
        val epgHost = secrets.epgUrl.trim().toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT)
        val tokenFromEpgOnly = secrets.playlistUrl.let(::extractTokenFromUrl).isBlank() &&
            (extractTokenFromUrl(secrets.epgUrl).isNotBlank() || secrets.exportHeaderValue.isNotBlank())
        val userPassFromEpgOnly = secrets.xtreamUsername.isBlank() && secrets.xtreamPassword.isBlank() &&
            extractBasicAuth(secrets.playlistUrl) == null &&
            QUERY_USER_RE.find(secrets.playlistUrl) == null &&
            QUERY_PASS_RE.find(secrets.playlistUrl) == null &&
            (extractBasicAuth(secrets.epgUrl) != null || QUERY_USER_RE.find(secrets.epgUrl) != null || QUERY_PASS_RE.find(secrets.epgUrl) != null)
        val targetMatchesEpgHost = !parsedTargetHost.isNullOrEmpty() && parsedTargetHost == epgHost
        val targetMatchesConfiguredOrigin = !parsedTargetHost.isNullOrEmpty() &&
            (parsedTargetHost == playlistHost || parsedTargetHost == xtreamHost || parsedTargetHost == xtreamBackupHost)
        if (PLACEHOLDER_TOKEN in out && (!tokenFromEpgOnly || targetMatchesEpgHost || targetMatchesConfiguredOrigin)) {
            out = out.replace(PLACEHOLDER_TOKEN, urlEncodePreservingAt(ctx.playlistToken))
        }
        if (PLACEHOLDER_XTREAM_USER in out && (!userPassFromEpgOnly || targetMatchesEpgHost)) {
            out = out.replace(PLACEHOLDER_XTREAM_USER, urlEncodePreservingAt(ctx.xtreamUsername))
        }
        if (PLACEHOLDER_XTREAM_PASS in out && (!userPassFromEpgOnly || targetMatchesEpgHost)) {
            out = out.replace(PLACEHOLDER_XTREAM_PASS, urlEncodePreservingAt(ctx.xtreamPassword))
        }
        if (PLACEHOLDER_BASIC_AUTH in out && ctx.xtreamUsername.isNotEmpty() && (!userPassFromEpgOnly || targetMatchesEpgHost)) {
            out = out.replace(
                PLACEHOLDER_BASIC_AUTH,
                "${urlEncodePreservingAt(ctx.xtreamUsername)}:${urlEncodePreservingAt(ctx.xtreamPassword)}",
            )
        }
        return out
    }

    private val PLACEHOLDER_SENTINELS = listOf(
        PLACEHOLDER_TOKEN to "__DB_PH_TOK__",
        PLACEHOLDER_XTREAM_USER to "__DB_PH_XU__",
        PLACEHOLDER_XTREAM_PASS to "__DB_PH_XP__",
        PLACEHOLDER_BASIC_AUTH to "__DB_PH_BA__",
    )

    private fun shieldPlaceholders(s: String): String =
        PLACEHOLDER_SENTINELS.fold(s) { acc, (ph, tok) -> acc.replace(ph, tok) }

    private fun unshieldPlaceholders(s: String): String =
        PLACEHOLDER_SENTINELS.fold(s) { acc, (ph, tok) -> acc.replace(tok, ph) }

    private fun resolveRelativeCatchupUrl(baseLiveUrl: String, relative: String): String {
        if (relative.startsWith("?")) {
            val cleanBase = baseLiveUrl.substringBefore('?')
            return "$cleanBase$relative"
        }
        return runCatching {
            val resolved = URI(shieldPlaceholders(baseLiveUrl)).resolve(shieldPlaceholders(relative)).toString()
            unshieldPlaceholders(resolved)
        }.getOrDefault(appendUrlSuffix(baseLiveUrl, relative))
    }

    private fun swapHostIfMatching(url: String, primaryBase: String, backupBase: String): String {
        val shielded = shieldPlaceholders(url)
        val u = shielded.toHttpUrlOrNull() ?: return url
        val p = normalizeXtreamBaseUrl(primaryBase).toHttpUrlOrNull() ?: return url
        val b = normalizeXtreamBaseUrl(backupBase).toHttpUrlOrNull() ?: return url
        if (u.scheme != p.scheme || u.host != p.host || u.port != p.port) return url
        val swapped = u.newBuilder()
            .scheme(b.scheme)
            .host(b.host)
            .port(b.port)
            .build()
            .toString()
        return unshieldPlaceholders(swapped)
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
