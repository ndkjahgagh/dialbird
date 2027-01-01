package com.dialbird.app.data.ingest

import com.dialbird.app.data.BoundedLruCache
import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.platformElapsedRealtimeMs
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.jsonBoolOrNull
import com.dialbird.app.data.config.jsonIntOrNull
import com.dialbird.app.data.config.jsonLongOrNull
import com.dialbird.app.data.config.jsonNonBlankStringOrNull
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.UtcOffset
import kotlinx.datetime.toInstant
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okio.IOException
import kotlin.concurrent.Volatile

/** Pure permission/status parser for Dispatcharr `/api/accounts/users/me/` and recording payloads. */
object DispatcharrDvrPermissionPolicy {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true; coerceInputValues = true }

    fun parseUserCapability(rawJson: String): DispatcharrDvrCapability {
        val root = runCatching { json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull()
            ?: return DispatcharrDvrCapability(authenticated = false, privilege = DispatcharrDvrPrivilege.UNKNOWN)
        val userLevel = root.intOrNull("user_level")
        // Dispatcharr 0.34.1 uses role limits and a separate Standard-user DVR setting.
        val privilege = when {
            userLevel == 0 -> DispatcharrDvrPrivilege.NONE
            userLevel == 10 && "custom_properties" in root -> DispatcharrDvrPrivilege.MANAGE
            userLevel == 1 && "custom_properties" in root -> {
                val properties = root["custom_properties"] as? JsonObject
                when (properties?.stringOrNull("dvr_access")?.trim()?.lowercase()) {
                    "manage" -> DispatcharrDvrPrivilege.MANAGE
                    "none" -> DispatcharrDvrPrivilege.NONE
                    else -> DispatcharrDvrPrivilege.VIEW
                }
            }
            else -> legacyPrivilege(root, userLevel)
        }
        return DispatcharrDvrCapability(authenticated = true, privilege = privilege, userLevel = userLevel)
    }

    private fun legacyPrivilege(root: JsonObject, userLevel: Int?): DispatcharrDvrPrivilege {
        val isSuperuser = root.booleanOrNull("is_superuser") == true || root.booleanOrNull("is_staff") == true
        val explicitPerm = root.stringOrNull("dvr_permission")
            ?: (root["permissions"] as? JsonObject)?.stringOrNull("dvr")
            ?: (root["permissions"] as? JsonObject)?.stringOrNull("dvr_permission")

        return when (explicitPerm?.trim()?.lowercase()) {
            "manage", "admin", "write", "read_write", "full" -> DispatcharrDvrPrivilege.MANAGE
            "view", "read", "readonly", "read_only" -> DispatcharrDvrPrivilege.VIEW
            "none", "deny", "disabled" -> DispatcharrDvrPrivilege.NONE
            else -> {
                val boolManage = root.booleanOrNull("can_manage_dvr")
                    ?: root.booleanOrNull("can_record")
                    ?: (root["permissions"] as? JsonObject)?.booleanOrNull("can_manage_dvr")
                val boolView = root.booleanOrNull("can_view_dvr")
                    ?: (root["permissions"] as? JsonObject)?.booleanOrNull("can_view_dvr")
                val permList = (root["permissions"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.lowercase() }
                    ?.toSet()
                    .orEmpty()
                when {
                    boolManage == true || isSuperuser || (userLevel != null && userLevel >= 10) ->
                        DispatcharrDvrPrivilege.MANAGE
                    permList.any { it.contains("add_recording") || it.contains("dvr.manage") || it.contains("change_recording") } ->
                        DispatcharrDvrPrivilege.MANAGE
                    boolView == true || permList.any { it.contains("view_recording") || it.contains("dvr.view") } ->
                        DispatcharrDvrPrivilege.VIEW
                    boolManage == false && boolView == false -> DispatcharrDvrPrivilege.NONE
                    userLevel != null && userLevel >= 1 -> DispatcharrDvrPrivilege.VIEW
                    else -> DispatcharrDvrPrivilege.VIEW
                }
            }
        }
    }

    fun parseRecordingStatus(raw: String?): DispatcharrRecordingStatus =
        when (raw?.trim()?.lowercase()) {
            "scheduled", "pending", "queued" -> DispatcharrRecordingStatus.SCHEDULED
            "recording", "active", "in_progress", "running" -> DispatcharrRecordingStatus.RECORDING
            "completed", "finished", "done", "ready", "success" -> DispatcharrRecordingStatus.COMPLETED
            "failed", "error", "interrupted" -> DispatcharrRecordingStatus.FAILED
            "stopped", "cancelled", "canceled", "aborted" -> DispatcharrRecordingStatus.STOPPED
            else -> DispatcharrRecordingStatus.UNKNOWN
        }
}

/** Matches Dialbird Dispatcharr channels back to Dispatcharr REST integer channel IDs. */
object DispatcharrChannelMatcher {
    /** Pre-indexed server channel lookup avoiding O(N*M) SHA-256 recomputation across sweeps. */
    class Index internal constructor(
        private val sourceId: String,
        serverChannels: List<DispatcharrServerChannel>,
    ) {
        private val byDeterministicId = HashMap<String, Int>(serverChannels.size * 2)
        private val byId = HashMap<Int, Int>(serverChannels.size)
        private val byUuidLower = HashMap<String, Int>(serverChannels.size)
        private val byNumAndName = HashMap<Pair<String, String>, Int?>(serverChannels.size)
        private val byTvgLower = HashMap<String, Int?>(serverChannels.size)
        private val uniqueByNum = HashMap<String, Int?>(serverChannels.size)
        private val uniqueByName = HashMap<String, Int?>(serverChannels.size)

        init {
            for (srv in serverChannels) {
                val uuid = srv.uuid.trim().lowercase()
                if (sourceId.isNotBlank()) {
                    if (uuid.isNotEmpty()) {
                        val detUuid = SmartChannelMapper.makeDeterministicChannelId(sourceId, "dsp:$uuid")
                        if (detUuid !in byDeterministicId) byDeterministicId[detUuid] = srv.id
                    }
                    val detXc = SmartChannelMapper.makeDeterministicChannelId(sourceId, "dsp:xc:${srv.id}")
                    if (detXc !in byDeterministicId) byDeterministicId[detXc] = srv.id
                }
                if (srv.id !in byId) byId[srv.id] = srv.id
                if (uuid.isNotEmpty() && uuid !in byUuidLower) byUuidLower[uuid] = srv.id
                val num = srv.channelNumber.trim()
                val name = srv.name.trim().lowercase()
                if (num.isNotEmpty() && name.isNotEmpty()) {
                    val pair = num to name
                    byNumAndName[pair] = if (pair in byNumAndName && byNumAndName[pair] != srv.id) null else srv.id
                }
                val tvg = srv.tvgId.trim().lowercase()
                if (tvg.isNotEmpty()) byTvgLower[tvg] = if (tvg in byTvgLower && byTvgLower[tvg] != srv.id) null else srv.id
                if (num.isNotEmpty()) {
                    uniqueByNum[num] = if (num in uniqueByNum) null else srv.id
                }
                if (name.isNotEmpty()) {
                    uniqueByName[name] = if (name in uniqueByName) null else srv.id
                }
            }
        }

        fun resolve(channel: ChannelEntity): Int? {
            if (byId.isEmpty()) return null
            if (channel.channelId.isNotBlank() && channel.sourceId.isNotBlank() && channel.sourceId == sourceId) {
                byDeterministicId[channel.channelId]?.let { return it }
            }
            val key = DispatcharrUrls.channelKeyFromStreamUrl(channel.streamRef)
            if (!key.isNullOrBlank()) {
                if (key.startsWith("xc:")) {
                    val numericId = key.removePrefix("xc:").toIntOrNull()
                    if (numericId != null) byId[numericId]?.let { return it }
                } else {
                    byUuidLower[key.lowercase()]?.let { return it }
                }
            }
            val normTitle = channel.title.trim().lowercase()
            val normTvg = channel.tvgId.trim().lowercase()
            val normNum = channel.channelNumber?.toString()?.trim().orEmpty()

            if (normNum.isNotEmpty() && normTitle.isNotEmpty()) {
                if ((normNum to normTitle) in byNumAndName) return byNumAndName[normNum to normTitle]
            }
            if (normTvg.isNotEmpty()) {
                if (normTvg in byTvgLower) return byTvgLower[normTvg]
            }
            if (normNum.isNotEmpty()) {
                uniqueByNum[normNum]?.let { return it }
            }
            if (normTitle.isNotEmpty()) {
                uniqueByName[normTitle]?.let { return it }
            }
            return null
        }
    }

    private class CachedIndex(
        val sourceId: String,
        val snapshot: List<DispatcharrServerChannel>,
        val isImmutable: Boolean,
        val size: Int,
        val first: DispatcharrServerChannel?,
        val last: DispatcharrServerChannel?,
        val index: Index,
    )

    @Volatile
    private var lastCachedIndex: CachedIndex? = null

    private fun matchesCachedSnapshot(
        cached: CachedIndex,
        srcId: String,
        serverChannels: List<DispatcharrServerChannel>,
    ): Boolean {
        if (cached.sourceId != srcId || cached.snapshot !== serverChannels) return false
        if (cached.isImmutable) return true
        return cached.size == serverChannels.size &&
            cached.first === serverChannels.firstOrNull() &&
            cached.last === serverChannels.lastOrNull()
    }

    fun resolveServerChannelId(
        channel: ChannelEntity,
        serverChannels: List<DispatcharrServerChannel>,
    ): Int? {
        if (serverChannels.isEmpty()) return null
        val srcId = channel.sourceId
        val cached = lastCachedIndex
        val index = if (cached != null && matchesCachedSnapshot(cached, srcId, serverChannels)) {
            cached.index
        } else {
            val built = Index(srcId, serverChannels)
            lastCachedIndex = CachedIndex(
                sourceId = srcId,
                snapshot = serverChannels,
                isImmutable = serverChannels is ImmutableServerChannelList,
                size = serverChannels.size,
                first = serverChannels.firstOrNull(),
                last = serverChannels.lastOrNull(),
                index = built,
            )
            built
        }
        return index.resolve(channel)
    }
}

/** Read-only snapshot wrapper guaranteeing O(1) reference-identity cache hits in [DispatcharrChannelMatcher]. */
private class ImmutableServerChannelList(
    private val items: List<DispatcharrServerChannel>,
) : AbstractList<DispatcharrServerChannel>(), RandomAccess {
    override val size: Int get() = items.size
    override fun get(index: Int): DispatcharrServerChannel = items[index]
}

/** Thrown when Dispatcharr timeout reconciliation finds multiple plausible matching recordings (D01). */
class DispatcharrBookingAmbiguousException(
    val candidates: List<DispatcharrServerRecording>,
    message: String = "Multiple active Dispatcharr recordings matched pending booking",
) : IOException(message)

/**
 * Reconciles ambiguous schedule failures/timeouts against GET `/api/channels/recordings/` before retrying,
 * preventing duplicate remote DVR jobs on transient socket failures.
 */
object DispatcharrDvrReconciler {
    const val MAX_BACKWARD_START_DRIFT_SEC: Long = 15L
    const val MAX_FORWARD_START_CLAMP_SEC: Long = 30L

    sealed class ReconcileResult {
        data class Matched(val recording: DispatcharrServerRecording, val tier: Int) : ReconcileResult()
        data class Ambiguous(val candidates: List<DispatcharrServerRecording>) : ReconcileResult()
        data object NotFound : ReconcileResult()
    }

    /**
     * 3-tier strict reconciliation for active (`SCHEDULED`/`RECORDING`) bookings on [channelId]:
     * - Tier 1: Exact non-blank [clientRequestId] correlation (`custom_properties.dialbird_request_id`).
     * - Tier 2: Exact `(startEpochSec, endEpochSec)` window match (preserving renamed-title matching).
     * - Tier 3: Bounded server start-time clamp/drift (`rec.endEpochSec == endEpochSec` strictly,
     *   `rec.startEpochSec in (startEpochSec - 15)..(startEpochSec + 30)` and `< rec.endEpochSec`,
     *   case-insensitive non-blank title match).
     */
    fun reconcileActiveRecording(
        recordings: List<DispatcharrServerRecording>,
        channelId: Int,
        startEpochSec: Long,
        endEpochSec: Long,
        title: String = "",
        clientRequestId: String = "",
    ): ReconcileResult {
        if (endEpochSec <= startEpochSec) return ReconcileResult.NotFound
        val activeOnChannel = recordings.filter { rec ->
            rec.channelId == channelId &&
                (rec.status == DispatcharrRecordingStatus.SCHEDULED ||
                    rec.status == DispatcharrRecordingStatus.RECORDING)
        }
        if (activeOnChannel.isEmpty()) return ReconcileResult.NotFound

        val cleanReqId = clientRequestId.trim()
        if (cleanReqId.isNotEmpty()) {
            val reqMatches = activeOnChannel.filter { rec ->
                rec.clientRequestId.trim() == cleanReqId
            }
            if (reqMatches.size == 1) return ReconcileResult.Matched(reqMatches.single(), tier = 1)
            if (reqMatches.size > 1) return ReconcileResult.Ambiguous(reqMatches)
        }

        // Requests and responses use whole seconds. The endpoints already include padding,
        // so even consecutive episodes with the same title can overlap substantially.
        val exactMatches = activeOnChannel.filter { rec ->
            rec.startEpochSec == startEpochSec && rec.endEpochSec == endEpochSec
        }
        if (exactMatches.size == 1) return ReconcileResult.Matched(exactMatches.single(), tier = 2)
        if (exactMatches.size > 1) return ReconcileResult.Ambiguous(exactMatches)

        val cleanTitle = title.trim()
        if (cleanTitle.isNotEmpty()) {
            val minStart = startEpochSec - MAX_BACKWARD_START_DRIFT_SEC
            val maxStart = startEpochSec + MAX_FORWARD_START_CLAMP_SEC
            val clampedMatches = activeOnChannel.filter { rec ->
                rec.endEpochSec == endEpochSec &&
                    rec.startEpochSec < rec.endEpochSec &&
                    rec.startEpochSec in minStart..maxStart &&
                    rec.title.trim().equals(cleanTitle, ignoreCase = true)
            }
            if (clampedMatches.size == 1) return ReconcileResult.Matched(clampedMatches.single(), tier = 3)
            if (clampedMatches.size > 1) return ReconcileResult.Ambiguous(clampedMatches)
        }

        return ReconcileResult.NotFound
    }

    fun findMatchingActiveRecording(
        existing: List<DispatcharrServerRecording>,
        channelId: Int,
        startEpochSec: Long,
        endEpochSec: Long,
        title: String = "",
        clientRequestId: String = "",
    ): DispatcharrServerRecording? =
        (reconcileActiveRecording(
            recordings = existing,
            channelId = channelId,
            startEpochSec = startEpochSec,
            endEpochSec = endEpochSec,
            title = title,
            clientRequestId = clientRequestId,
        ) as? ReconcileResult.Matched)?.recording
}

class DispatcharrDvrClient(private val http: IptvHttpClient = IptvHttpClient()) {
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; isLenient = true }

    private class TokenSession(initialToken: String) {
        var activeToken: String = initialToken.trim()
    }

    companion object {
        private const val MAX_JSON_BYTES: Long = 2L * 1024L * 1024L
        private const val SERVER_CHANNEL_CACHE_TTL_MS: Long = 3L * 60_000L
        private const val LOGIN_CACHE_TTL_MS: Long = 15L * 60_000L
        private const val MAX_CACHED_LOGINS: Int = 16
        private const val TIMEOUT_MS: Long = 15_000L
        private const val MAX_PAGINATION_PAGES: Int = 200
        private const val JSON_MEDIA_TYPE = "application/json; charset=utf-8"
        private val ISO_FLEX_RE = Regex(
            """^(\d{4})-(\d{2})-(\d{2})[T ](\d{2}):(\d{2}):(\d{2})(?:\.(\d+))?(?:([zZ])|([+-])(\d{2}):?(\d{2}))?$""",
        )
        private val SCHEME_PREFIX_RE = Regex("""^[A-Za-z][A-Za-z0-9+.\-]*://""")

        /**
         * Computes a deterministic, credential-free SHA-256 hex destination binding key (D01)
         * from the normalized Dispatcharr server origin (`scheme`, `host`, effective `port`,
         * trimmed base `path`) plus normalized `accountIdentity` and `profileId`.
         *
         * Strips userinfo, query parameters, fragments, and trailing slashes; never embeds
         * tokens, passwords, or raw credentials in the digest input or output.
         * Returns `""` when [baseUrl] is blank or not a valid HTTP(S) URL.
         */
        fun computeDestinationBindingKey(
            baseUrl: String,
            accountIdentity: String = "",
            profileId: String = "",
        ): String {
            val trimmed = baseUrl.trim()
            if (trimmed.isEmpty()) return ""
            val candidate = if (SCHEME_PREFIX_RE.containsMatchIn(trimmed)) trimmed else "http://$trimmed"
            val rawParsed = candidate.toParsedHttpUrlOrNull() ?: return ""

            val strippedParsed = ParsedHttpUrl.Builder()
                .scheme(rawParsed.scheme)
                .host(rawParsed.host)
                .port(rawParsed.port)
                .apply {
                    for (seg in rawParsed.pathSegments) {
                        if (seg.isNotEmpty()) addPathSegment(seg)
                    }
                }
                .build()

            val normalizedInput = DispatcharrUrls.normalizeBaseUrl(strippedParsed.toString())
            val effectiveParsed = normalizedInput?.baseUrl?.toParsedHttpUrlOrNull() ?: strippedParsed

            val scheme = effectiveParsed.scheme.lowercase()
            val host = effectiveParsed.host.lowercase()
            val effectivePort = effectiveParsed.port
            val trimmedPath = effectiveParsed.encodedPath
                .trimEnd('/')
                .let { if (it == "/") "" else it }
                .lowercase()
            val normAccount = accountIdentity.trim().lowercase()
            val normProfile = profileId.trim()
                .ifEmpty { normalizedInput?.profileFromPath.orEmpty().trim() }
                .lowercase()

            val canonical = buildString {
                append("dsp-dest-v1:")
                append(scheme.length).append(':').append(scheme).append('|')
                append(host.length).append(':').append(host).append('|')
                append(effectivePort).append('|')
                append(trimmedPath.length).append(':').append(trimmedPath).append('|')
                append(normAccount.length).append(':').append(normAccount).append('|')
                append(normProfile.length).append(':').append(normProfile)
            }
            return sha256Hex(canonical)
        }

        private fun sha256Hex(input: String): String {
            val digest = PlatformCrypto.sha256(input.encodeToByteArray())
            val hex = "0123456789abcdef"
            return buildString(digest.size * 2) {
                for (b in digest) {
                    val v = b.toInt() and 0xFF
                    append(hex[v ushr 4])
                    append(hex[v and 0x0F])
                }
            }
        }

        fun formatIsoUtc(epochSec: Long): String {
            val dt = Instant.fromEpochSeconds(epochSec).toLocalDateTime(TimeZone.UTC)
            val y = dt.year.toString().padStart(4, '0')
            val mo = dt.month.number.toString().padStart(2, '0')
            val d = dt.day.toString().padStart(2, '0')
            val h = dt.hour.toString().padStart(2, '0')
            val mi = dt.minute.toString().padStart(2, '0')
            val s = dt.second.toString().padStart(2, '0')
            return "$y-$mo-${d}T$h:$mi:${s}Z"
        }

        fun parseIsoEpochSec(raw: String?): Long {
            val s = raw?.trim().orEmpty()
            if (s.isEmpty()) return 0L
            s.toLongOrNull()?.let { numeric ->
                return if (numeric > 10_000_000_000L) numeric / 1000L else numeric
            }
            runCatching { Instant.parse(s).epochSeconds }.getOrNull()?.let { return it }
            val m = ISO_FLEX_RE.matchEntire(s) ?: return 0L
            val y = m.groupValues[1].toIntOrNull() ?: return 0L
            val mo = m.groupValues[2].toIntOrNull() ?: return 0L
            val d = m.groupValues[3].toIntOrNull() ?: return 0L
            val hh = m.groupValues[4].toIntOrNull() ?: return 0L
            val mm = m.groupValues[5].toIntOrNull() ?: return 0L
            val ss = m.groupValues[6].toIntOrNull() ?: return 0L
            return runCatching {
                val offset = if (m.groupValues[9].isNotEmpty()) {
                    val sign = if (m.groupValues[9] == "-") -1 else 1
                    val oh = m.groupValues[10].toIntOrNull() ?: return 0L
                    val om = m.groupValues[11].toIntOrNull() ?: return 0L
                    UtcOffset(hours = sign * oh, minutes = sign * om)
                } else {
                    UtcOffset.ZERO
                }
                LocalDateTime(y, mo, d, hh, mm, ss).toInstant(offset).epochSeconds
            }.getOrDefault(0L)
        }

        fun hasDvrCredentials(secrets: SourceSecrets): Boolean =
            secrets.dispatcharrApiToken.trim().isNotEmpty() ||
                (secrets.dispatcharrApiUsername.trim().isNotEmpty() && secrets.dispatcharrApiPassword.trim().isNotEmpty())

        /** Attaches Bearer/API auth header ONLY when [playbackUrl] matches the Dispatcharr origin exactly. */
        fun buildAuthorizedPlaybackHeaders(
            cfg: DispatcharrConfig,
            playbackUrl: String,
            secrets: SourceSecrets,
        ): Map<String, String> {
            val authHeader = formatAuthHeaderValue(secrets.dispatcharrApiToken)
            if (authHeader.isEmpty()) return emptyMap()
            if (!DispatcharrUrls.isExactTokenOrigin(cfg.baseUrl, playbackUrl)) return emptyMap()
            val parsed = playbackUrl.trim().toParsedHttpUrlOrNull() ?: return emptyMap()
            if (StreamUrlResolver.isStrictHttpsCredentialsEnabled() &&
                !parsed.isHttps &&
                !StreamUrlResolver.isLoopbackHttpUrl(parsed)
            ) {
                return emptyMap()
            }
            return mapOf("Authorization" to authHeader)
        }

        fun formatAuthHeaderValue(rawToken: String): String {
            val clean = StreamUrlResolver.sanitizeHeaderValue(rawToken)
            if (clean.isEmpty()) return ""
            return if (clean.startsWith("Bearer ", ignoreCase = true) ||
                clean.startsWith("Token ", ignoreCase = true)
            ) {
                clean
            } else {
                "Bearer $clean"
            }
        }
    }

    suspend fun authenticateAndCheckCapability(
        cfg: DispatcharrConfig,
        secrets: SourceSecrets,
        userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
        onTokenRefreshed: suspend (String) -> Unit = {},
    ): DispatcharrDvrCapability {
        if (!hasDvrCredentials(secrets)) {
            return DispatcharrDvrCapability(
                authenticated = false,
                privilege = DispatcharrDvrPrivilege.UNKNOWN,
            )
        }
        val body = executeWithAuthRetry(
            cfg = cfg,
            secrets = secrets,
            url = DispatcharrUrls.meUrl(cfg),
            method = "GET",
            jsonBody = null,
            userAgent = userAgent,
            onTokenRefreshed = onTokenRefreshed,
        )
        return DispatcharrDvrPermissionPolicy.parseUserCapability(body)
    }

    private data class CachedServerChannels(
        val fetchedAtMs: Long,
        val channels: List<DispatcharrServerChannel>,
    )

    private val channelCacheLock = kotlinx.atomicfu.locks.SynchronizedObject()
    private val serverChannelCache = LinkedHashMap<String, CachedServerChannels>(8)

    suspend fun fetchServerChannels(
        cfg: DispatcharrConfig,
        secrets: SourceSecrets,
        userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
        forceRefresh: Boolean = false,
        onTokenRefreshed: suspend (String) -> Unit = {},
    ): List<DispatcharrServerChannel> = fetchServerChannelsWithSession(
        cfg = cfg,
        secrets = secrets,
        userAgent = userAgent,
        forceRefresh = forceRefresh,
        onTokenRefreshed = onTokenRefreshed,
        tokenSession = TokenSession(secrets.dispatcharrApiToken),
    )

    private suspend fun fetchServerChannelsWithSession(
        cfg: DispatcharrConfig,
        secrets: SourceSecrets,
        userAgent: String,
        forceRefresh: Boolean,
        onTokenRefreshed: suspend (String) -> Unit,
        tokenSession: TokenSession,
    ): List<DispatcharrServerChannel> {
        val nowMs = Clock.System.now().toEpochMilliseconds()
        val cacheKey = DispatcharrUrls.channelsApiUrl(cfg)
        if (!forceRefresh) {
            val hit = kotlinx.atomicfu.locks.synchronized(channelCacheLock) {
                serverChannelCache[cacheKey]?.takeIf { nowMs - it.fetchedAtMs < SERVER_CHANNEL_CACHE_TTL_MS }
            }
            if (hit != null) return hit.channels
        }
        val out = ArrayList<DispatcharrServerChannel>()
        // M67: Request paginated 1000-row pages so large Dispatcharr lineups stay well under MAX_JSON_BYTES (2 MiB).
        val initialUrl = "${DispatcharrUrls.channelsApiUrl(cfg)}?page=1&page_size=1000"
        fetchPaginatedPages(
            cfg = cfg,
            secrets = secrets,
            initialUrl = initialUrl,
            userAgent = userAgent,
            onTokenRefreshed = onTokenRefreshed,
            tokenSession = tokenSession,
        ) { body ->
            val rows = parseChannelRows(body)
            if (rows.size != body.size) throw IOException("Invalid Dispatcharr channel")
            out.addAll(rows)
        }
        val snapshot: List<DispatcharrServerChannel> = ImmutableServerChannelList(out.toList())
        kotlinx.atomicfu.locks.synchronized(channelCacheLock) {
            if (serverChannelCache.size >= 8 && cacheKey !in serverChannelCache) {
                serverChannelCache.remove(serverChannelCache.keys.first())
            }
            serverChannelCache[cacheKey] = CachedServerChannels(nowMs, snapshot)
        }
        return snapshot
    }

    private suspend fun enrichMissingChannelNames(
        cfg: DispatcharrConfig,
        secrets: SourceSecrets,
        recordings: List<DispatcharrServerRecording>,
        userAgent: String,
        onTokenRefreshed: suspend (String) -> Unit,
        tokenSession: TokenSession,
    ): List<DispatcharrServerRecording> {
        if (recordings.none { it.channelName.isBlank() && it.channelId > 0 }) return recordings
        val nameById = try {
            fetchServerChannelsWithSession(
                cfg = cfg,
                secrets = secrets,
                userAgent = userAgent,
                forceRefresh = false,
                onTokenRefreshed = onTokenRefreshed,
                tokenSession = tokenSession,
            ).mapNotNull { ch -> ch.name.trim().takeIf { it.isNotEmpty() }?.let { ch.id to it } }.toMap()
        } catch (c: CancellationException) {
            throw c
        } catch (_: Exception) {
            return recordings
        }
        if (nameById.isEmpty()) return recordings
        return recordings.map { rec ->
            if (rec.channelName.isBlank() && rec.channelId > 0) {
                val resolved = nameById[rec.channelId]
                if (resolved != null) rec.copy(channelName = resolved) else rec
            } else {
                rec
            }
        }
    }

    suspend fun fetchRecordingForPlayback(
        cfg: DispatcharrConfig,
        secrets: SourceSecrets,
        recording: DispatcharrServerRecording,
        userAgent: String,
        onTokenRefreshed: suspend (String) -> Unit,
    ): DispatcharrServerRecording? {
        val tokenSession = TokenSession(secrets.dispatcharrApiToken)
        val body = executeWithAuthRetry(
            cfg = cfg,
            secrets = secrets,
            url = DispatcharrUrls.recordingDetailUrl(cfg, recording.id),
            method = "GET",
            jsonBody = null,
            userAgent = userAgent,
            onTokenRefreshed = onTokenRefreshed,
            tokenSession = tokenSession,
        )
        val obj = json.parseToJsonElement(body) as? JsonObject ?: return null
        val parsed = parseRecordingObject(cfg, obj, recording.sourceId, recording.sourceName)
            ?.takeIf { it.id == recording.id && it.channelId == recording.channelId && it.startEpochSec == recording.startEpochSec }
            ?: return null
        return enrichMissingChannelNames(
            cfg = cfg,
            secrets = secrets,
            recordings = listOf(parsed),
            userAgent = userAgent,
            onTokenRefreshed = onTokenRefreshed,
            tokenSession = tokenSession,
        ).single()
    }

    suspend fun listRecordings(
        cfg: DispatcharrConfig,
        secrets: SourceSecrets,
        sourceId: String = "",
        sourceName: String = "",
        userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
        onTokenRefreshed: suspend (String) -> Unit = {},
    ): List<DispatcharrServerRecording> = listRecordingsWithSession(
        cfg = cfg,
        secrets = secrets,
        tokenSession = TokenSession(secrets.dispatcharrApiToken),
        sourceId = sourceId,
        sourceName = sourceName,
        userAgent = userAgent,
        onTokenRefreshed = onTokenRefreshed,
    )

    private suspend fun listRecordingsWithSession(
        cfg: DispatcharrConfig,
        secrets: SourceSecrets,
        tokenSession: TokenSession,
        sourceId: String,
        sourceName: String,
        userAgent: String,
        onTokenRefreshed: suspend (String) -> Unit,
    ): List<DispatcharrServerRecording> {
        val out = ArrayList<DispatcharrServerRecording>()
        fetchPaginatedPages(
            cfg = cfg,
            secrets = secrets,
            tokenSession = tokenSession,
            initialUrl = DispatcharrUrls.recordingsApiUrl(cfg),
            userAgent = userAgent,
            onTokenRefreshed = onTokenRefreshed,
        ) { body ->
            val rows = parseRecordingRows(cfg, body, sourceId, sourceName)
            if (rows.size != body.size) throw IOException("Invalid Dispatcharr recording")
            out.addAll(rows)
        }
        return enrichMissingChannelNames(
            cfg = cfg,
            secrets = secrets,
            recordings = out,
            userAgent = userAgent,
            onTokenRefreshed = onTokenRefreshed,
            tokenSession = tokenSession,
        )
    }

    private suspend fun fetchPaginatedPages(
        cfg: DispatcharrConfig,
        secrets: SourceSecrets,
        initialUrl: String,
        userAgent: String,
        onTokenRefreshed: suspend (String) -> Unit,
        tokenSession: TokenSession = TokenSession(secrets.dispatcharrApiToken),
        onPageBody: (JsonArray) -> Unit,
    ) {
        var nextUrl: String? = initialUrl
        val seen = HashSet<String>(4)
        var page = 0
        while (nextUrl != null && page < MAX_PAGINATION_PAGES) {
            val cur = nextUrl
            if (!seen.add(cur)) throw IOException("Repeated Dispatcharr page")
            page++
            val body = executeWithAuthRetry(
                cfg = cfg,
                secrets = secrets,
                url = cur,
                method = "GET",
                jsonBody = null,
                userAgent = userAgent,
                onTokenRefreshed = onTokenRefreshed,
                tokenSession = tokenSession,
            )
            val pageJson = runCatching { json.parseToJsonElement(body) }.getOrNull()
                ?: throw IOException("Invalid Dispatcharr response")
            val items = extractItemsArray(pageJson) ?: throw IOException("Missing Dispatcharr results")
            onPageBody(items)
            val obj = pageJson as? JsonObject
            val link = obj?.get("next")
            if (link != null && link !is kotlinx.serialization.json.JsonNull &&
                (link !is JsonPrimitive || !link.isString || link.content.isBlank())) {
                throw IOException("Invalid Dispatcharr pagination link")
            }
            val rawNext = obj?.stringOrNull("next")
            val resolvedNext = if (!rawNext.isNullOrBlank()) {
                cur.toParsedHttpUrlOrNull()?.resolve(rawNext)?.toString()
            } else {
                null
            }
            val upgradedNext = resolvedNext?.let { DispatcharrUrls.upgradeToBaseScheme(cfg, it) }
            nextUrl = if (upgradedNext != null && DispatcharrUrls.isExactTokenOrigin(cfg.baseUrl, upgradedNext)) {
                upgradedNext
            } else {
                if (!rawNext.isNullOrBlank()) throw okio.IOException("Invalid Dispatcharr pagination origin")
                null
            }
        }
        if (nextUrl != null) throw IOException("Incomplete Dispatcharr pagination")
    }

    suspend fun scheduleRecording(
        cfg: DispatcharrConfig,
        secrets: SourceSecrets,
        channelId: Int,
        title: String,
        startEpochSec: Long,
        endEpochSec: Long,
        sourceId: String = "",
        sourceName: String = "",
        userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
        onTokenRefreshed: suspend (String) -> Unit = {},
        clientRequestId: String = "",
    ): DispatcharrServerRecording {
        val safeEnd = maxOf(endEpochSec, startEpochSec + 60L)
        val cleanReqId = clientRequestId.trim().take(128)
        val tokenSession = TokenSession(secrets.dispatcharrApiToken)
        suspend fun reconcileExisting(): DispatcharrDvrReconciler.ReconcileResult {
            val current = listRecordingsWithSession(cfg, secrets, tokenSession, sourceId, sourceName, userAgent, onTokenRefreshed)
            return DispatcharrDvrReconciler.reconcileActiveRecording(
                recordings = current,
                channelId = channelId,
                startEpochSec = startEpochSec,
                endEpochSec = safeEnd,
                title = title,
                clientRequestId = cleanReqId,
            )
        }
        suspend fun reconcileExistingSafe(): DispatcharrDvrReconciler.ReconcileResult? = try {
            reconcileExisting()
        } catch (c: CancellationException) {
            throw c
        } catch (_: Exception) {
            null
        }
        when (val pre = reconcileExisting()) {
            is DispatcharrDvrReconciler.ReconcileResult.Matched -> return pre.recording
            is DispatcharrDvrReconciler.ReconcileResult.Ambiguous -> throw DispatcharrBookingAmbiguousException(pre.candidates)
            DispatcharrDvrReconciler.ReconcileResult.NotFound -> Unit
        }

        val payload = buildJsonObject {
            put("channel", channelId)
            put("start_time", formatIsoUtc(startEpochSec))
            put("end_time", formatIsoUtc(safeEnd))
            val cleanTitle = title.trim().take(160)
            if (cleanTitle.isNotEmpty()) {
                put("title", cleanTitle)
            }
            if (cleanTitle.isNotEmpty() || cleanReqId.isNotEmpty()) {
                // 0.34 stores manual metadata here. A program object would apply server padding again.
                put("custom_properties", buildJsonObject {
                    if (cleanTitle.isNotEmpty()) put("title", cleanTitle)
                    if (cleanReqId.isNotEmpty()) put("dialbird_request_id", cleanReqId)
                })
            }
        }.toString()

        try {
            val respBody = executeWithAuthRetry(
                cfg = cfg,
                secrets = secrets,
                url = DispatcharrUrls.recordingsApiUrl(cfg),
                method = "POST",
                jsonBody = payload,
                userAgent = userAgent,
                onTokenRefreshed = onTokenRefreshed,
                tokenSession = tokenSession,
            )
            val obj = runCatching { json.parseToJsonElement(respBody) as? JsonObject }.getOrNull()
            val created = obj?.let { parseRecordingObject(cfg, it, sourceId = sourceId, sourceName = sourceName) }
            if (created != null) return created
            return when (val postCheck = reconcileExisting()) {
                is DispatcharrDvrReconciler.ReconcileResult.Matched -> postCheck.recording
                is DispatcharrDvrReconciler.ReconcileResult.Ambiguous -> throw DispatcharrBookingAmbiguousException(postCheck.candidates)
                DispatcharrDvrReconciler.ReconcileResult.NotFound ->
                    throw IOException("Scheduled recording could not be confirmed")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: DispatcharrBookingAmbiguousException) {
            throw e
        } catch (e: Exception) {
            if (e is DispatcharrHttpException && e.code in setOf(400, 401, 403, 404)) {
                throw e
            }
            when (val reconciled = reconcileExistingSafe()) {
                is DispatcharrDvrReconciler.ReconcileResult.Matched -> return reconciled.recording
                is DispatcharrDvrReconciler.ReconcileResult.Ambiguous -> throw DispatcharrBookingAmbiguousException(reconciled.candidates)
                else -> throw e
            }
        }
    }

    suspend fun stopRecording(
        cfg: DispatcharrConfig,
        secrets: SourceSecrets,
        recordingId: Long,
        userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
        onTokenRefreshed: suspend (String) -> Unit = {},
    ) {
        executeWithAuthRetry(
            cfg = cfg,
            secrets = secrets,
            url = DispatcharrUrls.recordingStopUrl(cfg, recordingId),
            method = "POST",
            jsonBody = "{}",
            userAgent = userAgent,
            onTokenRefreshed = onTokenRefreshed,
        )
    }

    suspend fun deleteRecording(
        cfg: DispatcharrConfig,
        secrets: SourceSecrets,
        recordingId: Long,
        userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
        onTokenRefreshed: suspend (String) -> Unit = {},
    ) {
        executeWithAuthRetry(
            cfg = cfg,
            secrets = secrets,
            url = DispatcharrUrls.recordingDetailUrl(cfg, recordingId),
            method = "DELETE",
            jsonBody = null,
            userAgent = userAgent,
            onTokenRefreshed = onTokenRefreshed,
        )
    }

    private suspend fun executeWithAuthRetry(
        cfg: DispatcharrConfig,
        secrets: SourceSecrets,
        url: String,
        method: String,
        jsonBody: String?,
        userAgent: String,
        onTokenRefreshed: suspend (String) -> Unit,
        tokenSession: TokenSession = TokenSession(secrets.dispatcharrApiToken),
    ): String {
        val hasLogin = secrets.dispatcharrApiUsername.isNotBlank() && secrets.dispatcharrApiPassword.isNotBlank()
        var mayRenew = hasLogin
        suspend fun renew() {
            val (token, issuedNow) = renewToken(cfg, secrets, tokenSession.activeToken, userAgent)
            tokenSession.activeToken = token
            // A token that another call obtained may have expired since. One just issued has not.
            mayRenew = !issuedNow
            onTokenRefreshed(token)
        }
        if (tokenSession.activeToken.isEmpty() && hasLogin) renew()
        if (tokenSession.activeToken.isEmpty()) throw DispatcharrHttpException(401)
        while (true) {
            try {
                return executeRaw(cfg, url, method, jsonBody, tokenSession.activeToken, userAgent)
            } catch (e: DispatcharrHttpException) {
                if (e.code != 401 || !mayRenew) throw e
                renew()
            }
        }
    }

    private class Login(val baseUrl: String) {
        val mutex = Mutex()
        var token = ""
        var issuedAtElapsedMs = 0L

        @Volatile
        var lastAccessElapsedMs = 0L
    }

    private val loginCacheLock = kotlinx.atomicfu.locks.SynchronizedObject()
    private val logins = BoundedLruCache<String, Login>(initialCapacity = 8, maxEntries = MAX_CACHED_LOGINS)

    /** Evicts all cached Dispatcharr JWT logins (e.g. on credential reset or sign-out). */
    fun clearCachedLogins() {
        kotlinx.atomicfu.locks.synchronized(loginCacheLock) {
            logins.clear()
        }
    }

    /** Evicts cached Dispatcharr JWT logins associated with [baseUrl] (e.g. on source edit/delete). */
    fun evictCachedLogins(baseUrl: String) {
        val normalizedBase = normalizeLoginBaseKey(baseUrl)
        if (normalizedBase.isEmpty()) return
        kotlinx.atomicfu.locks.synchronized(loginCacheLock) {
            for ((key, entry) in logins.entriesSnapshot()) {
                if (entry.baseUrl == normalizedBase) {
                    logins.remove(key)
                }
            }
        }
    }

    private fun normalizeLoginBaseKey(baseUrl: String): String {
        val trimmed = baseUrl.trim()
        if (trimmed.isEmpty()) return ""
        val candidate = if (SCHEME_PREFIX_RE.containsMatchIn(trimmed)) trimmed else "http://$trimmed"
        val rawParsed = candidate.toParsedHttpUrlOrNull()
            ?: return trimmed.trimEnd('/').lowercase()
        val stripped = ParsedHttpUrl.Builder()
            .scheme(rawParsed.scheme)
            .host(rawParsed.host)
            .port(rawParsed.port)
            .apply {
                for (seg in rawParsed.pathSegments) {
                    if (seg.isNotEmpty()) addPathSegment(seg)
                }
            }
            .build()
        val normalized = DispatcharrUrls.normalizeBaseUrl(stripped.toString())
        val effective = normalized?.baseUrl?.toParsedHttpUrlOrNull() ?: stripped
        val path = effective.encodedPath.trimEnd('/').let { if (it == "/") "" else it }.lowercase()
        val defaultPort = if (effective.scheme.equals("https", ignoreCase = true)) 443 else 80
        val portSuffix = if (effective.port == defaultPort) "" else ":${effective.port}"
        return "${effective.scheme.lowercase()}://${effective.host.lowercase()}$portSuffix$path"
    }

    private fun loginCacheKey(normalizedBase: String, username: String, password: String): String {
        val digest = PlatformCrypto.sha256("$normalizedBase\u0000$username\u0000$password".encodeToByteArray())
        val hex = "0123456789abcdef"
        return buildString(digest.size * 2) {
            for (b in digest) {
                val v = b.toInt() and 0xFF
                append(hex[v ushr 4])
                append(hex[v and 0x0F])
            }
        }
    }

    /** Returns a token other than [refused] and whether it is new, so that parallel calls share one sign-in. */
    private suspend fun renewToken(
        cfg: DispatcharrConfig,
        secrets: SourceSecrets,
        refused: String,
        userAgent: String,
    ): Pair<String, Boolean> {
        val username = secrets.dispatcharrApiUsername.trim()
        val password = secrets.dispatcharrApiPassword.trim()
        val normalizedBase = normalizeLoginBaseKey(cfg.baseUrl)
        val cacheKey = loginCacheKey(normalizedBase, username, password)
        val nowMs = platformElapsedRealtimeMs()
        val login = kotlinx.atomicfu.locks.synchronized(loginCacheLock) {
            for ((k, existing) in logins.entriesSnapshot()) {
                if (k != cacheKey && !existing.mutex.isLocked && nowMs - existing.lastAccessElapsedMs >= LOGIN_CACHE_TTL_MS) {
                    logins.remove(k)
                }
            }
            logins.getOrPut(cacheKey) { Login(normalizedBase) }.also {
                it.lastAccessElapsedMs = nowMs
            }
        }
        return login.mutex.withLock {
            val checkNowMs = platformElapsedRealtimeMs()
            val fresh = login.token.isNotEmpty() &&
                login.token != refused &&
                checkNowMs - login.issuedAtElapsedMs < LOGIN_CACHE_TTL_MS
            if (fresh) {
                login.lastAccessElapsedMs = checkNowMs
                return@withLock login.token to false
            }
            val issued = loginJwt(cfg, username, password, userAgent)
            val issuedAtMs = platformElapsedRealtimeMs()
            login.token = issued
            login.issuedAtElapsedMs = issuedAtMs
            login.lastAccessElapsedMs = issuedAtMs
            issued to true
        }
    }

    private suspend fun loginJwt(
        cfg: DispatcharrConfig,
        username: String,
        password: String,
        userAgent: String,
    ): String {
        val tokenEndpoint = DispatcharrUrls.tokenUrl(cfg)
        val parsedEndpoint = tokenEndpoint.toParsedHttpUrlOrNull()
        if (StreamUrlResolver.isStrictHttpsCredentialsEnabled() &&
            parsedEndpoint != null &&
            !parsedEndpoint.isHttps &&
            !StreamUrlResolver.isLoopbackHttpUrl(parsedEndpoint)
        ) {
            throw CredentialTransportException(downgraded = false)
        }
        val bodyJson = buildJsonObject {
            put("username", username)
            put("password", password)
        }.toString()
        val resp = executeRaw(
            cfg = cfg,
            url = tokenEndpoint,
            method = "POST",
            jsonBody = bodyJson,
            bearerToken = null,
            userAgent = userAgent,
        )
        val obj = runCatching { json.parseToJsonElement(resp) as? JsonObject }.getOrNull()
            ?: throw IOException("Invalid token response")
        val access = obj.stringOrNull("access")
            ?: obj.stringOrNull("token")
            ?: obj.stringOrNull("key")
            ?: throw DispatcharrHttpException(401)
        return access
    }

    private suspend fun executeRaw(
        cfg: DispatcharrConfig,
        url: String,
        method: String,
        jsonBody: String?,
        bearerToken: String?,
        userAgent: String,
    ): String {
        val parsed = url.toParsedHttpUrlOrNull() ?: throw IOException("Invalid Dispatcharr URL")
        val lan = StreamUrlResolver.isPrivateLanHostString(parsed.host)
        val hdrs = LinkedHashMap<String, String>().apply {
            put("Accept", "application/json")
            if (!bearerToken.isNullOrBlank() && DispatcharrUrls.isExactTokenOrigin(cfg.baseUrl, url)) {
                val auth = formatAuthHeaderValue(bearerToken)
                if (auth.isNotEmpty()) put("Authorization", auth)
            }
        }
        val methodUpper = method.uppercase()
        val bodyBytes = when (methodUpper) {
            "GET" -> null
            "POST" -> (jsonBody ?: "{}").encodeToByteArray()
            else -> jsonBody?.encodeToByteArray()
        }
        val resp = http.executeRawAsync(
            HttpRequestSpec(
                url = parsed.toString(),
                method = methodUpper,
                rejectMethodRewrite = methodUpper != "GET",
                headers = hdrs,
                userAgent = userAgent,
                rawBody = bodyBytes,
                contentType = if (bodyBytes != null) JSON_MEDIA_TYPE else null,
                zonePolicy = IptvHttpClient.OriginZonePolicy(allowPrivateLan = lan, lanOnly = lan, rootOriginHost = parsed.host),
                callTimeoutMs = TIMEOUT_MS,
                maxResponseBytes = MAX_JSON_BYTES,
            ),
        )
        if (resp.code !in 200..299) throw DispatcharrHttpException(resp.code)
        // A proxy serving an interactive login page did not acknowledge the mutation.
        if (methodUpper != "GET" && resp.bodyText.trimStart().startsWith("<")) {
            throw IOException("Unexpected response to Dispatcharr operation")
        }
        return resp.bodyText
    }

    fun parseChannels(rawJson: String): List<DispatcharrServerChannel> {
        val elem = runCatching { json.parseToJsonElement(rawJson) }.getOrNull() ?: return emptyList()
        val array = extractItemsArray(elem) ?: return emptyList()
        return parseChannelRows(array)
    }

    private fun parseChannelRows(array: JsonArray): List<DispatcharrServerChannel> {
        return array.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val id = obj.intOrNull("id") ?: return@mapNotNull null
            val number = obj["channel_number"] as? JsonPrimitive
            DispatcharrServerChannel(
                id = id,
                uuid = obj.stringOrNull("uuid").orEmpty(),
                channelNumber = obj.stringOrNull("channel_number")
                    ?: number?.content?.takeIf { it.toDoubleOrNull() != null }?.removeSuffix(".0").orEmpty(),
                name = obj.stringOrNull("name").orEmpty(),
                tvgId = obj.stringOrNull("tvg_id").orEmpty(),
            )
        }
    }

    fun parseRecordings(
        cfg: DispatcharrConfig,
        rawJson: String,
        sourceId: String = "",
        sourceName: String = "",
    ): List<DispatcharrServerRecording> {
        val elem = runCatching { json.parseToJsonElement(rawJson) }.getOrNull() ?: return emptyList()
        val array = extractItemsArray(elem) ?: return emptyList()
        return parseRecordingRows(cfg, array, sourceId, sourceName)
    }

    private fun parseRecordingRows(cfg: DispatcharrConfig, array: JsonArray, sourceId: String, sourceName: String): List<DispatcharrServerRecording> {
        return array.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            parseRecordingObject(cfg, obj, sourceId = sourceId, sourceName = sourceName)
        }
    }

    private fun parseRecordingObject(
        cfg: DispatcharrConfig,
        obj: JsonObject,
        sourceId: String,
        sourceName: String,
    ): DispatcharrServerRecording? {
        val id = obj.longOrNull("id") ?: return null
        val channelObj = obj["channel"] as? JsonObject
        val channelId = obj.intOrNull("channel")
            ?: obj.intOrNull("channel_id")
            ?: channelObj?.intOrNull("id")
            ?: 0
        val channelName = obj.stringOrNull("channel_name")
            ?: channelObj?.stringOrNull("name")
            ?: ""
        val customProps = obj["custom_properties"] as? JsonObject
        val title = obj.stringOrNull("title")
            ?: customProps?.stringOrNull("title")
            ?: (customProps?.get("program") as? JsonObject)?.stringOrNull("title")
            ?: obj.stringOrNull("name")
            ?: channelName.ifBlank { "Recording #$id" }
        // The API can return ISO text or numeric epochs. Preserve either form for exact retry matching.
        val startEpoch = parseIsoEpochSec(obj.stringOrNull("start_time") ?: obj.longOrNull("start_time")?.toString())
        val endEpoch = parseIsoEpochSec(obj.stringOrNull("end_time") ?: obj.longOrNull("end_time")?.toString())
        val statusStr = obj.stringOrNull("status") ?: obj.stringOrNull("state")
            ?: customProps?.stringOrNull("status")
        // Dispatcharr creates the task before its worker writes the first status.
        val status = if (statusStr == null && "task_id" in obj && startEpoch > 0 &&
            endEpoch > startEpoch && endEpoch > Clock.System.now().epochSeconds
        ) {
            DispatcharrRecordingStatus.SCHEDULED
        } else {
            DispatcharrDvrPermissionPolicy.parseRecordingStatus(statusStr)
        }
        val err = obj.stringOrNull("error")
            ?: obj.stringOrNull("error_message")
            ?: customProps?.stringOrNull("error")
            ?: customProps?.stringOrNull("interrupted_reason")
            ?: ""
        val rawFile = obj.stringOrNull("file_url") ?: customProps?.stringOrNull("file_url")
        val fileEndpoint = DispatcharrUrls.recordingFileUrl(cfg, id)
        val bytesWritten = customProps?.longOrNull("bytes_written")
        val hasExplicitFileUrl = !rawFile.isNullOrBlank()
        val resolvedFileUrl = when {
            status == DispatcharrRecordingStatus.STOPPED &&
                ((bytesWritten != null && bytesWritten <= 0L) || (!hasExplicitFileUrl && bytesWritten == null)) -> ""
            rawFile == "/api/channels/recordings/$id/hls/index.m3u8" ->
                DispatcharrUrls.recordingDetailUrl(cfg, id) + "hls/index.m3u8"
            !rawFile.isNullOrBlank() -> {
                val upgraded = DispatcharrUrls.upgradeToBaseScheme(cfg, rawFile)
                val basePath = cfg.baseUrl.toParsedHttpUrlOrNull()?.encodedPath?.trimEnd('/').orEmpty()
                val upgradedPath = upgraded.toParsedHttpUrlOrNull()?.encodedPath.orEmpty()
                val insideBasePath = basePath.isEmpty() || upgradedPath == basePath || upgradedPath.startsWith("$basePath/")
                if (DispatcharrUrls.isExactTokenOrigin(cfg.baseUrl, upgraded) && insideBasePath) upgraded else fileEndpoint
            }
            else -> fileEndpoint
        }
        val clientRequestId = customProps?.stringOrNull("dialbird_request_id").orEmpty()
        return DispatcharrServerRecording(
            id = id,
            channelId = channelId,
            channelName = channelName,
            title = title,
            startEpochSec = startEpoch,
            endEpochSec = endEpoch,
            status = status,
            errorMessage = err,
            fileUrl = resolvedFileUrl,
            sourceId = sourceId,
            sourceName = sourceName,
            clientRequestId = clientRequestId,
        )
    }

    private fun extractItemsArray(elem: JsonElement): JsonArray? =
        when (elem) {
            is JsonArray -> elem
            is JsonObject -> elem["results"] as? JsonArray ?: elem["items"] as? JsonArray
            else -> null
        }
}

private fun JsonObject.stringOrNull(key: String): String? = jsonNonBlankStringOrNull(key)

private fun JsonObject.intOrNull(key: String): Int? = jsonIntOrNull(key)

private fun JsonObject.longOrNull(key: String): Long? = jsonLongOrNull(key)

private fun JsonObject.booleanOrNull(key: String): Boolean? = jsonBoolOrNull(key)
