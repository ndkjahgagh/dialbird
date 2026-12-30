package com.dialbird.app.data.config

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
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.data.net.urlEncodeFormUtf8
import com.dialbird.app.player.DrmPlaybackConfig
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException
import kotlin.time.Clock
import kotlinx.datetime.TimeZone
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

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
        cacheKey: String,
        secrets: SourceSecrets,
        userAgent: String,
        command: String,
        replay: Boolean,
    ): ResolvedPlaybackRequest
}

/**
 * Backwards-compatible playback, mirror, and URL/security facade delegating pure security rules to
 * [UrlSecurityPolicy], secret redaction to [CredentialRedactor], DRM config parsing to
 * [DrmConfigResolver], and catch-up template/cache management to [CatchupTemplateEngine].
 */
object StreamUrlResolver : StreamUrlResolverBase() {
    const val PLACEHOLDER_TOKEN = "{M3U_TOKEN}"
    const val PLACEHOLDER_XTREAM_USER = "{XU}"
    const val PLACEHOLDER_XTREAM_PASS = "{XP}"
    const val PLACEHOLDER_BASIC_AUTH = "{BASIC_AUTH}"
    const val DEFAULT_USER_AGENT = UserAgentPresets.DIALBIRD
    private const val MAX_PORTAL_IDENTITY_CHARS = 256

    /** Address of a Jellyfin tuner channel. It names the item and opens nothing by itself. */
    const val JELLYFIN_LIVE_SCHEME = "jellyfin:"
    const val PREF_STRICT_HTTPS_CREDENTIALS = "strict_https_credentials"

    val PUBLIC_HTTP_HEADERS: Set<String> get() = UrlSecurityPolicy.PUBLIC_HTTP_HEADERS
    val SENSITIVE_AUTH_HEADER_NAMES: Set<String> get() = UrlSecurityPolicy.SENSITIVE_AUTH_HEADER_NAMES
    val GENERIC_NON_XTREAM_FIRST_SEGMENTS: Set<String> get() = UrlSecurityPolicy.GENERIC_NON_XTREAM_FIRST_SEGMENTS

    fun isValidMacAddress(mac: String): Boolean = UrlSecurityPolicy.isValidMacAddress(mac)

    private data class SecretSnapshot(
        val values: Set<String> = emptySet(),
        val compiled: List<UrlSecurityPolicy.CompiledSecretMatcher> = emptyList(),
    )
    private val activeSecrets = atomic(SecretSnapshot())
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

    private val QUERY_USER_RE = Regex("""([?&](?:username|user|u)=)([^&#]+)""", RegexOption.IGNORE_CASE)
    private val QUERY_PASS_RE = Regex("""([?&](?:password|pass|p)=)([^&#]+)""", RegexOption.IGNORE_CASE)
    private val QUERY_PARAM_PAIR_RE = Regex("""([?&])([^=&#]+)=([^&#]+)""")
    private val TOKEN_QUERY_PARAM_KEYS = setOf(
        "token", "x-plex-token", "x-emby-token", "apikey", "api_key", "pass", "password",
        "passkey", "pwd", "auth", "key", "tok", "access_token", "secret", "sid",
    )
    private val PASSWORD_QUERY_PARAM_KEYS = setOf("password", "pass", "p")
    private val USERNAME_QUERY_PARAM_KEYS = setOf("username", "user", "u")
    private val BASIC_AUTH_PREFIX_RE = Regex("""^(https?://)([^/\s]+)@(.+)$""", RegexOption.IGNORE_CASE)
    private val XTREAM_PREFIXED_PATH_RE = Regex(
        """^(https?://[^/]+(?:/[^/]+)*)/(live|movie|series|timeshift)/([^/]+)/([^/]+)/([A-Za-z0-9_.%:/-]+(?:\?[^#\s]*)?)$""",
        RegexOption.IGNORE_CASE,
    )
    private val XTREAM_ROOT_3SEG_PATH_RE = Regex(
        """^(https?://[^/]+)/([^/]+)/([^/]+)/([^/?#]+(?:\?[^#\s]*)?)$""",
        RegexOption.IGNORE_CASE,
    )
    private val XTREAM_EDITOR_FALLBACK_SPLIT_RE =
        Regex("""\s+|[,;]+(?=\s*[a-z][a-z0-9+.-]*://)""", RegexOption.IGNORE_CASE)
    private val XTREAM_INTERNAL_REF_RE = Regex("""^xtream:(?:live|vod|series):[A-Za-z0-9_.-]+$""")

    /**
     * Opens a stored stream reference via [StreamFieldCipher.open] (strictly rejecting unsealed
     * plaintext URLs whenever a storage key is configured, `P1-07`) while allowing internal typed
     * Xtream ID tokens (`xtream:live:<id>.<ext>`, `xtream:vod:...`, `xtream:series:...`) that
     * carry no URL or credentials and expand strictly against configured `secrets.xtreamBaseUrl`.
     */
    private fun openStreamRefForPlayback(streamRef: String, secrets: SourceSecrets): String {
        val trimmed = streamRef.trim()
        if (trimmed.isEmpty()) return ""
        if (XTREAM_INTERNAL_REF_RE.matches(trimmed)) return trimmed
        return StreamFieldCipher.open(trimmed, secrets).trim()
    }

    private val XTREAM_ENDPOINT_SUFFIX_RE = Regex("""/(?:player_api|get|xmltv)\.php$""", RegexOption.IGNORE_CASE)
    private val DUPLICATE_HTTP_SCHEME_RE = Regex("""^(https?://)(?:\1)+""", RegexOption.IGNORE_CASE)

    fun collapseDuplicateHttpScheme(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        return DUPLICATE_HTTP_SCHEME_RE.replace(trimmed, "$1")
    }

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

    fun extractTokenFromUrl(url: String): String =
        CredentialRedactor.QUERY_SECRET_RE.find(url)?.groupValues?.getOrNull(2).orEmpty()

    fun isValidCustomHeaderName(rawName: String): Boolean = UrlSecurityPolicy.isValidCustomHeaderName(rawName)
    fun sanitizeHeaderValue(rawValue: String): String = UrlSecurityPolicy.sanitizeHeaderValue(rawValue)
    fun decodePercentPreservingPlus(raw: String): String = UrlSecurityPolicy.decodePercentPreservingPlus(raw)
    fun splitUrlAndPipeHeaders(rawUrl: String): ParsedStreamUrlAndHeaders = UrlSecurityPolicy.splitUrlAndPipeHeaders(rawUrl)

    fun parseTvgShiftMinutes(raw: String?): Int = CatchupTemplateEngine.parseTvgShiftMinutes(raw)
    fun parseCatchupCorrectionMinutes(raw: String?): Int = CatchupTemplateEngine.parseCatchupCorrectionMinutes(raw)

    fun registerProgrammeCatchupId(
        sourceId: String,
        tvgIdLower: String,
        startEpochSec: Long,
        catchupId: String,
    ) = CatchupTemplateEngine.registerProgrammeCatchupId(sourceId, tvgIdLower, startEpochSec, catchupId)

    internal fun publishProgrammeIds(sourceId: String, published: Map<Long, Map<String, String>>) =
        CatchupTemplateEngine.publishProgrammeIds(sourceId, published)

    fun resolveProgrammeCatchupId(program: EpgProgramEntity): String? =
        CatchupTemplateEngine.resolveProgrammeCatchupId(program)

    fun clearProgrammeCatchupIds() = CatchupTemplateEngine.clearProgrammeCatchupIds()

    fun registerChannelTimeOffsets(
        channelId: String,
        tvgShiftMinutes: Int = 0,
        catchupCorrectionMinutes: Int = 0,
    ) = CatchupTemplateEngine.registerChannelTimeOffsets(channelId, tvgShiftMinutes, catchupCorrectionMinutes)

    fun getChannelTvgShiftMinutes(channelId: String): Int = CatchupTemplateEngine.getChannelTvgShiftMinutes(channelId)
    fun getChannelCatchupCorrectionMinutes(channelId: String): Int = CatchupTemplateEngine.getChannelCatchupCorrectionMinutes(channelId)
    fun effectiveCatchupCorrectionMinutes(channel: ChannelEntity, explicit: Int?): Int =
        CatchupTemplateEngine.effectiveCatchupCorrectionMinutes(channel, explicit)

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

    fun tokenizeUrlForStorage(rawUrl: String, context: UrlRedactionContext): String {
        var masked = rawUrl.trim()
        if (masked.isEmpty()) return ""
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
            val encPass = UrlSecurityPolicy.urlEncodePreservingAt(ctx.xtreamPassword)
            val before = masked
            masked = masked.replace("/${ctx.xtreamPassword}/", "/$PLACEHOLDER_XTREAM_PASS/")
            if (encPass != ctx.xtreamPassword) {
                masked = masked.replace("/$encPass/", "/$PLACEHOLDER_XTREAM_PASS/")
            }
            if (masked != before && ctx.xtreamUsername.isNotEmpty()) {
                val encUser = UrlSecurityPolicy.urlEncodePreservingAt(ctx.xtreamUsername)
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
                    keyLow in TOKEN_QUERY_PARAM_KEYS &&
                    (rawVal == ctx.playlistToken || decVal == ctx.playlistToken) -> PLACEHOLDER_TOKEN
                ctx.xtreamPassword.isNotEmpty() &&
                    keyLow in PASSWORD_QUERY_PARAM_KEYS &&
                    (rawVal == ctx.xtreamPassword || decVal == ctx.xtreamPassword) -> PLACEHOLDER_XTREAM_PASS
                ctx.xtreamUsername.isNotEmpty() &&
                    keyLow in USERNAME_QUERY_PARAM_KEYS &&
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
        val ctx = extractRedactionContext("", secrets)
        val candidates = LinkedHashSet<String>().apply {
            addAll(extractKnownSecrets(secrets))
            addAll(activeSecrets.value.values)
            ctx.xtreamPassword.takeIf { it.length >= 2 }?.let(::add)
            ctx.xtreamUsername.takeIf { it.length >= 2 }?.let(::add)
            secrets.xtreamPassword.takeIf { it.length >= 2 }?.let(::add)
            secrets.xtreamUsername.takeIf { it.length >= 2 }?.let(::add)
            secrets.portalPassword.takeIf { it.length >= 2 }?.let(::add)
            secrets.portalUser.takeIf { it.length >= 2 }?.let(::add)
            secrets.portalMac.takeIf { it.length >= 6 }?.let(::add)
            secrets.portalIdentity().values.filterTo(this) { it.length >= 2 }
            secrets.exportHeaderValue.takeIf { it.length >= 3 }?.let(::add)
            ctx.playlistToken.takeIf { it.length >= 3 }?.let(::add)
        }
        return CredentialRedactor.redactSecretsForLog(text, candidates)
    }

    fun normalizeXtreamBaseUrl(raw: String): String {
        val trimmed = collapseDuplicateHttpScheme(raw).trimEnd('/')
        if (trimmed.isEmpty()) return ""
        return trimmed
            .replace(XTREAM_ENDPOINT_SUFFIX_RE, "")
            .trimEnd('/')
    }

    fun isSafeHttpUrl(url: String): Boolean = UrlSecurityPolicy.isSafeHttpUrl(url)
    fun normalizeHost(raw: String): String = UrlSecurityPolicy.normalizeHost(raw)
    fun isLoopbackHttpUrl(parsed: ParsedHttpUrl): Boolean = UrlSecurityPolicy.isLoopbackHttpUrl(parsed)
    fun isLoopbackHttpUrl(url: String): Boolean = UrlSecurityPolicy.isLoopbackHttpUrl(url)
    fun stripSensitiveAuthHeaders(headers: Map<String, String>): Map<String, String> =
        UrlSecurityPolicy.stripSensitiveAuthHeaders(headers)
    fun formatMpvHttpHeaderFields(headers: List<Pair<String, String>>): String =
        UrlSecurityPolicy.formatMpvHttpHeaderFields(headers)
    fun isPrivateLanHostString(rawHost: String): Boolean = UrlSecurityPolicy.isPrivateLanHostString(rawHost)
    fun isPublicNonLanHttpUrl(url: String): Boolean = UrlSecurityPolicy.isPublicNonLanHttpUrl(url)
    fun isSourceConfiguredOnPrivateLan(secrets: SourceSecrets): Boolean =
        UrlSecurityPolicy.isSourceConfiguredOnPrivateLan(secrets)
    fun isSourceConfiguredOnPrivateLan(sourceType: SourceType, secrets: SourceSecrets): Boolean =
        UrlSecurityPolicy.isSourceConfiguredOnPrivateLan(sourceType, secrets)

    private fun cleanPortalIdentity(raw: String): String = sanitizeHeaderValue(raw).take(MAX_PORTAL_IDENTITY_CHARS)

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
                portalSerial = "",
                portalDeviceId = "",
                portalDeviceId2 = "",
                portalSignature = "",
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
                    portalSerial = "",
                    portalDeviceId = "",
                    portalDeviceId2 = "",
                    portalSignature = "",
                    hdhomerunHost = "",
                    dispatcharrUrl = "",
                    dispatcharrProfile = "",
                    dispatcharrApiUsername = "",
                    dispatcharrApiPassword = "",
                    dispatcharrApiToken = "",
                )
            }
            SourceType.STALKER -> secrets.copy(
                portalSerial = cleanPortalIdentity(secrets.portalSerial),
                portalDeviceId = cleanPortalIdentity(secrets.portalDeviceId),
                portalDeviceId2 = cleanPortalIdentity(secrets.portalDeviceId2),
                portalSignature = cleanPortalIdentity(secrets.portalSignature),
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
                portalSerial = "",
                portalDeviceId = "",
                portalDeviceId2 = "",
                portalSignature = "",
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
            SourceType.JELLYFIN_LIVE -> SourceSecrets(
                streamStorageKey = secrets.streamStorageKey,
                sharedConnectionAccount = secrets.sharedConnectionAccount,
                configuredMaxConnections = secrets.configuredMaxConnections,
                epgCacheScope = secrets.epgCacheScope,
            )
        }

    fun sanitizePublicLogoUrl(raw: String?): String =
        UrlSecurityPolicy.sanitizePublicLogoUrl(raw, activeConfiguredSecrets())

    fun sanitizeSourceScopedLogoUrl(raw: String?, lanOrigin: LanArtworkOriginPolicy.Pin?): String =
        UrlSecurityPolicy.sanitizeSourceScopedLogoUrl(raw, lanOrigin, activeConfiguredSecrets())

    fun hdhomerunProxyOriginPin(rawBase: String): LanArtworkOriginPolicy.Pin? =
        UrlSecurityPolicy.hdhomerunProxyOriginPin(rawBase)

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

    fun isSafeHostString(rawHost: String): Boolean = UrlSecurityPolicy.isSafeHostString(rawHost)
    fun hasPrivateHeaders(headers: Map<String, String>): Boolean = UrlSecurityPolicy.hasPrivateHeaders(headers)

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
        secrets.portalIdentity().values.forEach(::addIfSignificant)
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
                if (key in UrlSecurityPolicy.CREDENTIAL_QUERY_PARAMS) {
                    addIfSignificant(parsed.queryParameterValue(i))
                }
            }
        }
        return out
    }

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

    internal fun isShortCredentialQueryParam(url: ParsedHttpUrl, index: Int): Boolean =
        UrlSecurityPolicy.isShortCredentialQueryParam(url, index)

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
            if (clean.length >= 16 && '.' !in clean && UrlSecurityPolicy.OPAQUE_PATH_TOKEN_RE.matches(clean)) {
                addSig(clean)
            }
        }
        return out
    }

    /** Read every vault before replacing the process-wide registry, even in background processes. */
    fun refreshConfiguredSecrets(
        provider: SourceSecretProvider,
        plexConfig: PlexConfig? = provider.getPlexConfig(),
        userSyncConfig: UserSyncConfig? = provider.getUserSyncConfig(),
        tmdbConfig: TmdbConfig? = provider.getTmdbConfig(),
    ) = updateActiveConfiguredSecrets(
        allSecrets = provider.allSecrets().values,
        extraEpgUrls = provider.allExtraEpgUrls().values,
        smbDvrConfig = provider.getSmbDvrConfig(),
        jellyfinConfig = provider.getJellyfinConfig(),
        plexConfig = plexConfig,
        userSyncConfig = userSyncConfig,
        tmdbConfig = tmdbConfig,
    )

    fun updateActiveConfiguredSecrets(
        allSecrets: Collection<SourceSecrets>,
        extraEpgUrls: Collection<String> = emptyList(),
        smbDvrConfig: SmbDvrConfig? = null,
        jellyfinConfig: JellyfinConfig? = null,
        plexConfig: PlexConfig? = null,
        userSyncConfig: UserSyncConfig? = null,
        tmdbConfig: TmdbConfig? = null,
        extraSecrets: Collection<String> = emptyList(),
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
            val stalkerCreds = (listOf(s.portalUser, s.portalPassword, s.portalMac) + s.portalIdentity().values)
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
        userSyncConfig?.let { sync ->
            val davUrl = sync.webDavBaseUrl.trim()
            val davUrlCreds = if (davUrl.isNotEmpty()) extractUrlSecrets(davUrl) else emptySet()
            val syncSecrets = buildList {
                add(sync.webDavUsername)
                add(sync.webDavPassword)
                add(sync.syncPassphrase)
                addAll(davUrlCreds)
            }.map { it.trim() }.filter { it.length >= 3 }
            combined.addAll(syncSecrets)
            sync.syncPassphrase.trim().takeIf { it.length >= 3 }?.let { primaryHttpsSecrets.add(it) }
            if (!davUrl.startsWith("http://", ignoreCase = true) || isStrictHttpsCredentialsEnabled()) {
                sync.webDavPassword.trim().takeIf { it.length >= 3 }?.let { primaryHttpsSecrets.add(it) }
                primaryHttpsSecrets.addAll(davUrlCreds)
            }
        }
        tmdbConfig?.apiReadAccessToken?.trim()?.takeIf { it.length >= 3 }?.let { tmdbTok ->
            combined.add(tmdbTok)
            primaryHttpsSecrets.add(tmdbTok)
        }
        for (extra in extraSecrets) {
            extra.trim().takeIf { it.length >= 3 }?.let {
                combined.add(it)
            }
        }
        val httpsSecrets = LinkedHashSet<String>(primaryHttpsSecrets.size + epgHttpsSecrets.size).apply {
            addAll(primaryHttpsSecrets)
            for (sec in epgHttpsSecrets) {
                if (sec !in primaryHttpSecrets) add(sec)
            }
        }
        activeSecrets.value = SecretSnapshot(combined, UrlSecurityPolicy.compileSecrets(combined))
        httpsOnlyConfiguredSecretsRef.value = httpsSecrets
        LanArtworkOriginPolicy.updateFromSecrets(allSecrets)
        if (plexConfig != null) {
            LanArtworkOriginPolicy.updateFromPlexConfig(plexConfig)
        }
        if (jellyfinConfig != null) {
            LanArtworkOriginPolicy.updateFromJellyfinConfig(jellyfinConfig)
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
        activeSecrets.value = SecretSnapshot()
        httpsOnlyConfiguredSecretsRef.value = emptySet()
        LanArtworkOriginPolicy.clear()
        dispatcharrOriginsRef.value = emptySet()
        configuredSecretsInitialized.value = false
        strictHttpsCredentialsRef.value = false
        CatchupTemplateEngine.clearAllForTest()
    }

    fun activeConfiguredSecrets(): Set<String> = activeSecrets.value.values
    internal fun matchersFor(values: Collection<String>): List<UrlSecurityPolicy.CompiledSecretMatcher> {
        val current = activeSecrets.value
        return if (current.values === values) current.compiled else UrlSecurityPolicy.compileSecrets(values)
    }
    internal fun activeCompiledSecrets(): List<UrlSecurityPolicy.CompiledSecretMatcher> = activeSecrets.value.compiled
    fun httpsOnlyConfiguredSecrets(): Set<String> = httpsOnlyConfiguredSecretsRef.value

    fun containsCredentialPlaceholder(raw: String): Boolean = hasUnexpandedCredentialPlaceholder(raw)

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
        val url = UrlSecurityPolicy.parseSafeHttpUrl(raw) ?: return false
        if (hasUnexpandedCredentialPlaceholder(raw)) return false
        if (url.isHttps) return true
        if (enforceHttpsOnlySecrets) {
            if (hasPrivateHeaders) return false
            val active = activeSecrets.value.values
            val allKnown = if (active.containsAll(httpsOnlySecrets)) active else active + httpsOnlySecrets
            if (requireInitializedSecrets && !configuredSecretsInitialized.value && allKnown.isEmpty()) return false
            if (!isCredentialSafeTransportParsed(url, raw, knownSecrets = allKnown) ||
                UrlSecurityPolicy.looksLikeXtreamPath(url)
            ) return false
        }
        return true
    }

    fun containsKnownSecret(url: ParsedHttpUrl, knownSecrets: Collection<String>): Boolean =
        UrlSecurityPolicy.containsKnownSecret(url, knownSecrets)

    fun looksLikePlaintextXtreamPath(raw: String): Boolean =
        UrlSecurityPolicy.looksLikePlaintextXtreamPath(raw)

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
    ): Boolean = UrlSecurityPolicy.isCredentialSafeTransportParsed(
        url = url,
        raw = raw,
        credentialed = credentialed,
        knownSecrets = knownSecrets,
        isExemptDispatcharrProxy = ::isConfiguredDispatcharrProxyUrl,
    )

    fun headersContainSensitiveMaterial(
        headers: Iterable<Pair<String, String>>,
        knownSecrets: Collection<String> = activeConfiguredSecrets(),
    ): Boolean = UrlSecurityPolicy.headersContainSensitiveMaterial(headers, knownSecrets)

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
        // Rotating the login preserves mirrors. Only a provider change retires its old hosts.
        val retiredHosts = if (previous != null && normalizeXtreamBaseUrl(previous.xtreamBaseUrl) != primary) {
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

    fun resolveXtreamApiUrlAtDnsIndex(secrets: SourceSecrets, backupDnsIndex: Int = 0): String {
        val base = resolveEffectiveXtreamBaseAtDnsIndex(secrets, backupDnsIndex)
        return "$base/player_api.php"
    }

    fun resolveEffectiveXtreamBaseAtDnsIndex(secrets: SourceSecrets, backupDnsIndex: Int = 0): String {
        if (backupDnsIndex <= 0) {
            return normalizeXtreamBaseUrl(secrets.xtreamBaseUrl)
        }
        val candidates = resolveXtreamBaseCandidates(secrets)
        return candidates.getOrNull(backupDnsIndex) ?: normalizeXtreamBaseUrl(secrets.xtreamBaseUrl)
    }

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
            SourceType.STALKER, SourceType.HDHOMERUN, SourceType.DISPATCHARR, SourceType.JELLYFIN_LIVE -> ""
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
        // Only the player's slots can open this address, so nothing else can start a tuner that is never closed.
        if (source?.sourceType == SourceType.JELLYFIN_LIVE.name) {
            return ResolvedPlaybackRequest(channel.streamRef.takeIf { it.startsWith(JELLYFIN_LIVE_SCHEME) }.orEmpty(), ua)
        }
        val allowPrivateLan = source?.sourceType == SourceType.HDHOMERUN.name ||
            (source?.let { isSourceConfiguredOnPrivateLan(SourceType.fromString(it.sourceType), secrets) }
                ?: isSourceConfiguredOnPrivateLan(secrets))
        if (source?.sourceType == SourceType.STALKER.name) {
            val stalkerCacheKey = source.id.takeIf { it.isNotBlank() }
                ?: channel.sourceId.ifBlank { StalkerPortal.sessionSignature(secrets, ua) }
            return ResolvedPlaybackRequest(
                "stalker:${channel.channelId}",
                ua,
                resolvePortalLink = {
                    val command = StreamFieldCipher.open(channel.streamRef, secrets)
                    resolveStalkerBlocking(stalkerCacheKey, secrets, ua, command, replay = false)
                },
                allowPrivateLan = allowPrivateLan,
                resolvePortalLinkSuspend = {
                    val command = StreamFieldCipher.open(channel.streamRef, secrets)
                    StalkerPortal.acquireSharedSessionAsync(stalkerCacheKey, secrets, ua)
                        .tuneAsync(command, replay = false)
                },
            )
        }
        val url = resolveStreamRefAtDnsIndex(channel.streamRef, secrets, backupDnsIndex)
        // P1-06: Scope entry Cookie strictly to the primary entry origin so mirror host failover never leaks cookies.
        val entryOriginUrl = if (backupDnsIndex > 0) {
            resolveStreamRefAtDnsIndex(channel.streamRef, secrets, backupDnsIndex = 0)
        } else {
            url
        }
        val headers = LinkedHashMap<String, String>()
        val ref = sanitizeHeaderValue(StreamFieldCipher.open(channel.streamReferer, secrets))
        if (ref.isNotEmpty()) {
            headers["Referer"] = ref
        }
        headers.putAll(resolveStoredChannelHeaders(channel, secrets, entryStreamUrl = entryOriginUrl, targetUrl = url))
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

    fun resolveDrmConfig(
        channel: ChannelEntity,
        secrets: SourceSecrets,
        allowPrivateLan: Boolean,
    ): DrmPlaybackConfig? = DrmConfigResolver.resolveDrmConfig(
        channel = channel,
        secrets = secrets,
        allowPrivateLan = allowPrivateLan,
        expandTokens = ::expandTokens,
        isStrictHttpsCredentialsEnabled = ::isStrictHttpsCredentialsEnabled,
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
            val stalkerCacheKey = source.id.takeIf { it.isNotBlank() }
                ?: replay.sourceId.ifBlank { StalkerPortal.sessionSignature(secrets, ua) }
            return ResolvedPlaybackRequest(
                "stalker:${replay.replayId}",
                ua,
                resolvePortalLink = {
                    resolveStalkerBlocking(stalkerCacheKey, secrets, ua, StreamFieldCipher.open(replay.streamRef, secrets), replay = true)
                },
                allowPrivateLan = allowPrivateLan,
                resolvePortalLinkSuspend = {
                    val command = StreamFieldCipher.open(replay.streamRef, secrets)
                    StalkerPortal.acquireSharedSessionAsync(stalkerCacheKey, secrets, ua)
                        .tuneAsync(command, replay = true)
                },
            )
        }
        val opened = openStreamRefForPlayback(replay.streamRef, secrets)
        val entry = unpackReplayRef(opened)
        val ref = entry?.ref ?: opened
        val url = resolveOpenedRef(ref, secrets, backupDnsIndex)
        val headers = LinkedHashMap<String, String>()
        val entryUa = sanitizeHeaderValue(entry?.userAgent.orEmpty()).ifBlank { ua }
        if (entry != null) {
            val original = resolveOpenedRef(ref, secrets, 0)
            sanitizeHeaderValue(entry.referer).takeIf { it.isNotBlank() }?.let { headers["Referer"] = it }
            headers.putAll(scopeEntryHeadersToOrigin(StoredStreamHeaders.decode(entry.headers), original, url))
        }
        headers.putAll(safeCustomHeadersForUrl(url, secrets))
        return ResolvedPlaybackRequest(url = url, userAgent = entryUa, headers = headers, allowPrivateLan = allowPrivateLan)
    }

    @Serializable
    private data class ReplayRef(val ref: String, val userAgent: String, val referer: String, val headers: String)

    private const val REPLAY_PREFIX = "m3u-replay-v2\n"

    private fun unpackReplayRef(opened: String): ReplayRef? {
        if (opened.startsWith(REPLAY_PREFIX)) {
            return Json.decodeFromString<ReplayRef>(opened.removePrefix(REPLAY_PREFIX))
        }
        if (!opened.startsWith("m3u-replay-v1\n")) return null
        // Legacy rows put a multiline header block between two single-line fields.
        val parts = opened.split('\n', limit = 4)
        require(parts.size == 4 && '\n' in parts[3]) { "Incomplete replay reference" }
        return ReplayRef(parts[3].substringAfterLast('\n'), parts[1], parts[2], parts[3].substringBeforeLast('\n'))
    }

    // The entire value is sealed by the existing replay storage path.
    internal fun packReplayRef(ref: String, userAgent: String, referer: String, headers: String): String {
        if (userAgent.isBlank() && referer.isBlank() && headers.isBlank()) return ref
        return REPLAY_PREFIX + Json.encodeToString(
            ReplayRef(ref, sanitizeHeaderValue(userAgent), sanitizeHeaderValue(referer), headers),
        )
    }

    fun isCatchupAvailable(channel: ChannelEntity, program: EpgProgramEntity, nowSec: Long): Boolean =
        CatchupTemplateEngine.isCatchupAvailable(channel, program, nowSec)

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
        xtreamTimeshiftFormatOverride: String? = null,
    ): ResolvedPlaybackRequest? {
        if (!isCatchupAvailable(channel, program, nowEpochSec)) return null
        val effectiveCorrectionMin = effectiveCatchupCorrectionMinutes(channel, catchupCorrectionMinutes)
        val totalShiftMin = (catchupOffsetMinutes - effectiveCorrectionMin).coerceIn(-1440, 1440)
        val archiveShiftSec = totalShiftMin.toLong() * 60L
        val baseStartSec = program.providerStartEpochSec().coerceAtLeast(0L)
        val rawBaseEndSec = program.providerEndEpochSec().coerceAtLeast(baseStartSec + 60L)
        val clampedBaseEndSec = if (baseStartSec < nowEpochSec && rawBaseEndSec > nowEpochSec) nowEpochSec else rawBaseEndSec
        val startSec = (baseStartSec + archiveShiftSec).coerceAtLeast(0L)
        val endSec = (clampedBaseEndSec + archiveShiftSec).coerceAtLeast(startSec + 60L)
        val durationSec = (endSec - startSec).coerceAtLeast(60L)
        val durationMin = ((durationSec + 59L) / 60L).coerceAtLeast(1L)
        val effectiveCatchupId = sanitizeHeaderValue(catchupId).ifEmpty { resolveProgrammeCatchupId(program).orEmpty() }
        val rawTemplate = StreamFieldCipher.open(channel.catchupSource, secrets).trim()
        if (CatchupTemplateEngine.requiresCatchupId(rawTemplate) && effectiveCatchupId.isEmpty()) {
            return null
        }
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
            xtreamTimeshiftFormatOverride = xtreamTimeshiftFormatOverride,
        ).takeIf { request ->
            !containsCredentialPlaceholder(request.url) &&
                (if (request.allowPrivateLan) isSafeHttpUrl(request.url) else isPublicNonLanHttpUrl(request.url))
        }
    }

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
        xtreamTimeshiftFormatOverride: String? = null,
    ): ResolvedPlaybackRequest? {
        if (!channel.hasCatchup || channel.catchupDisabled || nowEpochSec <= 60L) return null
        if (source?.sourceType == SourceType.STALKER.name && channel.catchupSource.isBlank()) return null

        val maxLookbackSec = if (channel.catchupDays > 0) {
            channel.catchupDays.toLong() * 86_400L
        } else {
            30L * 86_400L
        }
        val minStartSec = (nowEpochSec - maxLookbackSec).coerceAtLeast(1L)
        val maxStartSec = (nowEpochSec - 60L).coerceAtLeast(minStartSec)
        val clampedBaseStart = startEpochSec.coerceIn(minStartSec, maxStartSec)
        val clampedDurationMin = durationMinutes.coerceIn(1, 720)
        val clampedBaseEnd = minOf(clampedBaseStart + clampedDurationMin.toLong() * 60L, nowEpochSec)
            .coerceAtLeast(clampedBaseStart + 60L)
        val effectiveCorrectionMin = effectiveCatchupCorrectionMinutes(channel, catchupCorrectionMinutes)
        val totalShiftMin = (catchupOffsetMinutes - effectiveCorrectionMin).coerceIn(-1440, 1440)
        val archiveShiftSec = totalShiftMin.toLong() * 60L
        val startSec = (clampedBaseStart + archiveShiftSec).coerceAtLeast(1L)
        val endSec = (clampedBaseEnd + archiveShiftSec).coerceAtLeast(startSec + 60L)
        val durationSec = (endSec - startSec).coerceAtLeast(60L)
        val durationMin = ((durationSec + 59L) / 60L).coerceAtLeast(1L)

        val effectiveCatchupId = sanitizeHeaderValue(catchupId)
        val rawTemplate = StreamFieldCipher.open(channel.catchupSource, secrets).trim()
        if (CatchupTemplateEngine.requiresCatchupId(rawTemplate) && effectiveCatchupId.isEmpty()) return null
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
            catchupId = effectiveCatchupId,
            xtreamTimeshiftFormatOverride = xtreamTimeshiftFormatOverride,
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

        val sourceIdKey = source?.id.orEmpty()
        val redactedUrl = redactArchiveSampleUrl(sampleReq.url, sourceIdKey, secrets)
        return try {
            val skipHead = HeadUnsupportedCache.shared.isHeadUnsupported(sourceIdKey, sampleReq.url)
            // Some archives ignore Range. Inspect headers without buffering media.
            suspend fun probe(head: Boolean): Pair<Int, String?> {
                val response = httpClient.openRawStreamAsync(
                    HttpRequestSpec(
                        url = sampleReq.url,
                        method = if (head) "HEAD" else "GET",
                        headers = if (head) sampleReq.headers else sampleReq.headers + ("Range" to "bytes=0-0"),
                        userAgent = sampleReq.userAgent,
                        allowPrivateLan = sampleReq.allowPrivateLan,
                        connectTimeoutMs = 6_000L,
                        readTimeoutMs = 8_000L,
                        callTimeoutMs = 10_000L,
                        maxResponseBytes = 64L * 1024L,
                        registerWithSyncRequests = false,
                    ),
                )
                return try {
                    response.code to response.contentType
                } finally {
                    response.close()
                }
            }
            val first = probe(head = !skipHead)
            val (code, type) = if (!skipHead && (first.first == 405 || first.first == 501)) {
                HeadUnsupportedCache.shared.recordHeadUnsupported(sourceIdKey, sampleReq.url)
                probe(head = false)
            } else first
            val reachable = code in 200..299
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
                httpStatusCode = code,
                contentType = type,
                detail = if (reachable) "Archive endpoint reachable (HTTP $code)" else "Archive probe returned HTTP $code",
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
        xtreamTimeshiftFormatOverride: String? = null,
    ): ResolvedPlaybackRequest {
        val baseLiveUrl = resolveStreamRefAtDnsIndex(channel.streamRef, secrets, backupDnsIndex = backupDnsIndex)
        val primaryLiveUrl = if (backupDnsIndex > 0) {
            resolveStreamRefAtDnsIndex(channel.streamRef, secrets, backupDnsIndex = 0)
        } else {
            baseLiveUrl
        }
        val ua = sanitizeHeaderValue(
            channel.streamUserAgent.ifBlank {
                source?.userAgent?.ifBlank { globalDefaultUserAgent } ?: globalDefaultUserAgent
            },
        ).ifBlank { DEFAULT_USER_AGENT }
        val cType = channel.catchupType.trim().lowercase()
        val rawTemplate = StreamFieldCipher.open(channel.catchupSource, secrets).trim()
        val tz = resolveCatchupServerTimeZone(
            rawTz = source?.serverTimezone,
            fallbackToSystemDefault = rawTemplate.isNotBlank() && source?.sourceType != SourceType.XTREAM.name,
        )

        val openedStreamRef = openStreamRefForPlayback(channel.streamRef, secrets)
        val finalUrl = when {
            rawTemplate.isNotBlank() -> {
                val rawIsRelative = !rawTemplate.startsWith("http://", ignoreCase = true) &&
                    !rawTemplate.startsWith("https://", ignoreCase = true)
                val expandedTime = CatchupTemplateEngine.applyCatchupTemplate(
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
                    cType == "append" -> CatchupTemplateEngine.appendUrlSuffix(baseLiveUrl, expandedTime)
                    !expandedTime.startsWith("http://", true) && !expandedTime.startsWith("https://", true) ->
                        CatchupTemplateEngine.resolveRelativeCatchupUrl(
                            baseLiveUrl = baseLiveUrl,
                            relative = expandedTime,
                            shield = ::shieldPlaceholders,
                            unshield = ::unshieldPlaceholders,
                        )
                    else -> expandedTime
                }
                val originEscaped = if (rawIsRelative) {
                    val baseParsed = expandTokens(baseLiveUrl, secrets).toParsedHttpUrlOrNull()
                    val resolvedParsed = expandTokens(resolved, secrets).toParsedHttpUrlOrNull()
                    baseParsed != null && (
                        resolvedParsed == null ||
                            !resolvedParsed.scheme.equals(baseParsed.scheme, ignoreCase = true) ||
                            !resolvedParsed.host.equals(baseParsed.host, ignoreCase = true) ||
                            resolvedParsed.port != baseParsed.port
                        )
                } else {
                    false
                }
                if (originEscaped) {
                    ""
                } else {
                    val hostResolved = swapHostForDnsIndex(resolved, secrets, backupDnsIndex)
                    if (backupDnsIndex > 0 && isStrictHttpsCredentialsEnabled() &&
                        resolved.startsWith("https://", ignoreCase = true) &&
                        hostResolved.startsWith("http://", ignoreCase = true) &&
                        !isLoopbackHttpUrl(hostResolved)
                    ) {
                        hostResolved
                    } else {
                        expandTokens(hostResolved, secrets)
                    }
                }
            }
            cType == "xc" || (openedStreamRef.startsWith("xtream:live:") && secrets.xtreamBaseUrl.isNotBlank()) -> {
                fun timeshiftUrl(base: String, user: String, pass: String, streamId: String, query: String = "") =
                    CatchupTemplateEngine.xtreamTimeshiftUrl(
                        base, user, pass, streamId, startSec, durationMin, tz,
                        format = xtreamTimeshiftFormatOverride
                            ?.takeIf { it in CatchupTemplateEngine.XTREAM_TIMESHIFT_FORMAT_CANDIDATES }
                            ?: CatchupTemplateEngine.getXtreamTimeshiftFormat(source?.id.orEmpty()),
                        query = query,
                    )
                if (openedStreamRef.startsWith("xtream:live:") && secrets.xtreamBaseUrl.isNotBlank()) {
                    val primaryBase = normalizeXtreamBaseUrl(secrets.xtreamBaseUrl)
                    val base = resolveEffectiveXtreamBaseAtDnsIndex(secrets, backupDnsIndex = backupDnsIndex)
                    if (backupDnsIndex > 0 && isStrictHttpsCredentialsEnabled() &&
                        primaryBase.startsWith("https://", ignoreCase = true) &&
                        base.startsWith("http://", ignoreCase = true) &&
                        !isLoopbackHttpUrl(base)
                    ) {
                        ""
                    } else {
                        timeshiftUrl(
                            base,
                            UrlSecurityPolicy.urlEncodePreservingAt(secrets.xtreamUsername),
                            UrlSecurityPolicy.urlEncodePreservingAt(secrets.xtreamPassword),
                            openedStreamRef.removePrefix("xtream:live:").substringBefore('.'),
                        )
                    }
                } else {
                    val xc = parseXtreamPath(baseLiveUrl)
                    if (xc != null) {
                        val path = xc.tail.substringBefore('?')
                        timeshiftUrl(xc.base, xc.user, xc.pass, path.substringBefore('.'), xc.tail.substringAfter('?', ""))
                    } else {
                        CatchupTemplateEngine.appendUrlSuffix(baseLiveUrl, "utc=$startSec&lutc=$nowEpochSec")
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
                        CatchupTemplateEngine.appendUrlSuffix(baseLiveUrl, "utc=$startSec&lutc=$nowEpochSec")
                    }
                } else {
                    CatchupTemplateEngine.appendUrlSuffix(baseLiveUrl, "utc=$startSec&lutc=$nowEpochSec")
                }
            }
            else -> {
                CatchupTemplateEngine.appendUrlSuffix(baseLiveUrl, "utc=$startSec&lutc=$nowEpochSec")
            }
        }
        val headers = LinkedHashMap<String, String>()
        val ref = sanitizeHeaderValue(StreamFieldCipher.open(channel.streamReferer, secrets))
        if (ref.isNotEmpty()) {
            headers["Referer"] = ref
        }
        headers.putAll(resolveStoredChannelHeaders(channel, secrets, entryStreamUrl = primaryLiveUrl, targetUrl = finalUrl))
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
        val ref = openStreamRefForPlayback(streamRef, secrets)
        return resolveOpenedRef(ref, secrets, backupDnsIndex)
    }

    private fun resolveOpenedRef(ref: String, secrets: SourceSecrets, backupDnsIndex: Int): String {
        fun xtreamBaseOrEmpty(): String {
            val primaryBase = normalizeXtreamBaseUrl(secrets.xtreamBaseUrl)
            val base = resolveEffectiveXtreamBaseAtDnsIndex(secrets, backupDnsIndex)
            if (backupDnsIndex > 0 && isStrictHttpsCredentialsEnabled() &&
                primaryBase.startsWith("https://", ignoreCase = true) &&
                base.startsWith("http://", ignoreCase = true) &&
                !isLoopbackHttpUrl(base)
            ) {
                return ""
            }
            return base
        }
        if (ref.startsWith("xtream:live:")) {
            val base = xtreamBaseOrEmpty()
            if (base.isEmpty()) return ""
            val file = ref.removePrefix("xtream:live:")
            val u = UrlSecurityPolicy.urlEncodePreservingAt(secrets.xtreamUsername)
            val p = UrlSecurityPolicy.urlEncodePreservingAt(secrets.xtreamPassword)
            return "$base/live/$u/$p/$file"
        }
        if (ref.startsWith("xtream:vod:")) {
            val base = xtreamBaseOrEmpty()
            if (base.isEmpty()) return ""
            val file = ref.removePrefix("xtream:vod:")
            val u = UrlSecurityPolicy.urlEncodePreservingAt(secrets.xtreamUsername)
            val p = UrlSecurityPolicy.urlEncodePreservingAt(secrets.xtreamPassword)
            return "$base/movie/$u/$p/$file"
        }
        if (ref.startsWith("xtream:series:")) {
            val base = xtreamBaseOrEmpty()
            if (base.isEmpty()) return ""
            val file = ref.removePrefix("xtream:series:")
            val u = UrlSecurityPolicy.urlEncodePreservingAt(secrets.xtreamUsername)
            val p = UrlSecurityPolicy.urlEncodePreservingAt(secrets.xtreamPassword)
            return "$base/series/$u/$p/$file"
        }
        // P1-06: Swap mirror host BEFORE expanding credential placeholders so HTTPS->HTTP
        // mirror swaps never expand credentials onto cleartext HTTP.
        val swapped = swapHostForDnsIndex(ref, secrets, backupDnsIndex)
        if (backupDnsIndex > 0 && isStrictHttpsCredentialsEnabled() &&
            ref.startsWith("https://", ignoreCase = true) &&
            swapped.startsWith("http://", ignoreCase = true) &&
            !isLoopbackHttpUrl(swapped)
        ) {
            return swapped
        }
        return expandTokens(swapped, secrets)
    }

    internal fun expandTokens(raw: String, secrets: SourceSecrets): String {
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
            out = out.replace(PLACEHOLDER_TOKEN, UrlSecurityPolicy.urlEncodePreservingAt(ctx.playlistToken))
        }
        if (ctx.xtreamUsername.isNotEmpty()) {
            out = out.replace(PLACEHOLDER_XTREAM_USER, UrlSecurityPolicy.urlEncodePreservingAt(ctx.xtreamUsername))
        }
        if (ctx.xtreamPassword.isNotEmpty()) {
            out = out.replace(PLACEHOLDER_XTREAM_PASS, UrlSecurityPolicy.urlEncodePreservingAt(ctx.xtreamPassword))
        }
        if (ctx.xtreamUsername.isNotEmpty() && ctx.xtreamPassword.isNotEmpty()) {
            out = out.replace(
                PLACEHOLDER_BASIC_AUTH,
                "${UrlSecurityPolicy.urlEncodePreservingAt(ctx.xtreamUsername)}:${UrlSecurityPolicy.urlEncodePreservingAt(ctx.xtreamPassword)}",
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
        val builder = u.newBuilder()
            .scheme(b.scheme)
            .host(b.host)
            .port(b.port)
        // P2-31: Preserve base path prefix mapping when primary and mirror base URLs differ in subpath.
        val pPrefix = p.encodedPath.trimEnd('/')
        val bPrefix = b.encodedPath.trimEnd('/')
        if (pPrefix != bPrefix) {
            val uPath = u.encodedPath
            val suffix = if (pPrefix.isNotEmpty() && (uPath == pPrefix || uPath.startsWith("$pPrefix/"))) {
                uPath.removePrefix(pPrefix)
            } else {
                uPath
            }
            val combined = (bPrefix + if (suffix.startsWith("/")) suffix else "/$suffix").ifEmpty { "/" }
            builder.encodedPath(combined)
        }
        return unshieldPlaceholders(builder.build().toString())
    }

    fun resolveCatchupServerTimeZone(rawTz: String?, fallbackToSystemDefault: Boolean = false): TimeZone =
        CatchupTemplateEngine.resolveCatchupServerTimeZone(rawTz, fallbackToSystemDefault)
}
