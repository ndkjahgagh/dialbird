package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runInterruptible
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
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import kotlin.math.abs

enum class DispatcharrDvrPrivilege {
    UNKNOWN,
    NONE,
    VIEW,
    MANAGE,
}

enum class DispatcharrRecordingStatus {
    SCHEDULED,
    RECORDING,
    COMPLETED,
    FAILED,
    STOPPED,
    UNKNOWN,
}

data class DispatcharrDvrCapability(
    val authenticated: Boolean = false,
    val privilege: DispatcharrDvrPrivilege = DispatcharrDvrPrivilege.UNKNOWN,
    val userLevel: Int? = null,
    val errorMessage: String = "",
)

data class DispatcharrServerChannel(
    val id: Int,
    val uuid: String = "",
    val channelNumber: String = "",
    val name: String = "",
    val tvgId: String = "",
)

data class DispatcharrServerRecording(
    val id: Long,
    val channelId: Int,
    val channelName: String = "",
    val title: String = "",
    val startEpochSec: Long = 0L,
    val endEpochSec: Long = 0L,
    val status: DispatcharrRecordingStatus = DispatcharrRecordingStatus.UNKNOWN,
    val errorMessage: String = "",
    val fileUrl: String = "",
    val sourceId: String = "",
    val sourceName: String = "",
)

/** Pure permission/status parser for Dispatcharr `/api/accounts/users/me/` and recording payloads. */
object DispatcharrDvrPermissionPolicy {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true; coerceInputValues = true }

    fun parseUserCapability(rawJson: String): DispatcharrDvrCapability {
        val root = runCatching { json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull()
            ?: return DispatcharrDvrCapability(authenticated = false, privilege = DispatcharrDvrPrivilege.UNKNOWN)
        val userLevel = root.intOrNull("user_level")
        val isSuperuser = root.booleanOrNull("is_superuser") == true || root.booleanOrNull("is_staff") == true
        val explicitPerm = root.stringOrNull("dvr_permission")
            ?: (root["permissions"] as? JsonObject)?.stringOrNull("dvr")
            ?: (root["permissions"] as? JsonObject)?.stringOrNull("dvr_permission")

        val priv = when (explicitPerm?.trim()?.lowercase(Locale.US)) {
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
                    ?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.lowercase(Locale.US) }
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
        return DispatcharrDvrCapability(
            authenticated = true,
            privilege = priv,
            userLevel = userLevel,
        )
    }

    fun parseRecordingStatus(raw: String?): DispatcharrRecordingStatus =
        when (raw?.trim()?.lowercase(Locale.US)) {
            "scheduled", "pending", "queued" -> DispatcharrRecordingStatus.SCHEDULED
            "recording", "active", "in_progress", "running" -> DispatcharrRecordingStatus.RECORDING
            "completed", "finished", "done", "ready", "success" -> DispatcharrRecordingStatus.COMPLETED
            "failed", "error" -> DispatcharrRecordingStatus.FAILED
            "stopped", "cancelled", "canceled", "aborted" -> DispatcharrRecordingStatus.STOPPED
            else -> DispatcharrRecordingStatus.UNKNOWN
        }
}

/** Matches Dialbird Dispatcharr channels back to Dispatcharr REST integer channel IDs. */
object DispatcharrChannelMatcher {
    fun resolveServerChannelId(
        channel: ChannelEntity,
        serverChannels: List<DispatcharrServerChannel>,
    ): Int? {
        if (serverChannels.isEmpty()) return null
        val key = DispatcharrUrls.channelKeyFromStreamUrl(channel.streamRef)
        if (!key.isNullOrBlank()) {
            if (key.startsWith("xc:")) {
                val numericId = key.removePrefix("xc:").toIntOrNull()
                if (numericId != null) {
                    serverChannels.firstOrNull { it.id == numericId }?.let { return it.id }
                }
            } else {
                serverChannels.firstOrNull { it.uuid.equals(key, ignoreCase = true) }?.let { return it.id }
            }
        }
        val normTitle = channel.title.trim().lowercase(Locale.US)
        val normTvg = channel.tvgId.trim().lowercase(Locale.US)
        val normNum = channel.channelNumber?.toString()?.trim().orEmpty()

        if (normNum.isNotEmpty() && normTitle.isNotEmpty()) {
            serverChannels.firstOrNull {
                it.channelNumber.trim() == normNum && it.name.trim().lowercase(Locale.US) == normTitle
            }?.let { return it.id }
        }
        if (normTvg.isNotEmpty()) {
            serverChannels.firstOrNull { it.tvgId.trim().lowercase(Locale.US) == normTvg }?.let { return it.id }
        }
        if (normNum.isNotEmpty()) {
            val numberMatches = serverChannels.filter { it.channelNumber.trim() == normNum }
            if (numberMatches.size == 1) return numberMatches.first().id
        }
        if (normTitle.isNotEmpty()) {
            val nameMatches = serverChannels.filter { it.name.trim().lowercase(Locale.US) == normTitle }
            if (nameMatches.size == 1) return nameMatches.first().id
        }
        return null
    }
}

/**
 * Reconciles ambiguous schedule failures/timeouts against GET `/api/channels/recordings/` before retrying,
 * preventing duplicate remote DVR jobs on transient socket failures.
 */
object DispatcharrDvrReconciler {
    fun findMatchingActiveRecording(
        existing: List<DispatcharrServerRecording>,
        channelId: Int,
        startEpochSec: Long,
        endEpochSec: Long,
        title: String,
    ): DispatcharrServerRecording? {
        val cleanTitle = title.trim().lowercase(Locale.US)
        return existing.firstOrNull { rec ->
            if (rec.channelId != channelId) return@firstOrNull false
            if (rec.status != DispatcharrRecordingStatus.SCHEDULED &&
                rec.status != DispatcharrRecordingStatus.RECORDING
            ) {
                return@firstOrNull false
            }
            val startDiff = abs(rec.startEpochSec - startEpochSec)
            val endDiff = abs(rec.endEpochSec - endEpochSec)
            if (startDiff <= 120L && endDiff <= 120L) return@firstOrNull true
            cleanTitle.isNotEmpty() &&
                rec.title.trim().lowercase(Locale.US) == cleanTitle &&
                startDiff <= 600L
        }
    }
}

class DispatcharrDvrClient(private val http: IptvHttpClient = IptvHttpClient()) {
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; isLenient = true }

    companion object {
        private const val MAX_JSON_BYTES: Long = 2L * 1024L * 1024L
        private const val TIMEOUT_MS: Long = 15_000L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun formatIsoUtc(epochSec: Long): String {
            val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            return sdf.format(Date(epochSec * 1000L))
        }

        fun parseIsoEpochSec(raw: String?): Long {
            val s = raw?.trim().orEmpty()
            if (s.isEmpty()) return 0L
            s.toLongOrNull()?.let { numeric ->
                return if (numeric > 10_000_000_000L) numeric / 1000L else numeric
            }
            val normalized = s.replaceFirst(Regex("""([+-]\d{2}):(\d{2})$"""), "$1$2")
            val patterns = listOf(
                "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
                "yyyy-MM-dd'T'HH:mm:ss'Z'",
                "yyyy-MM-dd'T'HH:mm:ss.SSSZ",
                "yyyy-MM-dd'T'HH:mm:ssZ",
                "yyyy-MM-dd HH:mm:ss",
            )
            for (pat in patterns) {
                val parsed = runCatching {
                    SimpleDateFormat(pat, Locale.US).apply {
                        timeZone = TimeZone.getTimeZone("UTC")
                    }.parse(normalized)
                }.getOrNull()
                if (parsed != null) return parsed.time / 1000L
            }
            return 0L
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
            val rawTok = secrets.dispatcharrApiToken.trim()
            if (rawTok.isEmpty()) return emptyMap()
            if (!DispatcharrUrls.isExactTokenOrigin(cfg.baseUrl, playbackUrl)) return emptyMap()
            return mapOf("Authorization" to formatAuthHeaderValue(rawTok))
        }

        internal fun formatAuthHeaderValue(rawToken: String): String {
            val trimmed = rawToken.trim()
            return if (trimmed.startsWith("Bearer ", ignoreCase = true) ||
                trimmed.startsWith("Token ", ignoreCase = true)
            ) {
                trimmed
            } else {
                "Bearer $trimmed"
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

    suspend fun fetchServerChannels(
        cfg: DispatcharrConfig,
        secrets: SourceSecrets,
        userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
        onTokenRefreshed: suspend (String) -> Unit = {},
    ): List<DispatcharrServerChannel> {
        val out = ArrayList<DispatcharrServerChannel>()
        fetchPaginatedPages(
            cfg = cfg,
            secrets = secrets,
            initialUrl = DispatcharrUrls.channelsApiUrl(cfg),
            userAgent = userAgent,
            onTokenRefreshed = onTokenRefreshed,
        ) { body ->
            out.addAll(parseChannels(body))
        }
        return out
    }

    suspend fun listRecordings(
        cfg: DispatcharrConfig,
        secrets: SourceSecrets,
        sourceId: String = "",
        sourceName: String = "",
        userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
        onTokenRefreshed: suspend (String) -> Unit = {},
    ): List<DispatcharrServerRecording> {
        val out = ArrayList<DispatcharrServerRecording>()
        fetchPaginatedPages(
            cfg = cfg,
            secrets = secrets,
            initialUrl = DispatcharrUrls.recordingsApiUrl(cfg),
            userAgent = userAgent,
            onTokenRefreshed = onTokenRefreshed,
        ) { body ->
            out.addAll(parseRecordings(cfg, body, sourceId = sourceId, sourceName = sourceName))
        }
        return out
    }

    private suspend fun fetchPaginatedPages(
        cfg: DispatcharrConfig,
        secrets: SourceSecrets,
        initialUrl: String,
        userAgent: String,
        onTokenRefreshed: suspend (String) -> Unit,
        onPageBody: (String) -> Unit,
    ) {
        var nextUrl: String? = initialUrl
        val seen = HashSet<String>(4)
        var page = 0
        while (nextUrl != null && page < 20) {
            val cur = nextUrl
            if (!seen.add(cur)) break
            page++
            val body = executeWithAuthRetry(
                cfg = cfg,
                secrets = secrets,
                url = cur,
                method = "GET",
                jsonBody = null,
                userAgent = userAgent,
                onTokenRefreshed = onTokenRefreshed,
            )
            onPageBody(body)
            val obj = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()
            val rawNext = obj?.stringOrNull("next")
            val resolvedNext = if (!rawNext.isNullOrBlank()) {
                cur.toHttpUrlOrNull()?.resolve(rawNext)?.toString()
            } else {
                null
            }
            nextUrl = if (resolvedNext != null && DispatcharrUrls.isExactTokenOrigin(cfg.baseUrl, resolvedNext)) {
                resolvedNext
            } else {
                null
            }
        }
    }

    /**
     * Schedules a server-side DVR recording with idempotent reconciliation:
     * queries existing jobs first, then attempts POST, and if the POST response is lost/5xx/times out
     * checks GET `/api/channels/recordings/` before surfacing an error.
     */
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
    ): DispatcharrServerRecording {
        val safeEnd = maxOf(endEpochSec, startEpochSec + 60L)
        suspend fun findExisting(): DispatcharrServerRecording? {
            val current = listRecordings(cfg, secrets, sourceId, sourceName, userAgent, onTokenRefreshed)
            return DispatcharrDvrReconciler.findMatchingActiveRecording(
                existing = current,
                channelId = channelId,
                startEpochSec = startEpochSec,
                endEpochSec = safeEnd,
                title = title,
            )
        }
        runCatching { findExisting() }.getOrNull()?.let { return it }

        val payload = buildJsonObject {
            put("channel", channelId)
            put("start_time", formatIsoUtc(startEpochSec))
            put("end_time", formatIsoUtc(safeEnd))
            val cleanTitle = title.trim().take(160)
            if (cleanTitle.isNotEmpty()) put("title", cleanTitle)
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
            )
            val obj = runCatching { json.parseToJsonElement(respBody) as? JsonObject }.getOrNull()
            val created = obj?.let { parseRecordingObject(cfg, it, sourceId = sourceId, sourceName = sourceName) }
            if (created != null) return created
            return findExisting() ?: throw IOException("Scheduled recording could not be confirmed")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is DispatcharrHttpException && e.code in setOf(400, 401, 403, 404)) {
                throw e
            }
            // Uncertain failure (timeout, 5xx, reset): reconcile before declaring failure or retrying.
            runCatching { findExisting() }.getOrNull()?.let { return it }
            throw e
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
    ): String {
        var token = secrets.dispatcharrApiToken.trim()
        val hasLogin = secrets.dispatcharrApiUsername.trim().isNotEmpty() &&
            secrets.dispatcharrApiPassword.trim().isNotEmpty()
        if (token.isEmpty() && hasLogin) {
            token = loginJwt(cfg, secrets.dispatcharrApiUsername.trim(), secrets.dispatcharrApiPassword.trim(), userAgent)
            onTokenRefreshed(token)
        }
        if (token.isEmpty()) throw DispatcharrHttpException(401)
        try {
            return runInterruptible {
                executeRaw(cfg, url, method, jsonBody, token, userAgent)
            }
        } catch (e: DispatcharrHttpException) {
            if (e.code != 401 || !hasLogin) throw e
            val freshToken = loginJwt(cfg, secrets.dispatcharrApiUsername.trim(), secrets.dispatcharrApiPassword.trim(), userAgent)
            onTokenRefreshed(freshToken)
            return runInterruptible {
                executeRaw(cfg, url, method, jsonBody, freshToken, userAgent)
            }
        }
    }

    private suspend fun loginJwt(
        cfg: DispatcharrConfig,
        username: String,
        password: String,
        userAgent: String,
    ): String {
        val bodyJson = buildJsonObject {
            put("username", username)
            put("password", password)
        }.toString()
        val resp = runInterruptible {
            executeRaw(
                cfg = cfg,
                url = DispatcharrUrls.tokenUrl(cfg),
                method = "POST",
                jsonBody = bodyJson,
                bearerToken = null,
                userAgent = userAgent,
            )
        }
        val obj = runCatching { json.parseToJsonElement(resp) as? JsonObject }.getOrNull()
            ?: throw IOException("Invalid token response")
        val access = obj.stringOrNull("access")
            ?: obj.stringOrNull("token")
            ?: obj.stringOrNull("key")
            ?: throw DispatcharrHttpException(401)
        return access
    }

    private fun executeRaw(
        cfg: DispatcharrConfig,
        url: String,
        method: String,
        jsonBody: String?,
        bearerToken: String?,
        userAgent: String,
    ): String {
        val parsed = url.toHttpUrlOrNull() ?: throw IOException("Invalid Dispatcharr URL")
        val lan = StreamUrlResolver.isPrivateLanHostString(parsed.host)
        val safeUa = StreamUrlResolver.sanitizeHeaderValue(userAgent).ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
        val reqBuilder = Request.Builder()
            .url(parsed)
            .header("User-Agent", safeUa)
            .header("Accept", "application/json")
            .tag(
                IptvHttpClient.OriginZonePolicy::class.java,
                IptvHttpClient.OriginZonePolicy(allowPrivateLan = lan, lanOnly = lan, rootOriginHost = parsed.host),
            )
        if (!bearerToken.isNullOrBlank() && DispatcharrUrls.isExactTokenOrigin(cfg.baseUrl, url)) {
            reqBuilder.header("Authorization", formatAuthHeaderValue(bearerToken))
        }
        when (method.uppercase(Locale.US)) {
            "GET" -> reqBuilder.get()
            "DELETE" -> reqBuilder.delete(jsonBody?.toRequestBody(JSON_MEDIA_TYPE))
            "POST" -> reqBuilder.post((jsonBody ?: "{}").toRequestBody(JSON_MEDIA_TYPE))
            else -> reqBuilder.method(method.uppercase(Locale.US), jsonBody?.toRequestBody(JSON_MEDIA_TYPE))
        }
        val call = http.client.newCall(reqBuilder.build())
        call.timeout().timeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        SyncRequests.register(call)
        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) throw DispatcharrHttpException(resp.code)
                if (resp.code == 204 || method.equals("DELETE", ignoreCase = true)) {
                    val bodyBytes = resp.body?.bytes() ?: return ""
                    return String(bodyBytes, Charsets.UTF_8)
                }
                val source = resp.body?.source() ?: return ""
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16_384)
                var total = 0L
                while (true) {
                    SyncRequests.checkActive()
                    val n = source.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > MAX_JSON_BYTES) throw IOException("Dispatcharr API response exceeded limit")
                    out.write(buf, 0, n)
                }
                return out.toString(Charsets.UTF_8.name())
            }
        } finally {
            SyncRequests.unregister(call)
        }
    }

    internal fun parseChannels(rawJson: String): List<DispatcharrServerChannel> {
        val elem = runCatching { json.parseToJsonElement(rawJson) }.getOrNull() ?: return emptyList()
        val array = extractItemsArray(elem) ?: return emptyList()
        return array.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val id = obj.intOrNull("id") ?: return@mapNotNull null
            DispatcharrServerChannel(
                id = id,
                uuid = obj.stringOrNull("uuid").orEmpty(),
                channelNumber = obj.stringOrNull("channel_number")
                    ?: obj.intOrNull("channel_number")?.toString().orEmpty(),
                name = obj.stringOrNull("name").orEmpty(),
                tvgId = obj.stringOrNull("tvg_id").orEmpty(),
            )
        }
    }

    internal fun parseRecordings(
        cfg: DispatcharrConfig,
        rawJson: String,
        sourceId: String = "",
        sourceName: String = "",
    ): List<DispatcharrServerRecording> {
        val elem = runCatching { json.parseToJsonElement(rawJson) }.getOrNull() ?: return emptyList()
        val array = extractItemsArray(elem) ?: return emptyList()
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
            ?: obj.stringOrNull("name")
            ?: channelName.ifBlank { "Recording #$id" }
        val startEpoch = parseIsoEpochSec(obj.stringOrNull("start_time"))
        val endEpoch = parseIsoEpochSec(obj.stringOrNull("end_time"))
        val statusStr = obj.stringOrNull("status") ?: obj.stringOrNull("state")
        val status = DispatcharrDvrPermissionPolicy.parseRecordingStatus(statusStr)
        val err = obj.stringOrNull("error")
            ?: obj.stringOrNull("error_message")
            ?: customProps?.stringOrNull("error")
            ?: ""
        val rawFile = obj.stringOrNull("file_url")
        val resolvedFileUrl = when {
            !rawFile.isNullOrBlank() && DispatcharrUrls.isExactTokenOrigin(cfg.baseUrl, rawFile) -> rawFile
            else -> DispatcharrUrls.recordingFileUrl(cfg, id)
        }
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
        )
    }

    private fun extractItemsArray(elem: JsonElement): JsonArray? =
        when (elem) {
            is JsonArray -> elem
            is JsonObject -> elem["results"] as? JsonArray ?: elem["items"] as? JsonArray
            else -> null
        }
}

private fun JsonObject.stringOrNull(key: String): String? {
    val prim = this[key] as? JsonPrimitive ?: return null
    return if (prim.isString) prim.content.takeIf { it.isNotBlank() } else null
}

private fun JsonObject.intOrNull(key: String): Int? =
    (this[key] as? JsonPrimitive)?.intOrNull

private fun JsonObject.longOrNull(key: String): Long? =
    (this[key] as? JsonPrimitive)?.longOrNull

private fun JsonObject.booleanOrNull(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.booleanOrNull
