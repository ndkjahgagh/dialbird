package com.dialbird.app.jellyfin

import com.dialbird.app.DialbirdBuildConstants
import com.dialbird.app.data.BoundedLruCache
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.jsonBoolOrNull
import com.dialbird.app.data.config.jsonDoubleOrNull
import com.dialbird.app.data.config.jsonInt
import com.dialbird.app.data.config.jsonIntOrNull
import com.dialbird.app.data.config.jsonLong
import com.dialbird.app.data.config.jsonStringIgnoreCase
import com.dialbird.app.data.config.jsonTrimmedString
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.ingest.HttpRequestSpec
import com.dialbird.app.data.ingest.IngestRegexes
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.IptvHttpSecurity
import com.dialbird.app.data.mapping.MappedChannelCandidate
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.data.net.urlEncodeFormUtf8
import com.dialbird.app.data.net.urlEncodePathSegmentUtf8
import com.dialbird.app.player.ConversionEvidence
import com.dialbird.app.player.DeviceCapabilitySnapshot
import com.dialbird.app.plex.MediaCodecProfilePolicy
import kotlin.time.Instant
import kotlin.time.TimeSource
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okio.IOException

internal expect suspend fun discoverJellyfinServersUdpAsync(
    timeoutMs: Long,
    port: Int,
    targetAddresses: List<String>,
): List<JellyfinDiscoveredServer>

/**
 * Lightweight, zero-dependency Jellyfin REST client backed by Dialbird's SSRF-guarded [IptvHttpClient].
 * Keeps strictly bounded in-memory caches (<= 200 items) and zero persistence outside CredentialStore.
 */
class JellyfinClient(
    internal val httpClient: IptvHttpClient = IptvHttpClient(),
) {
    private data class CachedJellyfinItem(
        val item: JellyfinItem,
        val cachedAtMs: Long,
    )

    private val startMark = TimeSource.Monotonic.markNow()
    internal var monotonicNowMs: () -> Long = { startMark.elapsedNow().inWholeMilliseconds }
    private val cacheLock = SynchronizedObject()
    private val itemCache = BoundedLruCache<String, CachedJellyfinItem>(64, MAX_CACHED_ITEMS)

    fun clearCache() {
        synchronized(cacheLock) { itemCache.clear() }
    }

    suspend fun probeServerAsync(rawServerUrl: String): JellyfinPublicSystemInfo =
        probeServerCanonicalAsync(rawServerUrl).first

    suspend fun probeServerCanonicalAsync(rawServerUrl: String): Pair<JellyfinPublicSystemInfo, String> {
        val base = normalizeServerUrl(rawServerUrl)
        val (raw, finalUrl) = executeJsonWithFinalUrlAsync(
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

    suspend fun isQuickConnectEnabledAsync(rawServerUrl: String): Boolean {
        val base = normalizeServerUrl(rawServerUrl)
        val raw = runSuspendCatching {
            executeJsonAsync("GET", "$base/QuickConnect/Enabled", base, token = "", deviceId = "", deviceName = "Dialbird")
        }.getOrNull()?.trim().orEmpty()
        return raw.equals("true", ignoreCase = true)
    }

    suspend fun initiateQuickConnectAsync(rawServerUrl: String, deviceId: String, deviceName: String): JellyfinQuickConnectState {
        val base = normalizeServerUrl(rawServerUrl)
        val raw = executeJsonAsync(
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

    suspend fun pollQuickConnectAsync(rawServerUrl: String, secret: String, deviceId: String, deviceName: String): JellyfinQuickConnectState {
        val base = normalizeServerUrl(rawServerUrl)
        val encSecret = urlEncodeFormUtf8(secret)
        val raw = executeJsonAsync(
            method = "GET",
            url = "$base/QuickConnect/Connect?secret=$encSecret",
            serverBase = base,
            token = "",
            deviceId = deviceId,
            deviceName = deviceName,
        )
        return json.decodeFromString(raw)
    }

    suspend fun authenticateWithQuickConnectAsync(rawServerUrl: String, secret: String, deviceId: String, deviceName: String): JellyfinAuthResult {
        val base = normalizeServerUrl(rawServerUrl)
        val body = buildJsonObject { put("Secret", secret) }.toString()
        val raw = executeJsonAsync(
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

    suspend fun authenticateByNameAsync(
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
        val raw = executeJsonAsync(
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

    suspend fun logoutAsync(config: JellyfinConfig, deviceName: String = "Dialbird") {
        if (!config.isConfigured) return
        val base = runCatching { normalizeServerUrl(config.serverUrl) }.getOrNull() ?: return
        runSuspendCatching {
            executeJsonAsync(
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

    suspend fun fetchHomeFeedAsync(
        config: JellyfinConfig,
        deviceName: String = "Dialbird",
        allowedViewPredicate: (JellyfinLibraryView) -> Boolean = { true },
        tagMultiViewHomeItems: Boolean = false,
    ): JellyfinHomeFeed {
        val base = normalizeServerUrl(config.serverUrl)
        val pathUid = urlEncodePathSegmentUtf8(config.userId)
        val queryUid = urlEncodeFormUtf8(config.userId)
        val permits = Semaphore(MAX_CONCURRENT_VIEW_QUERIES)
        val viewsRaw = executeJsonAsync("GET", "$base/Users/$pathUid/Views", base, config.accessToken, config.deviceId, deviceName)
        val allViews = parseLibraryViews(viewsRaw)
        val views = allViews.filter(allowedViewPredicate)
        if (views.isEmpty()) {
            return JellyfinHomeFeed(views = emptyList())
        }
        suspend fun runIsolatedHomeRow(block: suspend () -> List<JellyfinItem>): Result<List<JellyfinItem>> = try {
            Result.success(block())
        } catch (c: CancellationException) {
            throw c
        } catch (m: MalformedHomeResponseException) {
            throw m
        } catch (auth: JellyfinHttpException) {
            if (auth.statusCode == 401) throw auth
            Result.failure(auth)
        } catch (e: Exception) {
            Result.failure(e)
        }
        val usePerViewScopedQueries = views.size < allViews.size || (tagMultiViewHomeItems && views.size > 1)
        val (resume, nextUp, latest) = if (usePerViewScopedQueries) {
            val scopedViews = views.take(MAX_SCOPED_HOME_VIEWS)
            coroutineScope {
                val perView = scopedViews.map { view ->
                    async {
                        val encParent = urlEncodeFormUtf8(view.id)
                        val viewResume = async {
                            runIsolatedHomeRow {
                                permits.withPermit {
                                    executeJsonAsync(
                                        "GET",
                                        "$base/Users/$pathUid/Items/Resume?ParentId=$encParent&Limit=20&Recursive=true&Fields=Overview,Genres,PrimaryImageAspectRatio,ChildCount,ProviderIds&MediaTypes=Video&EnableUserData=true&EnableImages=true&ImageTypeLimit=1&EnableImageTypes=Primary,Backdrop,Thumb",
                                        base,
                                        config.accessToken,
                                        config.deviceId,
                                        deviceName,
                                    )
                                }.let { page ->
                                    parseHomeRows(page).map { it.copy(libraryViewName = view.name) }
                                }
                            }
                        }
                        val viewNextUp = async {
                            runIsolatedHomeRow {
                                permits.withPermit {
                                    executeJsonAsync(
                                        "GET",
                                        "$base/Shows/NextUp?UserId=$queryUid&ParentId=$encParent&Limit=20&Fields=Overview,Genres,DateCreated,ChildCount,ProviderIds&EnableUserData=true&EnableImages=true&ImageTypeLimit=1&EnableImageTypes=Primary,Backdrop,Thumb",
                                        base,
                                        config.accessToken,
                                        config.deviceId,
                                        deviceName,
                                    )
                                }.let { page ->
                                    parseHomeRows(page).map { it.copy(libraryViewName = view.name) }
                                }
                            }
                        }
                        val viewLatest = async {
                            runIsolatedHomeRow {
                                permits.withPermit {
                                    executeJsonAsync(
                                        "GET",
                                        "$base/Users/$pathUid/Items/Latest?ParentId=$encParent&Limit=24&IncludeItemTypes=Movie,Series&Fields=Overview,Genres,DateCreated,ChildCount,ProviderIds&EnableUserData=true&EnableImages=true&ImageTypeLimit=1&EnableImageTypes=Primary,Backdrop,Thumb",
                                        base,
                                        config.accessToken,
                                        config.deviceId,
                                        deviceName,
                                    )
                                }.let { page ->
                                    parseHomeRows(page, allowArray = true).map { it.copy(libraryViewName = view.name) }
                                }
                            }
                        }
                        Triple(viewResume.await(), viewNextUp.await(), viewLatest.await())
                    }
                }.awaitAll()
                val allResults = perView.flatMap { listOf(it.first, it.second, it.third) }
                if (allResults.isNotEmpty() && allResults.none { it.isSuccess }) {
                    throw allResults.firstNotNullOf { it.exceptionOrNull() }
                }
                val interleavedNextUp = buildList<JellyfinItem> {
                    val lists = perView.map { it.second.getOrDefault(emptyList()) }
                    val maxLen = lists.maxOfOrNull { it.size } ?: 0
                    for (idx in 0 until maxLen) {
                        for (list in lists) {
                            if (idx < list.size) add(list[idx])
                        }
                    }
                }
                Triple(
                    perView.flatMap { it.first.getOrDefault(emptyList()) }.distinctBy { it.id }.sortedByDescending { it.lastPlayedEpochMs }.take(20),
                    interleavedNextUp.distinctBy { it.id }.take(20),
                    perView.flatMap { it.third.getOrDefault(emptyList()) }.distinctBy { it.id }.sortedByDescending { it.dateCreatedEpochMs }.take(24),
                )
            }
        } else {
            // Single-view server: every Home item belongs to that sole view.
            // Unfiltered multi-view server without per-view queries: NEVER fake-tag with views.first().name.
            val homeScopeTag = if (views.size == 1 && allViews.size == 1) views[0].name else ""
            coroutineScope {
                val resumeDeferred = async {
                    runIsolatedHomeRow {
                        permits.withPermit {
                            executeJsonAsync(
                                "GET",
                                "$base/Users/$pathUid/Items/Resume?Limit=20&Recursive=true&Fields=Overview,Genres,PrimaryImageAspectRatio,ChildCount,ProviderIds&MediaTypes=Video&EnableUserData=true&EnableImages=true&ImageTypeLimit=1&EnableImageTypes=Primary,Backdrop,Thumb",
                                base,
                                config.accessToken,
                                config.deviceId,
                                deviceName,
                            )
                        }.let { page ->
                            parseHomeRows(page).map { if (homeScopeTag.isNotEmpty()) it.copy(libraryViewName = homeScopeTag) else it }
                        }
                    }
                }
                val nextUpDeferred = async {
                    runIsolatedHomeRow {
                        permits.withPermit {
                            executeJsonAsync(
                                "GET",
                                "$base/Shows/NextUp?UserId=$queryUid&Limit=20&Fields=Overview,Genres,DateCreated,ChildCount,ProviderIds&EnableUserData=true&EnableImages=true&ImageTypeLimit=1&EnableImageTypes=Primary,Backdrop,Thumb",
                                base,
                                config.accessToken,
                                config.deviceId,
                                deviceName,
                            )
                        }.let { page ->
                            parseHomeRows(page).map { if (homeScopeTag.isNotEmpty()) it.copy(libraryViewName = homeScopeTag) else it }
                        }
                    }
                }
                val latestDeferred = async {
                    runIsolatedHomeRow {
                        permits.withPermit {
                            executeJsonAsync(
                                "GET",
                                "$base/Users/$pathUid/Items/Latest?Limit=24&IncludeItemTypes=Movie,Series&Fields=Overview,Genres,DateCreated,ChildCount,ProviderIds&EnableUserData=true&EnableImages=true&ImageTypeLimit=1&EnableImageTypes=Primary,Backdrop,Thumb",
                                base,
                                config.accessToken,
                                config.deviceId,
                                deviceName,
                            )
                        }.let { page ->
                            parseHomeRows(page, allowArray = true).map { if (homeScopeTag.isNotEmpty()) it.copy(libraryViewName = homeScopeTag) else it }
                        }
                    }
                }
                val resumeRes = resumeDeferred.await()
                val nextUpRes = nextUpDeferred.await()
                val latestRes = latestDeferred.await()
                val allResults = listOf(resumeRes, nextUpRes, latestRes)
                if (allResults.none { it.isSuccess }) {
                    throw allResults.firstNotNullOf { it.exceptionOrNull() }
                }
                Triple(
                    resumeRes.getOrDefault(emptyList()),
                    nextUpRes.getOrDefault(emptyList()),
                    latestRes.getOrDefault(emptyList()),
                )
            }
        }
        cacheItems(config, resume)
        cacheItems(config, nextUp)
        cacheItems(config, latest)

        return JellyfinHomeFeed(
            views = views,
            resumeItems = resume,
            nextUpItems = nextUp,
            latestItems = latest,
        )
    }

    suspend fun fetchLibraryItemsAsync(
        config: JellyfinConfig,
        parentId: String,
        startIndex: Int = 0,
        limit: Int = 60,
        searchTerm: String = "",
        deviceName: String = "Dialbird",
        collectionType: String = "",
    ): JellyfinItemsPage {
        val base = normalizeServerUrl(config.serverUrl)
        val uid = urlEncodePathSegmentUtf8(config.userId)
        val includeItemTypes = when (collectionType.trim().lowercase()) {
            "homevideos" -> "Video"
            "musicvideos" -> "MusicVideo"
            "trailers" -> "Trailer"
            "", "mixed", "folders" -> if (parentId.isNotBlank() && parentId != "*" && searchTerm.isBlank()) {
                "Movie,Series,Video"
            } else {
                "Movie,Series"
            }
            else -> "Movie,Series"
        }
        val qs = buildString {
            append("IncludeItemTypes=").append(includeItemTypes).append("&Recursive=true&SortBy=SortName&SortOrder=Ascending")
            append("&Fields=Overview,Genres,ChildCount,ProviderIds&EnableUserData=true&EnableImages=true&ImageTypeLimit=1&EnableImageTypes=Primary,Backdrop,Thumb")
            append("&StartIndex=").append(startIndex.coerceAtLeast(0))
            append("&Limit=").append(limit.coerceIn(1, 100))
            if (parentId.isNotBlank() && parentId != "*") {
                append("&ParentId=").append(urlEncodeFormUtf8(parentId))
            }
            if (searchTerm.isNotBlank()) {
                append("&SearchTerm=").append(urlEncodeFormUtf8(searchTerm.trim()))
            }
        }
        val raw = executeJsonAsync("GET", "$base/Users/$uid/Items?$qs", base, config.accessToken, config.deviceId, deviceName)
        val page = parseItemsEnvelopePage(raw)
        cacheItems(config, page.items)
        return page
    }

    suspend fun fetchSeasonsAsync(config: JellyfinConfig, seriesId: String, deviceName: String = "Dialbird"): List<JellyfinItem> {
        val base = normalizeServerUrl(config.serverUrl)
        val uid = urlEncodeFormUtf8(config.userId)
        val sid = urlEncodePathSegmentUtf8(seriesId)
        val raw = executeJsonAsync(
            "GET",
            "$base/Shows/$sid/Seasons?UserId=$uid&Fields=Overview,ChildCount,ProviderIds&EnableUserData=true",
            base,
            config.accessToken,
            config.deviceId,
            deviceName,
        )
        return parseItemsEnvelopePage(raw).items
    }

    suspend fun fetchEpisodesAsync(
        config: JellyfinConfig,
        seriesId: String,
        seasonId: String = "",
        deviceName: String = "Dialbird",
    ): List<JellyfinItem> {
        val base = normalizeServerUrl(config.serverUrl)
        val uid = urlEncodeFormUtf8(config.userId)
        val sid = urlEncodePathSegmentUtf8(seriesId)
        val seasonParam = if (seasonId.isNotBlank()) "&SeasonId=${urlEncodeFormUtf8(seasonId)}" else ""
        val raw = executeJsonAsync(
            "GET",
            "$base/Shows/$sid/Episodes?UserId=$uid$seasonParam&Fields=Overview,ChildCount,ProviderIds&EnableUserData=true",
            base,
            config.accessToken,
            config.deviceId,
            deviceName,
        )
        val eps = parseItemsEnvelopePage(raw).items
        cacheItems(config, eps)
        return eps
    }

    suspend fun fetchItemDetailAsync(
        config: JellyfinConfig,
        itemId: String,
        deviceName: String = "Dialbird",
        forceRefresh: Boolean = false,
    ): JellyfinItem {
        val cacheKey = itemCacheKey(config, itemId)
        val now = monotonicNowMs()
        if (!forceRefresh) {
            synchronized(cacheLock) { itemCache[cacheKey] }
                ?.takeIf {
                    (now - it.cachedAtMs) in 0L until ITEM_CACHE_TTL_MS &&
                        (it.item.overview.isNotBlank() || it.item.runTimeTicks > 0L)
                }
                ?.let { return it.item }
        }
        val base = normalizeServerUrl(config.serverUrl)
        val uid = urlEncodePathSegmentUtf8(config.userId)
        val iid = urlEncodePathSegmentUtf8(itemId)
        val raw = executeJsonAsync("GET", "$base/Users/$uid/Items/$iid", base, config.accessToken, config.deviceId, deviceName)
        val obj = json.parseToJsonElement(raw) as? JsonObject ?: throw IOException("Invalid Jellyfin item response")
        val item = parseItemObject(obj) ?: throw IOException("Empty Jellyfin item")
        cacheItems(config, listOf(item))
        return item
    }

    suspend fun fetchMediaSegments(
        config: JellyfinConfig,
        itemId: String,
        deviceName: String = "Dialbird",
    ): List<JellyfinMediaSegment> {
        if (!config.isConfigured || itemId.isBlank()) return emptyList()
        val base = runCatching { normalizeServerUrl(config.serverUrl) }.getOrNull() ?: return emptyList()
        val iid = urlEncodePathSegmentUtf8(itemId)
        val endpoints = listOf(
            "$base/MediaSegments/$iid",
            "$base/Episode/$iid/IntroSkipperSegments",
            "$base/Episode/$iid/Timestamps",
        )
        for (endpoint in endpoints) {
            val parsed = try {
                val raw = executeJsonAsync(
                    method = "GET",
                    url = endpoint,
                    serverBase = base,
                    token = config.accessToken,
                    deviceId = config.deviceId,
                    deviceName = deviceName,
                )
                parseMediaSegmentsResponse(raw)
            } catch (c: CancellationException) {
                throw c
            } catch (e: JellyfinHttpException) {
                if (e.statusCode == 401 || e.statusCode == 403) return emptyList()
                emptyList()
            } catch (t: Throwable) {
                if (isConnectOrTimeoutFailure(t)) return emptyList()
                emptyList()
            }
            if (parsed.isNotEmpty()) return parsed
        }
        return emptyList()
    }

    /** Chapters and seek thumbnails for the item being played. Browse lists do not request either. */
    suspend fun fetchSeekMetadataAsync(
        config: JellyfinConfig,
        itemId: String,
        mediaSourceId: String,
        deviceName: String = "Dialbird",
    ): JellyfinSeekMetadata {
        if (!config.isConfigured || itemId.isBlank()) return JellyfinSeekMetadata()
        val base = normalizeServerUrl(config.serverUrl)
        val uid = urlEncodePathSegmentUtf8(config.userId)
        val iid = urlEncodePathSegmentUtf8(itemId)
        val raw = executeJsonAsync("GET", "$base/Users/$uid/Items/$iid", base, config.accessToken, config.deviceId, deviceName)
        return parseSeekMetadata(raw, itemId, mediaSourceId)
    }

    suspend fun fetchPlaybackPlanAsync(
        config: JellyfinConfig,
        itemId: String,
        forceTranscode: Boolean = false,
        maxBitrateOverrideBps: Int? = null,
        deviceName: String = "Dialbird",
        deviceCapabilities: DeviceCapabilitySnapshot? = null,
        ffmpegAudioAvailable: Boolean = true,
        audioStreamIndex: Int? = null,
        subtitleStreamIndex: Int? = null,
        localMaxBitrateMbps: Int? = null,
        remoteMaxBitrateMbps: Int? = null,
        isLocalNetwork: Boolean? = null,
        /**
         * Set for a tuner channel. The server then opens the tuner with this call, and the id that closes it is
         * reported here before the reply is judged, because a reply that cannot be played has opened one too.
         */
        onLiveStreamOpened: ((String) -> Unit)? = null,
        mediaSourceId: String? = null,
        requireVideoTranscode: Boolean = forceTranscode,
        allowVideoStreamCopy: Boolean? = null,
        allowAudioStreamCopy: Boolean? = null,
    ): JellyfinPlaybackPlan {
        val base = normalizeServerUrl(config.serverUrl)
        val parsedBase = base.toParsedHttpUrlOrNull() ?: throw IOException("Invalid Jellyfin server URL")
        val allowLan = StreamUrlResolver.isPrivateLanHostString(parsedBase.host) ||
            LanHostAddressPolicy.isAllowedLanHostString(parsedBase.host)
        val route = resolveNetworkRoute(base, isLocalTransport = isLocalNetwork)
        val effectiveBitrate = maxBitrateOverrideBps ?: resolveEffectiveMaxBitrateBps(
            route = route,
            localMaxBitrateMbps = localMaxBitrateMbps,
            remoteMaxBitrateMbps = remoteMaxBitrateMbps,
            legacyFallbackBps = config.maxStreamingBitrateBps,
        )
        // A live source often has no bitrate and then counts as over the cap. Asking for a conversion at once
        // avoids the second request below, which would open a second tuner.
        val transcodeOnly = forceTranscode || (onLiveStreamOpened != null && effectiveBitrate > 0)
        val effectiveCapBps = resolveEffectivePlaybackBitrateCapBps(effectiveBitrate, transcodeOnly)
        val uid = urlEncodeFormUtf8(config.userId)
        val iid = urlEncodePathSegmentUtf8(itemId)
        val authHeader = buildAuthorizationHeader(
            deviceName = deviceName,
            deviceId = config.deviceId.ifBlank { "dialbird" },
            token = config.accessToken,
        )
        suspend fun requestPlan(capBps: Int, forceTx: Boolean): JellyfinPlaybackPlan {
            val effectiveRequireVideoTx = forceTx || requireVideoTranscode
            val effectiveAllowVideoCopy = allowVideoStreamCopy ?: (!forceTx && !requireVideoTranscode)
            val effectiveAllowAudioCopy = allowAudioStreamCopy ?: !forceTx
            val payload = buildPlaybackInfoPayload(
                userId = config.userId,
                maxStreamingBitrateBps = capBps,
                enableDirectPlay = !forceTx,
                deviceCapabilities = deviceCapabilities,
                ffmpegAudioAvailable = ffmpegAudioAvailable,
                audioStreamIndex = audioStreamIndex,
                subtitleStreamIndex = subtitleStreamIndex,
                openLiveStream = onLiveStreamOpened != null,
                mediaSourceId = mediaSourceId,
                allowVideoStreamCopy = effectiveAllowVideoCopy,
                allowAudioStreamCopy = effectiveAllowAudioCopy,
            )
            val raw = executeJsonAsync(
                method = "POST",
                url = "$base/Items/$iid/PlaybackInfo?UserId=$uid",
                serverBase = base,
                token = config.accessToken,
                deviceId = config.deviceId,
                deviceName = deviceName,
                bodyJson = payload,
            )
            return parsePlaybackInfoResponse(
                onLiveStreamOpened = onLiveStreamOpened,
                serverUrl = base,
                itemId = itemId,
                rawJson = raw,
                maxBitrateBps = effectiveBitrate,
                authHeaderValue = authHeader,
                allowPrivateLan = allowLan,
                forceTranscode = forceTx,
                requestedAudioStreamIndex = audioStreamIndex,
                requestedSubtitleStreamIndex = subtitleStreamIndex,
                deviceCapabilities = deviceCapabilities,
                preferredMediaSourceId = mediaSourceId,
                requireVideoTranscode = effectiveRequireVideoTx,
            )
        }
        return try {
            requestPlan(effectiveCapBps, transcodeOnly)
        } catch (err: MissingTranscodeUrlForCapException) {
            if (transcodeOnly || onLiveStreamOpened != null || !err.retryableWithForceTranscode) throw err
            if (err.playSessionId.isNotBlank()) {
                stopActiveTranscodeAsync(config, err.playSessionId, deviceName)
            }
            requestPlan(effectiveCapBps, forceTx = true)
        }
    }

    private fun buildPlaybackReportJson(
        plan: JellyfinPlaybackPlan,
        positionMs: Long,
        playMethod: JellyfinPlayMethod,
        includeCanSeek: Boolean = true,
        isPaused: Boolean? = null,
        audioStreamIndex: Int? = plan.selectedAudioStreamIndex,
        subtitleStreamIndex: Int? = plan.selectedSubtitleStreamIndex,
    ): String = buildJsonObject {
        put("ItemId", plan.itemId)
        put("MediaSourceId", plan.mediaSourceId)
        put("PlaySessionId", plan.playSessionId)
        if (includeCanSeek) {
            put("CanSeek", true)
        }
        put("PlayMethod", playMethod.wireValue)
        if (isPaused != null) {
            put("IsPaused", isPaused)
        }
        if (audioStreamIndex != null && audioStreamIndex >= 0) {
            put("AudioStreamIndex", audioStreamIndex)
        }
        if (subtitleStreamIndex != null && subtitleStreamIndex >= -1) {
            put("SubtitleStreamIndex", subtitleStreamIndex)
        }
        put("PositionTicks", (positionMs.coerceAtLeast(0L)) * 10_000L)
    }.toString()

    suspend fun reportPlaybackStartAsync(
        config: JellyfinConfig,
        plan: JellyfinPlaybackPlan,
        positionMs: Long,
        isTranscoding: Boolean,
        deviceName: String = "Dialbird",
        playMethod: JellyfinPlayMethod? = null,
        audioStreamIndex: Int? = plan.selectedAudioStreamIndex,
        subtitleStreamIndex: Int? = plan.selectedSubtitleStreamIndex,
    ) {
        if (!config.isConfigured) return
        val base = runCatching { normalizeServerUrl(config.serverUrl) }.getOrNull() ?: return
        val resolvedMethod = resolveEffectivePlayMethod(plan, isTranscoding, playMethod)
        val body = buildPlaybackReportJson(
            plan = plan,
            positionMs = positionMs,
            playMethod = resolvedMethod,
            includeCanSeek = true,
            audioStreamIndex = audioStreamIndex,
            subtitleStreamIndex = subtitleStreamIndex,
        )
        runSuspendCatching {
            executeJsonAsync("POST", "$base/Sessions/Playing", base, config.accessToken, config.deviceId, deviceName, bodyJson = body)
        }
    }

    suspend fun reportPlaybackProgressAsync(
        config: JellyfinConfig,
        plan: JellyfinPlaybackPlan,
        positionMs: Long,
        isPaused: Boolean,
        isTranscoding: Boolean,
        deviceName: String = "Dialbird",
        playMethod: JellyfinPlayMethod? = null,
        audioStreamIndex: Int? = plan.selectedAudioStreamIndex,
        subtitleStreamIndex: Int? = plan.selectedSubtitleStreamIndex,
    ) {
        if (!config.isConfigured) return
        val base = runCatching { normalizeServerUrl(config.serverUrl) }.getOrNull() ?: return
        val resolvedMethod = resolveEffectivePlayMethod(plan, isTranscoding, playMethod)
        val body = buildPlaybackReportJson(
            plan = plan,
            positionMs = positionMs,
            playMethod = resolvedMethod,
            includeCanSeek = true,
            isPaused = isPaused,
            audioStreamIndex = audioStreamIndex,
            subtitleStreamIndex = subtitleStreamIndex,
        )
        runSuspendCatching {
            executeJsonAsync("POST", "$base/Sessions/Playing/Progress", base, config.accessToken, config.deviceId, deviceName, bodyJson = body)
        }
    }

    /** A failed result means the server may not know where playback stopped. */
    suspend fun reportPlaybackStoppedAsync(
        config: JellyfinConfig,
        plan: JellyfinPlaybackPlan,
        positionMs: Long,
        isTranscoding: Boolean,
        deviceName: String = "Dialbird",
        playMethod: JellyfinPlayMethod? = null,
        audioStreamIndex: Int? = plan.selectedAudioStreamIndex,
        subtitleStreamIndex: Int? = plan.selectedSubtitleStreamIndex,
    ): Result<Unit> {
        synchronized(cacheLock) { itemCache.remove(itemCacheKey(config, plan.itemId)) }
        val base = runCatching { normalizeServerUrl(config.serverUrl) }.getOrNull()
        if (!config.isConfigured || base == null) return Result.failure(IOException("Jellyfin is not configured"))
        val resolvedMethod = resolveEffectivePlayMethod(plan, isTranscoding, playMethod)
        val body = buildPlaybackReportJson(
            plan = plan,
            positionMs = positionMs,
            playMethod = resolvedMethod,
            includeCanSeek = false,
            isPaused = null,
            audioStreamIndex = audioStreamIndex,
            subtitleStreamIndex = subtitleStreamIndex,
        )
        val result = runSuspendCatching {
            executeJsonAsync("POST", "$base/Sessions/Playing/Stopped", base, config.accessToken, config.deviceId, deviceName, bodyJson = body)
            Unit
        }
        if ((isTranscoding || resolvedMethod == JellyfinPlayMethod.TRANSCODE || resolvedMethod == JellyfinPlayMethod.DIRECT_STREAM) &&
            plan.playSessionId.isNotBlank()
        ) {
            stopActiveTranscodeAsync(config, plan.playSessionId, deviceName)
        }
        return result
    }

    suspend fun markPlayedAsync(config: JellyfinConfig, itemId: String, deviceName: String = "Dialbird") {
        val base = normalizeServerUrl(config.serverUrl)
        val url = "$base/Users/${urlEncodePathSegmentUtf8(config.userId)}/PlayedItems/${urlEncodePathSegmentUtf8(itemId)}"
        executeJsonAsync("POST", url, base, config.accessToken, config.deviceId, deviceName)
        synchronized(cacheLock) { itemCache.remove(itemCacheKey(config, itemId)) }
    }

    /** B5: Mark a Jellyfin movie, episode, season, or series as unwatched. */
    suspend fun markUnplayedAsync(config: JellyfinConfig, itemId: String, deviceName: String = "Dialbird") {
        val base = normalizeServerUrl(config.serverUrl)
        val url = "$base/Users/${urlEncodePathSegmentUtf8(config.userId)}/PlayedItems/${urlEncodePathSegmentUtf8(itemId)}"
        executeJsonAsync("DELETE", url, base, config.accessToken, config.deviceId, deviceName)
        synchronized(cacheLock) { itemCache.remove(itemCacheKey(config, itemId)) }
    }

    suspend fun stopActiveTranscodeAsync(
        config: JellyfinConfig,
        playSessionId: String,
        deviceName: String = "Dialbird",
    ) {
        if (!config.isConfigured || playSessionId.isBlank()) return
        val base = runCatching { normalizeServerUrl(config.serverUrl) }.getOrNull() ?: return
        val devEnc = urlEncodeFormUtf8(config.deviceId.ifBlank { "dialbird" })
        val sessEnc = urlEncodeFormUtf8(playSessionId)
        runSuspendCatching {
            executeJsonAsync(
                method = "DELETE",
                url = "$base/Videos/ActiveEncodings?deviceId=$devEnc&playSessionId=$sessEnc",
                serverBase = base,
                token = config.accessToken,
                deviceId = config.deviceId,
                deviceName = deviceName,
            )
        }
    }

    /** Releases a tuner. False when the server could not be reached or failed, so the tuner may still be held. */
    suspend fun closeLiveStreamAsync(
        config: JellyfinConfig,
        liveStreamId: String,
        deviceName: String = "Dialbird",
    ): Boolean = runSuspendCatching {
        val base = normalizeServerUrl(config.serverUrl)
        val url = "$base/LiveStreams/Close?liveStreamId=${urlEncodeFormUtf8(liveStreamId)}"
        executeJsonAsync("POST", url, base, config.accessToken, config.deviceId, deviceName)
    }.fold(onSuccess = { true }, onFailure = { it is JellyfinHttpException && it.statusCode in setOf(404, 410) })

    suspend fun fetchLiveChannelsAsync(
        config: JellyfinConfig,
        deviceName: String = "Dialbird",
        replacingLineup: Boolean = false,
    ): List<MappedChannelCandidate> {
        val base = normalizeServerUrl(config.serverUrl)
        val uid = urlEncodeFormUtf8(config.userId)
        val out = ArrayList<MappedChannelCandidate>()
        val seen = HashSet<String>()
        var expectedTotal: Int? = null
        var startIndex = 0
        var pages = 0
        do {
            val raw = executeJsonAsync(
                "GET",
                "$base/LiveTv/Channels?userId=$uid&startIndex=$startIndex&limit=$LIVE_CHANNEL_PAGE&addCurrentProgram=false",
                base, config.accessToken, config.deviceId, deviceName,
            )
            val root = json.parseToJsonElement(raw) as? JsonObject
            val rows = root?.get("Items") as? JsonArray ?: throw IOException("Unexpected Jellyfin channel reply")
            val total = root.intOrNull("TotalRecordCount") ?: throw IOException("Missing Jellyfin channel count")
            if (total !in 0..MAX_LIVE_CHANNELS || (expectedTotal != null && expectedTotal != total) ||
                rows.size > total - startIndex || (rows.isEmpty() && startIndex < total)
            ) throw IOException("Incomplete Jellyfin channel lineup")
            expectedTotal = total
            for ((index, value) in rows.withIndex()) {
                val row = value as? JsonObject ?: throw IOException("Invalid Jellyfin live channel")
                val id = row.str("Id")
                val name = row.str("Name")
                // Discovery and first import can use valid channels alongside an unnamed
                // row. Count every raw row for pagination, even those we cannot display.
                if (id.isBlank() || name.isBlank()) {
                    if (replacingLineup) throw IOException("Incomplete Jellyfin channel metadata")
                    continue
                }
                if (!seen.add(id)) throw IOException("Repeated Jellyfin live channel")
                val logoTag = (row["ImageTags"] as? JsonObject)?.str("Primary").orEmpty()
                out.add(
                    MappedChannelCandidate(
                        streamRef = StreamUrlResolver.JELLYFIN_LIVE_SCHEME + id,
                        tvgId = LIVE_GUIDE_PREFIX + id,
                        tvgName = name,
                        title = name,
                        rawGroup = if (row.str("ChannelType").equals("Radio", ignoreCase = true)) "Radio" else "Live TV",
                        channelNumber = row.str("ChannelNumber").ifEmpty { row.str("Number") }.substringBefore('.').toIntOrNull(),
                        logoUrl = if (logoTag.isEmpty()) "" else buildPrimaryImageUrl(base, id, logoTag),
                        sortOrder = startIndex + index,
                        identityKey = id,
                    ),
                )
            }
            startIndex += rows.size
            pages++
        } while (startIndex < total && pages < MAX_LIVE_CHANNEL_PAGES)
        if (startIndex != expectedTotal) throw IOException("Jellyfin channel page limit exceeded")
        return out
    }

    /** Reads the guide of [channelIds], which are item ids, and returns the number of programmes handed to [onBatch]. */
    suspend fun fetchLiveProgramsAsync(
        config: JellyfinConfig,
        channelIds: List<String>,
        fromEpochSec: Long,
        untilEpochSec: Long,
        sourceId: String,
        deviceName: String = "Dialbird",
        onBatch: suspend (List<EpgProgramEntity>) -> Unit,
    ): Int {
        val base = normalizeServerUrl(config.serverUrl)
        var count = 0
        for (ids in channelIds.chunked(LIVE_GUIDE_CHANNELS)) {
            val body = buildJsonObject {
                put("UserId", config.userId)
                put("ChannelIds", buildJsonArray { ids.forEach { add(JsonPrimitive(it)) } })
                put("MinEndDate", Instant.fromEpochSeconds(fromEpochSec).toString())
                put("MaxStartDate", Instant.fromEpochSeconds(untilEpochSec).toString())
                put("Fields", buildJsonArray { add(JsonPrimitive("Overview")) })
                put("EnableImages", false)
                put("EnableTotalRecordCount", false)
            }.toString()
            val raw = executeJsonAsync("POST", "$base/LiveTv/Programs", base, config.accessToken, config.deviceId, deviceName, body)
            val programs = parseLiveProgramRows(raw).mapNotNull { parseLiveProgram(it, sourceId) }
            programs.chunked(500).forEach { onBatch(it) }
            count += programs.size
        }
        return count
    }

    private fun itemCacheKey(config: JellyfinConfig, itemId: String): String =
        "${config.serverUrl.trim().trimEnd('/')}|${config.userId.trim()}|$itemId"

    private fun cacheItems(config: JellyfinConfig, items: List<JellyfinItem>) {
        if (items.isEmpty()) return
        val now = monotonicNowMs()
        synchronized(cacheLock) {
            for (item in items) {
                itemCache[itemCacheKey(config, item.id)] = CachedJellyfinItem(item, now)
            }
        }
    }

    private suspend fun executeJsonAsync(
        method: String,
        url: String,
        serverBase: String,
        token: String,
        deviceId: String,
        deviceName: String,
        bodyJson: String? = null,
    ): String = executeJsonWithFinalUrlAsync(
        method = method,
        url = url,
        serverBase = serverBase,
        token = token,
        deviceId = deviceId,
        deviceName = deviceName,
        bodyJson = bodyJson,
    ).first

    private suspend fun executeJsonWithFinalUrlAsync(
        method: String,
        url: String,
        serverBase: String,
        token: String,
        deviceId: String,
        deviceName: String,
        bodyJson: String? = null,
    ): Pair<String, ParsedHttpUrl> {
        val parsedBase = serverBase.toParsedHttpUrlOrNull() ?: throw IOException("Invalid Jellyfin URL")
        val allowLan = StreamUrlResolver.isPrivateLanHostString(parsedBase.host) ||
            LanHostAddressPolicy.isAllowedLanHostString(parsedBase.host)
        val authHeader = buildAuthorizationHeader(
            deviceName = deviceName,
            deviceId = deviceId.ifBlank { "dialbird" },
            token = token,
        )
        val maxAttempts = if (method.equals("GET", ignoreCase = true)) 2 else 1
        var lastError: IOException? = null
        for (attempt in 0 until maxAttempts) {
            val hdrs = LinkedHashMap<String, String>().apply {
                put("Accept", "application/json")
                put("Authorization", authHeader)
            }
            val nonEmptyBodyBytes = bodyJson?.takeIf { it.isNotEmpty() }?.encodeToByteArray()
            val rawBodyBytes = when {
                nonEmptyBodyBytes != null -> nonEmptyBodyBytes
                method.equals("POST", ignoreCase = true) -> ByteArray(0)
                else -> null
            }
            try {
                val resp = httpClient.executeRawAsync(
                    HttpRequestSpec(
                        url = url,
                        method = method,
                        headers = hdrs,
                        userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
                        rawBody = rawBodyBytes,
                        contentType = if (nonEmptyBodyBytes != null) JSON_MEDIA_TYPE else null,
                        zonePolicy = IptvHttpClient.OriginZonePolicy(
                            allowPrivateLan = allowLan,
                            rootOriginHost = parsedBase.host,
                        ),
                        connectTimeoutMs = 10_000L,
                        readTimeoutMs = 25_000L,
                        callTimeoutMs = 35_000L,
                        successTextOnly = true,
                        maxResponseBytes = MAX_JSON_BYTES,
                        forceCloseConnection = attempt > 0,
                    ),
                )
                if (resp.code !in 200..299) {
                    val code = resp.code
                    val msg = when (code) {
                        401 -> "Jellyfin authentication failed (401)"
                        403 -> "Jellyfin access denied (403)"
                        404 -> "Jellyfin endpoint not found (404)"
                        else -> "Jellyfin HTTP $code"
                    }
                    throw JellyfinHttpException(code, msg)
                }
                val finalParsed = resp.finalUrl.toParsedHttpUrlOrNull() ?: parsedBase
                return resp.bodyText to finalParsed
            } catch (e: IOException) {
                lastError = e
                val canRetry = attempt + 1 < maxAttempts && IptvHttpClient.isRetryableStaleStreamIo(e)
                if (!canRetry) throw e
            }
        }
        throw lastError ?: IOException("Jellyfin request failed")
    }

    /** Thrown when Jellyfin returns an inner playback URL contradicting the selected MediaSourceId (P02). */
    class ConflictingMediaSourceIdException(message: String) : IOException(message)

    companion object {
        const val CLIENT_VERSION = DialbirdBuildConstants.VERSION_NAME
        const val DISCOVERY_PORT = 7359
        const val DISCOVERY_MESSAGE = "who is JellyfinServer?"
        const val DEFAULT_DISCOVERY_TIMEOUT_MS = 1_500L
        private const val MAX_CACHED_ITEMS = 200
        private const val MAX_CHAPTERS = 500
        private const val MAX_CHAPTER_NAME_LENGTH = 200
        private const val MAX_DISCOVERED_NAME_LENGTH = 80
        private const val PREFERRED_TRICKPLAY_WIDTH_PX = 320
        private const val MAX_TRICKPLAY_SHEET_EDGE_PX = 16_384L
        private const val ITEM_CACHE_TTL_MS = 60_000L
        private const val MAX_CONCURRENT_VIEW_QUERIES = 4
        private const val MAX_SCOPED_HOME_VIEWS = 16
        private const val MAX_JSON_BYTES = 16L * 1024L * 1024L
        private const val AUTO_DIRECT_PLAY_CAP_BPS = 120_000_000
        private const val DEFAULT_TRANSCODE_FALLBACK_BITRATE_BPS = 20_000_000
        private const val JSON_MEDIA_TYPE = "application/json; charset=utf-8"

        private val DEFAULT_DIRECT_PLAY_CONTAINERS = "mkv,mp4,ts,mov,webm,m4v,mpegts"
        private val STRIPPED_AUTH_QUERY_PARAMS = setOf("api_key", "apikey", "x-emby-token", "token")

        /** Guide id of a tuner channel, followed by its item id. */
        internal const val LIVE_GUIDE_PREFIX = "jellyfin."
        private const val LIVE_CHANNEL_PAGE = 500
        private const val MAX_LIVE_CHANNEL_PAGES = 100
        private const val MAX_LIVE_CHANNELS = 50_000

        /** Channels per guide request, which keeps a week of programmes well under [MAX_JSON_BYTES]. */
        private const val LIVE_GUIDE_CHANNELS = 25

        internal class JellyfinHttpException(
            val statusCode: Int,
            message: String,
        ) : IOException(message)

        private class MalformedHomeResponseException(
            message: String,
            cause: Throwable? = null,
        ) : IOException(message, cause)

        private class MissingTranscodeUrlForCapException(
            val playSessionId: String,
            message: String,
            val retryableWithForceTranscode: Boolean = true,
        ) : IOException(message)

        /**
         * Returns true when a Jellyfin `TranscodingUrl` instructs the server to stream-copy the
         * video track (`VideoCodec=copy` or `CopyVideoStream=true`) rather than transcoding video.
         */
        fun isVideoStreamCopyTranscodeUrl(url: String): Boolean {
            val trimmed = url.trim()
            if (trimmed.isEmpty()) return false
            val parsed = trimmed.toParsedHttpUrlOrNull()
            if (parsed != null) {
                for (i in 0 until parsed.querySize) {
                    val name = parsed.queryParameterName(i)
                    val value = parsed.queryParameterValue(i).orEmpty().trim()
                    if (name.equals("VideoCodec", ignoreCase = true) &&
                        value.split(',').any { it.trim().equals("copy", ignoreCase = true) }
                    ) {
                        return true
                    }
                    if (name.equals("CopyVideoStream", ignoreCase = true) &&
                        (value.equals("true", ignoreCase = true) || value == "1")
                    ) {
                        return true
                    }
                }
                return false
            }
            val query = trimmed.substringAfter('?', "").substringBefore('#')
            if (query.isEmpty()) return false
            for (pair in query.split('&')) {
                val eq = pair.indexOf('=')
                if (eq <= 0) continue
                val name = pair.substring(0, eq).trim()
                val value = pair.substring(eq + 1).trim()
                if (name.equals("VideoCodec", ignoreCase = true) &&
                    value.split(',').any { it.trim().equals("copy", ignoreCase = true) }
                ) {
                    return true
                }
                if (name.equals("CopyVideoStream", ignoreCase = true) &&
                    (value.equals("true", ignoreCase = true) || value == "1")
                ) {
                    return true
                }
            }
            return false
        }

        /**
         * Extracts explicit non-blank `MediaSourceId` query parameter values (case-insensitive)
         * from a Jellyfin playback URL (P02).
         */
        fun extractQueryMediaSourceIds(url: String): List<String> {
            val trimmed = url.trim()
            if (trimmed.isEmpty()) return emptyList()
            val out = ArrayList<String>(1)
            val parsed = trimmed.toParsedHttpUrlOrNull()
            if (parsed != null) {
                for (i in 0 until parsed.querySize) {
                    if (parsed.queryParameterName(i).equals("MediaSourceId", ignoreCase = true)) {
                        val value = parsed.queryParameterValue(i).orEmpty().trim()
                        if (value.isNotEmpty()) out.add(value)
                    }
                }
                return out
            }
            val query = trimmed.substringAfter('?', "").substringBefore('#')
            if (query.isEmpty()) return emptyList()
            for (pair in query.split('&')) {
                val eq = pair.indexOf('=')
                if (eq <= 0) continue
                val name = pair.substring(0, eq).trim()
                if (name.equals("MediaSourceId", ignoreCase = true)) {
                    val value = pair.substring(eq + 1).trim()
                    if (value.isNotEmpty()) out.add(value)
                }
            }
            return out
        }

        private fun isSameMediaSourceId(a: String, b: String): Boolean {
            val ca = a.trim()
            val cb = b.trim()
            if (ca == cb) return true
            val na = ca.replace("-", "")
            val nb = cb.replace("-", "")
            return na.length == 32 && nb.length == 32 && na.equals(nb, ignoreCase = true)
        }

        /**
         * Returns true when [url] explicitly carries a non-blank `MediaSourceId` query parameter
         * that differs from [expectedMediaSourceId] (P02). URLs omitting `MediaSourceId` remain valid.
         */
        fun hasConflictingMediaSourceId(url: String, expectedMediaSourceId: String): Boolean {
            val expected = expectedMediaSourceId.trim()
            if (expected.isEmpty()) return false
            val declared = extractQueryMediaSourceIds(url)
            if (declared.isEmpty()) return false
            return declared.any { !isSameMediaSourceId(it, expected) }
        }

        /**
         * Classifies video conversion evidence declared by a Jellyfin `TranscodingUrl` (G03):
         * - Explicit `VideoCodec=copy` or `CopyVideoStream=true` -> [ConversionEvidence.SERVER_DECLARED_COPY]
         * - Explicit non-copy `VideoCodec=<codec>` -> [ConversionEvidence.SERVER_DECLARED_TRANSCODE]
         * - Opaque URL omitting `VideoCodec` -> [ConversionEvidence.UNKNOWN]
         */
        fun classifyTranscodeUrlVideoConversion(url: String): ConversionEvidence {
            val trimmed = url.trim()
            if (trimmed.isEmpty()) return ConversionEvidence.UNKNOWN
            if (isVideoStreamCopyTranscodeUrl(trimmed)) return ConversionEvidence.SERVER_DECLARED_COPY
            val parsed = trimmed.toParsedHttpUrlOrNull()
            if (parsed != null) {
                for (i in 0 until parsed.querySize) {
                    if (parsed.queryParameterName(i).equals("VideoCodec", ignoreCase = true)) {
                        val codecs = parsed.queryParameterValue(i).orEmpty()
                            .split(',')
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                        if (codecs.isNotEmpty() && codecs.none { it.equals("copy", ignoreCase = true) }) {
                            return ConversionEvidence.SERVER_DECLARED_TRANSCODE
                        }
                    }
                }
                return ConversionEvidence.UNKNOWN
            }
            val query = trimmed.substringAfter('?', "").substringBefore('#')
            if (query.isEmpty()) return ConversionEvidence.UNKNOWN
            for (pair in query.split('&')) {
                val eq = pair.indexOf('=')
                if (eq <= 0) continue
                val name = pair.substring(0, eq).trim()
                if (name.equals("VideoCodec", ignoreCase = true)) {
                    val codecs = pair.substring(eq + 1).trim()
                        .split(',')
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                    if (codecs.isNotEmpty() && codecs.none { it.equals("copy", ignoreCase = true) }) {
                        return ConversionEvidence.SERVER_DECLARED_TRANSCODE
                    }
                }
            }
            return ConversionEvidence.UNKNOWN
        }

        private fun isConnectOrTimeoutFailure(err: Throwable): Boolean {
            var cur: Throwable? = err
            var depth = 0
            while (cur != null && depth++ < 8) {
                val name = cur::class.simpleName.orEmpty()
                if (name == "SocketTimeoutException" ||
                    name == "ConnectException" ||
                    name == "UnknownHostException" ||
                    name == "NoRouteToHostException" ||
                    name == "TimeoutCancellationException"
                ) {
                    return true
                }
                val msg = cur.message.orEmpty().lowercase()
                if ("timed out" in msg ||
                    "timeout" in msg ||
                    "connection refused" in msg ||
                    "failed to connect" in msg ||
                    "unable to resolve host" in msg ||
                    "no route to host" in msg
                ) {
                    return true
                }
                cur = cur.cause
            }
            return false
        }

        suspend fun discoverServersAsync(
            timeoutMs: Long = DEFAULT_DISCOVERY_TIMEOUT_MS,
            port: Int = DISCOVERY_PORT,
            targetAddresses: List<String> = emptyList(),
        ): List<JellyfinDiscoveredServer> = discoverJellyfinServersUdpAsync(
            timeoutMs = timeoutMs.coerceIn(100L, 10_000L),
            port = port.coerceIn(1, 65535),
            targetAddresses = targetAddresses,
        )

        fun parseDiscoveryResponse(rawJson: String, sourceHost: String? = null): JellyfinDiscoveredServer? {
            val trimmed = rawJson.trim()
            if (!trimmed.startsWith("{")) return null
            val obj = runCatching { json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull() ?: return null
            val rawAddress = obj.str("Address")
            val endpoint = obj.str("EndpointAddress").ifBlank { sourceHost.orEmpty().trim() }
            val candidateUrl = rawAddress.ifBlank {
                if (endpoint.isNotBlank()) "http://$endpoint:8096" else ""
            }
            if (candidateUrl.isBlank()) return null
            val normalizedUrl = runCatching { normalizeServerUrl(candidateUrl, requireHttps = false) }.getOrNull()
                ?: return null
            val id = obj.str("Id")
            // The name comes from an unauthenticated LAN peer: drop control and bidi characters that could
            // disguise the address shown beside it.
            val name = obj.str("Name")
                .filterNot { it.isISOControl() || it in '\u200E'..'\u200F' || it in '\u2028'..'\u202E' || it in '\u2066'..'\u2069' }
                .trim()
                .take(MAX_DISCOVERED_NAME_LENGTH)
            if (id.isBlank() && name.isBlank()) return null
            return JellyfinDiscoveredServer(
                address = normalizedUrl,
                id = id,
                name = name.ifBlank { normalizedUrl },
                endpointAddress = endpoint,
            )
        }

        fun resolveNetworkRoute(
            serverUrl: String,
            isLocalTransport: Boolean? = null,
        ): JellyfinNetworkRoute {
            val parsed = serverUrl.trim().toParsedHttpUrlOrNull()
            if (parsed == null) {
                return when (isLocalTransport) {
                    true -> JellyfinNetworkRoute.LOCAL_LAN
                    false -> JellyfinNetworkRoute.REMOTE_WAN
                    null -> JellyfinNetworkRoute.AUTO
                }
            }
            val isLanHost = StreamUrlResolver.isPrivateLanHostString(parsed.host) ||
                LanHostAddressPolicy.isAllowedLanHostString(parsed.host)
            return if (isLanHost && isLocalTransport != false) {
                JellyfinNetworkRoute.LOCAL_LAN
            } else {
                JellyfinNetworkRoute.REMOTE_WAN
            }
        }

        fun resolveEffectiveMaxBitrateBps(
            route: JellyfinNetworkRoute,
            localMaxBitrateMbps: Int? = null,
            remoteMaxBitrateMbps: Int? = null,
            legacyFallbackBps: Int = 0,
        ): Int {
            val selectedMbps = when (route) {
                JellyfinNetworkRoute.LOCAL_LAN -> localMaxBitrateMbps
                JellyfinNetworkRoute.REMOTE_WAN -> remoteMaxBitrateMbps
                JellyfinNetworkRoute.AUTO -> remoteMaxBitrateMbps ?: localMaxBitrateMbps
            }
            return when {
                selectedMbps == null -> legacyFallbackBps.coerceAtLeast(0)
                selectedMbps <= 0 -> 0
                else -> selectedMbps.coerceAtMost(2_000) * 1_000_000
            }
        }

        fun resolveEffectivePlayMethod(
            plan: JellyfinPlaybackPlan,
            isTranscoding: Boolean,
            explicitPlayMethod: JellyfinPlayMethod? = null,
        ): JellyfinPlayMethod = when {
            explicitPlayMethod != null -> explicitPlayMethod
            !isTranscoding -> if (plan.playMethod == JellyfinPlayMethod.DIRECT_STREAM) {
                JellyfinPlayMethod.DIRECT_STREAM
            } else {
                JellyfinPlayMethod.DIRECT_PLAY
            }
            plan.playMethod == JellyfinPlayMethod.DIRECT_STREAM -> JellyfinPlayMethod.DIRECT_STREAM
            else -> JellyfinPlayMethod.TRANSCODE
        }

        fun buildItemDownloadUrl(serverUrl: String, itemId: String): String {
            if (serverUrl.isBlank() || itemId.isBlank()) return ""
            val cleanBase = serverUrl.trim().trimEnd('/')
            return "$cleanBase/Items/${urlEncodePathSegmentUtf8(itemId)}/Download"
        }

        fun isItemDownloadUrl(url: String): Boolean {
            val parsed = url.trim().toParsedHttpUrlOrNull() ?: return false
            val path = parsed.encodedPath.trimEnd('/').lowercase()
            return path.startsWith("/items/") && path.endsWith("/download") ||
                "/items/" in path && path.endsWith("/download")
        }

        fun buildDownloadFallbackUrl(
            downloadUrl: String,
            itemId: String,
            mediaSourceId: String = "",
        ): String? {
            val parsed = downloadUrl.trim().toParsedHttpUrlOrNull() ?: return null
            val path = parsed.encodedPath.trimEnd('/')
            val idx = path.lowercase().lastIndexOf("/items/")
            if (idx < 0) return null
            val basePath = path.substring(0, idx)
            val rawItemId = itemId.trim()
            val encodedItemId = if (rawItemId.isNotEmpty()) {
                urlEncodePathSegmentUtf8(rawItemId)
            } else {
                // Already percent-encoded in parsed.encodedPath; reuse without double-encoding.
                path.substring(idx + "/items/".length).substringBefore('/').ifBlank { return null }
            }
            if (encodedItemId == "." || encodedItemId == "..") return null
            val ms = mediaSourceId.trim().ifBlank {
                parsed.queryParameter("mediaSourceId").orEmpty()
            }
            val query = buildString {
                append("Static=true")
                if (ms.isNotBlank()) {
                    append("&mediaSourceId=").append(urlEncodeFormUtf8(ms))
                }
            }
            return parsed.newBuilder()
                .encodedPath("$basePath/Videos/$encodedItemId/stream")
                .encodedQuery(query)
                .fragment(null)
                .build()
                .toString()
        }

        fun resolveEffectivePlaybackBitrateCapBps(
            effectiveBitrate: Int,
            forceTranscode: Boolean,
        ): Int = when {
            effectiveBitrate > 0 -> effectiveBitrate
            !forceTranscode -> AUTO_DIRECT_PLAY_CAP_BPS
            else -> DEFAULT_TRANSCODE_FALLBACK_BITRATE_BPS
        }

        private val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
            coerceInputValues = true
        }

        fun generateDeviceId(): String = "dialbird-" + PlatformCrypto.generateUuid().replace("-", "").take(16)

        fun normalizeServerUrl(
            raw: String,
            requireHttps: Boolean = StreamUrlResolver.isStrictHttpsCredentialsEnabled(),
        ): String {
            var trimmed = raw.trim()
            if (trimmed.isEmpty()) throw IllegalArgumentException("Enter a Jellyfin server URL")
            val withoutScheme = when {
                trimmed.startsWith("https://", ignoreCase = true) -> trimmed.substring(8)
                trimmed.startsWith("http://", ignoreCase = true) -> trimmed.substring(7)
                else -> trimmed
            }
            val rawAuthority = withoutScheme.substringBefore('/').substringBefore('?').substringBefore('#')
            if ('\\' in trimmed) {
                throw IllegalArgumentException("Invalid Jellyfin server URL")
            }
            if ('@' in rawAuthority) {
                throw IllegalArgumentException("Do not include credentials in the Jellyfin server URL")
            }
            if (!trimmed.startsWith("http://", ignoreCase = true) && !trimmed.startsWith("https://", ignoreCase = true)) {
                trimmed = "http://$trimmed"
            }
            val parsed = trimmed.toParsedHttpUrlOrNull() ?: throw IllegalArgumentException("Invalid Jellyfin server URL")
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

        fun extractCanonicalBaseUrl(
            initialBase: String,
            finalProbeUrl: ParsedHttpUrl,
            requireHttps: Boolean = StreamUrlResolver.isStrictHttpsCredentialsEnabled(),
        ): String {
            val initialParsed = initialBase.toParsedHttpUrlOrNull() ?: return initialBase
            if (!finalProbeUrl.host.equals(initialParsed.host, ignoreCase = true)) return initialBase
            if (initialParsed.isHttps && !finalProbeUrl.isHttps) return initialBase
            val trimmedPath = finalProbeUrl.encodedPath.trimEnd('/')
            val suffix = "/system/info/public"
            if (!trimmedPath.lowercase().endsWith(suffix)) return initialBase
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

        fun isSameOriginUrl(serverUrl: String, candidateUrl: String): Boolean =
            StreamUrlResolver.isSafeHttpUrl(candidateUrl) &&
                IptvHttpSecurity.sameOriginUrl(serverUrl.trim(), candidateUrl.trim())

        fun resolveSafeSameOriginPath(serverUrl: String, relativeOrAbsolute: String, stripApiKey: Boolean = true): String? {
            val clean = relativeOrAbsolute.trim()
            if (clean.isEmpty()) return null
            val base = serverUrl.trim().trimEnd('/').toParsedHttpUrlOrNull() ?: return null
            val resolved: ParsedHttpUrl = if (clean.startsWith("http://", true) || clean.startsWith("https://", true)) {
                clean.toParsedHttpUrlOrNull() ?: return null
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
                val directoryPath = when {
                    adjustedRelative.startsWith("/") || basePath.isEmpty() -> adjustedRelative
                    adjustedRelative.startsWith(basePath.drop(1) + "/") -> "/$adjustedRelative"
                    else -> "$basePath/$adjustedRelative"
                }
                base.resolve(directoryPath) ?: return null
            }
            if (!isSameOriginUrl(serverUrl, resolved.toString())) return null
            if (!stripApiKey) return resolved.toString()
            val builder = resolved.newBuilder()
            for (paramName in resolved.queryParameterNames) {
                if (paramName.lowercase() in STRIPPED_AUTH_QUERY_PARAMS) {
                    builder.removeAllQueryParameters(paramName)
                }
            }
            return builder.build().toString()
        }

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
            val encId = urlEncodePathSegmentUtf8(itemId)
            if (rawOriginal) {
                val query = if (tag.isNotBlank()) "?tag=${urlEncodeFormUtf8(tag)}" else ""
                return "$cleanBase/Items/$encId/Images/$safeType$query"
            }
            val clampedWidth = if (safeType.startsWith("Backdrop")) maxWidth.coerceIn(360, 1920) else maxWidth.coerceIn(120, 1280)
            val tagPart = if (tag.isNotBlank()) "tag=${urlEncodeFormUtf8(tag)}&" else ""
            val formatPart = if (forceJpg) "&format=jpg" else ""
            return "$cleanBase/Items/$encId/Images/$safeType?${tagPart}maxWidth=$clampedWidth&quality=85$formatPart"
        }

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
            val encId = urlEncodePathSegmentUtf8(itemId)
            val encTag = urlEncodeFormUtf8(tag)
            return "$cleanBase/Items/$encId/Images/Backdrop/0?tag=$encTag&maxWidth=${maxWidth.coerceIn(360, 1920)}&quality=80&format=jpg"
        }

        fun buildPlaybackInfoPayload(
            userId: String,
            maxStreamingBitrateBps: Int,
            enableDirectPlay: Boolean,
            deviceCapabilities: DeviceCapabilitySnapshot? = null,
            ffmpegAudioAvailable: Boolean = true,
            audioStreamIndex: Int? = null,
            subtitleStreamIndex: Int? = null,
            openLiveStream: Boolean = false,
            mediaSourceId: String? = null,
            allowVideoStreamCopy: Boolean = enableDirectPlay,
            allowAudioStreamCopy: Boolean = enableDirectPlay,
        ): String {
            val videoCodecCsv = MediaCodecProfilePolicy
                .jellyfinDirectPlayVideoCodecs(deviceCapabilities)
                .joinToString(",")
            val audioCodecCsv = MediaCodecProfilePolicy
                .jellyfinDirectPlayAudioCodecs(deviceCapabilities, ffmpegAudioAvailable)
                .joinToString(",")
            val supportsDolbyVision = deviceCapabilities?.supportsDolbyVisionDisplay != false
            val fallbackRanges = "SDR|HDR10|HDR10Plus|HLG|DOVIWithHDR10|DOVIWithHLG|DOVIWithSDR|" +
                "DOVIWithHDR10Plus|DOVIWithELHDR10|DOVIWithELHDR10Plus"
            val hdrVideoRangeTypes = if (supportsDolbyVision) "$fallbackRanges|DOVI" else fallbackRanges
            val transcodeVideoCodecs = MediaCodecProfilePolicy
                .jellyfinTranscodeVideoCodecs(deviceCapabilities)
                .joinToString(",")
            val transcodeAudioCodecs = MediaCodecProfilePolicy
                .jellyfinTranscodeAudioCodecs(deviceCapabilities, ffmpegAudioAvailable)
                .joinToString(",")
            fun codecProfile(codec: String, videoRangeTypes: String?): JsonObject? {
                val conditions = buildJsonArray {
                    fun condition(kind: String, property: String, value: String) = add(
                        buildJsonObject {
                            put("Condition", kind)
                            put("Property", property)
                            put("Value", value)
                            put("IsRequired", false)
                        },
                    )
                    videoRangeTypes?.let { condition("EqualsAny", "VideoRangeType", it) }
                    deviceCapabilities?.videoLimits?.get(codec)?.let { limits ->
                        for ((property, max) in listOf(
                            "Width" to limits.maxWidth,
                            "Height" to limits.maxHeight,
                            "VideoBitDepth" to limits.maxBitDepth,
                        )) {
                            if (max != Int.MAX_VALUE) condition("LessThanEqual", property, max.toString())
                        }
                    }
                }
                if (conditions.isEmpty()) return null
                return buildJsonObject {
                    put("Type", "Video")
                    put("Codec", codec)
                    put("Conditions", conditions)
                }
            }
            val effectiveMaxBitrate = maxStreamingBitrateBps.coerceAtLeast(1_000_000)
            val root = buildJsonObject {
                put("UserId", userId)
                put("MaxStreamingBitrate", effectiveMaxBitrate)
                put("EnableDirectPlay", enableDirectPlay)
                put("EnableDirectStream", enableDirectPlay)
                put("EnableTranscoding", true)
                put("AllowVideoStreamCopy", allowVideoStreamCopy)
                put("AllowAudioStreamCopy", allowAudioStreamCopy)
                if (!mediaSourceId.isNullOrBlank()) {
                    put("MediaSourceId", mediaSourceId.trim())
                }
                if (openLiveStream) put("AutoOpenLiveStream", true)
                if (audioStreamIndex != null && audioStreamIndex >= 0) {
                    put("AudioStreamIndex", audioStreamIndex)
                }
                if (subtitleStreamIndex != null && subtitleStreamIndex >= -1) {
                    put("SubtitleStreamIndex", subtitleStreamIndex)
                }
                put(
                    "DeviceProfile",
                    buildJsonObject {
                        put("Name", "Dialbird")
                        put("MaxStreamingBitrate", effectiveMaxBitrate)
                        put("MaxStaticBitrate", effectiveMaxBitrate)
                        put(
                            "DirectPlayProfiles",
                            buildJsonArray {
                                add(
                                    buildJsonObject {
                                        put("Type", "Video")
                                        put("Container", DEFAULT_DIRECT_PLAY_CONTAINERS)
                                        put("VideoCodec", videoCodecCsv)
                                        put("AudioCodec", audioCodecCsv)
                                    },
                                )
                            },
                        )
                        put(
                            "CodecProfiles",
                            buildJsonArray {
                                val hdrVideoCodecs = buildList {
                                    add("hevc")
                                    add("av1")
                                    if (deviceCapabilities == null ||
                                        "vvc" in deviceCapabilities.videoCodecs ||
                                        deviceCapabilities.supportsVvcHardware
                                    ) {
                                        add("vvc")
                                    }
                                }
                                for (hdrCodec in hdrVideoCodecs) codecProfile(hdrCodec, hdrVideoRangeTypes)?.let(::add)
                                codecProfile("vp9", "SDR|HDR10|HDR10Plus|HLG")?.let(::add)
                                codecProfile("h264", null)?.let(::add)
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
                                        // Apple HLS requires fMP4 for HEVC. Keep this TS profile AVC-only there.
                                put("VideoCodec", if (com.dialbird.app.data.appleHlsTranscoding) "h264" else transcodeVideoCodecs)
                                        put("AudioCodec", transcodeAudioCodecs)
                                        put("MaxAudioChannels", "6")
                                        put("CopyTimestamps", true)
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
                                for (fmt in listOf("pgssub", "dvdsub", "ass", "ssa", "srt", "vtt")) {
                                    add(buildJsonObject { put("Format", fmt); put("Method", "Embed") })
                                }
                            },
                        )
                    },
                )
            }
            return root.toString()
        }

        fun parsePlaybackInfoResponse(
            serverUrl: String,
            itemId: String,
            rawJson: String,
            maxBitrateBps: Int,
            authHeaderValue: String,
            allowPrivateLan: Boolean,
            forceTranscode: Boolean = false,
            requestedAudioStreamIndex: Int? = null,
            requestedSubtitleStreamIndex: Int? = null,
            deviceCapabilities: DeviceCapabilitySnapshot? = null,
            onLiveStreamOpened: ((String) -> Unit)? = null,
            preferredMediaSourceId: String? = null,
            requireVideoTranscode: Boolean = forceTranscode,
        ): JellyfinPlaybackPlan {
            val cleanBase = serverUrl.trim().trimEnd('/')
            val root = runCatching { json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull()
                ?: throw IOException("Invalid Jellyfin PlaybackInfo JSON")
            val playSessionId = root.str("PlaySessionId")
            val sources = (root["MediaSources"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            // Record every issued lease before any capability/URL check can
            // throw. The selected source below comes from this same decoded list.
            if (onLiveStreamOpened != null) {
                sources.mapNotNullTo(linkedSetOf()) { it.str("LiveStreamId").takeIf(String::isNotBlank) }
                    .forEach(onLiveStreamOpened)
            }
            fun decodable(candidate: JsonObject): Boolean {
                val caps = deviceCapabilities ?: return true
                val video = (candidate["MediaStreams"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
                    .firstOrNull { it.str("Type").equals("Video", ignoreCase = true) } ?: return true
                val codec = when (val name = video.str("Codec").lowercase()) {
                    "h265" -> "hevc"
                    "avc" -> "h264"
                    else -> name
                }
                return caps.supportsVideoFormat(codec, video.int("Width"), video.int("Height"), video.int("BitDepth"))
            }
            fun safeTranscodeUrlFor(candidate: JsonObject): String? {
                val raw = candidate.str("TranscodingUrl")
                return if (raw.isNotBlank()) resolveSafeSameOriginPath(cleanBase, raw, stripApiKey = true) else null
            }
            val wantedSourceId = preferredMediaSourceId?.trim()?.takeIf { it.isNotEmpty() }
            val source = if (wantedSourceId != null) {
                // P02: Pin strictly to the requested media source ID (UUID-normalized) and fail closed if absent.
                sources.firstOrNull { isSameMediaSourceId(it.str("Id"), wantedSourceId) }
                    ?: throw IOException("Requested media source '$wantedSourceId' is no longer offered by server")
            } else {
                // Respect the server order, but do not reject the entire title when
                // only its first version is incompatible with this device or cap.
                sources.firstOrNull { candidate ->
                    val candidateId = candidate.str("Id").ifBlank { itemId }
                    val withinCap = maxBitrateBps <= 0 || candidate.int("Bitrate") in 1..maxBitrateBps
                    val directStream = candidate.str("DirectStreamUrl")
                    val directStreamSafe = directStream.isBlank() ||
                        (resolveSafeSameOriginPath(cleanBase, directStream) != null &&
                            !hasConflictingMediaSourceId(directStream, candidateId))
                    val direct = candidate.bool("SupportsDirectPlay") != false ||
                        (candidate.bool("SupportsDirectStream") == true && directStreamSafe)
                    val usableTranscode = safeTranscodeUrlFor(candidate)?.takeUnless {
                        hasConflictingMediaSourceId(it, candidateId) ||
                            (requireVideoTranscode && isVideoStreamCopyTranscodeUrl(it))
                    }
                    (!forceTranscode && !requireVideoTranscode && withinCap && direct && decodable(candidate)) ||
                        usableTranscode != null
                } ?: sources.firstOrNull() ?: throw IOException("Jellyfin returned no playable media sources")
            }
            val mediaSourceId = source.str("Id").ifBlank { itemId }
            val container = source.str("Container")
            val bitrate = source.int("Bitrate")
            val playableVideo = decodable(source)
            val explicitDirectPlay = source.bool("SupportsDirectPlay")
            val supportsDirectPlayFlag = playableVideo && explicitDirectPlay != false
            val supportsDirectStreamFlag = playableVideo && source.bool("SupportsDirectStream") == true
            val bitrateCapActive = maxBitrateBps > 0
            val withinBitrateCap = !bitrateCapActive || (bitrate in 1..maxBitrateBps)
            val bitrateCapExceeded = bitrateCapActive && !withinBitrateCap
            val supportsDirect = !forceTranscode && !requireVideoTranscode && supportsDirectPlayFlag && withinBitrateCap
            val encItem = urlEncodePathSegmentUtf8(itemId)
            val encMs = urlEncodeFormUtf8(mediaSourceId)
            val liveQs = source.str("LiveStreamId").takeIf { it.isNotEmpty() }
                ?.let { "&liveStreamId=${urlEncodeFormUtf8(it)}" }.orEmpty()
            val directUrl = "$cleanBase/Videos/$encItem/stream?static=true&mediaSourceId=$encMs$liveQs"
            val rawDirectStream = source.str("DirectStreamUrl")
            val rawSafeDirectStreamUrl = if (rawDirectStream.isNotBlank()) {
                resolveSafeSameOriginPath(cleanBase, rawDirectStream, stripApiKey = true)
            } else if (supportsDirectStreamFlag) {
                val audioQs = requestedAudioStreamIndex?.takeIf { it >= 0 }?.let { "&audioStreamIndex=$it" }.orEmpty()
                val subQs = requestedSubtitleStreamIndex?.takeIf { it >= -1 }?.let { "&subtitleStreamIndex=$it" }.orEmpty()
                "$cleanBase/Videos/$encItem/stream?static=false&mediaSourceId=$encMs$liveQs$audioQs$subQs"
            } else {
                null
            }
            val directStreamConflictsSource = rawSafeDirectStreamUrl != null &&
                hasConflictingMediaSourceId(rawSafeDirectStreamUrl, mediaSourceId)
            val safeDirectStreamUrl = if (directStreamConflictsSource) null else rawSafeDirectStreamUrl
            val rawSafeTranscodeUrl = safeTranscodeUrlFor(source)
            val transcodeConflictsSource = rawSafeTranscodeUrl != null &&
                hasConflictingMediaSourceId(rawSafeTranscodeUrl, mediaSourceId)
            val transcodeCopiesVideo = rawSafeTranscodeUrl != null && !transcodeConflictsSource &&
                isVideoStreamCopyTranscodeUrl(rawSafeTranscodeUrl)
            val safeTranscodeUrl = when {
                transcodeConflictsSource -> null
                requireVideoTranscode && transcodeCopiesVideo -> null
                else -> rawSafeTranscodeUrl
            }
            val playMethod = when {
                forceTranscode || requireVideoTranscode || bitrateCapExceeded || !playableVideo -> when {
                    transcodeConflictsSource -> throw ConflictingMediaSourceIdException(
                        "Jellyfin TranscodingUrl MediaSourceId contradicts selected media source '$mediaSourceId'",
                    )
                    safeTranscodeUrl != null -> JellyfinPlayMethod.TRANSCODE
                    transcodeCopiesVideo -> throw MissingTranscodeUrlForCapException(
                        playSessionId = playSessionId,
                        message = "Jellyfin playback requires video transcoding, but server TranscodingUrl attempted video stream copy",
                        retryableWithForceTranscode = !forceTranscode,
                    )
                    else -> throw MissingTranscodeUrlForCapException(
                        playSessionId = playSessionId,
                        message = "Jellyfin playback requires transcoding, but server provided no safe TranscodingUrl",
                        retryableWithForceTranscode = !forceTranscode,
                    )
                }
                supportsDirect -> JellyfinPlayMethod.DIRECT_PLAY
                supportsDirectStreamFlag && directStreamConflictsSource -> throw ConflictingMediaSourceIdException(
                    "Jellyfin DirectStreamUrl MediaSourceId contradicts selected media source '$mediaSourceId'",
                )
                supportsDirectStreamFlag && safeDirectStreamUrl != null -> JellyfinPlayMethod.DIRECT_STREAM
                transcodeConflictsSource -> throw ConflictingMediaSourceIdException(
                    "Jellyfin TranscodingUrl MediaSourceId contradicts selected media source '$mediaSourceId'",
                )
                safeTranscodeUrl != null -> JellyfinPlayMethod.TRANSCODE
                else -> throw IOException(
                    "Jellyfin media source disallowed DirectPlay and provided no safe DirectStream or Transcode URL",
                )
            }
            val conversionEvidence = when (playMethod) {
                JellyfinPlayMethod.DIRECT_PLAY -> if (explicitDirectPlay == true) {
                    ConversionEvidence.SERVER_DECLARED_COPY
                } else {
                    ConversionEvidence.UNKNOWN
                }
                JellyfinPlayMethod.DIRECT_STREAM -> ConversionEvidence.SERVER_DECLARED_COPY
                JellyfinPlayMethod.TRANSCODE -> safeTranscodeUrl?.let(::classifyTranscodeUrlVideoConversion)
                    ?: ConversionEvidence.UNKNOWN
            }
            val videoCodecCopied = when (playMethod) {
                JellyfinPlayMethod.DIRECT_STREAM -> true
                JellyfinPlayMethod.TRANSCODE -> conversionEvidence == ConversionEvidence.SERVER_DECLARED_COPY
                JellyfinPlayMethod.DIRECT_PLAY -> false
            }
            val confirmedVideoTranscode =
                playMethod == JellyfinPlayMethod.TRANSCODE &&
                    conversionEvidence == ConversionEvidence.SERVER_DECLARED_TRANSCODE
            val externalSubs = ArrayList<JellyfinExternalSubtitle>()
            val mediaStreams = ArrayList<JellyfinMediaStream>()
            val streams = (source["MediaStreams"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            for (st in streams) {
                val stType = st.str("Type")
                val codec = st.str("Codec").lowercase()
                val isExternal = st.bool("IsExternal") == true || st.str("DeliveryMethod").equals("External", ignoreCase = true)
                val idx = st.int("Index")
                mediaStreams.add(
                    JellyfinMediaStream(
                        index = idx,
                        type = stType,
                        codec = codec,
                        language = st.str("Language"),
                        displayTitle = st.str("DisplayTitle").ifBlank { st.str("Language").ifBlank { codec.uppercase() } },
                        isDefault = st.bool("IsDefault") == true,
                        isForced = st.bool("IsForced") == true,
                        isExternal = isExternal,
                        channels = st.int("Channels"),
                        videoRangeType = st.str("VideoRangeType"),
                    ),
                )
                if (!stType.equals("Subtitle", ignoreCase = true) || !isExternal) continue
                val mimeType = when (codec) {
                    "vtt", "webvtt" -> "text/vtt"
                    "srt", "subrip" -> "application/x-subrip"
                    "ass", "ssa" -> "text/x-ssa"
                    "ttml" -> "application/ttml+xml"
                    else -> ""
                }
                val rawDelivery = st.str("DeliveryUrl")
                val safeDelivery: String
                val availableForDownload: Boolean
                val unavailableReason: String
                when {
                    mimeType.isEmpty() -> {
                        // P04: Retain unsupported external subtitle codecs (e.g. sup/sub/idx) so mandatory warnings fire.
                        safeDelivery = ""
                        availableForDownload = false
                        unavailableReason = "unsupported_subtitle_codec"
                    }
                    rawDelivery.isBlank() -> {
                        // P04: Preserve external subtitle descriptors lacking a DeliveryUrl so offline readiness
                        // can report unavailable forced/selected subtitles rather than silently dropping them.
                        safeDelivery = ""
                        availableForDownload = false
                        unavailableReason = "missing_delivery_url"
                    }
                    else -> {
                        val resolved = resolveSafeSameOriginPath(cleanBase, rawDelivery, stripApiKey = true)
                        if (resolved == null) {
                            // P04: Preserve cross-origin/unsafe subtitle descriptors as unavailable instead of dropping them.
                            safeDelivery = ""
                            availableForDownload = false
                            unavailableReason = "unsafe_or_cross_origin_delivery_url"
                        } else {
                            safeDelivery = resolved
                            availableForDownload = true
                            unavailableReason = ""
                        }
                    }
                }
                externalSubs.add(
                    JellyfinExternalSubtitle(
                        index = idx,
                        language = st.str("Language"),
                        displayTitle = st.str("DisplayTitle").ifBlank { st.str("Language").ifBlank { codec.uppercase() } },
                        codec = codec,
                        mimeType = mimeType,
                        deliveryUrl = safeDelivery,
                        isDefault = st.bool("IsDefault") == true,
                        isForced = st.bool("IsForced") == true,
                        isAvailableForDownload = availableForDownload,
                        unavailableReason = unavailableReason,
                    ),
                )
            }
            val selectedAudio = requestedAudioStreamIndex
                ?: source.intOrNull("DefaultAudioStreamIndex")
                ?: mediaStreams.firstOrNull { it.type.equals("Audio", ignoreCase = true) && it.isDefault }?.index
            val selectedSub = requestedSubtitleStreamIndex
                ?: source.intOrNull("DefaultSubtitleStreamIndex")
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
                supportsDirectStream = supportsDirectStreamFlag,
                directStreamUrl = safeDirectStreamUrl,
                playMethod = playMethod,
                selectedAudioStreamIndex = selectedAudio,
                selectedSubtitleStreamIndex = selectedSub,
                mediaStreams = mediaStreams,
                videoCodecCopied = videoCodecCopied,
                confirmedVideoTranscode = confirmedVideoTranscode,
                conversionEvidence = conversionEvidence,
            )
        }

        private fun homeArray(raw: String, allowArray: Boolean): JsonArray {
            val root = try {
                json.parseToJsonElement(raw)
            } catch (e: Exception) {
                throw MalformedHomeResponseException("Jellyfin returned an incomplete library", e)
            }
            return (if (allowArray && root is JsonArray) root else (root as? JsonObject)?.get("Items") as? JsonArray)
                ?: throw MalformedHomeResponseException("Jellyfin returned an incomplete library")
        }

        private fun parseHomeRows(raw: String, allowArray: Boolean = false): List<JellyfinItem> =
            homeArray(raw, allowArray).map { row ->
                (row as? JsonObject)?.let(::parseItemObject) ?: throw MalformedHomeResponseException("Invalid Jellyfin item")
            }

        fun parseLibraryViews(rawJson: String): List<JellyfinLibraryView> {
            val rows = homeArray(rawJson, false)
            val ignoredCollectionTypes = setOf("music", "books", "photos", "livetv", "playlists", "boxsets")
            return rows.mapNotNull { row ->
                val obj = row as? JsonObject ?: throw MalformedHomeResponseException("Invalid Jellyfin library view")
                val ctype = obj.str("CollectionType").lowercase()
                if (ctype in ignoredCollectionTypes) return@mapNotNull null
                val id = obj.str("Id")
                val name = obj.str("Name")
                if (id.isBlank() || name.isBlank()) {
                    throw MalformedHomeResponseException("Invalid Jellyfin library view")
                }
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

        fun parseItemsEnvelopePage(rawJson: String): JellyfinItemsPage {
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

        private fun parseLiveProgramRows(rawJson: String): List<JsonObject> {
            val root = runCatching { json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull()
            val rows = root?.get("Items") as? JsonArray ?: throw IOException("Unexpected Jellyfin live TV reply")
            return rows.filterIsInstance<JsonObject>()
        }

        private fun parseLiveProgram(row: JsonObject, sourceId: String): EpgProgramEntity? {
            fun text(key: String) = SmartChannelMapper.sanitizeMetadataField(row.str(key))
            fun epochSec(key: String) = runCatching { Instant.parse(row.str(key)).epochSeconds }.getOrNull()
            val channelId = row.str("ChannelId")
            val title = text("Name")
            val start = epochSec("StartDate") ?: return null
            val end = epochSec("EndDate") ?: return null
            if (channelId.isEmpty() || title.isBlank() || end <= start) return null
            return EpgProgramEntity(
                sourceId = sourceId,
                tvgIdLower = (LIVE_GUIDE_PREFIX + channelId).lowercase(),
                startEpochSec = start,
                endEpochSec = end,
                title = title,
                subtitle = text("EpisodeTitle"),
                description = text("Overview").take(1200),
                category = if (row.bool("IsSports") == true) "Sports" else "",
                isLive = row.bool("IsLive") == true,
                isSpecificMatchup = IngestRegexes.MATCHUP_HINT_RE.containsMatchIn(title),
                contentRating = text("OfficialRating"),
                isPreviouslyShown = row.bool("IsRepeat") == true,
                isPremiere = row.bool("IsPremiere") == true,
            )
        }

        fun parseItemsArrayOrEnvelope(rawJson: String): List<JellyfinItem> {
            val elem = runCatching { json.parseToJsonElement(rawJson) }.getOrNull() ?: return emptyList()
            return when (elem) {
                is JsonArray -> parseItemArray(elem)
                is JsonObject -> parseItemArray(elem["Items"] as? JsonArray)
                else -> emptyList()
            }
        }

        fun parseMediaSegmentsResponse(rawJson: String): List<JellyfinMediaSegment> {
            val elem = runCatching { json.parseToJsonElement(rawJson) }.getOrNull() ?: return emptyList()
            val out = ArrayList<JellyfinMediaSegment>()

            fun parseObjectSegment(obj: JsonObject, fallbackTypeRaw: String? = null) {
                if (obj.bool("Valid") == false) return
                val startTicks = obj.long("StartTicks")
                val endTicks = obj.long("EndTicks")
                val startMs: Long
                val endMs: Long
                if (endTicks > 0L) {
                    startMs = startTicks / 10_000L
                    endMs = endTicks / 10_000L
                } else {
                    val startSec = obj.doubleOrNull("Start") ?: obj.doubleOrNull("IntroStart")
                    val endSec = obj.doubleOrNull("End") ?: obj.doubleOrNull("IntroEnd")
                    if (startSec == null || endSec == null) return
                    startMs = (startSec * 1_000.0).toLong()
                    endMs = (endSec * 1_000.0).toLong()
                }
                if (startMs < 0L || endMs <= startMs) return
                val typeRaw = obj.str("Type").ifBlank { fallbackTypeRaw.orEmpty() }
                val type = MediaSegmentType.fromString(typeRaw)
                val id = obj.str("Id").ifBlank { "${type.name.lowercase()}_$startMs" }
                out.add(
                    JellyfinMediaSegment(
                        id = id,
                        type = type,
                        startMs = startMs,
                        endMs = endMs,
                    ),
                )
            }

            when (elem) {
                is JsonArray -> {
                    for (entry in elem) {
                        (entry as? JsonObject)?.let { parseObjectSegment(it) }
                    }
                }
                is JsonObject -> {
                    val itemsArray = elem["Items"] as? JsonArray
                    if (itemsArray != null) {
                        for (entry in itemsArray) {
                            (entry as? JsonObject)?.let { parseObjectSegment(it) }
                        }
                    } else {
                        // Intro Skipper /Episode/{id}/IntroSkipperSegments map keyed by segment name
                        for ((key, value) in elem) {
                            val subObj = value as? JsonObject ?: continue
                            val segType = MediaSegmentType.fromString(subObj.str("Type").ifBlank { key })
                            if (segType != MediaSegmentType.UNKNOWN) {
                                parseObjectSegment(subObj, fallbackTypeRaw = key)
                            }
                        }
                        // Legacy Intro Skipper /Episode/{id}/Timestamps flat object
                        if (out.isEmpty() && elem.bool("Valid") != false) {
                            val legacyPrefixes = listOf(
                                "Intro" to MediaSegmentType.INTRO,
                                "Introduction" to MediaSegmentType.INTRO,
                                "Credits" to MediaSegmentType.OUTRO,
                                "Outro" to MediaSegmentType.OUTRO,
                                "Commercial" to MediaSegmentType.COMMERCIAL,
                                "Recap" to MediaSegmentType.RECAP,
                                "Preview" to MediaSegmentType.PREVIEW,
                            )
                            for ((prefix, segType) in legacyPrefixes) {
                                val sSec = elem.doubleOrNull("${prefix}Start") ?: continue
                                val eSec = elem.doubleOrNull("${prefix}End") ?: continue
                                val sMs = (sSec * 1_000.0).toLong()
                                val eMs = (eSec * 1_000.0).toLong()
                                if (sMs >= 0L && eMs > sMs && out.none { it.type == segType && it.startMs == sMs }) {
                                    out.add(
                                        JellyfinMediaSegment(
                                            id = "${segType.name.lowercase()}_$sMs",
                                            type = segType,
                                            startMs = sMs,
                                            endMs = eMs,
                                        ),
                                    )
                                }
                            }
                        }
                    }
                }
                else -> Unit
            }
            return out.sortedBy { it.startMs }
        }

        fun parseSeekMetadata(rawJson: String, itemId: String, mediaSourceId: String): JellyfinSeekMetadata {
            val root = runCatching { json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull()
                ?: return JellyfinSeekMetadata()
            val returnedId = root.str("Id")
            if (returnedId.isNotEmpty() && !sameJellyfinId(returnedId, itemId)) return JellyfinSeekMetadata()
            val runtimeTicks = root.long("RunTimeTicks")
            val chapters = (root["Chapters"] as? JsonArray).orEmpty()
                .asSequence()
                .filterIsInstance<JsonObject>()
                .mapNotNull { obj ->
                    val ticks = (obj["StartPositionTicks"] as? JsonPrimitive)?.longOrNull ?: return@mapNotNull null
                    if (ticks < 0L || (runtimeTicks > 0L && ticks >= runtimeTicks)) return@mapNotNull null
                    JellyfinChapter(
                        name = obj.str("Name").take(MAX_CHAPTER_NAME_LENGTH),
                        startMs = ticks / 10_000L,
                        imageTag = obj.str("ImageTag"),
                    )
                }
                .take(MAX_CHAPTERS)
                .sortedBy { it.startMs }
                .distinctBy { it.startMs }
                .toList()
            return JellyfinSeekMetadata(
                chapters = chapters,
                trickplay = parseTrickplayManifest(root["Trickplay"] as? JsonObject, mediaSourceId.ifBlank { itemId }),
            )
        }

        /** Thumbnails of another version of the title would show the wrong frames, so only an exact source matches. */
        private fun parseTrickplayManifest(root: JsonObject?, mediaSourceId: String): JellyfinTrickplayManifest? {
            val entry = root?.entries?.firstOrNull { sameJellyfinId(it.key, mediaSourceId) } ?: return null
            val resolutions = (entry.value as? JsonObject)?.values.orEmpty()
                .filterIsInstance<JsonObject>()
                .map { obj ->
                    JellyfinTrickplayManifest(
                        mediaSourceId = mediaSourceId,
                        width = obj.int("Width"),
                        height = obj.int("Height"),
                        tileWidth = obj.int("TileWidth"),
                        tileHeight = obj.int("TileHeight"),
                        thumbnailCount = obj.int("ThumbnailCount"),
                        intervalMs = obj.long("Interval"),
                    )
                }
                .filter {
                    it.width > 0 && it.height > 0 && it.tileWidth > 0 && it.tileHeight > 0 &&
                        it.thumbnailCount > 0 && it.intervalMs > 0L &&
                        it.width.toLong() * it.tileWidth <= MAX_TRICKPLAY_SHEET_EDGE_PX &&
                        it.height.toLong() * it.tileHeight <= MAX_TRICKPLAY_SHEET_EDGE_PX
                }
            return resolutions.filter { it.width >= PREFERRED_TRICKPLAY_WIDTH_PX }.minByOrNull { it.width }
                ?: resolutions.maxByOrNull { it.width }
        }

        private fun sameJellyfinId(a: String, b: String): Boolean =
            a.trim().replace("-", "").equals(b.trim().replace("-", ""), ignoreCase = true)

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
            val resolvedBackdropTag = backdropTag.ifBlank { parentBackdropTag }
            val resolvedBackdropItemId = when {
                backdropTag.isNotBlank() -> id
                parentBackdropTag.isNotBlank() -> parentBackdropTargetId
                else -> ""
            }
            val primaryMediaSourceId = (obj["MediaSources"] as? JsonArray)
                ?.asSequence()
                ?.filterIsInstance<JsonObject>()
                ?.map { it.str("Id") }
                ?.firstOrNull { it.isNotBlank() }
                .orEmpty()
            val rawProviderIds = (obj["ProviderIds"] as? JsonObject)
                ?: obj.entries.firstOrNull { it.key.equals("ProviderIds", ignoreCase = true) }?.value as? JsonObject
            val providerIds = buildMap {
                rawProviderIds?.forEach { (rawKey, rawVal) ->
                    val prim = rawVal as? JsonPrimitive ?: return@forEach
                    if (!prim.isString) return@forEach
                    val key = rawKey.trim().lowercase()
                    val value = prim.content.trim()
                    if (key.isNotEmpty() && value.isNotEmpty()) put(key, value)
                }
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
                backdropImageTag = resolvedBackdropTag,
                backdropImageItemId = resolvedBackdropItemId,
                episodeStillImageTag = if (isEpisode) ownPrimaryTag else "",
                unwatchedItemCount = userData?.intOrNull("UnplayedItemCount"),
                childCount = obj.intOrNull("ChildCount"),
                seriesId = seriesId,
                seriesName = obj.str("SeriesName"),
                seasonId = seasonId,
                seasonNumber = obj.intOrNull("ParentIndexNumber"),
                episodeNumber = obj.intOrNull("IndexNumber"),
                genres = genres,
                lastPlayedEpochMs = userData?.str("LastPlayedDate")
                    ?.takeIf(String::isNotBlank)
                    ?.let { runCatching { Instant.parse(it).toEpochMilliseconds() }.getOrDefault(0L) }
                    ?: 0L,
                dateCreatedEpochMs = obj.str("DateCreated")
                    .takeIf(String::isNotBlank)
                    ?.let { runCatching { Instant.parse(it).toEpochMilliseconds() }.getOrDefault(0L) }
                    ?: 0L,
                primaryMediaSourceId = primaryMediaSourceId,
                providerIds = providerIds,
            )
        }

        private fun JsonObject.str(key: String): String = jsonTrimmedString(key)
        private fun JsonObject.strIgnoreCase(key: String): String = jsonStringIgnoreCase(key)
        private fun JsonObject.int(key: String): Int = jsonInt(key)
        private fun JsonObject.intOrNull(key: String): Int? = jsonIntOrNull(key)
        private fun JsonObject.long(key: String): Long = jsonLong(key)
        private fun JsonObject.doubleOrNull(key: String): Double? = jsonDoubleOrNull(key)
        private fun JsonObject.bool(key: String): Boolean? = jsonBoolOrNull(key)
    }
}
