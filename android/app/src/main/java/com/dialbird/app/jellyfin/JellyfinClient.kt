package com.dialbird.app.jellyfin

import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.SyncRequests
import com.dialbird.app.player.DeviceMediaCapabilities
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Lightweight, zero-dependency Jellyfin REST client backed by Dialbird's shared SSRF-guarded OkHttpClient.
 * Keeps strictly bounded in-memory caches (<= 200 items) and zero persistence outside CredentialStore.
 */
class JellyfinClient(
    baseClient: OkHttpClient = IptvHttpClient.sharedBaseClient,
) {
    private val http: OkHttpClient = baseClient.newBuilder()
        .connectionPool(okhttp3.ConnectionPool(6, 30, TimeUnit.SECONDS))
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .callTimeout(35, TimeUnit.SECONDS)
        .build()

    private val cacheLock = Any()
    private val itemCache = object : LinkedHashMap<String, JellyfinItem>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, JellyfinItem>?): Boolean =
            size > MAX_CACHED_ITEMS
    }

    fun clearCache() {
        synchronized(cacheLock) { itemCache.clear() }
    }

    fun probeServer(rawServerUrl: String): JellyfinPublicSystemInfo =
        probeServerCanonical(rawServerUrl).first

    fun probeServerCanonical(rawServerUrl: String): Pair<JellyfinPublicSystemInfo, String> {
        val base = normalizeServerUrl(rawServerUrl)
        val (raw, finalUrl) = executeJsonWithFinalUrl(
            method = "GET",
            url = "$base/System/Info/Public",
            serverBase = base,
            token = "",
            deviceId = "",
            deviceName = "Dialbird",
        )
        val info = json.decodeFromString<JellyfinPublicSystemInfo>(raw)
        val canonicalBase = extractCanonicalBaseUrl(base, finalUrl)
        return info to canonicalBase
    }

    fun isQuickConnectEnabled(rawServerUrl: String): Boolean {
        val base = normalizeServerUrl(rawServerUrl)
        val raw = runCatching {
            executeJson("GET", "$base/QuickConnect/Enabled", base, token = "", deviceId = "", deviceName = "Dialbird")
        }.getOrNull()?.trim().orEmpty()
        return raw.equals("true", ignoreCase = true)
    }

    fun initiateQuickConnect(rawServerUrl: String, deviceId: String, deviceName: String): JellyfinQuickConnectState {
        val base = normalizeServerUrl(rawServerUrl)
        val raw = executeJson(
            method = "POST",
            url = "$base/QuickConnect/Initiate",
            serverBase = base,
            token = "",
            deviceId = deviceId,
            deviceName = deviceName,
            bodyJson = "",
        )
        return json.decodeFromString(raw)
    }

    fun pollQuickConnect(rawServerUrl: String, secret: String, deviceId: String, deviceName: String): JellyfinQuickConnectState {
        val base = normalizeServerUrl(rawServerUrl)
        val encSecret = URLEncoder.encode(secret, "UTF-8")
        val raw = executeJson(
            method = "GET",
            url = "$base/QuickConnect/Connect?secret=$encSecret",
            serverBase = base,
            token = "",
            deviceId = deviceId,
            deviceName = deviceName,
        )
        return json.decodeFromString(raw)
    }

    fun authenticateWithQuickConnect(rawServerUrl: String, secret: String, deviceId: String, deviceName: String): JellyfinAuthResult {
        val base = normalizeServerUrl(rawServerUrl)
        val body = buildJsonObject { put("Secret", secret) }.toString()
        val raw = executeJson(
            method = "POST",
            url = "$base/Users/AuthenticateWithQuickConnect",
            serverBase = base,
            token = "",
            deviceId = deviceId,
            deviceName = deviceName,
            bodyJson = body,
        )
        return json.decodeFromString(raw)
    }

    fun authenticateByName(
        rawServerUrl: String,
        username: String,
        password: String,
        deviceId: String,
        deviceName: String,
    ): JellyfinAuthResult {
        val base = normalizeServerUrl(rawServerUrl)
        val body = buildJsonObject {
            put("Username", username)
            put("Pw", password)
        }.toString()
        val raw = executeJson(
            method = "POST",
            url = "$base/Users/AuthenticateByName",
            serverBase = base,
            token = "",
            deviceId = deviceId,
            deviceName = deviceName,
            bodyJson = body,
        )
        return json.decodeFromString(raw)
    }

    fun logout(config: JellyfinConfig, deviceName: String = "Dialbird") {
        if (!config.isConfigured) return
        val base = runCatching { normalizeServerUrl(config.serverUrl) }.getOrNull() ?: return
        runCatching {
            executeJson(
                method = "POST",
                url = "$base/Sessions/Logout",
                serverBase = base,
                token = config.accessToken,
                deviceId = config.deviceId.ifBlank { "dialbird" },
                deviceName = deviceName,
                bodyJson = "",
            )
        }
    }

    fun fetchHomeFeed(
        config: JellyfinConfig,
        deviceName: String = "Dialbird",
        allowedViewPredicate: (JellyfinLibraryView) -> Boolean = { true },
        tagMultiViewHomeItems: Boolean = false,
    ): JellyfinHomeFeed {
        val base = normalizeServerUrl(config.serverUrl)
        val uid = URLEncoder.encode(config.userId, "UTF-8")
        val viewsRaw = executeJson("GET", "$base/Users/$uid/Views", base, config.accessToken, config.deviceId, deviceName)
        val allViews = parseLibraryViews(viewsRaw)
        val views = allViews.filter(allowedViewPredicate)
        if (views.size < allViews.size) {
            // Parental rules excluded at least one library; do not leak unscoped cross-library rails.
            return JellyfinHomeFeed(views = views)
        }
        val homeScopeTag = when {
            views.size == 1 -> views[0].name
            tagMultiViewHomeItems -> views.firstOrNull()?.name.orEmpty()
            else -> ""
        }

        // Parse and cache each rail sequentially so we never retain three raw JSON payloads simultaneously.
        val resume = runCatching {
            executeJson(
                "GET",
                "$base/Users/$uid/Items/Resume?Limit=20&Recursive=true&Fields=Overview,Genres,PrimaryImageAspectRatio&MediaTypes=Video&EnableUserData=true&EnableImages=true&ImageTypeLimit=1&EnableImageTypes=Primary,Backdrop,Thumb",
                base,
                config.accessToken,
                config.deviceId,
                deviceName,
            )
        }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { page ->
            parseItemsEnvelopePage(page).items.map { if (homeScopeTag.isNotEmpty()) it.copy(libraryViewName = homeScopeTag) else it }
        }.orEmpty()
        cacheItems(config, resume)

        val nextUp = runCatching {
            executeJson(
                "GET",
                "$base/Shows/NextUp?UserId=$uid&Limit=20&Fields=Overview,Genres&EnableUserData=true&EnableImages=true&ImageTypeLimit=1&EnableImageTypes=Primary,Backdrop,Thumb",
                base,
                config.accessToken,
                config.deviceId,
                deviceName,
            )
        }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { page ->
            parseItemsEnvelopePage(page).items.map { if (homeScopeTag.isNotEmpty()) it.copy(libraryViewName = homeScopeTag) else it }
        }.orEmpty()
        cacheItems(config, nextUp)

        val latest = runCatching {
            executeJson(
                "GET",
                "$base/Users/$uid/Items/Latest?Limit=24&IncludeItemTypes=Movie,Series&Fields=Overview,Genres&EnableUserData=true&EnableImages=true&ImageTypeLimit=1&EnableImageTypes=Primary,Backdrop,Thumb",
                base,
                config.accessToken,
                config.deviceId,
                deviceName,
            )
        }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { page ->
            parseItemsArrayOrEnvelope(page).map { if (homeScopeTag.isNotEmpty()) it.copy(libraryViewName = homeScopeTag) else it }
        }.orEmpty()
        cacheItems(config, latest)

        return JellyfinHomeFeed(
            views = views,
            resumeItems = resume,
            nextUpItems = nextUp,
            latestItems = latest,
        )
    }

    fun fetchLibraryItems(
        config: JellyfinConfig,
        parentId: String,
        startIndex: Int = 0,
        limit: Int = 60,
        searchTerm: String = "",
        deviceName: String = "Dialbird",
    ): JellyfinItemsPage {
        val base = normalizeServerUrl(config.serverUrl)
        val uid = URLEncoder.encode(config.userId, "UTF-8")
        val qs = buildString {
            append("IncludeItemTypes=Movie,Series&Recursive=true&SortBy=SortName&SortOrder=Ascending")
            append("&Fields=Overview,Genres&EnableUserData=true&EnableImages=true&ImageTypeLimit=1&EnableImageTypes=Primary,Backdrop,Thumb")
            append("&StartIndex=").append(startIndex.coerceAtLeast(0))
            append("&Limit=").append(limit.coerceIn(1, 100))
            if (parentId.isNotBlank() && parentId != "*") {
                append("&ParentId=").append(URLEncoder.encode(parentId, "UTF-8"))
            }
            if (searchTerm.isNotBlank()) {
                append("&SearchTerm=").append(URLEncoder.encode(searchTerm.trim(), "UTF-8"))
            }
        }
        val raw = executeJson("GET", "$base/Users/$uid/Items?$qs", base, config.accessToken, config.deviceId, deviceName)
        val page = parseItemsEnvelopePage(raw)
        cacheItems(config, page.items)
        return page
    }

    fun fetchSeasons(config: JellyfinConfig, seriesId: String, deviceName: String = "Dialbird"): List<JellyfinItem> {
        val base = normalizeServerUrl(config.serverUrl)
        val uid = URLEncoder.encode(config.userId, "UTF-8")
        val sid = URLEncoder.encode(seriesId, "UTF-8")
        val raw = executeJson(
            "GET",
            "$base/Shows/$sid/Seasons?UserId=$uid&Fields=Overview&EnableUserData=true",
            base,
            config.accessToken,
            config.deviceId,
            deviceName,
        )
        return parseItemsEnvelopePage(raw).items
    }

    fun fetchEpisodes(
        config: JellyfinConfig,
        seriesId: String,
        seasonId: String = "",
        deviceName: String = "Dialbird",
    ): List<JellyfinItem> {
        val base = normalizeServerUrl(config.serverUrl)
        val uid = URLEncoder.encode(config.userId, "UTF-8")
        val sid = URLEncoder.encode(seriesId, "UTF-8")
        val seasonParam = if (seasonId.isNotBlank()) "&SeasonId=${URLEncoder.encode(seasonId, "UTF-8")}" else ""
        val raw = executeJson(
            "GET",
            "$base/Shows/$sid/Episodes?UserId=$uid$seasonParam&Fields=Overview&EnableUserData=true",
            base,
            config.accessToken,
            config.deviceId,
            deviceName,
        )
        val eps = parseItemsEnvelopePage(raw).items
        cacheItems(config, eps)
        return eps
    }

    fun fetchItemDetail(config: JellyfinConfig, itemId: String, deviceName: String = "Dialbird"): JellyfinItem {
        val cacheKey = itemCacheKey(config, itemId)
        synchronized(cacheLock) { itemCache[cacheKey] }?.takeIf { it.overview.isNotBlank() || it.runTimeTicks > 0L }?.let {
            return it
        }
        val base = normalizeServerUrl(config.serverUrl)
        val uid = URLEncoder.encode(config.userId, "UTF-8")
        val iid = URLEncoder.encode(itemId, "UTF-8")
        val raw = executeJson("GET", "$base/Users/$uid/Items/$iid", base, config.accessToken, config.deviceId, deviceName)
        val obj = json.parseToJsonElement(raw) as? JsonObject ?: throw IOException("Invalid Jellyfin item response")
        val item = parseItemObject(obj) ?: throw IOException("Empty Jellyfin item")
        cacheItems(config, listOf(item))
        return item
    }

    fun fetchPlaybackPlan(
        config: JellyfinConfig,
        itemId: String,
        forceTranscode: Boolean = false,
        maxBitrateOverrideBps: Int? = null,
        deviceName: String = "Dialbird",
        deviceCapabilities: DeviceMediaCapabilities.Snapshot? = null,
        ffmpegAudioAvailable: Boolean = true,
    ): JellyfinPlaybackPlan {
        val base = normalizeServerUrl(config.serverUrl)
        val parsedBase = base.toHttpUrlOrNull() ?: throw IOException("Invalid Jellyfin server URL")
        val allowLan = StreamUrlResolver.isPrivateLanHostString(parsedBase.host)
        val effectiveBitrate = maxBitrateOverrideBps ?: config.maxStreamingBitrateBps
        val allowDirect = !forceTranscode && effectiveBitrate <= 0
        val effectiveCapBps = resolveEffectivePlaybackBitrateCapBps(effectiveBitrate, forceTranscode)
        val uid = URLEncoder.encode(config.userId, "UTF-8")
        val iid = URLEncoder.encode(itemId, "UTF-8")
        val authHeader = buildAuthorizationHeader(
            deviceName = deviceName,
            deviceId = config.deviceId.ifBlank { "dialbird" },
            token = config.accessToken,
        )
        fun requestPlan(capBps: Int, forceTx: Boolean): JellyfinPlaybackPlan {
            val payload = buildPlaybackInfoPayload(
                userId = config.userId,
                maxStreamingBitrateBps = capBps,
                enableDirectPlay = !forceTx && effectiveBitrate <= 0,
                deviceCapabilities = deviceCapabilities,
                ffmpegAudioAvailable = ffmpegAudioAvailable,
            )
            val raw = executeJson(
                method = "POST",
                url = "$base/Items/$iid/PlaybackInfo?UserId=$uid",
                serverBase = base,
                token = config.accessToken,
                deviceId = config.deviceId,
                deviceName = deviceName,
                bodyJson = payload,
            )
            return parsePlaybackInfoResponse(
                serverUrl = base,
                itemId = itemId,
                rawJson = raw,
                maxBitrateBps = effectiveBitrate,
                authHeaderValue = authHeader,
                allowPrivateLan = allowLan,
                forceTranscode = forceTx,
            )
        }
        val firstPlan = requestPlan(effectiveCapBps, forceTranscode)
        if (allowDirect && !firstPlan.supportsDirectPlay && firstPlan.transcodeHlsUrl != null) {
            return runCatching { requestPlan(DEFAULT_TRANSCODE_FALLBACK_BITRATE_BPS, true) }
                .getOrDefault(firstPlan)
        }
        return firstPlan
    }

    private fun buildPlaybackReportJson(
        plan: JellyfinPlaybackPlan,
        positionMs: Long,
        isTranscoding: Boolean? = null,
        isPaused: Boolean? = null,
    ): String = buildJsonObject {
        put("ItemId", plan.itemId)
        put("MediaSourceId", plan.mediaSourceId)
        put("PlaySessionId", plan.playSessionId)
        if (isTranscoding != null) {
            put("CanSeek", true)
            put("PlayMethod", if (isTranscoding) "Transcode" else "DirectPlay")
        }
        if (isPaused != null) {
            put("IsPaused", isPaused)
        }
        put("PositionTicks", (positionMs.coerceAtLeast(0L)) * 10_000L)
    }.toString()

    fun reportPlaybackStart(
        config: JellyfinConfig,
        plan: JellyfinPlaybackPlan,
        positionMs: Long,
        isTranscoding: Boolean,
        deviceName: String = "Dialbird",
    ) {
        if (!config.isConfigured) return
        val base = runCatching { normalizeServerUrl(config.serverUrl) }.getOrNull() ?: return
        val body = buildPlaybackReportJson(plan, positionMs, isTranscoding = isTranscoding)
        runCatching {
            executeJson("POST", "$base/Sessions/Playing", base, config.accessToken, config.deviceId, deviceName, bodyJson = body)
        }
    }

    fun reportPlaybackProgress(
        config: JellyfinConfig,
        plan: JellyfinPlaybackPlan,
        positionMs: Long,
        isPaused: Boolean,
        isTranscoding: Boolean,
        deviceName: String = "Dialbird",
    ) {
        if (!config.isConfigured) return
        val base = runCatching { normalizeServerUrl(config.serverUrl) }.getOrNull() ?: return
        val body = buildPlaybackReportJson(plan, positionMs, isTranscoding = isTranscoding, isPaused = isPaused)
        runCatching {
            executeJson("POST", "$base/Sessions/Playing/Progress", base, config.accessToken, config.deviceId, deviceName, bodyJson = body)
        }
    }

    fun reportPlaybackStopped(
        config: JellyfinConfig,
        plan: JellyfinPlaybackPlan,
        positionMs: Long,
        isTranscoding: Boolean,
        deviceName: String = "Dialbird",
    ) {
        synchronized(cacheLock) { itemCache.remove(itemCacheKey(config, plan.itemId)) }
        if (!config.isConfigured) return
        val base = runCatching { normalizeServerUrl(config.serverUrl) }.getOrNull() ?: return
        val body = buildPlaybackReportJson(plan, positionMs)
        runCatching {
            executeJson("POST", "$base/Sessions/Playing/Stopped", base, config.accessToken, config.deviceId, deviceName, bodyJson = body)
        }
        if (isTranscoding && plan.playSessionId.isNotBlank()) {
            stopActiveTranscode(config, plan.playSessionId, deviceName)
        }
    }

    fun stopActiveTranscode(
        config: JellyfinConfig,
        playSessionId: String,
        deviceName: String = "Dialbird",
    ) {
        if (!config.isConfigured || playSessionId.isBlank()) return
        val base = runCatching { normalizeServerUrl(config.serverUrl) }.getOrNull() ?: return
        val devEnc = URLEncoder.encode(config.deviceId.ifBlank { "dialbird" }, "UTF-8")
        val sessEnc = URLEncoder.encode(playSessionId, "UTF-8")
        runCatching {
            executeJson(
                method = "DELETE",
                url = "$base/Videos/ActiveEncodings?deviceId=$devEnc&playSessionId=$sessEnc",
                serverBase = base,
                token = config.accessToken,
                deviceId = config.deviceId,
                deviceName = deviceName,
            )
        }
    }

    private fun itemCacheKey(config: JellyfinConfig, itemId: String): String =
        "${config.serverUrl.trim().trimEnd('/')}|${config.userId.trim()}|$itemId"

    private fun cacheItems(config: JellyfinConfig, items: List<JellyfinItem>) {
        if (items.isEmpty()) return
        synchronized(cacheLock) {
            for (item in items) itemCache[itemCacheKey(config, item.id)] = item
        }
    }

    private fun executeJson(
        method: String,
        url: String,
        serverBase: String,
        token: String,
        deviceId: String,
        deviceName: String,
        bodyJson: String? = null,
    ): String = executeJsonWithFinalUrl(
        method = method,
        url = url,
        serverBase = serverBase,
        token = token,
        deviceId = deviceId,
        deviceName = deviceName,
        bodyJson = bodyJson,
    ).first

    private fun executeJsonWithFinalUrl(
        method: String,
        url: String,
        serverBase: String,
        token: String,
        deviceId: String,
        deviceName: String,
        bodyJson: String? = null,
    ): Pair<String, HttpUrl> {
        val parsedBase = serverBase.toHttpUrlOrNull() ?: throw IOException("Invalid Jellyfin URL")
        val allowLan = StreamUrlResolver.isPrivateLanHostString(parsedBase.host)
        val authHeader = buildAuthorizationHeader(
            deviceName = deviceName,
            deviceId = deviceId.ifBlank { "dialbird" },
            token = token,
        )
        val reqBuilder = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", StreamUrlResolver.DEFAULT_USER_AGENT)
            .header("Authorization", authHeader)
            .tag(
                IptvHttpClient.OriginZonePolicy::class.java,
                IptvHttpClient.OriginZonePolicy(
                    allowPrivateLan = allowLan,
                    rootOriginHost = parsedBase.host,
                ),
            )
        when (method) {
            "POST" -> reqBuilder.post((bodyJson ?: "").toRequestBody(JSON_MEDIA_TYPE))
            "DELETE" -> reqBuilder.delete()
            else -> reqBuilder.get()
        }
        val maxAttempts = if (method.equals("GET", ignoreCase = true)) 2 else 1
        var lastError: IOException? = null
        for (attempt in 0 until maxAttempts) {
            val req = if (attempt == 0) {
                reqBuilder.build()
            } else {
                reqBuilder.build().newBuilder().header("Connection", "close").build()
            }
            val call = http.newCall(req)
            SyncRequests.register(call)
            try {
                call.execute().use { resp ->
                    if (!resp.isSuccessful) {
                        val code = resp.code
                        val msg = when (code) {
                            401 -> "Jellyfin authentication failed (401)"
                            403 -> "Jellyfin access denied (403)"
                            404 -> "Jellyfin endpoint not found (404)"
                            else -> "Jellyfin HTTP $code"
                        }
                        throw IOException(msg)
                    }
                    val src = resp.body?.source() ?: return "" to resp.request.url
                    if (src.request(MAX_JSON_BYTES + 1)) throw IOException("Jellyfin response exceeds 16 MiB")
                    return src.readUtf8() to resp.request.url
                }
            } catch (e: IOException) {
                lastError = e
                val canRetry = attempt + 1 < maxAttempts &&
                    !call.isCanceled() &&
                    IptvHttpClient.isRetryableStaleStreamIo(e)
                if (!canRetry) throw e
            } finally {
                SyncRequests.unregister(call)
            }
        }
        throw lastError ?: IOException("Jellyfin request failed")
    }

    companion object {
        const val CLIENT_VERSION = "3.0.2"
        private const val MAX_CACHED_ITEMS = 200
        private const val MAX_JSON_BYTES = 16L * 1024L * 1024L
        private const val AUTO_DIRECT_PLAY_CAP_BPS = 120_000_000
        private const val DEFAULT_TRANSCODE_FALLBACK_BITRATE_BPS = 20_000_000

        private val JELLYFIN_TRANSCODE_ERROR_CODES = setOf(
            androidx.media3.common.PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            androidx.media3.common.PlaybackException.ERROR_CODE_DECODING_FAILED,
            androidx.media3.common.PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            androidx.media3.common.PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
        )

        /**
         * P2-JF-02: Restrict server-side transcode fallback to decode/container/format errors.
         * Transient IO, HTTP 5xx/429, or codec exhaustion errors retry Direct Play instead.
         */
        internal fun shouldFallbackToTranscode(
            errorCode: Int,
            httpCode: Int?,
            isUnrecognizedFormat: Boolean,
            isAudioErr: Boolean,
            audioRetryAttempted: Boolean,
        ): Boolean {
            if (httpCode in setOf(401, 403, 404, 410)) return false
            if (isUnrecognizedFormat) return true
            if (errorCode in JELLYFIN_TRANSCODE_ERROR_CODES) return true
            return isAudioErr && audioRetryAttempted
        }

        internal fun resolveEffectivePlaybackBitrateCapBps(
            effectiveBitrate: Int,
            forceTranscode: Boolean,
        ): Int = when {
            effectiveBitrate > 0 -> effectiveBitrate
            !forceTranscode -> AUTO_DIRECT_PLAY_CAP_BPS
            else -> DEFAULT_TRANSCODE_FALLBACK_BITRATE_BPS
        }
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
            coerceInputValues = true
        }

        fun generateDeviceId(): String = "dialbird-" + UUID.randomUUID().toString().replace("-", "").take(16)

        fun normalizeServerUrl(
            raw: String,
            requireHttps: Boolean = StreamUrlResolver.isStrictHttpsCredentialsEnabled(),
        ): String {
            var trimmed = raw.trim()
            if (trimmed.isEmpty()) throw IllegalArgumentException("Enter a Jellyfin server URL")
            if ('\\' in trimmed || '@' in trimmed.substringBefore('/', trimmed)) {
                throw IllegalArgumentException("Invalid Jellyfin server URL")
            }
            if (!trimmed.startsWith("http://", ignoreCase = true) && !trimmed.startsWith("https://", ignoreCase = true)) {
                trimmed = "http://$trimmed"
            }
            val parsed = trimmed.toHttpUrlOrNull() ?: throw IllegalArgumentException("Invalid Jellyfin server URL")
            if (parsed.encodedUsername.isNotEmpty() || parsed.encodedPassword.isNotEmpty()) {
                throw IllegalArgumentException("Do not include credentials in the Jellyfin server URL")
            }
            if (!StreamUrlResolver.isSafeHttpUrl(parsed.toString())) {
                throw IllegalArgumentException("Blocked unsafe Jellyfin server URL")
            }
            if (requireHttps && !parsed.isHttps) {
                throw IllegalArgumentException("HTTPS is required for Jellyfin when Strict HTTPS Credentials is enabled")
            }
            return parsed.newBuilder()
                .query(null)
                .fragment(null)
                .build()
                .toString()
                .trimEnd('/')
        }

        internal fun extractCanonicalBaseUrl(
            initialBase: String,
            finalProbeUrl: HttpUrl,
            requireHttps: Boolean = StreamUrlResolver.isStrictHttpsCredentialsEnabled(),
        ): String {
            val initialParsed = initialBase.toHttpUrlOrNull() ?: return initialBase
            if (initialParsed.isHttps && !finalProbeUrl.isHttps) return initialBase
            if (!StreamUrlResolver.isPrivateLanHostString(initialParsed.host) &&
                StreamUrlResolver.isPrivateLanHostString(finalProbeUrl.host)
            ) {
                return initialBase
            }
            val trimmedPath = finalProbeUrl.encodedPath.trimEnd('/')
            val suffix = "/system/info/public"
            if (!trimmedPath.lowercase(Locale.US).endsWith(suffix)) return initialBase
            val basePath = trimmedPath.substring(0, trimmedPath.length - suffix.length)
            val candidate = finalProbeUrl.newBuilder()
                .encodedPath(if (basePath.isEmpty()) "/" else basePath)
                .query(null)
                .fragment(null)
                .build()
                .toString()
                .trimEnd('/')
            return runCatching { normalizeServerUrl(candidate, requireHttps = requireHttps) }
                .getOrDefault(initialBase)
        }

        fun buildAuthorizationHeader(
            deviceName: String,
            deviceId: String,
            version: String = CLIENT_VERSION,
            token: String = "",
        ): String {
            fun esc(raw: String): String =
                StreamUrlResolver.sanitizeHeaderValue(raw).replace("\"", "").replace(",", "").trim()
            val cleanDevice = esc(deviceName).ifBlank { "Dialbird" }
            val cleanDeviceId = esc(deviceId).ifBlank { "dialbird" }
            val cleanVersion = esc(version).ifBlank { CLIENT_VERSION }
            val cleanToken = esc(token)
            val base = """MediaBrowser Client="Dialbird", Device="$cleanDevice", DeviceId="$cleanDeviceId", Version="$cleanVersion""""
            return if (cleanToken.isNotEmpty()) """$base, Token="$cleanToken"""" else base
        }

        fun isSameOriginUrl(serverUrl: String, candidateUrl: String): Boolean {
            if (!StreamUrlResolver.isSafeHttpUrl(candidateUrl)) return false
            val base = serverUrl.trim().toHttpUrlOrNull() ?: return false
            val cand = candidateUrl.trim().toHttpUrlOrNull() ?: return false
            return base.scheme.equals(cand.scheme, ignoreCase = true) &&
                base.host.equals(cand.host, ignoreCase = true) &&
                base.port == cand.port
        }

        fun resolveSafeSameOriginPath(serverUrl: String, relativeOrAbsolute: String, stripApiKey: Boolean = true): String? {
            val clean = relativeOrAbsolute.trim()
            if (clean.isEmpty()) return null
            val base = serverUrl.trim().trimEnd('/').toHttpUrlOrNull() ?: return null
            val resolved: HttpUrl = if (clean.startsWith("http://", true) || clean.startsWith("https://", true)) {
                clean.toHttpUrlOrNull() ?: return null
            } else {
                val basePath = base.encodedPath.trimEnd('/')
                val adjustedRelative = if (
                    basePath.isNotEmpty() &&
                    clean.startsWith("/") &&
                    !clean.startsWith("//") &&
                    clean != basePath &&
                    !clean.startsWith("$basePath/") &&
                    !clean.startsWith("$basePath?")
                ) {
                    "$basePath$clean"
                } else {
                    clean
                }
                base.resolve(adjustedRelative) ?: return null
            }
            if (!isSameOriginUrl(serverUrl, resolved.toString())) return null
            if (!stripApiKey) return resolved.toString()
            val builder = resolved.newBuilder()
            builder.removeAllQueryParameters("api_key")
            builder.removeAllQueryParameters("ApiKey")
            return builder.build().toString()
        }

        /** Builds an unauthenticated Jellyfin artwork URL (NEVER embeds accessToken or api_key). */
        fun buildItemImageUrl(
            serverUrl: String,
            itemId: String,
            imageType: String = "Primary",
            tag: String,
            maxWidth: Int = 360,
            allowTagless: Boolean = false,
            forceJpg: Boolean = false,
            rawOriginal: Boolean = false,
        ): String {
            if (serverUrl.isBlank() || itemId.isBlank()) return ""
            if (tag.isBlank() && !allowTagless) return ""
            val safeType = when (imageType.trim()) {
                "Thumb" -> "Thumb"
                "Backdrop" -> "Backdrop/0"
                "Backdrop/0" -> "Backdrop/0"
                else -> "Primary"
            }
            val cleanBase = serverUrl.trim().trimEnd('/')
            val encId = URLEncoder.encode(itemId, "UTF-8")
            if (rawOriginal) {
                val query = if (tag.isNotBlank()) "?tag=${URLEncoder.encode(tag, "UTF-8")}" else ""
                return "$cleanBase/Items/$encId/Images/$safeType$query"
            }
            val clampedWidth = if (safeType.startsWith("Backdrop")) maxWidth.coerceIn(360, 1920) else maxWidth.coerceIn(120, 1280)
            val tagPart = if (tag.isNotBlank()) "tag=${URLEncoder.encode(tag, "UTF-8")}&" else ""
            val formatPart = if (forceJpg) "&format=jpg" else ""
            return "$cleanBase/Items/$encId/Images/$safeType?${tagPart}maxWidth=$clampedWidth&quality=85$formatPart"
        }

        /** Builds an unauthenticated Jellyfin primary artwork URL (NEVER embeds accessToken or api_key). */
        fun buildPrimaryImageUrl(
            serverUrl: String,
            itemId: String,
            tag: String,
            maxWidth: Int = 360,
            forceJpg: Boolean = false,
            rawOriginal: Boolean = false,
        ): String = buildItemImageUrl(
            serverUrl = serverUrl,
            itemId = itemId,
            imageType = "Primary",
            tag = tag,
            maxWidth = maxWidth,
            forceJpg = forceJpg,
            rawOriginal = rawOriginal,
        )

        fun buildBackdropImageUrl(serverUrl: String, itemId: String, tag: String, maxWidth: Int = 1280): String {
            if (serverUrl.isBlank() || itemId.isBlank() || tag.isBlank()) return ""
            val cleanBase = serverUrl.trim().trimEnd('/')
            val encId = URLEncoder.encode(itemId, "UTF-8")
            val encTag = URLEncoder.encode(tag, "UTF-8")
            return "$cleanBase/Items/$encId/Images/Backdrop/0?tag=$encTag&maxWidth=${maxWidth.coerceIn(360, 1920)}&quality=80&format=jpg"
        }

        internal fun buildPlaybackInfoPayload(
            userId: String,
            maxStreamingBitrateBps: Int,
            enableDirectPlay: Boolean,
            deviceCapabilities: DeviceMediaCapabilities.Snapshot? = null,
            ffmpegAudioAvailable: Boolean = true,
        ): String {
            val videoCodecCsv = deviceCapabilities?.directPlayVideoCodecs()?.joinToString(",")
                ?: "h264,hevc,vp8,vp9,av1,mpeg2video"
            val audioCodecCsv = deviceCapabilities?.directPlayAudioCodecs(ffmpegAudioAvailable)?.joinToString(",")
                ?: "aac,mp3,ac3,eac3,dts,flac,opus,vorbis,pcm,truehd"
            val root = buildJsonObject {
                put("UserId", userId)
                put("MaxStreamingBitrate", maxStreamingBitrateBps.coerceAtLeast(1_000_000))
                put("EnableDirectPlay", enableDirectPlay)
                put("EnableDirectStream", enableDirectPlay)
                put("EnableTranscoding", true)
                put("AllowVideoStreamCopy", true)
                put("AllowAudioStreamCopy", true)
                put(
                    "DeviceProfile",
                    buildJsonObject {
                        put("Name", "Dialbird Android Media3")
                        put("MaxStreamingBitrate", maxStreamingBitrateBps.coerceAtLeast(1_000_000))
                        put(
                            "DirectPlayProfiles",
                            buildJsonArray {
                                add(
                                    buildJsonObject {
                                        put("Type", "Video")
                                        put("Container", "mp4,m4v,mkv,webm,mov,ts,mpegts")
                                        put("VideoCodec", videoCodecCsv)
                                        put("AudioCodec", audioCodecCsv)
                                    },
                                )
                            },
                        )
                        put(
                            "TranscodingProfiles",
                            buildJsonArray {
                                add(
                                    buildJsonObject {
                                        put("Type", "Video")
                                        put("Context", "Streaming")
                                        put("Protocol", "hls")
                                        put("Container", "ts")
                                        put("VideoCodec", "h264")
                                        put("AudioCodec", "aac,mp3,ac3")
                                        put("MaxAudioChannels", "6")
                                        put("BreakOnNonKeyFrames", true)
                                    },
                                )
                            },
                        )
                        put(
                            "SubtitleProfiles",
                            buildJsonArray {
                                for (fmt in listOf("vtt", "srt", "subrip", "ass", "ssa", "ttml")) {
                                    add(buildJsonObject { put("Format", fmt); put("Method", "External") })
                                }
                                for (fmt in listOf("pgssub", "dvdsub")) {
                                    add(buildJsonObject { put("Format", fmt); put("Method", "Embed") })
                                }
                            },
                        )
                    },
                )
            }
            return root.toString()
        }

        internal fun parsePlaybackInfoResponse(
            serverUrl: String,
            itemId: String,
            rawJson: String,
            maxBitrateBps: Int,
            authHeaderValue: String,
            allowPrivateLan: Boolean,
            forceTranscode: Boolean = false,
        ): JellyfinPlaybackPlan {
            val cleanBase = serverUrl.trim().trimEnd('/')
            val root = runCatching { json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull()
                ?: throw IOException("Invalid Jellyfin PlaybackInfo JSON")
            val playSessionId = root.str("PlaySessionId")
            val sources = (root["MediaSources"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            val source = sources.firstOrNull() ?: throw IOException("Jellyfin returned no playable media sources")
            val mediaSourceId = source.str("Id").ifBlank { itemId }
            val container = source.str("Container")
            val bitrate = source.int("Bitrate")
            val supportsDirect = !forceTranscode && maxBitrateBps <= 0 && (source.bool("SupportsDirectPlay") != false)
            val encItem = URLEncoder.encode(itemId, "UTF-8")
            val encMs = URLEncoder.encode(mediaSourceId, "UTF-8")
            val directUrl = "$cleanBase/Videos/$encItem/stream?static=true&mediaSourceId=$encMs"
            val rawTranscode = source.str("TranscodingUrl")
            val safeTranscodeUrl = if (rawTranscode.isNotBlank()) {
                resolveSafeSameOriginPath(cleanBase, rawTranscode, stripApiKey = true)
            } else {
                null
            }
            val externalSubs = ArrayList<JellyfinExternalSubtitle>()
            val streams = (source["MediaStreams"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            for (st in streams) {
                if (!st.str("Type").equals("Subtitle", ignoreCase = true)) continue
                val isExternal = st.bool("IsExternal") == true || st.str("DeliveryMethod").equals("External", ignoreCase = true)
                if (!isExternal) continue
                val codec = st.str("Codec").lowercase(Locale.US)
                val mimeType = when (codec) {
                    "vtt", "webvtt" -> "text/vtt"
                    "srt", "subrip" -> "application/x-subrip"
                    "ass", "ssa" -> "text/x-ssa"
                    "ttml" -> "application/ttml+xml"
                    else -> continue
                }
                val rawDelivery = st.str("DeliveryUrl")
                val safeDelivery = resolveSafeSameOriginPath(cleanBase, rawDelivery, stripApiKey = true) ?: continue
                externalSubs.add(
                    JellyfinExternalSubtitle(
                        index = st.int("Index"),
                        language = st.str("Language"),
                        displayTitle = st.str("DisplayTitle").ifBlank { st.str("Language").ifBlank { codec.uppercase(Locale.US) } },
                        codec = codec,
                        mimeType = mimeType,
                        deliveryUrl = safeDelivery,
                        isDefault = st.bool("IsDefault") == true,
                        isForced = st.bool("IsForced") == true,
                    ),
                )
            }
            return JellyfinPlaybackPlan(
                itemId = itemId,
                mediaSourceId = mediaSourceId,
                playSessionId = playSessionId,
                directPlayUrl = directUrl,
                transcodeHlsUrl = safeTranscodeUrl,
                externalSubtitles = externalSubs,
                supportsDirectPlay = supportsDirect,
                container = container,
                bitrateBps = bitrate,
                allowPrivateLan = allowPrivateLan,
                authHeaderValue = authHeaderValue,
            )
        }

        internal fun parseLibraryViews(rawJson: String): List<JellyfinLibraryView> {
            val root = runCatching { json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull() ?: return emptyList()
            val arr = (root["Items"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            return arr.mapNotNull { obj ->
                val id = obj.str("Id")
                val name = obj.str("Name")
                val ctype = obj.str("CollectionType").lowercase(Locale.US)
                if (id.isBlank() || name.isBlank()) return@mapNotNull null
                if (ctype in setOf("music", "books", "photos", "livetv", "playlists", "boxsets")) return@mapNotNull null
                val imageTags = obj["ImageTags"] as? JsonObject
                JellyfinLibraryView(
                    id = id,
                    name = name,
                    collectionType = ctype,
                    imageTag = imageTags?.str("Primary").orEmpty(),
                )
            }
        }

        private fun parseItemArray(array: JsonArray?): List<JellyfinItem> =
            array?.mapNotNull { (it as? JsonObject)?.let(::parseItemObject) }.orEmpty()

        internal fun parseItemsEnvelopePage(rawJson: String): JellyfinItemsPage {
            val root = runCatching { json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull()
                ?: return JellyfinItemsPage(emptyList(), rawRowCount = 0, totalRecordCount = 0)
            val total = root.int("TotalRecordCount")
            val rawArray = root["Items"] as? JsonArray
            val rawRowCount = rawArray?.size ?: 0
            val items = parseItemArray(rawArray)
            return JellyfinItemsPage(
                items = items,
                rawRowCount = rawRowCount,
                totalRecordCount = maxOf(total, rawRowCount),
            )
        }

        internal fun parseItemsArrayOrEnvelope(rawJson: String): List<JellyfinItem> {
            val elem = runCatching { json.parseToJsonElement(rawJson) }.getOrNull() ?: return emptyList()
            return when (elem) {
                is JsonArray -> parseItemArray(elem)
                is JsonObject -> parseItemArray(elem["Items"] as? JsonArray)
                else -> emptyList()
            }
        }

        private fun parseItemObject(obj: JsonObject): JellyfinItem? {
            val id = obj.str("Id")
            val name = obj.str("Name")
            val type = obj.str("Type")
            if (id.isBlank() || name.isBlank()) return null
            val imageTags = obj["ImageTags"] as? JsonObject
            val backdropTags = obj["BackdropImageTags"] as? JsonArray
            val userData = obj["UserData"] as? JsonObject
            val genres = (obj["Genres"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
                .orEmpty()
            val ownPrimaryTag = imageTags?.strIgnoreCase("Primary").orEmpty()
                .ifBlank { obj.strIgnoreCase("PrimaryImageTag") }
            val ownThumbTag = imageTags?.strIgnoreCase("Thumb").orEmpty()
            val albumPrimaryTag = obj.strIgnoreCase("AlbumPrimaryImageTag")
            val albumId = obj.str("AlbumId")
            val backdropTag = backdropTags?.firstOrNull()?.let { (it as? JsonPrimitive)?.contentOrNull?.trim() }.orEmpty()
            val parentBackdropTags = obj["ParentBackdropImageTags"] as? JsonArray
            val parentBackdropTag = parentBackdropTags?.firstOrNull()?.let { (it as? JsonPrimitive)?.contentOrNull?.trim() }.orEmpty()
            val parentBackdropItemId = obj.str("ParentBackdropItemId")
            val seriesId = obj.str("SeriesId")
            val seasonId = obj.str("SeasonId")
            val seriesPrimaryTag = obj.str("SeriesPrimaryImageTag")
            val parentPrimaryTag = obj.str("ParentPrimaryImageTag")
            val parentPrimaryItemId = obj.str("ParentPrimaryImageItemId")
            val parentThumbTag = obj.str("ParentThumbImageTag")
            val parentThumbItemId = obj.str("ParentThumbItemId")
            val isEpisode = type.equals("Episode", ignoreCase = true)
            val parentPrimaryTargetId = parentPrimaryItemId.ifBlank { seasonId.ifBlank { seriesId } }
            val parentThumbTargetId = parentThumbItemId.ifBlank { seriesId }
            val parentBackdropTargetId = parentBackdropItemId.ifBlank { seriesId }
            val (resolvedPrimaryType, resolvedPrimaryTag, resolvedPrimaryItemId) = when {
                isEpisode && seriesId.isNotBlank() && seriesPrimaryTag.isNotBlank() -> Triple("Primary", seriesPrimaryTag, seriesId)
                ownPrimaryTag.isNotBlank() -> Triple("Primary", ownPrimaryTag, id)
                seriesId.isNotBlank() && seriesPrimaryTag.isNotBlank() -> Triple("Primary", seriesPrimaryTag, seriesId)
                parentPrimaryTargetId.isNotBlank() && parentPrimaryTag.isNotBlank() -> Triple("Primary", parentPrimaryTag, parentPrimaryTargetId)
                ownThumbTag.isNotBlank() -> Triple("Thumb", ownThumbTag, id)
                parentThumbTargetId.isNotBlank() && parentThumbTag.isNotBlank() -> Triple("Thumb", parentThumbTag, parentThumbTargetId)
                backdropTag.isNotBlank() -> Triple("Backdrop/0", backdropTag, id)
                parentBackdropTargetId.isNotBlank() && parentBackdropTag.isNotBlank() -> Triple("Backdrop/0", parentBackdropTag, parentBackdropTargetId)
                albumPrimaryTag.isNotBlank() -> Triple("Primary", albumPrimaryTag, albumId.ifBlank { id })
                else -> Triple("Primary", "", if (isEpisode && seriesId.isNotBlank()) seriesId else id)
            }
            return JellyfinItem(
                id = id,
                name = name,
                type = type,
                overview = obj.str("Overview").take(2000),
                productionYear = obj.intOrNull("ProductionYear"),
                communityRating = (obj["CommunityRating"] as? JsonPrimitive)?.floatOrNull,
                officialRating = obj.str("OfficialRating"),
                runTimeTicks = userData?.long("RunTimeTicks").takeIf { (it ?: 0L) > 0L } ?: obj.long("RunTimeTicks"),
                playbackPositionTicks = userData?.long("PlaybackPositionTicks") ?: 0L,
                played = userData?.bool("Played") == true,
                primaryImageTag = resolvedPrimaryTag,
                primaryImageItemId = resolvedPrimaryItemId,
                primaryImageType = resolvedPrimaryType,
                backdropImageTag = backdropTag,
                seriesId = seriesId,
                seriesName = obj.str("SeriesName"),
                seasonId = seasonId,
                seasonNumber = obj.intOrNull("ParentIndexNumber"),
                episodeNumber = obj.intOrNull("IndexNumber"),
                genres = genres,
            )
        }

        private fun JsonObject.str(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        private fun JsonObject.strIgnoreCase(key: String): String {
            str(key).takeIf { it.isNotEmpty() }?.let { return it }
            for ((k, v) in this) {
                if (k.equals(key, ignoreCase = true)) {
                    return (v as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                }
            }
            return ""
        }
        private fun JsonObject.int(key: String): Int = (this[key] as? JsonPrimitive)?.intOrNull ?: 0
        private fun JsonObject.intOrNull(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
        private fun JsonObject.long(key: String): Long = (this[key] as? JsonPrimitive)?.longOrNull ?: 0L
        private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
    }
}
