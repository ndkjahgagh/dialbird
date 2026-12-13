package com.dialbird.app.data.config

import com.dialbird.app.data.BoundedLruCache
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.ingest.DispatcharrConfig
import com.dialbird.app.data.ingest.DispatcharrUrls
import com.dialbird.app.data.ingest.HttpRequestSpec
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.LanArtworkOriginPolicy
import com.dialbird.app.data.ingest.StalkerPortal
import com.dialbird.app.data.ingest.fromSecrets
import com.dialbird.app.data.net.DialbirdIpUtils
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.data.net.urlEncodeFormUtf8
import com.dialbird.app.player.DrmPlaybackConfig
import com.dialbird.app.player.DrmScheme
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.datetime.Clock
import kotlinx.datetime.FixedOffsetTimeZone
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.UtcOffset
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

data class UrlRedactionContext(
    val sourceId: String,
    val playlistToken: String = "",
    val xtreamUsername: String = "",
    val xtreamPassword: String = "",
    val encryptedOriginContexts: Map<Triple<String, String, Int>, UrlRedactionContext> = emptyMap(),
)

data class XtreamEditorEndpoints(
    val primaryBaseUrl: String,
    val backupBaseUrl: String,
    val fallbackBaseUrls: List<String>,
)

data class ParsedStreamUrlAndHeaders(
    val cleanUrl: String,
    val userAgent: String = "",
    val referer: String = "",
    val cookie: String = "",
    val extraHeaders: Map<String, String> = emptyMap(),
)

@Serializable
data class CatchupDiagnosticReport(
    val channelId: String,
    val hasCatchupFlag: Boolean,
    val catchupType: String,
    val catchupDays: Int,
    val templatePresent: Boolean,
    val resolvedSampleUrlRedacted: String = "",
    val urlConstructed: Boolean = false,
    val probeAttempted: Boolean = false,
    val probeReachable: Boolean = false,
    val httpStatusCode: Int? = null,
    val contentType: String? = null,
    val detail: String = "",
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
        "x-plex-token",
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
        """([?&](?:token|tok|access_token|auth_token|x-plex-token|x-emby-token|x-mediabrowser-token|x-auth-token|apikey|api_key|pass|password|auth|key|secret|jwt|session|session_id|sessionid|sid|sig|signature)=)([^&#\s]+)""",
        RegexOption.IGNORE_CASE,
    )
    private val HEADER_SECRET_RE = Regex(
        """((?:X-Plex-Token|X-Emby-Token|X-MediaBrowser-Token|X-Auth-Token|X-Api-Key|Api-Key)\s*[:=]\s*|Bearer\s+|Token=")([^\s",;]+)""",
        RegexOption.IGNORE_CASE,
    )
    private val QUERY_USER_RE = Regex("""([?&](?:username|user|u)=)([^&#]+)""", RegexOption.IGNORE_CASE)
    private val QUERY_PASS_RE = Regex("""([?&](?:password|pass|p)=)([^&#]+)""", RegexOption.IGNORE_CASE)
    private val QUERY_PARAM_PAIR_RE = Regex("""([?&])([^=&#]+)=([^&#]+)""")
    private val PIPE_HEADER_SPLIT_RE = Regex(
        """&(?=(?:user-agent|http-user-agent|referer|referrer|http-referrer|cookie|cookies|origin)=)""",
        RegexOption.IGNORE_CASE,
    )
    private val CATCHUP_PLACEHOLDER_RE = Regex(
        """\$?\{(utc|start|timestamp|utcend|end|lutc|now|offset|duration|duration_minutes|catchup-id)(?::([^}]+))?\}""",
        RegexOption.IGNORE_CASE,
    )
    private val HOUR_COLON_MIN_RE = Regex("""^([+-])?(\d{1,2}):(\d{2})$""")
    private val catchupMetaLock = SynchronizedObject()
    private val programmeCatchupIds = BoundedLruCache<String, String>(256, 10_000)
    private val channelTimeOffsets = BoundedLruCache<String, Pair<Int, Int>>(128, 8_192)
    private val BASIC_AUTH_PREFIX_RE = Regex("""^(https?://)([^/\s]+)@(.+)$""", RegexOption.IGNORE_CASE)
    private val BASIC_AUTH_IN_TEXT_RE = Regex("""(https?://)([^/@\s]+@)""", RegexOption.IGNORE_CASE)
    private val XTREAM_PREFIXED_PATH_RE = Regex(
        """^(https?://[^/]+(?:/[^/]+)*)/(live|movie|series|timeshift)/([^/]+)/([^/]+)/([A-Za-z0-9_.%:/-]+(?:\?[^#\s]*)?)$""",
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
     * Parses Kodi/IPTV pipe suffixes such as `http://host/live.ts|User-Agent=VLC&Referer=http://x&Cookie=sid=1`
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

    /** Parses a Kodi `tvg-shift` value (decimal hours like `1.5` or `-2` or `+01:30`) into clamped minutes. */
    fun parseTvgShiftMinutes(raw: String?): Int = parseHoursOffsetToMinutes(raw)

    /** Parses a Kodi `catchup-correction` value (decimal hours like `-1` or `+0.5` or `01:30`) into clamped minutes. */
    fun parseCatchupCorrectionMinutes(raw: String?): Int = parseHoursOffsetToMinutes(raw)

    private fun parseHoursOffsetToMinutes(raw: String?): Int {
        val clean = raw?.trim().orEmpty()
        if (clean.isEmpty()) return 0
        HOUR_COLON_MIN_RE.matchEntire(clean)?.let { m ->
            val sign = if (m.groupValues[1] == "-") -1 else 1
            val h = m.groupValues[2].toIntOrNull() ?: return 0
            val min = m.groupValues[3].toIntOrNull()?.coerceIn(0, 59) ?: 0
            return (sign * (h * 60 + min)).coerceIn(-1440, 1440)
        }
        val hours = clean.toDoubleOrNull() ?: return 0
        if (!hours.isFinite()) return 0
        return kotlin.math.round(hours * 60.0).toInt().coerceIn(-1440, 1440)
    }

    fun registerProgrammeCatchupId(
        sourceId: String,
        tvgIdLower: String,
        startEpochSec: Long,
        catchupId: String,
    ) {
        val cleanId = sanitizeHeaderValue(catchupId)
        val cleanTvg = tvgIdLower.trim().lowercase()
        if (cleanId.isEmpty() || cleanTvg.isEmpty() || startEpochSec <= 0L) return
        val key = "$sourceId|$cleanTvg|$startEpochSec"
        synchronized(catchupMetaLock) {
            programmeCatchupIds[key] = cleanId
        }
    }

    /** Published by the sync transaction owner only after Room has committed the corresponding feed. */
    internal fun publishProgrammeIds(sourceId: String, published: Map<Long, Map<String, String>>) {
        synchronized(catchupMetaLock) {
            for ((feedKey, ids) in published) {
                val prefix = "$feedKey|$sourceId|"
                programmeCatchupIds.keys.removeAll { it.startsWith(prefix) }
                for ((key, id) in ids) {
                    val clean = sanitizeHeaderValue(id)
                    if (clean.isNotEmpty()) programmeCatchupIds["$feedKey|$key"] = clean
                }
            }
        }
    }

    fun resolveProgrammeCatchupId(program: EpgProgramEntity): String? {
        val cleanTvg = program.tvgIdLower.trim().lowercase()
        if (cleanTvg.isEmpty()) return null
        val provStart = program.providerStartEpochSec()
        val dispStart = program.startEpochSec
        return synchronized(catchupMetaLock) {
            val prefix = if (program.feedKey == 0L) "" else "${program.feedKey}|"
            programmeCatchupIds["$prefix${program.sourceId}|$cleanTvg|$provStart"]
                ?: if (dispStart != provStart) programmeCatchupIds["$prefix${program.sourceId}|$cleanTvg|$dispStart"] else null
        }
    }

    fun clearProgrammeCatchupIds() {
        synchronized(catchupMetaLock) {
            programmeCatchupIds.clear()
        }
    }

    fun registerChannelTimeOffsets(
        channelId: String,
        tvgShiftMinutes: Int = 0,
        catchupCorrectionMinutes: Int = 0,
    ) {
        val cleanId = channelId.trim()
        if (cleanId.isEmpty()) return
        val shift = tvgShiftMinutes.coerceIn(-1440, 1440)
        val corr = catchupCorrectionMinutes.coerceIn(-1440, 1440)
        synchronized(catchupMetaLock) {
            if (shift == 0 && corr == 0) {
                channelTimeOffsets.remove(cleanId)
            } else {
                channelTimeOffsets[cleanId] = shift to corr
            }
        }
    }

    fun getChannelTvgShiftMinutes(channelId: String): Int = synchronized(catchupMetaLock) {
        channelTimeOffsets[channelId.trim()]?.first ?: 0
    }

    fun getChannelCatchupCorrectionMinutes(channelId: String): Int = synchronized(catchupMetaLock) {
        channelTimeOffsets[channelId.trim()]?.second ?: 0
    }

    fun buildRedactionContext(sourceId: String, secrets: SourceSecrets): UrlRedactionContext {
        val context = extractRedactionContext(sourceId, secrets)
        val origins = credentialOriginContexts(sourceId, secrets)
        return if (origins.isEmpty()) context else context.copy(encryptedOriginContexts = origins)
    }

    private fun credentialOrigin(rawUrl: String): Triple<String, String, Int>? {
        if ('\\' in rawUrl.substringBefore('?').substringBefore('#')) return null
        val url = shieldPlaceholders(rawUrl.trim()).toParsedHttpUrlOrNull() ?: return null
        return Triple(url.scheme, url.host.lowercase(), url.port)
    }

    private fun credentialOriginContexts(
        sourceId: String,
        secrets: SourceSecrets,
    ): Map<Triple<String, String, Int>, UrlRedactionContext> {
        val primary = extractRedactionContext(sourceId, secrets.copy(epgUrl = ""))
        val origins = mutableMapOf<Triple<String, String, Int>, UrlRedactionContext>()
        for (endpoint in listOf(secrets.playlistUrl, secrets.xtreamBaseUrl, secrets.xtreamBackupBaseUrl, secrets.dispatcharrUrl) + secrets.xtreamFallbackBaseUrls) {
            credentialOrigin(endpoint)?.let { origins[it] = primary }
        }
        credentialOrigin(secrets.epgUrl)?.let { epg ->
            origins[epg] = if (epg in origins) {
                extractRedactionContext(sourceId, secrets)
            } else {
                val epgHeader = if (origins.isEmpty()) secrets.exportHeaderValue else ""
                extractRedactionContext(sourceId, SourceSecrets(epgUrl = secrets.epgUrl, exportHeaderValue = epgHeader))
            }
        }
        return origins
    }

    private fun extractRedactionContext(sourceId: String, secrets: SourceSecrets): UrlRedactionContext {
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
    fun tokenizeUrlForStorage(rawUrl: String, context: UrlRedactionContext): String {
        var masked = rawUrl.trim()
        if (masked.isEmpty()) return ""
        // Preserve literal per-channel CDN grants inside the encrypted stream field. A foreign
        // reference containing only placeholders never acquires credentials on playback.
        val origin = if (context.encryptedOriginContexts.isEmpty()) null else credentialOrigin(masked)
        val ctx = if (origin == null) context else context.encryptedOriginContexts[origin] ?: return masked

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
                    keyLow in setOf("token", "x-plex-token", "x-emby-token", "apikey", "api_key", "pass", "password", "passkey", "pwd", "auth", "key", "tok", "access_token", "secret", "sid") &&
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
        val ctx = extractRedactionContext("", secrets)
        val candidates = LinkedHashSet<String>().apply {
            addAll(extractKnownSecrets(secrets))
            addAll(activeConfiguredSecretsRef.value)
            ctx.xtreamPassword.takeIf { it.length >= 2 }?.let(::add)
            ctx.xtreamUsername.takeIf { it.length >= 2 }?.let(::add)
            secrets.xtreamPassword.takeIf { it.length >= 2 }?.let(::add)
            secrets.xtreamUsername.takeIf { it.length >= 2 }?.let(::add)
            secrets.portalPassword.takeIf { it.length >= 2 }?.let(::add)
            secrets.portalUser.takeIf { it.length >= 2 }?.let(::add)
            secrets.portalMac.takeIf { it.length >= 6 }?.let(::add)
            secrets.exportHeaderValue.takeIf { it.length >= 3 }?.let(::add)
            ctx.playlistToken.takeIf { it.length >= 3 }?.let(::add)
        }.sortedByDescending { it.length }
        for (secret in candidates) {
            out = out.replace(secret, "***")
            val enc = runCatching { urlEncodeFormUtf8(secret) }.getOrNull()
            if (!enc.isNullOrBlank() && enc != secret) {
                out = out.replace(enc, "***")
            }
        }
        out = BASIC_AUTH_IN_TEXT_RE.replace(out) { mr -> "${mr.groupValues[1]}***@" }
        out = QUERY_SECRET_RE.replace(out) { mr -> "${mr.groupValues[1]}***" }
        out = HEADER_SECRET_RE.replace(out) { mr -> "${mr.groupValues[1]}***" }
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

    fun normalizeHost(raw: String): String {
        var host = raw.trim().lowercase()
        while (host.endsWith('.')) host = host.dropLast(1)
        if (host.startsWith("[") && host.endsWith("]") && host.length > 2) {
            host = host.substring(1, host.length - 1)
        }
        while (host.endsWith('.')) host = host.dropLast(1)
        return host
    }

    fun isLoopbackHttpUrl(parsed: ParsedHttpUrl): Boolean {
        val scheme = parsed.scheme.lowercase()
        if (scheme != "http" && scheme != "https") return false
        var host = normalizeHost(parsed.host)
        val zoneIdx = host.indexOf('%')
        if (zoneIdx >= 0 && ':' !in host.substring(0, zoneIdx)) return false
        if (zoneIdx >= 0) host = host.substring(0, zoneIdx)
        if (host.isEmpty()) return false
        if (host == "localhost" || host == "localhost.localdomain" || host.endsWith(".localhost")) return true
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

    /** Formats header pairs using libmpv's `%<byteLen>%<value>` list syntax so comma values never split. */
    fun formatMpvHttpHeaderFields(headers: List<Pair<String, String>>): String {
        if (headers.isEmpty()) return ""
        val encoded = ArrayList<String>(headers.size)
        for ((rawKey, rawValue) in headers) {
            val k = rawKey.trim()
            if (k.isEmpty() || !RFC7230_HEADER_NAME_RE.matches(k)) continue
            val v = sanitizeHeaderValue(rawValue)
            if (v.isEmpty()) continue
            val field = "$k: $v"
            val byteLen = field.encodeToByteArray().size
            encoded.add("%$byteLen%$field")
        }
        return encoded.joinToString(",")
    }

    /**
     * Returns true if [rawHost] refers to a private LAN, CGNAT, ULA, link-local/loopback,
     * single-label local hostname, or mDNS/local-domain suffix.
     */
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
        if (LocalPlaylistReference.isLocal(secrets.playlistUrl)) return true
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
                xtreamFallbackBaseUrls = emptyList(),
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
            SourceType.XTREAM -> {
                val cleanPrimary = normalizeXtreamBaseUrl(secrets.xtreamBaseUrl)
                val cleanBackup = normalizeXtreamBaseUrl(secrets.xtreamBackupBaseUrl)
                val cleanFallbacks = secrets.xtreamFallbackBaseUrls
                    .map { normalizeXtreamBaseUrl(it) }
                    .filter { it.isNotBlank() && it != cleanPrimary && it != cleanBackup }
                    .distinct()
                secrets.copy(
                    xtreamFallbackBaseUrls = cleanFallbacks,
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
            }
            SourceType.STALKER -> secrets.copy(
                playlistUrl = "",
                xtreamBaseUrl = "",
                xtreamBackupBaseUrl = "",
                xtreamFallbackBaseUrls = emptyList(),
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
                xtreamFallbackBaseUrls = emptyList(),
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

    fun isConfiguredDispatcharrOrigin(url: ParsedHttpUrl): Boolean {
        val origins = dispatcharrOriginsRef.value
        if (origins.isEmpty()) return false
        return LanArtworkOriginPolicy.pinOf(url.host, url.port) in origins
    }

    fun isConfiguredDispatcharrProxyUrl(url: ParsedHttpUrl): Boolean {
        val origins = dispatcharrOriginsRef.value
        if (origins.isEmpty()) return false
        val pin = LanArtworkOriginPolicy.pinOf(url.host, url.port)
        return pin in origins && DispatcharrUrls.isDispatcharrProxyStreamPath(url)
    }

    fun isSafeHostString(rawHost: String): Boolean {
        var host = normalizeHost(rawHost)
        val zoneIdx = host.indexOf('%')
        if (zoneIdx >= 0 && ':' !in host.substring(0, zoneIdx)) return false
        if (zoneIdx >= 0) host = host.substring(0, zoneIdx)
        if (host.isEmpty()) return false
        if (host == "localhost" || host == "localhost.localdomain" || host.endsWith(".localhost") ||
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
        LanHostAddressPolicy.parsePlexDirectIpBytes(host)?.let { plexIp ->
            if (DialbirdIpUtils.isBlockedSpecialAddressBytes(plexIp)) return false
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
        for (rawUrl in listOf(secrets.playlistUrl, secrets.epgUrl) + secrets.xtreamFallbackBaseUrls) {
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
        return (listOf(secrets.xtreamBackupBaseUrl, secrets.epgUrl) + secrets.xtreamFallbackBaseUrls)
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
        plexConfig: PlexConfig? = null,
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
        plexConfig?.let { plex ->
            val plexTokens = buildList {
                add(plex.accountToken)
                add(plex.serverAccessToken)
                addAll(plex.homeUserTokens.values)
                add(plex.smbPassword)
            }.map { it.trim() }.filter { it.length >= 3 }
            combined.addAll(plexTokens)
            val onlyCleartextLan = plex.lanBaseUrls.isNotEmpty() &&
                plex.lanBaseUrls.all { it.trim().startsWith("http://", ignoreCase = true) } &&
                plex.tailscaleBaseUrls.isEmpty() &&
                plex.wanBaseUrls.isEmpty()
            if (!onlyCleartextLan || isStrictHttpsCredentialsEnabled()) {
                primaryHttpsSecrets.addAll(plexTokens)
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
        if (plexConfig != null) {
            LanArtworkOriginPolicy.updateFromPlexConfig(plexConfig)
        }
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
        synchronized(catchupMetaLock) {
            programmeCatchupIds.clear()
            channelTimeOffsets.clear()
        }
    }

    fun areConfiguredSecretsInitialized(): Boolean = configuredSecretsInitialized.value

    fun activeConfiguredSecrets(): Set<String> = activeConfiguredSecretsRef.value

    fun httpsOnlyConfiguredSecrets(): Set<String> = httpsOnlyConfiguredSecretsRef.value

    fun containsCredentialPlaceholder(raw: String): Boolean =
        hasUnexpandedCredentialPlaceholder(raw)

    fun hasUnexpandablePlaceholder(raw: String, secrets: SourceSecrets): Boolean =
        containsCredentialPlaceholder(raw) && hasUnexpandedCredentialPlaceholder(expandTokens(raw, secrets))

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
                if (!isCredentialSafeTransport(raw, credentialed = true, knownSecrets = emptySet())) {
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
        val trustedUrls = (listOfNotNull(
            secrets.playlistUrl.takeIf { it.isNotBlank() },
            secrets.epgUrl.takeIf { it.isNotBlank() },
            normalizeXtreamBaseUrl(secrets.xtreamBaseUrl).takeIf { it.isNotBlank() },
            normalizeXtreamBaseUrl(secrets.xtreamBackupBaseUrl).takeIf { it.isNotBlank() },
        ) + secrets.xtreamFallbackBaseUrls.mapNotNull {
            normalizeXtreamBaseUrl(it).takeIf { clean -> clean.isNotBlank() }
        }).mapNotNull { it.toParsedHttpUrlOrNull() }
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

    private val XTREAM_EDITOR_FALLBACK_SPLIT_RE =
        Regex("""\s+|[,;]+(?=\s*[a-z][a-z0-9+.-]*://)""", RegexOption.IGNORE_CASE)

    // Split explicitly edited text on whitespace or delimiters preceding another URL scheme.
    // Commas and semicolons inside a provider's base path remain part of that URL, while
    // leading/trailing delimiter characters on mirror entries are stripped cleanly.
    fun parseXtreamEditorFallbackUrls(text: String): List<String> {
        val trimmed = text.trim { it.isWhitespace() || it == ',' || it == ';' }
        if (trimmed.isEmpty()) return emptyList()
        return trimmed.split(XTREAM_EDITOR_FALLBACK_SPLIT_RE)
            .mapNotNull { token ->
                token.trim { it.isWhitespace() || it == ',' || it == ';' }
                    .takeIf { it.isNotEmpty() }
            }
    }

    fun resolveXtreamEditorEndpoints(
        previous: SourceSecrets?,
        primaryUrl: String,
        username: String,
        password: String,
        backupUrl: String,
        fallbackUrls: List<String>,
    ): XtreamEditorEndpoints {
        val primary = normalizeXtreamBaseUrl(primaryUrl)
        val retiredHosts = if (previous != null &&
            (normalizeXtreamBaseUrl(previous.xtreamBaseUrl) != primary ||
                previous.xtreamUsername != username || previous.xtreamPassword != password)
        ) {
            resolveXtreamBaseCandidates(previous)
                .mapNotNull { it.toParsedHttpUrlOrNull()?.host?.let(::normalizeHost) }
                .toSet()
        } else {
            emptySet()
        }
        fun cleanMirror(raw: String): String? {
            val url = normalizeXtreamBaseUrl(raw)
            val host = url.toParsedHttpUrlOrNull()?.host?.let(::normalizeHost) ?: return null
            return url.takeIf { it != primary && host !in retiredHosts && isSafeHttpUrl(it) }
        }
        val backup = cleanMirror(backupUrl).orEmpty()
        val fallbacks = fallbackUrls.mapNotNull(::cleanMirror).filter { it != backup }.distinct()
        return XtreamEditorEndpoints(primary, backup, fallbacks)
    }

    fun resolveXtreamBaseCandidates(secrets: SourceSecrets): List<String> {
        val candidates = ArrayList<String>(4)
        fun addIfPresent(raw: String) {
            val clean = normalizeXtreamBaseUrl(raw)
            if (clean.isNotEmpty() && clean !in candidates) {
                candidates.add(clean)
            }
        }
        addIfPresent(secrets.xtreamBaseUrl)
        addIfPresent(secrets.xtreamBackupBaseUrl)
        for (fallback in secrets.xtreamFallbackBaseUrls) {
            addIfPresent(fallback)
        }
        return candidates
    }

    fun resolveXtreamApiUrl(secrets: SourceSecrets, useBackupDns: Boolean = false): String =
        resolveXtreamApiUrlAtDnsIndex(secrets, backupDnsIndex = if (useBackupDns) 1 else 0)

    fun resolveXtreamApiUrlAtDnsIndex(secrets: SourceSecrets, backupDnsIndex: Int = 0): String {
        val base = resolveEffectiveXtreamBaseAtDnsIndex(secrets, backupDnsIndex)
        return "$base/player_api.php"
    }

    fun resolveEffectiveXtreamBase(secrets: SourceSecrets, useBackupDns: Boolean = false): String =
        resolveEffectiveXtreamBaseAtDnsIndex(secrets, backupDnsIndex = if (useBackupDns) 1 else 0)

    fun resolveEffectiveXtreamBaseAtDnsIndex(secrets: SourceSecrets, backupDnsIndex: Int = 0): String {
        if (backupDnsIndex <= 0) {
            return normalizeXtreamBaseUrl(secrets.xtreamBaseUrl)
        }
        val candidates = resolveXtreamBaseCandidates(secrets)
        return candidates.getOrNull(backupDnsIndex) ?: normalizeXtreamBaseUrl(secrets.xtreamBaseUrl)
    }

    fun resolveEffectiveEpgUrl(
        source: PlaylistSourceEntity,
        secrets: SourceSecrets,
        useBackupDns: Boolean = false,
    ): String = resolveEffectiveEpgUrlAtDnsIndex(source, secrets, backupDnsIndex = if (useBackupDns) 1 else 0)

    fun resolveEffectiveEpgUrlAtDnsIndex(
        source: PlaylistSourceEntity,
        secrets: SourceSecrets,
        backupDnsIndex: Int = 0,
    ): String {
        if (SourceType.fromString(source.sourceType) == SourceType.DISPATCHARR) {
            return DispatcharrConfig.fromSecrets(secrets)
                ?.let(DispatcharrUrls::epgUrl)
                .orEmpty()
        }
        val explicit = secrets.epgUrl.trim()
        if (explicit.isNotEmpty()) {
            return swapHostForDnsIndex(explicit, secrets, backupDnsIndex)
        }
        return when (SourceType.fromString(source.sourceType)) {
            SourceType.XTREAM -> {
                val base = resolveEffectiveXtreamBaseAtDnsIndex(secrets, backupDnsIndex)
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
    ): List<String> = resolveAllEffectiveEpgUrlsAtDnsIndex(
        source = source,
        secrets = secrets,
        discoveredThisSync = discoveredThisSync,
        backupDnsIndex = if (useBackupDns) 1 else 0,
    )

    fun resolveAllEffectiveEpgUrlsAtDnsIndex(
        source: PlaylistSourceEntity,
        secrets: SourceSecrets,
        discoveredThisSync: List<String> = emptyList(),
        backupDnsIndex: Int = 0,
    ): List<String> {
        if (SourceType.fromString(source.sourceType) == SourceType.DISPATCHARR) {
            val dspUrl = resolveEffectiveEpgUrlAtDnsIndex(source, secrets, backupDnsIndex)
            return if (isSafeHttpUrl(dspUrl)) listOf(dspUrl) else emptyList()
        }
        val explicit = secrets.epgUrl.trim()
        if (explicit.isNotEmpty()) {
            val url = resolveEffectiveEpgUrlAtDnsIndex(source, secrets, backupDnsIndex)
            return if (isSafeHttpUrl(url)) listOf(url) else emptyList()
        }
        val parsedType = SourceType.fromString(source.sourceType)
        if (parsedType == SourceType.XTREAM) {
            val xtUrl = resolveEffectiveEpgUrlAtDnsIndex(source, secrets, backupDnsIndex)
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
    ): ResolvedPlaybackRequest = resolveLivePlaybackAtDnsIndex(
        channel = channel,
        source = source,
        secrets = secrets,
        globalDefaultUserAgent = globalDefaultUserAgent,
        backupDnsIndex = if (useBackupDns) 1 else 0,
    )

    fun resolveLivePlaybackAtDnsIndex(
        channel: ChannelEntity,
        source: PlaylistSourceEntity?,
        secrets: SourceSecrets,
        globalDefaultUserAgent: String = DEFAULT_USER_AGENT,
        backupDnsIndex: Int = 0,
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
        val url = resolveStreamRefAtDnsIndex(channel.streamRef, secrets, backupDnsIndex)
        val headers = LinkedHashMap<String, String>()
        val ref = sanitizeHeaderValue(StreamFieldCipher.open(channel.streamReferer, secrets))
        if (ref.isNotEmpty()) {
            headers["Referer"] = ref
        }
        headers.putAll(resolveStoredChannelHeaders(channel, secrets))
        headers.putAll(safeCustomHeadersForUrl(url, secrets))
        val drmConfig = resolveDrmConfig(channel, secrets, allowPrivateLan)
        return ResolvedPlaybackRequest(
            url = url,
            userAgent = ua,
            headers = headers,
            allowPrivateLan = allowPrivateLan,
            drmConfig = drmConfig,
        )
    }

    /**
     * Opens and decodes the per-entry playlist headers (`Cookie`, `Origin`) persisted for [channel]
     * during M3U sync. Unreadable blobs (rotated key, legacy rows) yield no headers instead of failing playback.
     *
     * When [entryStreamUrl] (the entry's own stream URL) and [targetUrl] (the URL actually opened, e.g. a
     * catch-up archive) are given, the `Cookie` is kept only if both share scheme+host+port (see
     * [scopeEntryHeadersToOrigin]).
     */
    fun resolveStoredChannelHeaders(
        channel: ChannelEntity,
        secrets: SourceSecrets,
        entryStreamUrl: String? = null,
        targetUrl: String? = null,
    ): Map<String, String> {
        if (channel.streamHeadersRef.isBlank()) return emptyMap()
        val opened = runCatching { StreamFieldCipher.open(channel.streamHeadersRef, secrets) }.getOrNull()
            ?: return emptyMap()
        val decoded = StoredStreamHeaders.decode(opened)
        if (entryStreamUrl == null || targetUrl == null) return decoded
        return scopeEntryHeadersToOrigin(decoded, entryStreamUrl, targetUrl)
    }

    /**
     * A playlist entry's `Cookie` is a session credential for the entry's own stream origin: it is dropped when
     * [targetUrl] (catch-up `catchup-source` template, mirror, ...) is on another scheme+host+port than
     * [entryStreamUrl]. `Origin` is not a credential and is kept.
     */
    fun scopeEntryHeadersToOrigin(
        headers: Map<String, String>,
        entryStreamUrl: String,
        targetUrl: String,
    ): Map<String, String> {
        if (headers.keys.none { it.equals("Cookie", ignoreCase = true) }) return headers
        val entry = entryStreamUrl.trim().toParsedHttpUrlOrNull()
        val target = targetUrl.trim().toParsedHttpUrlOrNull()
        val sameOrigin = entry != null && target != null &&
            entry.scheme.equals(target.scheme, ignoreCase = true) &&
            entry.host.equals(target.host, ignoreCase = true) &&
            entry.port == target.port
        return if (sameOrigin) headers else headers.filterKeys { !it.equals("Cookie", ignoreCase = true) }
    }

    /** Effective catch-up correction: explicit override, else the playlist-persisted value, else the runtime registry. */
    fun effectiveCatchupCorrectionMinutes(channel: ChannelEntity, explicit: Int?): Int =
        explicit
            ?: channel.catchupCorrectionMinutes.takeIf { it != 0 }?.coerceIn(-1440, 1440)
            ?: getChannelCatchupCorrectionMinutes(channel.channelId)

    fun resolveDrmConfig(
        channel: ChannelEntity,
        secrets: SourceSecrets,
        allowPrivateLan: Boolean,
    ): DrmPlaybackConfig? {
        val scheme = when (channel.drmScheme.trim().uppercase()) {
            "WIDEVINE" -> DrmScheme.WIDEVINE
            "CLEARKEY" -> DrmScheme.CLEARKEY
            else -> DrmScheme.NONE
        }
        if (scheme == DrmScheme.NONE || channel.drmLicenseRef.isBlank()) return null
        val rawLicense = runCatching { StreamFieldCipher.open(channel.drmLicenseRef, secrets).trim() }
            .getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?: return null

        if (rawLicense.startsWith("http://", ignoreCase = true) || rawLicense.startsWith("https://", ignoreCase = true)) {
            val pipeIdx = rawLicense.indexOf('|')
            val urlPart = if (pipeIdx > 0) rawLicense.substring(0, pipeIdx).trim() else rawLicense
            val expandedUrl = expandTokens(urlPart, secrets)
            val parsed = expandedUrl.toParsedHttpUrlOrNull() ?: return null
            if (!isSafeHostString(parsed.host) || containsCredentialPlaceholder(expandedUrl)) return null
            val isLan = isPrivateLanHostString(parsed.host)
            if (!parsed.isHttps && (!allowPrivateLan || !isLan || isStrictHttpsCredentialsEnabled())) {
                return null
            }
            val drmHeaders = LinkedHashMap<String, String>()
            if (pipeIdx > 0) {
                val suffix = rawLicense.substring(pipeIdx + 1).trim()
                if (suffix.isNotEmpty()) {
                    for (part in suffix.split('&')) {
                        val eq = part.indexOf('=')
                        if (eq <= 0) continue
                        val k = part.substring(0, eq).trim()
                        val v = sanitizeHeaderValue(decodePercentPreservingPlus(part.substring(eq + 1).trim()))
                        if (isValidCustomHeaderName(k) && v.isNotEmpty()) {
                            drmHeaders[k] = v
                        }
                    }
                }
            }
            return DrmPlaybackConfig(
                scheme = scheme,
                licenseUrl = expandedUrl,
                headers = drmHeaders,
            )
        }

        if (scheme != DrmScheme.CLEARKEY) return null
        val pairs = parseClearKeyMap(rawLicense)
        if (pairs.isEmpty()) return null
        return DrmPlaybackConfig(
            scheme = DrmScheme.CLEARKEY,
            clearKeyPairs = pairs,
        )
    }

    private fun parseClearKeyMap(rawLicense: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val trimmed = rawLicense.trim()
        if (trimmed.startsWith("{")) {
            val root = runCatching { Json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
            val keys = root?.get("keys") as? JsonArray
            if (keys != null) {
                for (el in keys) {
                    val obj = el as? JsonObject ?: continue
                    val kid = (obj["kid"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    val key = (obj["k"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    if (kid.isNotEmpty() && key.isNotEmpty()) {
                        out[kid] = key
                    }
                }
            }
            return out
        }
        for (entry in trimmed.split(',', ';', ' ', '\t')) {
            val clean = entry.trim()
            if (clean.isEmpty()) continue
            val colon = clean.indexOf(':')
            if (colon <= 0 || colon >= clean.length - 1) continue
            val kid = clean.substring(0, colon).trim().replace("-", "")
            val key = clean.substring(colon + 1).trim().replace("-", "")
            if (isHexOrKeyToken(kid) && isHexOrKeyToken(key)) {
                out[kid.lowercase()] = key.lowercase()
            }
        }
        return out
    }

    private fun isHexOrKeyToken(token: String): Boolean =
        token.length >= 16 && token.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == '_' || it == '-' }

    fun resolveSportsReplayPlayback(
        replay: SportsReplayEntity,
        source: PlaylistSourceEntity?,
        secrets: SourceSecrets,
        globalDefaultUserAgent: String = DEFAULT_USER_AGENT,
        useBackupDns: Boolean = false,
    ): ResolvedPlaybackRequest = resolveSportsReplayPlaybackAtDnsIndex(
        replay = replay,
        source = source,
        secrets = secrets,
        globalDefaultUserAgent = globalDefaultUserAgent,
        backupDnsIndex = if (useBackupDns) 1 else 0,
    )

    fun resolveSportsReplayPlaybackAtDnsIndex(
        replay: SportsReplayEntity,
        source: PlaylistSourceEntity?,
        secrets: SourceSecrets,
        globalDefaultUserAgent: String = DEFAULT_USER_AGENT,
        backupDnsIndex: Int = 0,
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
        val url = resolveStreamRefAtDnsIndex(replay.streamRef, secrets, backupDnsIndex)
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
        catchupId: String = "",
        catchupCorrectionMinutes: Int? = null,
    ): ResolvedPlaybackRequest? = resolveCatchupPlaybackAtDnsIndex(
        channel = channel,
        program = program,
        source = source,
        secrets = secrets,
        globalDefaultUserAgent = globalDefaultUserAgent,
        nowEpochSec = nowEpochSec,
        backupDnsIndex = if (useBackupDns) 1 else 0,
        catchupOffsetMinutes = catchupOffsetMinutes,
        catchupId = catchupId,
        catchupCorrectionMinutes = catchupCorrectionMinutes,
    )

    fun resolveCatchupPlaybackAtDnsIndex(
        channel: ChannelEntity,
        program: EpgProgramEntity,
        source: PlaylistSourceEntity?,
        secrets: SourceSecrets,
        globalDefaultUserAgent: String = DEFAULT_USER_AGENT,
        nowEpochSec: Long = Clock.System.now().epochSeconds,
        backupDnsIndex: Int = 0,
        catchupOffsetMinutes: Int = 0,
        catchupId: String = "",
        catchupCorrectionMinutes: Int? = null,
    ): ResolvedPlaybackRequest? {
        if (!isCatchupAvailable(channel, program, nowEpochSec)) return null
        val effectiveCorrectionMin = effectiveCatchupCorrectionMinutes(channel, catchupCorrectionMinutes)
        val totalShiftMin = (catchupOffsetMinutes + effectiveCorrectionMin).coerceIn(-1440, 1440)
        val archiveShiftSec = totalShiftMin.toLong() * 60L
        val startSec = (program.providerStartEpochSec() + archiveShiftSec).coerceAtLeast(0L)
        val rawEndSec = (program.providerEndEpochSec() + archiveShiftSec).coerceAtLeast(startSec + 60L)
        val endSec = if (startSec < nowEpochSec && rawEndSec > nowEpochSec) nowEpochSec else rawEndSec
        val durationSec = (endSec - startSec).coerceAtLeast(60L)
        val durationMin = ((durationSec + 59L) / 60L).coerceAtLeast(1L)
        val effectiveCatchupId = sanitizeHeaderValue(catchupId).ifEmpty { resolveProgrammeCatchupId(program).orEmpty() }
        return buildCatchupPlaybackRequest(
            channel = channel,
            source = source,
            secrets = secrets,
            startSec = startSec,
            endSec = endSec,
            durationSec = durationSec,
            durationMin = durationMin,
            nowEpochSec = nowEpochSec,
            globalDefaultUserAgent = globalDefaultUserAgent,
            backupDnsIndex = backupDnsIndex,
            catchupId = effectiveCatchupId,
        )?.takeIf { request ->
            !containsCredentialPlaceholder(request.url) &&
                (if (request.allowPrivateLan) isSafeHttpUrl(request.url) else isPublicNonLanHttpUrl(request.url))
        }
    }

    /**
     * Builds an EPG-less ("Go Back To...") catch-up playback request for [channel] starting at [startEpochSec],
     * clamping the window inside [ChannelEntity.catchupDays] and enforcing URL safety.
     */
    fun resolveManualArchivePlayback(
        channel: ChannelEntity,
        source: PlaylistSourceEntity?,
        secrets: SourceSecrets,
        startEpochSec: Long,
        durationMinutes: Int = 120,
        globalDefaultUserAgent: String = DEFAULT_USER_AGENT,
        nowEpochSec: Long = Clock.System.now().epochSeconds,
        useBackupDns: Boolean = false,
        catchupOffsetMinutes: Int = 0,
        catchupId: String = "",
        catchupCorrectionMinutes: Int? = null,
    ): ResolvedPlaybackRequest? = resolveManualArchivePlaybackAtDnsIndex(
        channel = channel,
        source = source,
        secrets = secrets,
        startEpochSec = startEpochSec,
        durationMinutes = durationMinutes,
        globalDefaultUserAgent = globalDefaultUserAgent,
        nowEpochSec = nowEpochSec,
        backupDnsIndex = if (useBackupDns) 1 else 0,
        catchupOffsetMinutes = catchupOffsetMinutes,
        catchupId = catchupId,
        catchupCorrectionMinutes = catchupCorrectionMinutes,
    )

    fun resolveManualArchivePlaybackAtDnsIndex(
        channel: ChannelEntity,
        source: PlaylistSourceEntity?,
        secrets: SourceSecrets,
        startEpochSec: Long,
        durationMinutes: Int = 120,
        globalDefaultUserAgent: String = DEFAULT_USER_AGENT,
        nowEpochSec: Long = Clock.System.now().epochSeconds,
        backupDnsIndex: Int = 0,
        catchupOffsetMinutes: Int = 0,
        catchupId: String = "",
        catchupCorrectionMinutes: Int? = null,
    ): ResolvedPlaybackRequest? {
        if (!channel.hasCatchup || nowEpochSec <= 60L) return null
        if (source?.sourceType == SourceType.STALKER.name && channel.catchupSource.isBlank()) return null

        val maxLookbackSec = if (channel.catchupDays > 0) {
            channel.catchupDays.toLong() * 86_400L
        } else {
            30L * 86_400L
        }
        val minStartSec = (nowEpochSec - maxLookbackSec).coerceAtLeast(1L)
        val maxStartSec = (nowEpochSec - 60L).coerceAtLeast(minStartSec)
        val clampedBaseStart = startEpochSec.coerceIn(minStartSec, maxStartSec)
        val effectiveCorrectionMin = effectiveCatchupCorrectionMinutes(channel, catchupCorrectionMinutes)
        val totalShiftMin = (catchupOffsetMinutes + effectiveCorrectionMin).coerceIn(-1440, 1440)
        val archiveShiftSec = totalShiftMin.toLong() * 60L
        val startSec = (clampedBaseStart + archiveShiftSec).coerceIn(1L, maxStartSec)
        val clampedDurationMin = durationMinutes.coerceIn(1, 720)
        val rawEndSec = startSec + clampedDurationMin.toLong() * 60L
        val endSec = minOf(rawEndSec, nowEpochSec).coerceAtLeast(startSec + 60L)
        val durationSec = (endSec - startSec).coerceAtLeast(60L)
        val durationMin = ((durationSec + 59L) / 60L).coerceAtLeast(1L)

        val request = buildCatchupPlaybackRequest(
            channel = channel,
            source = source,
            secrets = secrets,
            startSec = startSec,
            endSec = endSec,
            durationSec = durationSec,
            durationMin = durationMin,
            nowEpochSec = nowEpochSec,
            globalDefaultUserAgent = globalDefaultUserAgent,
            backupDnsIndex = backupDnsIndex,
            catchupId = sanitizeHeaderValue(catchupId),
        )
        if (containsCredentialPlaceholder(request.url)) return null
        val urlSafe = if (request.allowPrivateLan) {
            isSafeHttpUrl(request.url)
        } else {
            isPublicNonLanHttpUrl(request.url)
        }
        return if (urlSafe) request else null
    }

    suspend fun inspectCatchupReadiness(
        channel: ChannelEntity,
        source: PlaylistSourceEntity?,
        secrets: SourceSecrets,
        httpClient: IptvHttpClient,
        globalDefaultUserAgent: String = DEFAULT_USER_AGENT,
        nowEpochSec: Long = Clock.System.now().epochSeconds,
    ): CatchupDiagnosticReport {
        val templatePresent = channel.catchupSource.isNotBlank()
        if (!channel.hasCatchup) {
            return CatchupDiagnosticReport(
                channelId = channel.channelId,
                hasCatchupFlag = false,
                catchupType = channel.catchupType,
                catchupDays = channel.catchupDays,
                templatePresent = templatePresent,
                detail = "Channel does not advertise catch-up support",
            )
        }
        val sampleStartSec = (nowEpochSec - 3600L).coerceAtLeast(1L)
        val sampleReq = resolveManualArchivePlayback(
            channel = channel,
            source = source,
            secrets = secrets,
            startEpochSec = sampleStartSec,
            durationMinutes = 30,
            globalDefaultUserAgent = globalDefaultUserAgent,
            nowEpochSec = nowEpochSec,
        ) ?: return CatchupDiagnosticReport(
            channelId = channel.channelId,
            hasCatchupFlag = true,
            catchupType = channel.catchupType,
            catchupDays = channel.catchupDays,
            templatePresent = templatePresent,
            urlConstructed = false,
            detail = "Unable to construct a safe catch-up archive URL",
        )

        val redactedUrl = redactArchiveSampleUrl(sampleReq.url, source?.id.orEmpty(), secrets)
        return try {
            var resp = httpClient.executeRawAsync(
                HttpRequestSpec(
                    url = sampleReq.url,
                    method = "HEAD",
                    headers = sampleReq.headers,
                    userAgent = sampleReq.userAgent,
                    allowPrivateLan = sampleReq.allowPrivateLan,
                    connectTimeoutMs = 6_000L,
                    readTimeoutMs = 8_000L,
                    callTimeoutMs = 10_000L,
                    maxResponseBytes = 64L * 1024L,
                    registerWithSyncRequests = false,
                ),
            )
            if (resp.code == 405 || resp.code == 501) {
                resp = httpClient.executeRawAsync(
                    HttpRequestSpec(
                        url = sampleReq.url,
                        method = "GET",
                        headers = sampleReq.headers + ("Range" to "bytes=0-0"),
                        userAgent = sampleReq.userAgent,
                        allowPrivateLan = sampleReq.allowPrivateLan,
                        connectTimeoutMs = 6_000L,
                        readTimeoutMs = 8_000L,
                        callTimeoutMs = 10_000L,
                        maxResponseBytes = 64L * 1024L,
                        registerWithSyncRequests = false,
                    ),
                )
            }
            val reachable = resp.code in 200..299 || resp.code == 206
            CatchupDiagnosticReport(
                channelId = channel.channelId,
                hasCatchupFlag = true,
                catchupType = channel.catchupType,
                catchupDays = channel.catchupDays,
                templatePresent = templatePresent,
                resolvedSampleUrlRedacted = redactedUrl,
                urlConstructed = true,
                probeAttempted = true,
                probeReachable = reachable,
                httpStatusCode = resp.code,
                contentType = resp.contentType,
                detail = if (reachable) "Archive endpoint reachable (HTTP ${resp.code})" else "Archive probe returned HTTP ${resp.code}",
            )
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            val safeErr = redactSecretsForLog(t.message ?: t::class.simpleName.orEmpty(), secrets)
            CatchupDiagnosticReport(
                channelId = channel.channelId,
                hasCatchupFlag = true,
                catchupType = channel.catchupType,
                catchupDays = channel.catchupDays,
                templatePresent = templatePresent,
                resolvedSampleUrlRedacted = redactedUrl,
                urlConstructed = true,
                probeAttempted = true,
                probeReachable = false,
                detail = safeErr.ifBlank { "Archive probe failed" },
            )
        }
    }

    private fun redactArchiveSampleUrl(
        rawUrl: String,
        sourceId: String,
        secrets: SourceSecrets,
    ): String {
        var out = tokenizeUrlForStorage(rawUrl, extractRedactionContext(sourceId, secrets))
        out = out
            .replace(PLACEHOLDER_TOKEN, "***")
            .replace(PLACEHOLDER_XTREAM_USER, "***")
            .replace(PLACEHOLDER_XTREAM_PASS, "***")
            .replace(PLACEHOLDER_BASIC_AUTH, "***:***")
        parseXtreamPath(out)?.let { parts ->
            val kind = parts.kind.takeIf { it.isNotEmpty() }?.let { "$it/" }.orEmpty()
            out = "${parts.base}/$kind***/***/${parts.tail}"
        }
        return redactSecretsForLog(out, secrets)
    }

    private fun buildCatchupPlaybackRequest(
        channel: ChannelEntity,
        source: PlaylistSourceEntity?,
        secrets: SourceSecrets,
        startSec: Long,
        endSec: Long,
        durationSec: Long,
        durationMin: Long,
        nowEpochSec: Long,
        globalDefaultUserAgent: String,
        backupDnsIndex: Int,
        catchupId: String = "",
    ): ResolvedPlaybackRequest {

        val baseLiveUrl = resolveStreamRefAtDnsIndex(channel.streamRef, secrets, backupDnsIndex = backupDnsIndex)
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
                val expandedTime = applyCatchupTemplate(
                    template = rawTemplate,
                    startSec = startSec,
                    endSec = endSec,
                    durationSec = durationSec,
                    durationMin = durationMin,
                    nowSec = nowEpochSec,
                    tz = tz,
                    catchupId = catchupId,
                )
                val resolved = when {
                    cType == "append" -> appendUrlSuffix(baseLiveUrl, expandedTime)
                    !expandedTime.startsWith("http://", true) && !expandedTime.startsWith("https://", true) ->
                        resolveRelativeCatchupUrl(baseLiveUrl, expandedTime)
                    else -> expandedTime
                }
                val hostResolved = swapHostForDnsIndex(resolved, secrets, backupDnsIndex)
                expandTokens(hostResolved, secrets)
            }
            cType == "xc" || (openedStreamRef.startsWith("xtream:live:") && secrets.xtreamBaseUrl.isNotBlank()) -> {
                if (openedStreamRef.startsWith("xtream:live:") && secrets.xtreamBaseUrl.isNotBlank()) {
                    val base = resolveEffectiveXtreamBaseAtDnsIndex(secrets, backupDnsIndex = backupDnsIndex)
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
        headers.putAll(resolveStoredChannelHeaders(channel, secrets, entryStreamUrl = baseLiveUrl, targetUrl = finalUrl))
        headers.putAll(safeCustomHeadersForUrl(finalUrl, secrets))
        val allowPrivateLan = source?.sourceType == SourceType.HDHOMERUN.name ||
            (source?.let { isSourceConfiguredOnPrivateLan(SourceType.fromString(it.sourceType), secrets) }
                ?: isSourceConfiguredOnPrivateLan(secrets))
        val drmConfig = resolveDrmConfig(channel, secrets, allowPrivateLan)
        return ResolvedPlaybackRequest(
            url = finalUrl,
            userAgent = ua,
            headers = headers,
            allowPrivateLan = allowPrivateLan,
            drmConfig = drmConfig,
        )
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
    ): String = resolveStreamRefAtDnsIndex(streamRef, secrets, backupDnsIndex = if (useBackupDns) 1 else 0)

    fun resolveStreamRefAtDnsIndex(
        streamRef: String,
        secrets: SourceSecrets,
        backupDnsIndex: Int = 0,
    ): String {
        val ref = StreamFieldCipher.open(streamRef, secrets).trim()
        if (ref.startsWith("xtream:live:")) {
            val file = ref.removePrefix("xtream:live:")
            val base = resolveEffectiveXtreamBaseAtDnsIndex(secrets, backupDnsIndex)
            val u = urlEncodePreservingAt(secrets.xtreamUsername)
            val p = urlEncodePreservingAt(secrets.xtreamPassword)
            return "$base/live/$u/$p/$file"
        }
        if (ref.startsWith("xtream:vod:")) {
            val file = ref.removePrefix("xtream:vod:")
            val base = resolveEffectiveXtreamBaseAtDnsIndex(secrets, backupDnsIndex)
            val u = urlEncodePreservingAt(secrets.xtreamUsername)
            val p = urlEncodePreservingAt(secrets.xtreamPassword)
            return "$base/movie/$u/$p/$file"
        }
        if (ref.startsWith("xtream:series:")) {
            val file = ref.removePrefix("xtream:series:")
            val base = resolveEffectiveXtreamBaseAtDnsIndex(secrets, backupDnsIndex)
            val u = urlEncodePreservingAt(secrets.xtreamUsername)
            val p = urlEncodePreservingAt(secrets.xtreamPassword)
            return "$base/series/$u/$p/$file"
        }
        val url = expandTokens(ref, secrets)
        return swapHostForDnsIndex(url, secrets, backupDnsIndex)
    }

    private fun expandTokens(raw: String, secrets: SourceSecrets): String {
        if (raw.isEmpty()) return raw
        val hasSecretPlaceholder = PLACEHOLDER_TOKEN in raw ||
            PLACEHOLDER_XTREAM_USER in raw ||
            PLACEHOLDER_XTREAM_PASS in raw ||
            PLACEHOLDER_BASIC_AUTH in raw
        if (!hasSecretPlaceholder) return raw
        if (!raw.trimStart().startsWith("https://", ignoreCase = true) &&
            !isSourceConfiguredOverHttp(secrets)
        ) {
            return raw
        }
        var out = raw
        val origin = credentialOrigin(raw) ?: return raw
        val ctx = credentialOriginContexts("", secrets)[origin] ?: return raw
        if (ctx.playlistToken.isNotEmpty()) {
            out = out.replace(PLACEHOLDER_TOKEN, urlEncodePreservingAt(ctx.playlistToken))
        }
        if (ctx.xtreamUsername.isNotEmpty()) {
            out = out.replace(PLACEHOLDER_XTREAM_USER, urlEncodePreservingAt(ctx.xtreamUsername))
        }
        if (ctx.xtreamPassword.isNotEmpty()) {
            out = out.replace(PLACEHOLDER_XTREAM_PASS, urlEncodePreservingAt(ctx.xtreamPassword))
        }
        if (ctx.xtreamUsername.isNotEmpty() && ctx.xtreamPassword.isNotEmpty()) {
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

    private fun swapHostForDnsIndex(url: String, secrets: SourceSecrets, backupDnsIndex: Int): String {
        if (backupDnsIndex <= 0) return url
        val targetBase = resolveEffectiveXtreamBaseAtDnsIndex(secrets, backupDnsIndex)
        if (targetBase.isBlank()) return url
        return swapHostIfMatching(url, secrets.xtreamBaseUrl, targetBase)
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

    private val SAFE_CATCHUP_ID_RE = Regex("""^[A-Za-z0-9_.\-:]+$""")

    private fun applyCatchupTemplate(
        template: String,
        startSec: Long,
        endSec: Long,
        durationSec: Long,
        durationMin: Long,
        nowSec: Long,
        tz: TimeZone,
        catchupId: String = "",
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
        val safeCatchupId = catchupId.trim().let { rawId ->
            when {
                rawId.isEmpty() -> ""
                SAFE_CATCHUP_ID_RE.matches(rawId) -> rawId
                else -> urlEncodePreservingAt(rawId)
            }
        }

        val dynamicExpanded = CATCHUP_PLACEHOLDER_RE.replace(template) { mr ->
            val key = mr.groupValues[1].lowercase()
            val arg = mr.groupValues[2]
            when (key) {
                "utc", "start", "timestamp" -> if (arg.isEmpty()) startSec.toString() else formatCatchupTimestamp(startSec, arg, tz)
                "utcend", "end" -> if (arg.isEmpty()) endSec.toString() else formatCatchupTimestamp(endSec, arg, tz)
                "lutc", "now" -> if (arg.isEmpty()) nowSec.toString() else formatCatchupTimestamp(nowSec, arg, tz)
                "offset" -> {
                    val divisor = arg.trim().toLongOrNull()?.takeIf { it > 0L }
                    if (divisor != null) (offsetSec / divisor).toString() else offsetSec.toString()
                }
                "duration" -> {
                    val divisor = arg.trim().toLongOrNull()?.takeIf { it > 0L }
                    if (divisor != null) (durationSec / divisor).toString() else durationSec.toString()
                }
                "duration_minutes" -> durationMin.toString()
                "catchup-id" -> safeCatchupId
                else -> mr.value
            }
        }

        return dynamicExpanded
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

    private fun formatCatchupTimestamp(epochSec: Long, format: String, tz: TimeZone): String {
        val dt = Instant.fromEpochSeconds(epochSec).toLocalDateTime(tz)
        val yyyy = dt.year.toString().padStart(4, '0')
        val yy = yyyy.takeLast(2)
        val mm = dt.monthNumber.toString().padStart(2, '0')
        val dd = dt.dayOfMonth.toString().padStart(2, '0')
        val hh = dt.hour.toString().padStart(2, '0')
        val min = dt.minute.toString().padStart(2, '0')
        val ss = dt.second.toString().padStart(2, '0')

        val sb = StringBuilder(format.length + 8)
        var i = 0
        while (i < format.length) {
            val ch = format[i]
            if (ch == '\'') {
                val close = format.indexOf('\'', i + 1)
                if (close > i) {
                    sb.append(format, i + 1, close)
                    i = close + 1
                    continue
                }
            }
            when {
                format.startsWith("yyyy", i) -> { sb.append(yyyy); i += 4 }
                format.startsWith("yy", i) -> { sb.append(yy); i += 2 }
                format.startsWith("MM", i) -> { sb.append(mm); i += 2 }
                format.startsWith("dd", i) -> { sb.append(dd); i += 2 }
                format.startsWith("HH", i) -> { sb.append(hh); i += 2 }
                format.startsWith("mm", i) -> { sb.append(min); i += 2 }
                format.startsWith("ss", i) -> { sb.append(ss); i += 2 }
                ch == 'Y' -> { sb.append(yyyy); i++ }
                ch == 'y' -> { sb.append(yy); i++ }
                ch == 'm' -> { sb.append(mm); i++ }
                ch == 'd' -> { sb.append(dd); i++ }
                ch == 'H' -> { sb.append(hh); i++ }
                ch == 'M' -> { sb.append(min); i++ }
                ch == 'S' -> { sb.append(ss); i++ }
                else -> { sb.append(ch); i++ }
            }
        }
        return sb.toString()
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
