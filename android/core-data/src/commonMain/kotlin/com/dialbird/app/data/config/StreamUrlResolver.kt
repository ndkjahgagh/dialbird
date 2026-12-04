package com.dialbird.app.data.config

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.ingest.DispatcharrConfig
import com.dialbird.app.data.ingest.DispatcharrUrls
import com.dialbird.app.data.ingest.LanArtworkOriginPolicy
import com.dialbird.app.data.ingest.StalkerPortal
import com.dialbird.app.data.ingest.fromSecrets
import com.dialbird.app.data.net.DialbirdIpUtils
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.data.net.urlEncodeFormUtf8
import kotlinx.atomicfu.atomic
import kotlinx.datetime.Clock
import kotlinx.datetime.FixedOffsetTimeZone
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.UtcOffset
import kotlinx.datetime.toLocalDateTime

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

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
expect open class StreamUrlResolverPlatformBase()

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
expect open class StreamUrlResolverBase() : StreamUrlResolverPlatformBase {
    internal fun resolveStalkerBlocking(
        secrets: SourceSecrets,
        userAgent: String,
        command: String,
        replay: Boolean,
    ): ResolvedPlaybackRequest
}

object StreamUrlResolver : StreamUrlResolverBase() {
    const val PLACEHOLDER_TOKEN = "{M3U_TOKEN}"
    const val PLACEHOLDER_XTREAM_USER = "{XU}"
    const val PLACEHOLDER_XTREAM_PASS = "{XP}"
    const val PLACEHOLDER_BASIC_AUTH = "{BASIC_AUTH}"
    const val DEFAULT_USER_AGENT = UserAgentPresets.DIALBIRD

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

    const val PREF_STRICT_HTTPS_CREDENTIALS = "strict_https_credentials"
    private val MAC_ADDR_RE = Regex("""^[0-9a-f]{2}(?::[0-9a-f]{2}){5}$""", RegexOption.IGNORE_CASE)
    fun isValidMacAddress(mac: String): Boolean = MAC_ADDR_RE.matches(mac)

    private val activeConfiguredSecretsRef = atomic<Set<String>>(emptySet())
    private val dispatcharrOriginsRef = atomic<Set<LanArtworkOriginPolicy.Pin>>(emptySet())
    private val httpsOnlyConfiguredSecretsRef = atomic<Set<String>>(emptySet())
    private val configuredSecretsInitialized = atomic(false)
    private val strictHttpsCredentialsRef = atomic(false)

    fun isStrictHttpsCredentialsEnabled(): Boolean = strictHttpsCredentialsRef.value

    fun setStrictHttpsCredentialsEnabled(enabled: Boolean) {
        strictHttpsCredentialsRef.value = enabled
    }

    fun hydrateStrictHttpsPref(prefs: PreferencesStore): Boolean {
        val enabled = runCatching {
            prefs.getBoolean(PREF_STRICT_HTTPS_CREDENTIALS, false)
        }.getOrDefault(false)
        strictHttpsCredentialsRef.value = enabled
        return enabled
    }

    private val QUERY_SECRET_RE = Regex(
        """([?&](?:token|apikey|api_key|pass|password|auth|key)=)([^&#]+)""",
        RegexOption.IGNORE_CASE,
    )
    private val QUERY_USER_RE = Regex("""([?&](?:username|user|u)=)([^&#]+)""", RegexOption.IGNORE_CASE)
    private val QUERY_PASS_RE = Regex("""([?&](?:password|pass|p)=)([^&#]+)""", RegexOption.IGNORE_CASE)
    private val QUERY_PARAM_PAIR_RE = Regex("""([?&])([^=&#]+)=([^&#]+)""")
    private val PIPE_HEADER_SPLIT_RE = Regex(
        """&(?=(?:user-agent|http-user-agent|referer|referrer|http-referrer|cookie|origin)=)""",
        RegexOption.IGNORE_CASE,
    )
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

    /**
     * Parses Kodi/IPTV pipe suffixes such as `http://host/live.ts|User-Agent=VLC&Referer=http://x`
     * into a clean URL and sanitized HTTP headers while preserving `+` and `Referer` query `&` params.
     */
    fun splitUrlAndPipeHeaders(rawUrl: String): ParsedStreamUrlAndHeaders {
        val trimmed = rawUrl.trim()
        val pipeIdx = trimmed.indexOf('|')
        if (pipeIdx <= 0) return ParsedStreamUrlAndHeaders(cleanUrl = trimmed)
        val clean = trimmed.substring(0, pipeIdx).trim()
        val suffix = trimmed.substring(pipeIdx + 1).trim()
        var ua = ""
        var ref = ""
        if (suffix.isNotEmpty()) {
            for (part in suffix.split(PIPE_HEADER_SPLIT_RE)) {
                val eq = part.indexOf('=')
                if (eq <= 0) continue
                val k = part.substring(0, eq).trim().lowercase()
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

        masked = QUERY_PARAM_PAIR_RE.replace(masked) { mr ->
            val sep = mr.groupValues[1]
            val key = mr.groupValues[2]
            val rawVal = mr.groupValues[3]
            val keyLow = key.lowercase()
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

        if (ctx.playlistToken.length >= 6 && PLACEHOLDER_TOKEN !in masked && PLACEHOLDER_XTREAM_PASS !in masked) {
            val schemeEnd = masked.indexOf("://")
            val pathStart = if (schemeEnd >= 0) masked.indexOf('/', schemeEnd + 3) else -1
            if (pathStart > 0) {
                val head = masked.substring(0, pathStart)
                var tail = masked.substring(pathStart)
                tail = tail.replace(ctx.playlistToken, PLACEHOLDER_TOKEN)
                val encTok = runCatching { urlEncodeFormUtf8(ctx.playlistToken) }.getOrDefault("")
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
            val enc = runCatching { urlEncodeFormUtf8(secret) }.getOrNull()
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
        val low = trimmed.lowercase()
        if (!low.startsWith("http://") && !low.startsWith("https://")) return false
        val authorityAndPath = trimmed.substringBefore('?').substringBefore('#')
        if ('\\' in authorityAndPath) return false
        val parsed = trimmed.toParsedHttpUrlOrNull() ?: return false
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
        var host = rawHost.trim().lowercase()
        while (host.endsWith('.')) host = host.dropLast(1)
        if (host.startsWith("[") && host.endsWith("]") && host.length > 2) {
            host = host.substring(1, host.length - 1)
        }
        val zoneIdx = host.indexOf('%')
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
        return false
    }

    /**
     * Strict public-Internet HTTP(S) check rejecting loopback/metadata AND private LAN, CGNAT,
     * ULA, single-label, and `.local`/`.lan`/`.internal`/`.home.arpa` hosts.
     */
    fun isPublicNonLanHttpUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (!isSafeHttpUrl(trimmed)) return false
        val parsed = trimmed.toParsedHttpUrlOrNull() ?: return false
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
            val parsed = raw.toParsedHttpUrlOrNull()
            parsed != null && isSafeHostString(parsed.host) && isPrivateLanHostString(parsed.host)
        }
    }

    fun isSourceConfiguredOnPrivateLan(sourceType: SourceType, secrets: SourceSecrets): Boolean =
        when (sourceType) {
            SourceType.HDHOMERUN -> secrets.hdhomerunHost.trim().isNotEmpty()
            SourceType.M3U_PLAYLIST -> {
                val raw = secrets.playlistUrl.trim()
                if (raw.startsWith("content://", ignoreCase = true)) {
                    true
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
        val low = trimmed.lowercase()
        if (!low.startsWith("http://") && !low.startsWith("https://")) return ""
        val authorityAndPath = trimmed.substringBefore('?').substringBefore('#')
        if ('\\' in authorityAndPath) return ""
        if (extractTokenFromUrl(trimmed).isNotEmpty() || BASIC_AUTH_IN_TEXT_RE.containsMatchIn(trimmed)) return ""
        val parsed = trimmed.toParsedHttpUrlOrNull() ?: return ""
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
        lanOrigin: LanArtworkOriginPolicy.Pin?,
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

    /** Origin pin of a configured HDHomeRun base ("host[:port][/path]") when it is a valid private-LAN base. */
    fun hdhomerunProxyOriginPin(rawBase: String): LanArtworkOriginPolicy.Pin? {
        if (rawBase.isBlank()) return null
        val base = LanHostAddressPolicy.hdhomerunNormalizeBase(rawBase)
        if (base.isEmpty() || !LanHostAddressPolicy.hdhomerunIsValidLanBase(base)) return null
        val parsed = "http://$base/".toParsedHttpUrlOrNull() ?: return null
        if (!isPrivateLanHostString(parsed.host)) return null
        return LanArtworkOriginPolicy.pinOf(parsed.host, parsed.port)
    }

    fun isConfiguredDispatcharrProxyUrl(url: ParsedHttpUrl): Boolean {
        val origins = dispatcharrOriginsRef.value
        if (origins.isEmpty()) return false
        val pin = LanArtworkOriginPolicy.pinOf(url.host, url.port)
        return pin in origins && DispatcharrUrls.isDispatcharrProxyStreamPath(url)
    }

    fun isSafeHostString(rawHost: String): Boolean {
        var host = rawHost.trim().lowercase()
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

        DialbirdIpUtils.parseFlexibleIpv4Literal(host)?.let { ipv4Bytes ->
            return !DialbirdIpUtils.isBlockedSpecialAddressBytes(ipv4Bytes)
        }
        if (':' in host) {
            val ipv6Bytes = DialbirdIpUtils.parseIpv6Literal(host) ?: return false
            return !DialbirdIpUtils.isBlockedSpecialAddressBytes(ipv6Bytes)
        }
        return true
    }

    fun hasPrivateHeaders(headers: Map<String, String>): Boolean =
        headers.keys.any { it.trim().lowercase() !in PUBLIC_HTTP_HEADERS }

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
            val parsed = rawUrl.trim().toParsedHttpUrlOrNull() ?: continue
            addIfSignificant(parsed.username)
            addIfSignificant(parsed.password)
            for (i in 0 until parsed.querySize) {
                val key = parsed.queryParameterName(i).lowercase()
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

    fun extractUrlSecrets(rawUrl: String): Set<String> {
        val out = LinkedHashSet<String>()
        fun addSig(v: String?) {
            val t = v?.trim().orEmpty()
            if (t.length >= 3) out.add(t)
        }
        val parsed = rawUrl.trim().toParsedHttpUrlOrNull() ?: return out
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
        activeConfiguredSecretsRef.value = combined
        httpsOnlyConfiguredSecretsRef.value = httpsSecrets
        LanArtworkOriginPolicy.updateFromSecrets(allSecrets)
        dispatcharrOriginsRef.value =
            LinkedHashSet<LanArtworkOriginPolicy.Pin>().apply {
                for (s in allSecrets) {
                    DispatcharrUrls.originPinOfBaseUrl(s.dispatcharrUrl)?.let { add(it) }
                    hdhomerunProxyOriginPin(s.hdhomerunHost)?.let { add(it) }
                }
            }
        configuredSecretsInitialized.value = true
    }

    fun resetConfiguredSecretsForTest() {
        activeConfiguredSecretsRef.value = emptySet()
        httpsOnlyConfiguredSecretsRef.value = emptySet()
        LanArtworkOriginPolicy.clear()
        dispatcharrOriginsRef.value = emptySet()
        configuredSecretsInitialized.value = false
        strictHttpsCredentialsRef.value = false
    }

    fun areConfiguredSecretsInitialized(): Boolean = configuredSecretsInitialized.value

    fun activeConfiguredSecrets(): Set<String> = activeConfiguredSecretsRef.value

    fun httpsOnlyConfiguredSecrets(): Set<String> = httpsOnlyConfiguredSecretsRef.value

    fun containsCredentialPlaceholder(raw: String): Boolean =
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
        enforceHttpsOnlySecrets: Boolean = strictHttpsCredentialsRef.value,
        hasPrivateHeaders: Boolean = false,
    ): Boolean {
        if (!isSafeHttpUrl(raw)) return false
        if (hasUnexpandedCredentialPlaceholder(raw)) return false
        val url = raw.toParsedHttpUrlOrNull() ?: return false
        if (url.isHttps) return true
        if (enforceHttpsOnlySecrets) {
            if (hasPrivateHeaders) return false
            val allKnown = if (httpsOnlySecrets.isNotEmpty()) {
                LinkedHashSet<String>(httpsOnlySecrets.size + activeConfiguredSecretsRef.value.size).apply {
                    addAll(httpsOnlySecrets)
                    addAll(activeConfiguredSecretsRef.value)
                }
            } else {
                activeConfiguredSecretsRef.value
            }
            if (requireInitializedSecrets && !configuredSecretsInitialized.value && allKnown.isEmpty()) {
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

    fun containsKnownSecret(url: ParsedHttpUrl, knownSecrets: Collection<String>): Boolean {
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
            val formEncoded = runCatching { urlEncodeFormUtf8(secret) }.getOrDefault(secret)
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
        val url = raw.toParsedHttpUrlOrNull() ?: return false
        if (url.isHttps) return false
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

    /** Allow plain HTTP only for public provider resources with no authentication material. */
    fun isCredentialSafeTransport(
        raw: String,
        credentialed: Boolean = false,
        knownSecrets: Collection<String> = emptyList(),
    ): Boolean {
        val url = raw.toParsedHttpUrlOrNull() ?: return false
        return isCredentialSafeTransportParsed(url, raw, credentialed, knownSecrets)
    }

    fun isCredentialSafeTransportParsed(
        url: ParsedHttpUrl,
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
        val exemptSegment = if (isConfiguredDispatcharrProxyUrl(url)) {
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
        knownSecrets: Collection<String> = activeConfiguredSecrets(),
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
        val target = targetUrl.toParsedHttpUrlOrNull() ?: return false
        val trustedUrls = listOfNotNull(
            secrets.playlistUrl.takeIf { it.isNotBlank() },
            secrets.epgUrl.takeIf { it.isNotBlank() },
            normalizeXtreamBaseUrl(secrets.xtreamBaseUrl).takeIf { it.isNotBlank() },
            normalizeXtreamBaseUrl(secrets.xtreamBackupBaseUrl).takeIf { it.isNotBlank() },
        ).mapNotNull { it.toParsedHttpUrlOrNull() }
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
            return DispatcharrConfig.fromSecrets(secrets)
                ?.let(DispatcharrUrls::epgUrl)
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
                    val u = urlEncodeFormUtf8(secrets.xtreamUsername)
                    val p = urlEncodeFormUtf8(secrets.xtreamPassword)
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
            return ResolvedPlaybackRequest(
                "stalker:${channel.channelId}",
                ua,
                resolvePortalLink = {
                    val command = StreamFieldCipher.open(channel.streamRef, secrets)
                    resolveStalkerBlocking(secrets, ua, command, replay = false)
                },
                allowPrivateLan = allowPrivateLan,
                resolvePortalLinkSuspend = {
                    val command = StreamFieldCipher.open(channel.streamRef, secrets)
                    StalkerPortal(secrets, ua).connectAsync().tuneAsync(command, replay = false)
                },
            )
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
            return ResolvedPlaybackRequest(
                "stalker:${replay.replayId}",
                ua,
                resolvePortalLink = {
                    resolveStalkerBlocking(secrets, ua, StreamFieldCipher.open(replay.streamRef, secrets), replay = true)
                },
                allowPrivateLan = allowPrivateLan,
                resolvePortalLinkSuspend = {
                    val command = StreamFieldCipher.open(replay.streamRef, secrets)
                    StalkerPortal(secrets, ua).connectAsync().tuneAsync(command, replay = true)
                },
            )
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
        nowEpochSec: Long = Clock.System.now().epochSeconds,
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
        val cType = channel.catchupType.trim().lowercase()
        val rawTemplate = StreamFieldCipher.open(channel.catchupSource, secrets).trim()
        val tz = resolveCatchupServerTimeZone(source?.serverTimezone)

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
                val pathOnlyLow = baseLiveUrl.substring(0, pathEnd).lowercase()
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

    fun resolveStreamRef(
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
        if (hasSecretPlaceholder &&
            !raw.trimStart().startsWith("https://", ignoreCase = true) &&
            !isSourceConfiguredOverHttp(secrets)
        ) {
            return raw
        }
        var out = raw
        val ctx = buildRedactionContext("", secrets)
        val parsedTargetHost = out.trim().toParsedHttpUrlOrNull()?.host?.lowercase()
        val playlistHost = secrets.playlistUrl.trim().toParsedHttpUrlOrNull()?.host?.lowercase()
        val xtreamHost = secrets.xtreamBaseUrl.trim().toParsedHttpUrlOrNull()?.host?.lowercase()
        val xtreamBackupHost = secrets.xtreamBackupBaseUrl.trim().toParsedHttpUrlOrNull()?.host?.lowercase()
        val epgHost = secrets.epgUrl.trim().toParsedHttpUrlOrNull()?.host?.lowercase()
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
        val parsed = shieldPlaceholders(baseLiveUrl).toParsedHttpUrlOrNull()
        val resolved = parsed?.resolve(shieldPlaceholders(relative))?.toString()
        return if (resolved != null) unshieldPlaceholders(resolved) else appendUrlSuffix(baseLiveUrl, relative)
    }

    private fun swapHostIfMatching(url: String, primaryBase: String, backupBase: String): String {
        val shielded = shieldPlaceholders(url)
        val u = shielded.toParsedHttpUrlOrNull() ?: return url
        val p = normalizeXtreamBaseUrl(primaryBase).toParsedHttpUrlOrNull() ?: return url
        val b = normalizeXtreamBaseUrl(backupBase).toParsedHttpUrlOrNull() ?: return url
        if (u.scheme != p.scheme || u.host != p.host || u.port != p.port) return url
        val swapped = u.newBuilder()
            .scheme(b.scheme)
            .host(b.host)
            .port(b.port)
            .build()
            .toString()
        return unshieldPlaceholders(swapped)
    }

    fun resolveCatchupServerTimeZone(rawTz: String?): TimeZone {
        val clean = rawTz?.trim().orEmpty()
        if (clean.isEmpty()) return TimeZone.UTC
        NUMERIC_TZ_RE.matchEntire(clean)?.let { m ->
            val sign = m.groupValues[1]
            val h = m.groupValues[2].toIntOrNull()?.coerceIn(0, 14) ?: 0
            val min = m.groupValues[3].toIntOrNull()?.coerceIn(0, 59) ?: 0
            val offsetStr = "$sign${h.toString().padStart(2, '0')}:${min.toString().padStart(2, '0')}"
            return FixedOffsetTimeZone(UtcOffset.parse(offsetStr))
        }
        return runCatching { TimeZone.of(clean) }.getOrElse { TimeZone.UTC }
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
        val dt = Instant.fromEpochSeconds(epochSec).toLocalDateTime(tz)
        val yyyy = dt.year.toString().padStart(4, '0')
        val mm = dt.monthNumber.toString().padStart(2, '0')
        val dd = dt.dayOfMonth.toString().padStart(2, '0')
        val hh = dt.hour.toString().padStart(2, '0')
        val min = dt.minute.toString().padStart(2, '0')
        val ss = dt.second.toString().padStart(2, '0')
        return when (pattern) {
            "yyyy" -> yyyy
            "MM" -> mm
            "dd" -> dd
            "HH" -> hh
            "mm" -> min
            "ss" -> ss
            "yyyy-MM-dd:HH-mm" -> "$yyyy-$mm-$dd:$hh-$min"
            else -> "$yyyy-$mm-$dd:$hh-$min"
        }
    }

    private fun urlEncodePreservingAt(raw: String): String {
        return runCatching {
            urlEncodeFormUtf8(raw)
                .replace("%40", "@")
                .replace("+", "%20")
        }.getOrDefault(raw)
    }
}
