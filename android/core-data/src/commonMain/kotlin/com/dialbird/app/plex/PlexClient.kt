package com.dialbird.app.plex

import com.dialbird.app.DialbirdBuildConstants
import com.dialbird.app.data.BoundedLruCache
import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.ingest.HttpRequestSpec
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.net.DialbirdIpUtils
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.data.net.urlEncodeFormUtf8
import com.dialbird.app.player.DeviceCapabilitySnapshot
import kotlin.time.TimeSource
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import okio.IOException

/**
 * Lightweight, KMP-safe Plex Media Server & plex.tv REST client backed by Dialbird's
 * SSRF-guarded [IptvHttpClient] and strictly bounded in-memory LRU caches (<= 200 items).
 */
class PlexClient(
    internal val httpClient: IptvHttpClient = IptvHttpClient(),
) {
    private data class CachedDetailItem(
        val item: PlexMediaItem,
        val cachedAtMs: Long,
    )

    private val startMark = TimeSource.Monotonic.markNow()
    internal var monotonicNowMs: () -> Long = { startMark.elapsedNow().inWholeMilliseconds }
    private val cacheLock = SynchronizedObject()
    private val summaryCache = BoundedLruCache<String, PlexMediaItem>(64, MAX_CACHED_ITEMS)
    private val detailCache = BoundedLruCache<String, CachedDetailItem>(64, MAX_CACHED_ITEMS)
    private val hubsCache = BoundedLruCache<String, List<PlexHub>>(16, 32)
    private val sectionsCache = BoundedLruCache<String, List<PlexLibrarySection>>(16, 32)

    fun clearCache() {
        synchronized(cacheLock) {
            summaryCache.clear()
            detailCache.clear()
            hubsCache.clear()
            sectionsCache.clear()
        }
    }

    suspend fun createPin(
        clientIdentifier: String,
        product: String = PLEX_PRODUCT,
        platform: String = PLEX_PLATFORM,
        platformVersion: String = "",
        device: String = "",
        deviceName: String = "",
    ): PlexPinSession {
        val raw = executePlexTv(
            method = "POST",
            // plex.tv/link takes a four-character code. Strong PINs require the browser auth flow.
            url = "$PLEX_TV_BASE/api/v2/pins?strong=false",
            token = "",
            clientIdentifier = clientIdentifier,
            product = product,
            platform = platform,
            platformVersion = platformVersion,
            device = device,
            deviceName = deviceName,
        )
        return parsePinResponse(raw)
    }

    suspend fun pollPin(
        pinId: Long,
        clientIdentifier: String,
        product: String = PLEX_PRODUCT,
        platform: String = PLEX_PLATFORM,
        platformVersion: String = "",
        device: String = "",
        deviceName: String = "",
    ): PlexPinSession {
        val raw = executePlexTv(
            method = "GET",
            url = "$PLEX_TV_BASE/api/v2/pins/$pinId",
            token = "",
            clientIdentifier = clientIdentifier,
            product = product,
            platform = platform,
            platformVersion = platformVersion,
            device = device,
            deviceName = deviceName,
        )
        return parsePinResponse(raw)
    }

    suspend fun fetchResources(
        accountToken: String,
        clientIdentifier: String,
        product: String = PLEX_PRODUCT,
        platform: String = PLEX_PLATFORM,
        platformVersion: String = "",
        device: String = "",
        deviceName: String = "",
    ): List<PlexResourceServer> {
        suspend fun directory(path: String, xml: Boolean = false) = executePlexTv(
            method = "GET",
            url = "$PLEX_TV_BASE$path",
            token = accountToken,
            clientIdentifier = clientIdentifier,
            product = product,
            platform = platform,
            platformVersion = platformVersion,
            device = device,
            deviceName = deviceName,
            xml = xml,
        )
        val resources = directory("/api/v2/resources?includeHttps=1&includeRelay=0&includeIPv6=0")
        val discovery = parseResourceDirectory(resources)
        if (discovery.candidates.isEmpty()) return discovery.servers

        // Some owned servers advertise only a controller or sync role. The server
        // directory may confirm their ID, but must never supply credentials or URLs.
        val confirmed = try {
            ownedPlexServerIds(directory("/pms/servers.xml", xml = true))
        } catch (e: IOException) {
            if (discovery.servers.isEmpty()) throw e
            return discovery.servers
        }
        val candidates = discovery.candidates.filter { it.clientIdentifier in confirmed }
        if (candidates.isEmpty()) return discovery.servers

        // Confirm a live /identity before sign-in can persist a recovered server or
        // grant it artwork credentials. Use the normal LAN, Tailscale, WAN order.
        val racer = PlexEndpointRacer(this)
        val recovered = candidates.filter { server ->
            val routes = PlexConfig(
                serverMachineId = server.clientIdentifier,
                lanBaseUrls = server.lanBaseUrls,
                tailscaleBaseUrls = server.tailscaleBaseUrls,
                wanBaseUrls = server.wanBaseUrls,
            )
            racer.raceBestEndpoint(routes, token = "") != null
        }
        if (discovery.servers.isEmpty() && recovered.isEmpty()) {
            throw IOException("Plex found your server but could not verify its identity. Check your connection and try again.")
        }
        return discovery.servers + recovered
    }

    suspend fun fetchHomeUsers(
        accountToken: String,
        clientIdentifier: String,
        product: String = PLEX_PRODUCT,
        platform: String = PLEX_PLATFORM,
        platformVersion: String = "",
        device: String = "",
        deviceName: String = "",
    ): List<PlexHomeUser> {
        val raw = executePlexTv(
            method = "GET",
            url = "$PLEX_TV_BASE/api/v2/home/users",
            token = accountToken,
            clientIdentifier = clientIdentifier,
            product = product,
            platform = platform,
            platformVersion = platformVersion,
            device = device,
            deviceName = deviceName,
        )
        return parseHomeUsersResponse(raw)
    }

    suspend fun switchHomeUser(
        accountToken: String,
        userUuid: String,
        clientIdentifier: String,
        pin: String? = null,
        product: String = PLEX_PRODUCT,
        platform: String = PLEX_PLATFORM,
        platformVersion: String = "",
        device: String = "",
        deviceName: String = "",
    ): Pair<PlexHomeUser, String> {
        val encUuid = urlEncodeFormUtf8(userUuid.trim())
        val pinSuffix = pin?.trim()?.takeIf { it.isNotEmpty() }?.let { "?pin=${urlEncodeFormUtf8(it)}" }.orEmpty()
        val raw = executePlexTv(
            method = "POST",
            url = "$PLEX_TV_BASE/api/v2/home/users/$encUuid/switch$pinSuffix",
            token = accountToken,
            clientIdentifier = clientIdentifier,
            product = product,
            platform = platform,
            platformVersion = platformVersion,
            device = device,
            deviceName = deviceName,
        )
        val result = parseSwitchUserResponse(raw, fallbackUuid = userUuid)
        clearCache()
        return result
    }

    suspend fun probeIdentity(
        baseUrl: String,
        token: String,
        clientIdentifier: String = "",
        timeoutMs: Long = 2_000L,
        allowPrivateLanOverride: Boolean? = null,
    ): PlexEndpointProbeResult {
        val cleanBase = normalizeServerBaseUrl(baseUrl)
        val parsed = cleanBase.toParsedHttpUrlOrNull() ?: throw IllegalArgumentException("Invalid Plex server URL")
        val isPrivate = allowPrivateLanOverride ?: isPrivateOrTailscaleHost(parsed.host)
        val startMark = TimeSource.Monotonic.markNow()
        val raw = executeServerJson(
            method = "GET",
            url = "$cleanBase/identity",
            serverBase = cleanBase,
            token = token,
            clientIdentifier = clientIdentifier,
            allowPrivateLan = isPrivate,
            lanOnly = isPrivate,
            timeoutMs = timeoutMs,
        )
        val elapsedMs = startMark.elapsedNow().inWholeMilliseconds.coerceAtLeast(0L)
        return parseIdentityResponse(raw, cleanBase, elapsedMs)
    }

    suspend fun fetchHomeHubs(
        baseUrl: String,
        token: String,
        clientIdentifier: String,
        count: Int = 16,
        forceRefresh: Boolean = false,
    ): List<PlexHub> {
        val cleanBase = normalizeServerBaseUrl(baseUrl)
        val tokFp = tokenFingerprint(token)
        val cacheKey = "${cleanBase}|$tokFp|$count"
        if (!forceRefresh) {
            synchronized(cacheLock) { hubsCache.get(cacheKey) }?.let { return it }
        }
        val clampedCount = count.coerceIn(1, 50)
        val raw = executeServerJson(
            method = "GET",
            url = "$cleanBase/hubs?count=$clampedCount&includeEmpty=0&includeMarkers=1",
            serverBase = cleanBase,
            token = token,
            clientIdentifier = clientIdentifier,
        )
        val hubs = decodeHubContainer(raw) ?: throw IOException("Invalid Plex home response")
        synchronized(cacheLock) {
            hubsCache[cacheKey] = hubs
            for (hub in hubs) {
                for (item in hub.items) {
                    summaryCache["${cleanBase}|$tokFp|${item.ratingKey}"] = item
                }
            }
        }
        return hubs
    }

    suspend fun fetchSections(
        baseUrl: String,
        token: String,
        clientIdentifier: String,
        forceRefresh: Boolean = false,
    ): List<PlexLibrarySection> {
        val cleanBase = normalizeServerBaseUrl(baseUrl)
        val cacheKey = "${cleanBase}|${tokenFingerprint(token)}"
        if (!forceRefresh) {
            synchronized(cacheLock) { sectionsCache[cacheKey] }?.let { return it }
        }
        val raw = executeServerJson(
            method = "GET",
            url = "$cleanBase/library/sections",
            serverBase = cleanBase,
            token = token,
            clientIdentifier = clientIdentifier,
        )
        val sections = parseSectionsResponse(raw)
        synchronized(cacheLock) { sectionsCache[cacheKey] = sections }
        return sections
    }

    suspend fun fetchSectionItems(
        baseUrl: String,
        token: String,
        clientIdentifier: String,
        sectionKey: String,
        start: Int = 0,
        size: Int = 60,
        sort: String = "titleSort:asc",
        typeFilter: Int? = null,
    ): List<PlexMediaItem> {
        val cleanBase = normalizeServerBaseUrl(baseUrl)
        val path = PlexCollectionRoute.libraryPath(sectionKey)
        if (path != null) {
            val query = "X-Plex-Container-Start=" + start.coerceAtLeast(0) +
                "&X-Plex-Container-Size=" + size.coerceIn(1, 200)
            val raw = executeServerJson(
                method = "GET",
                url = "$cleanBase/library/$path?$query",
                serverBase = cleanBase,
                token = token,
                clientIdentifier = clientIdentifier,
            )
            // Collection summaries are too sparse for the detail / playback cache.
            return parseMetadataListResponse(raw)
        }
        require(!sectionKey.startsWith("@")) { "Invalid library section" }
        val items = fetchSectionPage(cleanBase, token, clientIdentifier, sectionKey, start, size, sort, typeFilter)
        cacheItems(cleanBase, token, items)
        return items
    }

    // History uses a lightweight library listing. It must not replace full detail
    // metadata (chapters, markers and stream choices) in the playback cache.
    internal suspend fun fetchSectionPage(
        cleanBase: String,
        token: String,
        clientIdentifier: String,
        sectionKey: String,
        start: Int,
        size: Int,
        sort: String,
        typeFilter: Int?,
    ): List<PlexMediaItem> {
        val encSection = urlEncodeFormUtf8(sectionKey.trim())
        val qs = buildString {
            append("X-Plex-Container-Start=").append(start.coerceAtLeast(0))
            append("&X-Plex-Container-Size=").append(size.coerceIn(1, 200))
            if (sort.isNotBlank()) {
                append("&sort=").append(urlEncodeFormUtf8(sort.trim()))
            }
            if (typeFilter != null) {
                append("&type=").append(typeFilter)
            }
        }
        val raw = executeServerJson(
            method = "GET",
            url = "$cleanBase/library/sections/$encSection/all?$qs",
            serverBase = cleanBase,
            token = token,
            clientIdentifier = clientIdentifier,
        )
        return parseMetadataListResponse(raw)
    }

    suspend fun fetchChildren(
        baseUrl: String,
        token: String,
        clientIdentifier: String,
        ratingKey: String,
    ): List<PlexMediaItem> = fetchMetadataRelation(
        baseUrl = baseUrl,
        token = token,
        clientIdentifier = clientIdentifier,
        ratingKey = ratingKey,
        relation = "children",
    )

    suspend fun fetchAllLeaves(
        baseUrl: String,
        token: String,
        clientIdentifier: String,
        ratingKey: String,
    ): List<PlexMediaItem> = fetchMetadataRelation(
        baseUrl = baseUrl,
        token = token,
        clientIdentifier = clientIdentifier,
        ratingKey = ratingKey,
        relation = "allLeaves",
    )

    private suspend fun fetchMetadataRelation(
        baseUrl: String,
        token: String,
        clientIdentifier: String,
        ratingKey: String,
        relation: String,
    ): List<PlexMediaItem> {
        val cleanBase = normalizeServerBaseUrl(baseUrl)
        val encKey = urlEncodeFormUtf8(ratingKey.trim())
        val raw = executeServerJson(
            method = "GET",
            url = "$cleanBase/library/metadata/$encKey/$relation",
            serverBase = cleanBase,
            token = token,
            clientIdentifier = clientIdentifier,
        )
        val items = parseMetadataListResponse(raw)
        cacheItems(cleanBase, token, items)
        return items
    }

    suspend fun fetchMetadataDetail(
        baseUrl: String,
        token: String,
        clientIdentifier: String,
        ratingKey: String,
        forceRefresh: Boolean = false,
    ): PlexMediaItem? {
        val cleanBase = normalizeServerBaseUrl(baseUrl)
        val cleanKey = ratingKey.trim()
        val cacheKey = "${cleanBase}|${tokenFingerprint(token)}|$cleanKey"
        val now = monotonicNowMs()
        if (!forceRefresh) {
            synchronized(cacheLock) { detailCache[cacheKey] }
                ?.takeIf { (now - it.cachedAtMs) in 0L until DETAIL_CACHE_TTL_MS }
                ?.let { return it.item }
        }
        val encKey = urlEncodeFormUtf8(cleanKey)
        val raw = executeServerJson(
            method = "GET",
            url = "$cleanBase/library/metadata/$encKey?includeMarkers=1&includeChapters=1",
            serverBase = cleanBase,
            token = token,
            clientIdentifier = clientIdentifier,
        )
        val item = parseMetadataListResponse(raw).firstOrNull()
        if (item != null) {
            val cachedNow = monotonicNowMs()
            synchronized(cacheLock) {
                detailCache[cacheKey] = CachedDetailItem(item = item, cachedAtMs = cachedNow)
            }
        }
        return item
    }

    /** A valid search response is required before offering the corresponding server-side add. */
    suspend fun findSubtitles(
        baseUrl: String, token: String, clientIdentifier: String, ratingKey: String,
        language: String, forced: Boolean, hearingImpaired: Boolean,
    ): List<PlexSubtitleMatch> {
        val normalizedLang = language.trim().lowercase()
        require(ratingKey.toLongOrNull()?.let { it > 0 } == true && SUBTITLE_LANG_RE.matches(normalizedLang))
        val base = normalizeServerBaseUrl(baseUrl)
        val query = "language=${urlEncodeFormUtf8(normalizedLang)}&forced=${if (forced) 1 else 0}&hearingImpaired=${if (hearingImpaired) 1 else 0}"
        val raw = executeServerJson("GET", "$base/library/metadata/$ratingKey/subtitles?$query",
            base, token, clientIdentifier, timeoutMs = 8_000L)
        return parseSubtitleMatches(raw, ratingKey, normalizedLang)
            .filter { (!forced || it.forced) && (!hearingImpaired || it.hearingImpaired) }
    }

    suspend fun addSubtitle(baseUrl: String, token: String, clientIdentifier: String, match: PlexSubtitleMatch) {
        val base = normalizeServerBaseUrl(baseUrl)
        val params = listOf(
            "key" to match.sourceKey, "codec" to match.codec, "language" to match.language,
            "forced" to if (match.forced) "1" else "0", "hearingImpaired" to if (match.hearingImpaired) "1" else "0",
            "providerTitle" to match.provider,
        ).joinToString("&") { (k, v) -> "$k=${urlEncodeFormUtf8(v)}" }
        executeServerJson("PUT", "$base/library/metadata/${match.ratingKey}/subtitles?$params",
            base, token, clientIdentifier, timeoutMs = 8_000L)
    }

    suspend fun search(
        baseUrl: String,
        token: String,
        clientIdentifier: String,
        query: String,
        limit: Int = 40,
    ): List<PlexMediaItem> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        val cleanBase = normalizeServerBaseUrl(baseUrl)
        val raw = executeServerJson(
            method = "GET",
            url = "$cleanBase/hubs/search?query=${urlEncodeFormUtf8(trimmed)}&limit=${limit.coerceIn(1, 100)}",
            serverBase = cleanBase,
            token = token,
            clientIdentifier = clientIdentifier,
        )
        val items = parseSearchResponse(raw)
        cacheItems(cleanBase, token, items)
        return items
    }

    suspend fun reportTimeline(
        baseUrl: String,
        token: String,
        clientIdentifier: String,
        sessionIdentifier: String,
        ratingKey: String,
        state: String,
        timeMs: Long,
        durationMs: Long,
        product: String = PLEX_PRODUCT,
        platform: String = PLEX_PLATFORM,
        platformVersion: String = "",
        device: String = "",
        deviceName: String = "",
        playbackId: String? = null,
    ): PlexTimelineResponse {
        val cleanBase = normalizeServerBaseUrl(baseUrl)
        val safeState = when (state.trim().lowercase()) {
            "playing", "paused", "stopped", "buffering" -> state.trim().lowercase()
            else -> "playing"
        }
        val encKey = urlEncodeFormUtf8(ratingKey.trim())
        val encMetaPath = urlEncodeFormUtf8("/library/metadata/${ratingKey.trim()}")
        val safeDur = durationMs.coerceAtLeast(0L)
        val safeTime = if (safeDur > 0L) timeMs.coerceIn(0L, safeDur) else timeMs.coerceAtLeast(0L)
        val url = "$cleanBase/:/timeline?ratingKey=$encKey&key=$encMetaPath&state=$safeState&time=$safeTime&duration=$safeDur"
        val extraHeaders = mapOf(
            "X-Plex-Session-Identifier" to StreamUrlResolver.sanitizeHeaderValue(sessionIdentifier.ifBlank { generateClientIdentifier() }),
        )
        val raw = executeServerJson(
            method = "POST",
            url = url,
            serverBase = cleanBase,
            token = token,
            clientIdentifier = clientIdentifier,
            extraHeaders = extraHeaders,
            product = product,
            platform = platform,
            platformVersion = platformVersion,
            device = device,
            deviceName = deviceName,
            playbackId = playbackId,
        )
        invalidateDetailItem(cleanBase, token, ratingKey.trim())
        return parseTimelineResponse(raw)
    }

    suspend fun stopTranscodeSession(
        baseUrl: String,
        token: String,
        clientIdentifier: String,
        sessionIdentifier: String,
        product: String = PLEX_PRODUCT,
        platform: String = PLEX_PLATFORM,
        platformVersion: String = "",
        device: String = "",
        deviceName: String = "",
    ) {
        val cleanSession = sessionIdentifier.trim()
        if (cleanSession.isEmpty()) return
        val cleanBase = normalizeServerBaseUrl(baseUrl)
        val encSession = urlEncodeFormUtf8(cleanSession)
        executeServerJson(
            method = "GET",
            url = "$cleanBase/video/:/transcode/universal/stop?session=$encSession",
            serverBase = cleanBase,
            token = token,
            clientIdentifier = clientIdentifier,
            extraHeaders = mapOf(
                "X-Plex-Session-Identifier" to StreamUrlResolver.sanitizeHeaderValue(cleanSession),
            ),
            product = product,
            platform = platform,
            platformVersion = platformVersion,
            device = device,
            deviceName = deviceName,
        )
    }

    suspend fun selectPartStreams(
        baseUrl: String,
        token: String,
        clientIdentifier: String,
        partId: Long,
        audioStreamId: Long? = null,
        subtitleStreamId: Long? = null,
        allParts: Boolean = true,
        product: String = PLEX_PRODUCT,
        platform: String = PLEX_PLATFORM,
        platformVersion: String = "",
        device: String = "",
        deviceName: String = "",
    ) {
        if (partId <= 0L) return
        val params = buildList {
            if (audioStreamId != null && audioStreamId > 0L) {
                add("audioStreamID" to audioStreamId.toString())
            }
            if (subtitleStreamId != null && subtitleStreamId >= 0L) {
                add("subtitleStreamID" to subtitleStreamId.toString())
            }
        }
        if (params.isEmpty()) return
        val fullParams = if (allParts) params + ("allParts" to "1") else params
        val qs = fullParams.joinToString("&") { (k, v) -> "${urlEncodeFormUtf8(k)}=${urlEncodeFormUtf8(v)}" }
        val cleanBase = normalizeServerBaseUrl(baseUrl)
        executeServerJson(
            method = "PUT",
            url = "$cleanBase/library/parts/$partId?$qs",
            serverBase = cleanBase,
            token = token,
            clientIdentifier = clientIdentifier,
            product = product,
            platform = platform,
            platformVersion = platformVersion,
            device = device,
            deviceName = deviceName,
        )
    }

    suspend fun scrobble(
        baseUrl: String,
        token: String,
        clientIdentifier: String,
        ratingKey: String,
    ) {
        val cleanBase = normalizeServerBaseUrl(baseUrl)
        val encKey = urlEncodeFormUtf8(ratingKey.trim())
        executeServerJson(
            method = "GET",
            url = "$cleanBase/:/scrobble?identifier=com.plexapp.plugins.library&key=$encKey",
            serverBase = cleanBase,
            token = token,
            clientIdentifier = clientIdentifier,
        )
        invalidateDetailItem(cleanBase, token, ratingKey.trim())
    }

    suspend fun unscrobble(
        baseUrl: String,
        token: String,
        clientIdentifier: String,
        ratingKey: String,
    ) {
        val cleanBase = normalizeServerBaseUrl(baseUrl)
        val encKey = urlEncodeFormUtf8(ratingKey.trim())
        executeServerJson(
            method = "GET",
            url = "$cleanBase/:/unscrobble?identifier=com.plexapp.plugins.library&key=$encKey",
            serverBase = cleanBase,
            token = token,
            clientIdentifier = clientIdentifier,
        )
        invalidateDetailItem(cleanBase, token, ratingKey.trim())
    }

    suspend fun requestTranscodeDecision(
        baseUrl: String,
        token: String,
        clientIdentifier: String,
        sessionIdentifier: String,
        ratingKey: String,
        directPlay: Boolean = false,
        directStream: Boolean = true,
        maxVideoBitrateKbps: Int = 0,
        videoResolution: String = "",
        controlledTranscode: Boolean = false,
        audioStreamId: Long? = null,
        mediaIndex: Int = 0,
        partIndex: Int = 0,
        location: String = "wan",
        product: String = PLEX_PRODUCT,
        platform: String = PLEX_PLATFORM,
        platformVersion: String = "",
        device: String = "",
        deviceName: String = "",
        playbackId: String? = null,
        deviceCapabilities: DeviceCapabilitySnapshot? = null,
        ffmpegAudioAvailable: Boolean = true,
    ): PlexTranscodeDecision {
        val cleanBase = normalizeServerBaseUrl(baseUrl)
        val url = buildTranscodeDecisionUrl(
            baseUrl = cleanBase,
            token = "",
            clientIdentifier = clientIdentifier,
            sessionIdentifier = sessionIdentifier,
            ratingKey = ratingKey,
            directPlay = directPlay,
            directStream = directStream,
            maxVideoBitrateKbps = maxVideoBitrateKbps,
            videoResolution = videoResolution,
            controlledTranscode = controlledTranscode,
            audioStreamId = audioStreamId,
            mediaIndex = mediaIndex,
            partIndex = partIndex,
            location = location,
            product = product,
            platform = platform,
            platformVersion = platformVersion,
            device = device,
            deviceName = deviceName,
            playbackId = playbackId,
            deviceCapabilities = deviceCapabilities,
            ffmpegAudioAvailable = ffmpegAudioAvailable,
        )
        val raw = executeServerJson(
            method = "GET",
            url = url,
            serverBase = cleanBase,
            token = token,
            clientIdentifier = clientIdentifier,
            extraHeaders = mapOf(
                "X-Plex-Session-Identifier" to StreamUrlResolver.sanitizeHeaderValue(sessionIdentifier),
            ),
            product = product,
            platform = platform,
            platformVersion = platformVersion,
            device = device,
            deviceName = deviceName,
            playbackId = playbackId,
        )
        return parseTranscodeDecisionResponse(raw)
    }

    /**
     * Best-effort pre-flight wrapper around [requestTranscodeDecision] that falls back to `null`
     * on HTTP/network errors while preserving coroutine cancellation.
     */
    suspend fun evaluateDecision(
        baseUrl: String,
        token: String,
        clientIdentifier: String,
        sessionIdentifier: String,
        ratingKey: String,
        directPlay: Boolean = false,
        directStream: Boolean = true,
        maxVideoBitrateKbps: Int = 0,
        videoResolution: String = "",
        controlledTranscode: Boolean = false,
        audioStreamId: Long? = null,
        mediaIndex: Int = 0,
        partIndex: Int = 0,
        location: String = "wan",
        product: String = PLEX_PRODUCT,
        platform: String = PLEX_PLATFORM,
        platformVersion: String = "",
        device: String = "",
        deviceName: String = "",
        playbackId: String? = null,
        deviceCapabilities: DeviceCapabilitySnapshot? = null,
        ffmpegAudioAvailable: Boolean = true,
    ): PlexTranscodeDecision? = runSuspendCatching {
        requestTranscodeDecision(
            baseUrl = baseUrl,
            token = token,
            clientIdentifier = clientIdentifier,
            sessionIdentifier = sessionIdentifier,
            ratingKey = ratingKey,
            directPlay = directPlay,
            directStream = directStream,
            maxVideoBitrateKbps = maxVideoBitrateKbps,
            videoResolution = videoResolution,
            controlledTranscode = controlledTranscode,
            audioStreamId = audioStreamId,
            mediaIndex = mediaIndex,
            partIndex = partIndex,
            location = location,
            product = product,
            platform = platform,
            platformVersion = platformVersion,
            device = device,
            deviceName = deviceName,
            playbackId = playbackId,
            deviceCapabilities = deviceCapabilities,
            ffmpegAudioAvailable = ffmpegAudioAvailable,
        )
    }.getOrElse { err ->
        if (err is CancellationException) throw err
        null
    }

    private fun cacheItems(baseUrl: String, token: String, items: List<PlexMediaItem>) {
        if (items.isEmpty()) return
        val prefix = "${baseUrl}|${tokenFingerprint(token)}|"
        synchronized(cacheLock) {
            for (item in items) {
                summaryCache["$prefix${item.ratingKey}"] = item
            }
        }
    }

    private fun invalidateDetailItem(cleanBase: String, token: String, ratingKey: String) {
        if (ratingKey.isEmpty()) return
        val cacheKey = "${cleanBase}|${tokenFingerprint(token)}|$ratingKey"
        synchronized(cacheLock) { detailCache.remove(cacheKey) }
    }

    private suspend fun executePlexTv(
        method: String,
        url: String,
        token: String,
        clientIdentifier: String,
        product: String = PLEX_PRODUCT,
        platform: String = PLEX_PLATFORM,
        platformVersion: String = "",
        device: String = "",
        deviceName: String = "",
        xml: Boolean = false,
    ): String {
        val headers = buildPlexHeaders(
            token = token,
            clientIdentifier = clientIdentifier,
            product = product,
            platform = platform,
            platformVersion = platformVersion,
            device = device,
            deviceName = deviceName,
            extraHeaders = if (xml) mapOf("Accept" to "application/xml") else emptyMap(),
        )
        val resp = httpClient.executeRawAsync(
            HttpRequestSpec(
                url = url,
                method = method,
                headers = headers,
                userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
                rawBody = if (method == "POST" || method == "PUT") ByteArray(0) else null,
                contentType = null,
                zonePolicy = IptvHttpClient.OriginZonePolicy(
                    allowPrivateLan = false,
                    rootOriginHost = "plex.tv",
                ),
                connectTimeoutMs = 10_000L,
                readTimeoutMs = 20_000L,
                callTimeoutMs = if (xml) 8_000L else 30_000L,
                maxResponseBytes = if (xml) 1024L * 1024L else MAX_JSON_BYTES,
                registerWithSyncRequests = false,
            ),
        )
        if (resp.code !in 200..299) {
            throw PlexHttpException(resp.code, httpErrorMessage(resp.code))
        }
        return resp.bodyText
    }

    private suspend fun executeServerJson(
        method: String,
        url: String,
        serverBase: String,
        token: String,
        clientIdentifier: String,
        extraHeaders: Map<String, String> = emptyMap(),
        allowPrivateLan: Boolean? = null,
        lanOnly: Boolean = false,
        timeoutMs: Long? = null,
        product: String = PLEX_PRODUCT,
        platform: String = PLEX_PLATFORM,
        platformVersion: String = "",
        device: String = "",
        deviceName: String = "",
        playbackId: String? = null,
    ): String {
        val parsedBase = serverBase.toParsedHttpUrlOrNull()
            ?: throw IllegalArgumentException("Invalid Plex server URL")
        val allowLan = allowPrivateLan ?: isPrivateOrTailscaleHost(parsedBase.host)
        val headers = buildPlexHeaders(
            token = token,
            clientIdentifier = clientIdentifier,
            product = product,
            platform = platform,
            extraHeaders = extraHeaders,
            platformVersion = platformVersion,
            device = device,
            deviceName = deviceName,
            playbackId = playbackId,
        )
        var lastError: IOException? = null
        val maxAttempts = if (method == "GET") 2 else 1
        for (attempt in 0 until maxAttempts) {
            try {
                val resp = httpClient.executeRawAsync(
                    HttpRequestSpec(
                        url = url,
                        method = method,
                        headers = headers,
                        userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
                        rawBody = if (method == "POST" || method == "PUT") ByteArray(0) else null,
                        contentType = null,
                        zonePolicy = IptvHttpClient.OriginZonePolicy(
                            allowPrivateLan = allowLan,
                            lanOnly = lanOnly,
                            rootOriginHost = parsedBase.host,
                        ),
                        connectTimeoutMs = timeoutMs ?: 10_000L,
                        readTimeoutMs = timeoutMs ?: 25_000L,
                        callTimeoutMs = timeoutMs ?: 35_000L,
                        maxResponseBytes = MAX_JSON_BYTES,
                        forceCloseConnection = attempt > 0,
                        registerWithSyncRequests = false,
                    ),
                )
                if (resp.code !in 200..299) {
                    throw PlexHttpException(resp.code, httpErrorMessage(resp.code))
                }
                return resp.bodyText
            } catch (c: CancellationException) {
                throw c
            } catch (e: IOException) {
                lastError = e
                val canRetry = attempt + 1 < maxAttempts && IptvHttpClient.isRetryableStaleStreamIo(e)
                if (!canRetry) throw e
            }
        }
        throw lastError ?: IOException("Plex request failed")
    }

    companion object {
        const val PLEX_TV_BASE = "https://plex.tv"
        const val PLEX_PRODUCT = "Dialbird"
        const val PLEX_VERSION = DialbirdBuildConstants.VERSION_NAME
        const val PLEX_PLATFORM = "Android"
        const val PLEX_PROVIDES = "player"
        const val PLEX_CLIENT_PROFILE_NAME = "Generic"
        const val DIRECT_PLAY_PROFILE_EXTRA =
            "add-direct-play-profile(type=videoProfile&protocol=http&container=mkv,mp4,mpegts,mov,avi&videoCodec=hevc,h264,vp9,av1,vc1&audioCodec=aac,ac3,eac3,truehd,dca,flac,alac,opus,vorbis,mp3,mp2,pcm,ac4,mlp,wavpack,wmapro,wmalossless,wmav2,ape,xhe-aac&subtitleCodec=srt,ass,ssa,pgs,vobsub,dvd_subtitle,smi,vtt,webvtt)" +
                "+add-limitation(scope=videoCodec&scopeName=hevc&type=upperBound&name=video.bitDepth&value=10)" +
                "+add-limitation(scope=videoCodec&scopeName=vp9&type=upperBound&name=video.bitDepth&value=10)" +
                "+add-limitation(scope=videoCodec&scopeName=av1&type=upperBound&name=video.bitDepth&value=10)" +
                "+add-limitation(scope=videoCodec&scopeName=*&type=match&name=video.colorTrc&value=bt709,bt2020-10,smpte2084,arib-std-b67&isRequired=false)" +
                "+add-limitation(scope=videoCodec&scopeName=hevc&type=upperBound&name=video.DOVIProfile&value=8&isRequired=false)"
        const val DIRECT_STREAM_PROFILE_EXTRA =
            DIRECT_PLAY_PROFILE_EXTRA +
                "+add-transcode-target(type=videoProfile&context=streaming&protocol=hls&container=mpegts&videoCodec=hevc,h264,vp9,av1&audioCodec=aac,ac3,eac3,dca,truehd,flac,opus&replace=true)"
        const val CONTROLLED_TRANSCODE_PROFILE_EXTRA =
            "add-transcode-target(type=videoProfile&context=streaming&protocol=hls&container=mpegts&videoCodec=hevc,h264&audioCodec=aac,ac3,eac3&replace=true)" +
                "+add-limitation(scope=videoCodec&scopeName=hevc&type=upperBound&name=video.bitDepth&value=10)"

        fun buildDirectPlayProfileExtra(
            deviceCapabilities: DeviceCapabilitySnapshot? = null,
            ffmpegAudioAvailable: Boolean = true,
        ): String {
            if (deviceCapabilities == null && ffmpegAudioAvailable) {
                return DIRECT_PLAY_PROFILE_EXTRA
            }
            val videoCodecs = MediaCodecProfilePolicy.plexDirectPlayVideoCodecs(deviceCapabilities)
            val audioCodecs = MediaCodecProfilePolicy.plexDirectPlayAudioCodecs(deviceCapabilities, ffmpegAudioAvailable)
            val sb = StringBuilder()
            sb.append(
                "add-direct-play-profile(type=videoProfile&protocol=http&container=mkv,mp4,mpegts,mov,avi" +
                    "&videoCodec=${videoCodecs.joinToString(",")}" +
                    "&audioCodec=${audioCodecs.joinToString(",")}" +
                    "&subtitleCodec=srt,ass,ssa,pgs,vobsub,dvd_subtitle,smi,vtt,webvtt)",
            )
            for (bitDepthCodec in listOf("hevc", "vp9", "av1", "vvc")) {
                if (bitDepthCodec in videoCodecs) {
                    sb.append("+add-limitation(scope=videoCodec&scopeName=$bitDepthCodec&type=upperBound&name=video.bitDepth&value=10)")
                }
            }
            sb.append("+add-limitation(scope=videoCodec&scopeName=*&type=match&name=video.colorTrc&value=bt709,bt2020-10,smpte2084,arib-std-b67&isRequired=false)")
            val supportsDv = deviceCapabilities?.supportsDolbyVisionDisplay != false
            if (supportsDv) {
                val maxDvProfile = if (deviceCapabilities?.supportsDvProfile10 == true) 10 else 8
                sb.append("+add-limitation(scope=videoCodec&scopeName=hevc&type=upperBound&name=video.DOVIProfile&value=$maxDvProfile&isRequired=false)")
                if (maxDvProfile >= 10 && "av1" in videoCodecs) {
                    sb.append("+add-limitation(scope=videoCodec&scopeName=av1&type=upperBound&name=video.DOVIProfile&value=10&isRequired=false)")
                }
            }
            return sb.toString()
        }

        fun buildDirectStreamProfileExtra(
            deviceCapabilities: DeviceCapabilitySnapshot? = null,
            ffmpegAudioAvailable: Boolean = true,
        ): String {
            if (deviceCapabilities == null && ffmpegAudioAvailable) {
                return DIRECT_STREAM_PROFILE_EXTRA
            }
            val streamVideo = MediaCodecProfilePolicy.plexDirectStreamVideoCodecs(deviceCapabilities).joinToString(",")
            val streamAudio = MediaCodecProfilePolicy.plexDirectStreamAudioCodecs(deviceCapabilities, ffmpegAudioAvailable).joinToString(",")
            return buildDirectPlayProfileExtra(deviceCapabilities, ffmpegAudioAvailable) +
                "+add-transcode-target(type=videoProfile&context=streaming&protocol=hls&container=mpegts&videoCodec=$streamVideo&audioCodec=$streamAudio&replace=true)"
        }

        fun buildControlledTranscodeProfileExtra(
            deviceCapabilities: DeviceCapabilitySnapshot? = null,
            ffmpegAudioAvailable: Boolean = true,
        ): String {
            if (deviceCapabilities == null && ffmpegAudioAvailable) {
                return CONTROLLED_TRANSCODE_PROFILE_EXTRA
            }
            val transcodeVideo = MediaCodecProfilePolicy.plexControlledTranscodeVideoCodecs(deviceCapabilities)
            val transcodeAudio = MediaCodecProfilePolicy.plexControlledTranscodeAudioCodecs(deviceCapabilities, ffmpegAudioAvailable)
            val sb = StringBuilder()
            sb.append(
                "add-transcode-target(type=videoProfile&context=streaming&protocol=hls&container=mpegts" +
                    "&videoCodec=${transcodeVideo.joinToString(",")}" +
                    "&audioCodec=${transcodeAudio.joinToString(",")}" +
                    "&replace=true)",
            )
            if ("hevc" in transcodeVideo) {
                sb.append("+add-limitation(scope=videoCodec&scopeName=hevc&type=upperBound&name=video.bitDepth&value=10)")
            }
            return sb.toString()
        }

        private const val MAX_CACHED_ITEMS = 200
        private const val DETAIL_CACHE_TTL_MS = 60_000L
        private const val MAX_JSON_BYTES = 16L * 1024L * 1024L
        private val HEX_CHARS = "0123456789abcdef".toCharArray()
        private val SUBTITLE_LANG_RE = Regex("^[a-z]{2,3}(?:-[a-z0-9]{2,8}){0,2}$")
        private val SUBTITLE_CODEC_RE = Regex("^[a-z0-9_]{2,24}$")

        private val xmlTerminationCodeRe = Regex("""terminationCode\s*=\s*"(\d+)"""", RegexOption.IGNORE_CASE)
        private val xmlTerminationTextRe = Regex("""terminationText\s*=\s*"([^"]*)"""", RegexOption.IGNORE_CASE)

        internal fun tokenFingerprint(token: String): String {
            val digest = PlatformCrypto.sha256(token.encodeToByteArray())
            return buildString(digest.size * 2) {
                for (b in digest) {
                    val v = b.toInt() and 0xFF
                    append(HEX_CHARS[v ushr 4])
                    append(HEX_CHARS[v and 0x0F])
                }
            }
        }

        private fun isPrivateOrTailscaleHost(host: String): Boolean {
            val clean = host.trim().trimEnd('.').lowercase()
            return StreamUrlResolver.isPrivateLanHostString(clean) || clean.endsWith(".ts.net")
        }

        fun transcodeLocationForTier(tier: PlexRouteTier): String =
            if (tier == PlexRouteTier.LAN_SMB || tier == PlexRouteTier.LAN_HTTP) "lan" else "wan"

        private val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
            coerceInputValues = true
        }

        fun generateClientIdentifier(): String =
            "dialbird-plex-" + PlatformCrypto.generateUuid().replace("-", "").take(16)

        fun normalizeServerBaseUrl(
            raw: String,
            requireHttps: Boolean = StreamUrlResolver.isStrictHttpsCredentialsEnabled(),
        ): String {
            var trimmed = raw.trim()
            if (trimmed.isEmpty()) throw IllegalArgumentException("Enter a Plex server URL")
            val withoutScheme = when {
                trimmed.startsWith("https://", ignoreCase = true) -> trimmed.substring(8)
                trimmed.startsWith("http://", ignoreCase = true) -> trimmed.substring(7)
                else -> trimmed
            }
            val rawAuthority = withoutScheme.substringBefore('/').substringBefore('?').substringBefore('#')
            if ('\\' in trimmed) {
                throw IllegalArgumentException("Invalid Plex server URL")
            }
            if ('@' in rawAuthority) {
                throw IllegalArgumentException("Do not include credentials in the Plex server URL")
            }
            if (!trimmed.startsWith("http://", ignoreCase = true) && !trimmed.startsWith("https://", ignoreCase = true)) {
                trimmed = "http://$trimmed"
            }
            val parsed = trimmed.toParsedHttpUrlOrNull() ?: throw IllegalArgumentException("Invalid Plex server URL")
            if (parsed.encodedUsername.isNotEmpty() || parsed.encodedPassword.isNotEmpty()) {
                throw IllegalArgumentException("Do not include credentials in the Plex server URL")
            }
            if (!StreamUrlResolver.isSafeHttpUrl(parsed.toString())) {
                throw IllegalArgumentException("Blocked unsafe Plex server URL")
            }
            if (requireHttps && !parsed.isHttps) {
                throw IllegalArgumentException("HTTPS is required for Plex")
            }
            return parsed.newBuilder()
                .query(null)
                .fragment(null)
                .build()
                .toString()
                .trimEnd('/')
        }

        fun buildPlexHeaders(
            token: String,
            clientIdentifier: String,
            product: String = PLEX_PRODUCT,
            platform: String = PLEX_PLATFORM,
            extraHeaders: Map<String, String> = emptyMap(),
            platformVersion: String = "",
            device: String = "",
            deviceName: String = "",
            provides: String = PLEX_PROVIDES,
            playbackId: String? = null,
        ): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            val cleanProduct = StreamUrlResolver.sanitizeHeaderValue(product).ifBlank { PLEX_PRODUCT }
            val cleanPlatform = StreamUrlResolver.sanitizeHeaderValue(platform).ifBlank { PLEX_PLATFORM }
            val cleanPlatformVersion = StreamUrlResolver.sanitizeHeaderValue(platformVersion)
            val cleanDevice = StreamUrlResolver.sanitizeHeaderValue(device).ifBlank { cleanPlatform }
            val cleanDeviceName = StreamUrlResolver.sanitizeHeaderValue(deviceName).ifBlank { cleanProduct }
            val cleanProvides = StreamUrlResolver.sanitizeHeaderValue(provides).ifBlank { PLEX_PROVIDES }
            val cleanClientId = StreamUrlResolver.sanitizeHeaderValue(clientIdentifier).ifBlank { "dialbird" }
            val cleanPlaybackId = StreamUrlResolver.sanitizeHeaderValue(playbackId.orEmpty())

            out["Accept"] = "application/json"
            out["X-Plex-Product"] = cleanProduct
            out["X-Plex-Version"] = PLEX_VERSION
            out["X-Plex-Platform"] = cleanPlatform
            if (cleanPlatformVersion.isNotEmpty()) {
                out["X-Plex-Platform-Version"] = cleanPlatformVersion
            }
            out["X-Plex-Device"] = cleanDevice
            out["X-Plex-Device-Name"] = cleanDeviceName
            out["X-Plex-Provides"] = cleanProvides
            out["X-Plex-Client-Identifier"] = cleanClientId
            if (cleanPlaybackId.isNotEmpty()) {
                out["X-Plex-Playback-Id"] = cleanPlaybackId
            }
            val cleanToken = StreamUrlResolver.sanitizeHeaderValue(token)
            if (cleanToken.isNotEmpty()) {
                out["X-Plex-Token"] = cleanToken
            }
            for ((k, v) in extraHeaders) {
                if (StreamUrlResolver.isValidCustomHeaderName(k)) {
                    val safeV = StreamUrlResolver.sanitizeHeaderValue(v)
                    if (safeV.isNotEmpty()) out[k.trim()] = safeV
                }
            }
            return out
        }

        fun resolveServerRelativeUrl(baseUrl: String, relativePath: String): String {
            val cleanBase = baseUrl.trim().trimEnd('/')
            val cleanRel = relativePath.trim()
            if (cleanBase.isEmpty() || cleanRel.isEmpty()) return ""
            if ('\r' in cleanRel || '\n' in cleanRel) return ""
            val baseParsed = cleanBase.toParsedHttpUrlOrNull() ?: return ""
            val resolved: ParsedHttpUrl = if (
                cleanRel.startsWith("http://", ignoreCase = true) ||
                cleanRel.startsWith("https://", ignoreCase = true)
            ) {
                cleanRel.toParsedHttpUrlOrNull() ?: return ""
            } else {
                val basePath = baseParsed.encodedPath.trimEnd('/')
                val normalizedRel = if (cleanRel.startsWith("/")) cleanRel else "/$cleanRel"
                val adjustedRelative = if (
                    basePath.isNotEmpty() &&
                    normalizedRel.startsWith("/") &&
                    !normalizedRel.startsWith("//") &&
                    normalizedRel != basePath &&
                    !normalizedRel.startsWith("$basePath/") &&
                    !normalizedRel.startsWith("$basePath?")
                ) {
                    "$basePath$normalizedRel"
                } else {
                    normalizedRel
                }
                baseParsed.resolve(adjustedRelative) ?: return ""
            }
            if (!resolved.scheme.equals(baseParsed.scheme, ignoreCase = true) ||
                !resolved.host.equals(baseParsed.host, ignoreCase = true) ||
                resolved.port != baseParsed.port
            ) {
                return ""
            }
            return resolved.newBuilder()
                .fragment(null)
                .build()
                .toString()
        }

        fun buildDirectFileUrl(
            baseUrl: String,
            partKey: String,
            token: String,
            download: Boolean = false,
        ): String {
            val resolved = resolveServerRelativeUrl(baseUrl, partKey)
            if (resolved.isEmpty()) return ""
            val params = buildList {
                if (download) add("download=1")
                val encTok = urlEncodeFormUtf8(token.trim())
                if (encTok.isNotEmpty()) add("X-Plex-Token=$encTok")
            }
            if (params.isEmpty()) return resolved
            val sep = if ('?' in resolved) "&" else "?"
            return "$resolved$sep${params.joinToString("&")}"
        }

        fun buildSubtitleStreamUrl(
            baseUrl: String,
            streamKey: String,
            token: String,
            codec: String = "",
        ): String {
            val resolved = resolveServerRelativeUrl(baseUrl, streamKey)
            if (resolved.isEmpty()) return ""
            val params = buildList {
                val encTok = urlEncodeFormUtf8(token.trim())
                if (encTok.isNotEmpty()) add("X-Plex-Token=$encTok")
                add("encoding=utf-8")
                if (codec.trim().equals("smi", ignoreCase = true)) {
                    add("format=srt")
                }
            }
            val sep = if ('?' in resolved) "&" else "?"
            return "$resolved$sep${params.joinToString("&")}"
        }

        fun buildImageUrl(
            baseUrl: String,
            thumbOrArtPath: String,
            token: String,
            maxWidth: Int = 480,
            maxHeight: Int = 720,
        ): String {
            val cleanBase = baseUrl.trim().trimEnd('/')
            val cleanPath = thumbOrArtPath.trim()
            if (cleanBase.isEmpty() || cleanPath.isEmpty()) return ""
            if (cleanPath.startsWith("http://", ignoreCase = true) || cleanPath.startsWith("https://", ignoreCase = true)) {
                val parsedImage = cleanPath.toParsedHttpUrlOrNull() ?: return ""
                if (!StreamUrlResolver.isSafeHttpUrl(parsedImage.toString())) return ""
                val parsedBase = cleanBase.toParsedHttpUrlOrNull() ?: return ""
                if (StreamUrlResolver.isPrivateLanHostString(parsedImage.host)) {
                    val sameOrigin = parsedImage.scheme.equals(parsedBase.scheme, ignoreCase = true) &&
                        parsedImage.host.equals(parsedBase.host, ignoreCase = true) &&
                        parsedImage.port == parsedBase.port
                    if (!sameOrigin) return ""
                }
                return parsedImage.newBuilder().fragment(null).build().toString()
            }
            val w = maxWidth.coerceIn(120, 1920)
            val h = maxHeight.coerceIn(120, 1080)
            val encPath = urlEncodeFormUtf8(cleanPath)
            val encTok = urlEncodeFormUtf8(token.trim())
            val tokPart = if (encTok.isNotEmpty()) "&X-Plex-Token=$encTok" else ""
            return "$cleanBase/photo/:/transcode?width=$w&height=$h&minSize=1&upscale=1&url=$encPath$tokPart"
        }

        fun buildTranscodeDecisionUrl(
            baseUrl: String,
            token: String,
            clientIdentifier: String,
            sessionIdentifier: String,
            ratingKey: String,
            directPlay: Boolean = false,
            directStream: Boolean = true,
            maxVideoBitrateKbps: Int = 0,
            videoResolution: String = "",
            controlledTranscode: Boolean = false,
            audioStreamId: Long? = null,
            mediaIndex: Int = 0,
            partIndex: Int = 0,
            location: String = "wan",
            product: String = PLEX_PRODUCT,
            platform: String = PLEX_PLATFORM,
            platformVersion: String = "",
            device: String = "",
            deviceName: String = "",
            playbackId: String? = null,
            deviceCapabilities: DeviceCapabilitySnapshot? = null,
            ffmpegAudioAvailable: Boolean = true,
            forcedBurnStreamId: Long? = null,
        ): String = buildTranscodeEndpointUrl(
            endpointPath = "/video/:/transcode/universal/decision",
            forcedBurnStreamId = forcedBurnStreamId,
            baseUrl = baseUrl,
            token = token,
            clientIdentifier = clientIdentifier,
            sessionIdentifier = sessionIdentifier,
            ratingKey = ratingKey,
            directPlay = directPlay,
            directStream = directStream,
            maxVideoBitrateKbps = maxVideoBitrateKbps,
            videoResolution = videoResolution,
            controlledTranscode = controlledTranscode,
            audioStreamId = audioStreamId,
            mediaIndex = mediaIndex,
            partIndex = partIndex,
            location = location,
            product = product,
            platform = platform,
            platformVersion = platformVersion,
            device = device,
            deviceName = deviceName,
            playbackId = playbackId,
            deviceCapabilities = deviceCapabilities,
            ffmpegAudioAvailable = ffmpegAudioAvailable,
        )

        fun buildTranscodeStartUrl(
            baseUrl: String,
            token: String,
            clientIdentifier: String,
            sessionIdentifier: String,
            ratingKey: String,
            directPlay: Boolean = false,
            directStream: Boolean = true,
            maxVideoBitrateKbps: Int = 0,
            videoResolution: String = "",
            controlledTranscode: Boolean = false,
            audioStreamId: Long? = null,
            mediaIndex: Int = 0,
            partIndex: Int = 0,
            location: String = "wan",
            product: String = PLEX_PRODUCT,
            platform: String = PLEX_PLATFORM,
            platformVersion: String = "",
            device: String = "",
            deviceName: String = "",
            playbackId: String? = null,
            deviceCapabilities: DeviceCapabilitySnapshot? = null,
            ffmpegAudioAvailable: Boolean = true,
            forcedBurnStreamId: Long? = null,
        ): String = buildTranscodeEndpointUrl(
            endpointPath = "/video/:/transcode/universal/start.m3u8",
            forcedBurnStreamId = forcedBurnStreamId,
            baseUrl = baseUrl,
            token = token,
            clientIdentifier = clientIdentifier,
            sessionIdentifier = sessionIdentifier,
            ratingKey = ratingKey,
            directPlay = directPlay,
            directStream = directStream,
            maxVideoBitrateKbps = maxVideoBitrateKbps,
            videoResolution = videoResolution,
            controlledTranscode = controlledTranscode,
            audioStreamId = audioStreamId,
            mediaIndex = mediaIndex,
            partIndex = partIndex,
            location = location,
            product = product,
            platform = platform,
            platformVersion = platformVersion,
            device = device,
            deviceName = deviceName,
            playbackId = playbackId,
            deviceCapabilities = deviceCapabilities,
            ffmpegAudioAvailable = ffmpegAudioAvailable,
        )

        private fun buildTranscodeEndpointUrl(
            endpointPath: String,
            baseUrl: String,
            token: String,
            clientIdentifier: String,
            sessionIdentifier: String,
            ratingKey: String,
            directPlay: Boolean,
            directStream: Boolean,
            maxVideoBitrateKbps: Int,
            videoResolution: String,
            controlledTranscode: Boolean,
            audioStreamId: Long?,
            mediaIndex: Int,
            partIndex: Int,
            location: String,
            product: String,
            platform: String,
            platformVersion: String,
            device: String,
            deviceName: String,
            playbackId: String?,
            deviceCapabilities: DeviceCapabilitySnapshot? = null,
            ffmpegAudioAvailable: Boolean = true,
            forcedBurnStreamId: Long? = null,
        ): String {
            val cleanBase = baseUrl.trim().trimEnd('/')
            val metaPath = "/library/metadata/${ratingKey.trim()}"
            val normalizedLocation = if (location.trim().equals("lan", ignoreCase = true)) "lan" else "wan"
            val cleanProduct = StreamUrlResolver.sanitizeHeaderValue(product).ifBlank { PLEX_PRODUCT }
            val cleanPlatform = StreamUrlResolver.sanitizeHeaderValue(platform).ifBlank { PLEX_PLATFORM }
            val cleanPlatformVersion = StreamUrlResolver.sanitizeHeaderValue(platformVersion)
            val cleanDevice = StreamUrlResolver.sanitizeHeaderValue(device).ifBlank { cleanPlatform }
            val cleanDeviceName = StreamUrlResolver.sanitizeHeaderValue(deviceName).ifBlank { cleanProduct }
            val cleanPlaybackId = StreamUrlResolver.sanitizeHeaderValue(playbackId.orEmpty())
            val protocol = if (!endpointPath.endsWith("/start.m3u8") && directPlay && !directStream && !controlledTranscode) {
                "http"
            } else {
                "hls"
            }
            val params = buildList {
                add("hasMDE" to "1")
                add("path" to metaPath)
                add("mediaIndex" to mediaIndex.coerceAtLeast(0).toString())
                add("partIndex" to partIndex.coerceAtLeast(0).toString())
                add("protocol" to protocol)
                add("fastSeek" to "1")
                add("directPlay" to if (directPlay) "1" else "0")
                add("directStream" to if (directStream) "1" else "0")
                add("directStreamAudio" to "1")
                add("location" to normalizedLocation)
                if (controlledTranscode && !directPlay && forcedBurnStreamId != null && forcedBurnStreamId > 0L) {
                    add("subtitles" to "burn")
                    add("skipSubtitles" to "0")
                    add("subtitleStreamID" to forcedBurnStreamId.toString())
                } else {
                    add("subtitles" to "none")
                    add("skipSubtitles" to "1")
                }
                add("copyts" to "1")
                add("autoAdjustQuality" to "0")
                add("session" to sessionIdentifier)
                add("X-Plex-Session-Identifier" to sessionIdentifier)
                add("X-Plex-Client-Profile-Name" to PLEX_CLIENT_PROFILE_NAME)
                add("X-Plex-Product" to cleanProduct)
                add("X-Plex-Version" to PLEX_VERSION)
                add("X-Plex-Platform" to cleanPlatform)
                if (cleanPlatformVersion.isNotEmpty()) {
                    add("X-Plex-Platform-Version" to cleanPlatformVersion)
                }
                add("X-Plex-Device" to cleanDevice)
                add("X-Plex-Device-Name" to cleanDeviceName)
                add("X-Plex-Provides" to PLEX_PROVIDES)
                add("X-Plex-Client-Identifier" to clientIdentifier.ifBlank { "dialbird" })
                if (cleanPlaybackId.isNotEmpty()) {
                    add("X-Plex-Playback-Id" to cleanPlaybackId)
                }
                if (maxVideoBitrateKbps > 0) {
                    add("maxVideoBitrate" to maxVideoBitrateKbps.toString())
                }
                if (videoResolution.isNotBlank()) {
                    add("videoResolution" to videoResolution.trim())
                }
                if (audioStreamId != null && audioStreamId > 0L) {
                    add("audioStreamID" to audioStreamId.toString())
                }
                if (controlledTranscode) {
                    add("videoQuality" to "100")
                    add(
                        "X-Plex-Client-Profile-Extra" to buildControlledTranscodeProfileExtra(
                            deviceCapabilities = deviceCapabilities,
                            ffmpegAudioAvailable = ffmpegAudioAvailable,
                        ),
                    )
                } else if (directStream) {
                    add(
                        "X-Plex-Client-Profile-Extra" to buildDirectStreamProfileExtra(
                            deviceCapabilities = deviceCapabilities,
                            ffmpegAudioAvailable = ffmpegAudioAvailable,
                        ),
                    )
                } else if (directPlay) {
                    add(
                        "X-Plex-Client-Profile-Extra" to buildDirectPlayProfileExtra(
                            deviceCapabilities = deviceCapabilities,
                            ffmpegAudioAvailable = ffmpegAudioAvailable,
                        ),
                    )
                }
                val cleanTok = token.trim()
                if (cleanTok.isNotEmpty()) {
                    add("X-Plex-Token" to cleanTok)
                }
            }
            val qs = params.joinToString("&") { (k, v) -> "${urlEncodeFormUtf8(k)}=${urlEncodeFormUtf8(v)}" }
            return "$cleanBase$endpointPath?$qs"
        }

        fun classifyConnectionTier(
            uri: String,
            address: String,
            local: Boolean,
        ): PlexRouteTier {
            val host = uri.toParsedHttpUrlOrNull()?.host?.ifBlank { address } ?: address
            val cleanHost = host.trim().trimEnd('.').lowercase()
            val cleanAddr = address.trim().trimEnd('.').lowercase()
            if (cleanHost.endsWith(".ts.net") || cleanAddr.endsWith(".ts.net")) {
                return PlexRouteTier.TAILSCALE
            }
            val directIp = DialbirdIpUtils.parseFlexibleIpv4Literal(cleanAddr)
                ?: DialbirdIpUtils.parseFlexibleIpv4Literal(cleanHost)
                ?: LanHostAddressPolicy.parsePlexDirectIpBytes(cleanHost)
            if (directIp != null && directIp.size == 4) {
                val a = directIp[0].toInt() and 0xFF
                val b = directIp[1].toInt() and 0xFF
                if (a == 100 && b in 64..127) {
                    // RFC 6598 CGNAT is shared by Tailscale local NICs (local=true) and ISP WAN CGNAT (local=false).
                    return if (local) PlexRouteTier.TAILSCALE else PlexRouteTier.WAN
                }
                if (DialbirdIpUtils.isPrivateLanAddressBytes(directIp)) return PlexRouteTier.LAN_HTTP
                return PlexRouteTier.WAN
            }
            if (local || StreamUrlResolver.isPrivateLanHostString(cleanHost)) {
                return PlexRouteTier.LAN_HTTP
            }
            return PlexRouteTier.WAN
        }

        fun parsePinResponse(rawJson: String): PlexPinSession {
            val obj = runCatching { json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull()
                ?: throw IOException("Invalid Plex PIN response")
            val id = obj.long("id")
            val code = obj.str("code")
            if (id <= 0L || code.isBlank()) {
                throw IOException("Missing Plex PIN id or code")
            }
            return PlexPinSession(
                id = id,
                code = code,
                authToken = obj.str("authToken"),
                expiresAt = obj.str("expiresAt"),
            )
        }

        fun parseResourcesResponse(rawJson: String): List<PlexResourceServer> =
            parseResourceDirectory(rawJson).servers

        private class ResourceDirectory(
            val servers: List<PlexResourceServer> = emptyList(),
            val candidates: List<PlexResourceServer> = emptyList(),
        )

        private fun parseResourceDirectory(rawJson: String): ResourceDirectory {
            val elem = runCatching { json.parseToJsonElement(rawJson) }.getOrNull() ?: return ResourceDirectory()
            val arr = when (elem) {
                is JsonArray -> elem
                is JsonObject -> (elem["resources"] as? JsonArray)
                    ?: (elem["MediaContainer"] as? JsonObject)?.get("Device") as? JsonArray
                else -> null
            } ?: return ResourceDirectory()
            val servers = linkedMapOf<String, PlexResourceServer>()
            val candidates = linkedMapOf<String, PlexResourceServer>()
            for (entry in arr) {
                val obj = entry as? JsonObject ?: continue
                val roles = obj.str("provides").lowercase().split(',').map { it.trim() }
                val advertised = "server" in roles
                if (!advertised) {
                    if (obj.bool("owned") != true || obj.str("product") != "Plex Media Server") continue
                    if ("controller" !in roles && "sync" !in roles) continue
                }
                val clientId = obj.str("clientIdentifier").ifBlank { obj.str("machineIdentifier") }
                if (clientId.isBlank()) continue
                val name = obj.str("name").ifBlank { "Plex Server" }
                val rawConns = (obj["connections"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
                val conns = rawConns.mapNotNull { c ->
                    val uri = c.str("uri").trimEnd('/')
                    if (uri.isBlank() || !StreamUrlResolver.isSafeHttpUrl(uri)) return@mapNotNull null
                    val relay = c.bool("relay") == true
                    val iPv6 = c.bool("IPv6") == true || c.bool("ipv6") == true
                    if (relay) return@mapNotNull null
                    val addr = c.str("address")
                    val local = c.bool("local") == true
                    val tier = classifyConnectionTier(uri = uri, address = addr, local = local)
                    PlexConnectionEndpoint(
                        uri = uri,
                        protocol = c.str("protocol").ifBlank { if (uri.startsWith("https://", true)) "https" else "http" },
                        address = addr,
                        port = c.int("port").takeIf { it > 0 } ?: 32400,
                        local = local,
                        relay = relay,
                        iPv6 = iPv6,
                        tier = tier,
                    )
                }
                if (conns.isEmpty()) continue
                val target = if (advertised) servers else candidates
                if (clientId in target) continue
                target[clientId] = PlexResourceServer(
                    name = name,
                    clientIdentifier = clientId,
                    accessToken = obj.str("accessToken"),
                    owned = obj.bool("owned") != false,
                    productVersion = obj.str("productVersion"),
                    platform = obj.str("platform"),
                    connections = conns,
                )
            }
            for (id in servers.keys) candidates.remove(id)
            return ResourceDirectory(servers.values.toList(), candidates.values.toList())
        }

        fun parseHomeUsersResponse(rawJson: String): List<PlexHomeUser> {
            val elem = runCatching { json.parseToJsonElement(rawJson) }.getOrNull() ?: return emptyList()
            val arr = when (elem) {
                is JsonArray -> elem
                is JsonObject -> (elem["users"] as? JsonArray)
                    ?: (elem["MediaContainer"] as? JsonObject)?.get("User") as? JsonArray
                else -> null
            } ?: return emptyList()
            return arr.mapNotNull { parseHomeUserObject(it as? JsonObject) }
        }

        fun parseSwitchUserResponse(rawJson: String, fallbackUuid: String = ""): Pair<PlexHomeUser, String> {
            val obj = runCatching { json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull()
                ?: throw IOException("Invalid Plex Home switch response")
            val userObj = (obj["user"] as? JsonObject) ?: obj
            val token = obj.str("authToken").ifBlank { userObj.str("authToken") }
            if (token.isBlank()) throw IOException("Plex Home user switch returned no authToken")
            val user = parseHomeUserObject(userObj, fallbackUuid = fallbackUuid)
                ?: throw IOException("Plex Home user switch returned invalid user")
            return user to token
        }

        private fun parseHomeUserObject(obj: JsonObject?, fallbackUuid: String = ""): PlexHomeUser? {
            if (obj == null) return null
            val uuid = obj.str("uuid").ifBlank { fallbackUuid }
            val title = obj.str("title").ifBlank { obj.str("username") }.ifBlank { "User" }
            if (uuid.isBlank()) return null
            return PlexHomeUser(
                uuid = uuid,
                id = obj.long("id"),
                title = title,
                username = obj.str("username"),
                thumb = obj.str("thumb"),
                hasPassword = obj.bool("hasPassword") == true,
                protected = obj.bool("protected") == true,
                admin = obj.bool("admin") == true,
                restricted = obj.bool("restricted") == true,
            )
        }

        fun parseIdentityResponse(
            rawJson: String,
            baseUrl: String,
            latencyMs: Long = 0L,
        ): PlexEndpointProbeResult {
            val root = runCatching { json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull()
                ?: throw IOException("Invalid Plex identity response")
            val mc = (root["MediaContainer"] as? JsonObject) ?: root
            val machineId = mc.str("machineIdentifier")
            if (machineId.isBlank()) throw IOException("Plex /identity missing machineIdentifier")
            val tier = classifyConnectionTier(
                uri = baseUrl,
                address = baseUrl.toParsedHttpUrlOrNull()?.host.orEmpty(),
                local = false,
            )
            return PlexEndpointProbeResult(
                baseUrl = baseUrl.trimEnd('/'),
                tier = tier,
                machineIdentifier = machineId,
                version = mc.str("version"),
                latencyMs = latencyMs,
            )
        }

        fun parseSectionsResponse(rawJson: String): List<PlexLibrarySection> {
            val root = runCatching { json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull() ?: return emptyList()
            val mc = (root["MediaContainer"] as? JsonObject) ?: root
            val dirs = (mc["Directory"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            return dirs.mapNotNull { d ->
                val key = d.str("key")
                val title = d.str("title")
                val type = d.str("type").lowercase()
                if (key.isBlank() || title.isBlank()) return@mapNotNull null
                if (type !in setOf("movie", "show")) return@mapNotNull null
                PlexLibrarySection(
                    key = key,
                    title = title,
                    type = type,
                    agent = d.str("agent"),
                    thumb = d.str("thumb"),
                    art = d.str("art"),
                )
            }
        }

        fun parseHubsResponse(rawJson: String): List<PlexHub> = decodeHubContainer(rawJson).orEmpty()

        // Search responses can omit Hub. An invalid home response, however, must
        // not overwrite a previous successful result or clear TV recommendations.
        private fun decodeHubContainer(rawJson: String): List<PlexHub>? {
            val root = runCatching { json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull() ?: return null
            val mc = (root["MediaContainer"] as? JsonObject) ?: root
            val hubs = mc["Hub"] as? JsonArray
                ?: return if (mc.intOrNull("size") == 0 && "Hub" !in mc) emptyList() else null
            return hubs.filterIsInstance<JsonObject>().mapNotNull { h ->
                val hubId = h.str("hubIdentifier").ifBlank { h.str("title") }
                val title = h.str("title")
                if (hubId.isBlank() || title.isBlank()) return@mapNotNull null
                val metadataArr = (h["Metadata"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
                val items = metadataArr.mapNotNull(::parseMediaItemObject)
                if (items.isEmpty()) return@mapNotNull null
                PlexHub(
                    hubIdentifier = hubId,
                    title = title,
                    type = h.str("type"),
                    context = h.str("context"),
                    items = items,
                )
            }
        }

        internal fun parseSubtitleMatches(raw: String, ratingKey: String, language: String): List<PlexSubtitleMatch> {
            val root = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
                ?: throw IOException("Invalid subtitle search")
            val container = root["MediaContainer"] as? JsonObject ?: throw IOException("Unsupported subtitle search")
            val streams = container["Stream"] as? JsonArray
                ?: if (container.intOrNull("size") == 0) return emptyList() else throw IOException("Unsupported subtitle search")
            return streams.mapNotNull { element ->
                val s = element as? JsonObject ?: return@mapNotNull null
                val key = s.str("key")
                val provider = s.str("providerTitle")
                val codec = s.str("codec").lowercase()
                val code = s.str("languageCode").lowercase().ifBlank { language.trim().lowercase() }
                if (s.bool("downloaded") == true || key.isBlank() || key.length > 2048 ||
                    key.any { it.isISOControl() } || key.contains("X-Plex-Token", true) ||
                    !SUBTITLE_LANG_RE.matches(code) || !SUBTITLE_CODEC_RE.matches(codec) ||
                    provider.isBlank() || provider.length > 80 ||
                    provider.any { !it.isLetterOrDigit() && it !in " ._()-" }) return@mapNotNull null
                PlexSubtitleMatch(ratingKey, key, provider, codec, code,
                    s.bool("forced") == true, s.bool("hearingImpaired") == true,
                    s.str("title").ifBlank { s.str("displayTitle") }.take(100)
                        .takeIf { name -> name.all { it.isLetterOrDigit() || it in " ._-[]()" } }.orEmpty())
            }.distinctBy { it.sourceKey }.take(20)
        }

        fun parseMetadataListResponse(rawJson: String): List<PlexMediaItem> {
            val root = runCatching { json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull() ?: return emptyList()
            val mc = (root["MediaContainer"] as? JsonObject) ?: root
            val metadataArr = (mc["Metadata"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            return metadataArr.mapNotNull(::parseMediaItemObject)
        }

        fun parseSearchResponse(rawJson: String): List<PlexMediaItem> {
            val hubs = parseHubsResponse(rawJson)
            if (hubs.isNotEmpty()) {
                val seen = HashSet<String>()
                val out = ArrayList<PlexMediaItem>()
                for (hub in hubs) {
                    for (item in hub.items) {
                        if (item.type.lowercase() in setOf("movie", "show", "season", "episode", "collection") && seen.add(item.ratingKey)) {
                            out.add(item)
                        }
                    }
                }
                return out
            }
            return parseMetadataListResponse(rawJson)
        }

        fun parseTimelineResponse(rawJson: String): PlexTimelineResponse {
            val trimmed = rawJson.trim()
            if (trimmed.isEmpty()) return PlexTimelineResponse()
            val root = runCatching { json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
            if (root != null) {
                val mc = (root["MediaContainer"] as? JsonObject) ?: root
                return PlexTimelineResponse(
                    terminationCode = mc.intOrNull("terminationCode"),
                    terminationText = mc.str("terminationText"),
                )
            }
            if (trimmed.contains("termination", ignoreCase = true)) {
                val code = xmlTerminationCodeRe.find(trimmed)?.groupValues?.getOrNull(1)?.toIntOrNull()
                val text = xmlTerminationTextRe.find(trimmed)?.groupValues?.getOrNull(1)?.trim().orEmpty()
                if (code != null || text.isNotEmpty()) {
                    return PlexTimelineResponse(terminationCode = code, terminationText = text)
                }
            }
            return PlexTimelineResponse()
        }

        fun parseTranscodeDecisionResponse(rawJson: String): PlexTranscodeDecision {
            val root = runCatching { json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull()
                ?: throw IOException("Invalid Plex transcode decision JSON")
            val mc = (root["MediaContainer"] as? JsonObject) ?: root
            val generalCode = mc.int("generalDecisionCode")
            val generalText = mc.str("generalDecisionText")
            val mdeCode = mc.int("mdeDecisionCode")
            val mdeText = mc.str("mdeDecisionText")
            val transcodeCode = mc.int("transcodeDecisionCode")
            val transcodeText = mc.str("transcodeDecisionText")
            val sessionKey = mc.str("transcodeSessionKey")
            val metadata = (mc["Metadata"] as? JsonArray)?.firstOrNull() as? JsonObject
            val media = (metadata?.get("Media") as? JsonArray)?.firstOrNull() as? JsonObject
                ?: (mc["Media"] as? JsonArray)?.firstOrNull() as? JsonObject
            val part = (media?.get("Part") as? JsonArray)?.firstOrNull() as? JsonObject
            val streams = (part?.get("Stream") as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            fun pickActiveStream(type: Int): JsonObject? {
                val matching = streams.filter { it.int("streamType") == type }
                if (matching.isEmpty()) return null
                return matching.firstOrNull { it.str("decision").isNotBlank() && it.bool("selected") == true }
                    ?: matching.firstOrNull { it.str("decision").isNotBlank() }
                    ?: matching.firstOrNull { it.bool("selected") == true }
                    ?: matching.first()
            }
            val videoStream = pickActiveStream(1)
            val audioStream = pickActiveStream(2)
            val subStream = pickActiveStream(3)
            val partDecision = part?.str("decision").orEmpty()
            val topVideoDecision = mc.str("videoDecision").ifBlank { part?.str("videoDecision").orEmpty() }
            val videoDecision = when {
                topVideoDecision.isNotBlank() -> topVideoDecision
                videoStream?.str("decision")?.isNotBlank() == true -> videoStream.str("decision")
                partDecision.equals("directplay", ignoreCase = true) ||
                    partDecision.equals("directstream", ignoreCase = true) ||
                    partDecision.equals("copy", ignoreCase = true) -> "copy"
                partDecision.equals("transcode", ignoreCase = true) -> "transcode"
                generalCode == 1000 -> "copy"
                else -> ""
            }
            val audioDecision = mc.str("audioDecision")
                .ifBlank { audioStream?.str("decision").orEmpty() }
                .ifBlank {
                    when {
                        partDecision.equals("directplay", ignoreCase = true) ||
                            partDecision.equals("copy", ignoreCase = true) ||
                            generalCode == 1000 -> "copy"
                        partDecision.equals("transcode", ignoreCase = true) -> "transcode"
                        else -> ""
                    }
                }
            val subtitleDecision = mc.str("subtitleDecision")
                .ifBlank { subStream?.str("decision").orEmpty() }
                .ifBlank { "none" }
            val directPlayUrl = mc.str("directPlayUrl")
                .ifBlank { if (partDecision.equals("directplay", ignoreCase = true)) part?.str("key").orEmpty() else "" }
                .takeIf { it.isNotBlank() }
            return PlexTranscodeDecision(
                generalDecisionCode = generalCode,
                generalDecisionText = generalText,
                videoDecision = videoDecision,
                audioDecision = audioDecision,
                subtitleDecision = subtitleDecision,
                transcodeSessionKey = sessionKey,
                container = media?.str("container").orEmpty().ifBlank { part?.str("container").orEmpty() },
                videoCodec = videoStream?.str("codec").orEmpty().ifBlank { media?.str("videoCodec").orEmpty() },
                audioCodec = audioStream?.str("codec").orEmpty().ifBlank { media?.str("audioCodec").orEmpty() },
                bitrateKbps = media?.int("bitrate") ?: 0,
                directPlayUrl = directPlayUrl,
                mdeDecisionCode = mdeCode,
                mdeDecisionText = mdeText,
                transcodeDecisionCode = transcodeCode,
                transcodeDecisionText = transcodeText,
            )
        }

        private fun parseMediaItemObject(obj: JsonObject): PlexMediaItem? {
            val ratingKey = obj.str("ratingKey")
            val title = obj.str("title")
            if (ratingKey.isBlank() || title.isBlank()) return null
            val genres = (obj["Genre"] as? JsonArray).orEmpty()
                .filterIsInstance<JsonObject>()
                .mapNotNull { it.str("tag").takeIf(String::isNotEmpty) }
            val mediaList = (obj["Media"] as? JsonArray).orEmpty()
                .filterIsInstance<JsonObject>()
                .map(::parseMediaVersion)
            val markers = (obj["Marker"] as? JsonArray).orEmpty()
                .filterIsInstance<JsonObject>()
                .mapNotNull { m ->
                    val type = m.str("type").lowercase()
                    val start = m.long("startTimeOffset")
                    val end = m.long("endTimeOffset")
                    if (type.isBlank() || end <= start) return@mapNotNull null
                    PlexMarker(
                        id = m.long("id"),
                        type = type,
                        startTimeOffsetMs = start,
                        endTimeOffsetMs = end,
                        final = m.bool("final") == true,
                    )
                }
                .sortedBy { it.startTimeOffsetMs }
            val chapters = (obj["Chapter"] as? JsonArray).orEmpty()
                .filterIsInstance<JsonObject>()
                .mapNotNull { c ->
                    val start = c.long("startTimeOffset")
                    val end = c.long("endTimeOffset")
                    if (end <= start) return@mapNotNull null
                    PlexChapter(
                        id = c.long("id"),
                        index = c.int("index"),
                        tag = c.str("tag"),
                        startTimeOffsetMs = start,
                        endTimeOffsetMs = end,
                        thumb = c.str("thumb"),
                    )
                }
                .sortedBy { it.startTimeOffsetMs }
            return PlexMediaItem(
                ratingKey = ratingKey,
                key = obj.str("key").ifBlank { "/library/metadata/$ratingKey" },
                guid = obj.str("guid"),
                type = obj.str("type").lowercase(),
                title = title,
                originalTitle = obj.str("originalTitle"),
                summary = obj.str("summary").take(2500),
                year = obj.intOrNull("year"),
                contentRating = obj.str("contentRating"),
                rating = obj.floatOrNull("rating"),
                audienceRating = obj.floatOrNull("audienceRating"),
                durationMs = obj.long("duration"),
                viewOffsetMs = obj.long("viewOffset"),
                viewCount = obj.int("viewCount"),
                lastViewedAt = obj.long("lastViewedAt").takeIf { it > 0L } ?: obj.long("viewedAt").coerceAtLeast(0L),
                thumb = obj.str("thumb"),
                art = obj.str("art"),
                parentThumb = obj.str("parentThumb"),
                grandparentThumb = obj.str("grandparentThumb"),
                grandparentArt = obj.str("grandparentArt"),
                parentRatingKey = obj.str("parentRatingKey"),
                grandparentRatingKey = obj.str("grandparentRatingKey"),
                parentTitle = obj.str("parentTitle"),
                grandparentTitle = obj.str("grandparentTitle"),
                index = obj.intOrNull("index"),
                parentIndex = obj.intOrNull("parentIndex"),
                leafCount = obj.int("leafCount"),
                viewedLeafCount = obj.int("viewedLeafCount"),
                librarySectionId = obj.str("librarySectionID"),
                librarySectionTitle = obj.str("librarySectionTitle"),
                genres = genres,
                media = mediaList,
                markers = markers,
                chapters = chapters,
                editionTitle = obj.str("editionTitle"),
            )
        }

        private fun parseMediaVersion(obj: JsonObject): PlexMediaVersion {
            val parts = (obj["Part"] as? JsonArray).orEmpty()
                .filterIsInstance<JsonObject>()
                .map(::parseMediaPart)
            return PlexMediaVersion(
                id = obj.long("id"),
                bitrateKbps = obj.int("bitrate"),
                width = obj.int("width"),
                height = obj.int("height"),
                videoCodec = obj.str("videoCodec"),
                audioCodec = obj.str("audioCodec"),
                audioChannels = obj.int("audioChannels"),
                container = obj.str("container"),
                videoProfile = obj.str("videoProfile"),
                parts = parts,
                selected = obj.bool("selected") == true,
            )
        }

        private fun parseMediaPart(obj: JsonObject): PlexMediaPart {
            val streams = (obj["Stream"] as? JsonArray).orEmpty()
                .filterIsInstance<JsonObject>()
                .map(::parseMediaStream)
            return PlexMediaPart(
                id = obj.long("id"),
                key = obj.str("key"),
                file = obj.str("file"),
                sizeBytes = obj.long("size"),
                durationMs = obj.long("duration"),
                container = obj.str("container"),
                streams = streams,
                accessible = obj.bool("accessible") != false,
                exists = obj.bool("exists") != false,
                hasPreviewIndex = obj.str("indexes").split(',').any { it.trim() == "sd" },
            )
        }

        private fun parseMediaStream(obj: JsonObject): PlexMediaStream = PlexMediaStream(
            id = obj.long("id"),
            streamType = obj.int("streamType"),
            codec = obj.str("codec"),
            displayTitle = obj.str("displayTitle"),
            extendedDisplayTitle = obj.str("extendedDisplayTitle"),
            language = obj.str("language"),
            languageCode = obj.str("languageCode"),
            selected = obj.bool("selected") == true,
            default = obj.bool("default") == true,
            forced = obj.bool("forced") == true,
            key = obj.str("key"),
            channels = obj.int("channels"),
            bitDepth = obj.int("bitDepth"),
            profile = obj.str("profile"),
            dolbyVisionProfile = obj.intOrNull("DOVIProfile"),
            dolbyVisionBlPresent = obj.bool("DOVIBLPresent") == true,
            dolbyVisionElPresent = obj.bool("DOVIELPresent") == true,
            dolbyVisionRpuPresent = obj.bool("DOVIRPUPresent") == true,
            colorTransfer = obj.str("colorTrc"),
            colorSpace = obj.str("colorSpace"),
            index = obj.intOrNull("index"),
            hearingImpaired = obj.bool("hearingImpaired") == true,
            title = obj.str("title"),
            languageTag = obj.str("languageTag"),
        )

        private fun httpErrorMessage(code: Int): String = when (code) {
            401 -> "Plex authentication failed (401)"
            403 -> "Plex access denied (403)"
            404 -> "Plex endpoint not found (404)"
            else -> "Plex HTTP $code"
        }

        private fun JsonObject.str(key: String): String =
            (this[key] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()

        private fun JsonObject.int(key: String): Int =
            (this[key] as? JsonPrimitive)?.intOrNull ?: 0

        private fun JsonObject.intOrNull(key: String): Int? =
            (this[key] as? JsonPrimitive)?.intOrNull

        private fun JsonObject.long(key: String): Long =
            (this[key] as? JsonPrimitive)?.longOrNull ?: 0L

        private fun JsonObject.floatOrNull(key: String): Float? =
            (this[key] as? JsonPrimitive)?.floatOrNull

        private fun JsonObject.bool(key: String): Boolean? {
            val prim = this[key] as? JsonPrimitive ?: return null
            prim.booleanOrNull?.let { return it }
            return when (prim.contentOrNull?.trim()) {
                "1", "true", "TRUE" -> true
                "0", "false", "FALSE" -> false
                else -> null
            }
        }
    }
}
