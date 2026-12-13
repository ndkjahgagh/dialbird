package com.dialbird.app.vod

import com.dialbird.app.data.BoundedLruCache
import com.dialbird.app.data.config.LocalPlaylistReference
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StoredStreamHeaders
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.M3uStreamParser
import com.dialbird.app.data.ingest.StalkerPortal
import com.dialbird.app.data.ingest.XtreamClient
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import okio.BufferedSource
import okio.IOException
import okio.use

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
expect open class IptvVodRepositoryBase() {
    internal fun resolveVodPortalBlocking(
        sourceId: String,
        secrets: SourceSecrets,
        ua: String,
        cmd: String,
        seriesEp: String,
    ): ResolvedPlaybackRequest
}

/**
 * Strictly lazy, on-demand IPTV VOD facade (Xtream, Stalker, M3U).
 * Holds ONLY tightly bounded in-memory LRU caches (never writes bulk VOD to Room,
 * and allocates zero network calls until explicitly queried from the On-Demand tab).
 */
class IptvVodRepository(
    internal val httpClient: IptvHttpClient = IptvHttpClient(),
) : IptvVodRepositoryBase() {
    internal var localSourceOpenerInternal: ((String) -> BufferedSource?)? = null

    private val xtreamClient by lazy { XtreamClient(httpClient) }
    private val lock = SynchronizedObject()

    private val categoriesCache = BoundedLruCache<String, List<VodCategory>>(16, MAX_CATEGORY_CACHE_ENTRIES)
    private val itemsCache = BoundedLruCache<String, VodCategoryPageResult>(8, MAX_ITEMS_CACHE_ENTRIES)
    private val detailCache = BoundedLruCache<String, VodDetailInfo>(32, MAX_DETAIL_CACHE_ENTRIES)

    private var cachedM3uSourceId: String? = null
    private var cachedM3uCatalog: M3uVodCatalog? = null
    private val stalkerPortals = HashMap<String, Pair<String, StalkerPortal>>()

    internal suspend fun stalkerSessionAsync(
        sourceId: String,
        secrets: SourceSecrets,
        ua: String,
        forceReconnect: Boolean = false,
    ): StalkerPortal {
        val signature = "${secrets.portalUrl}|${secrets.portalMac}|${secrets.portalUser}|${secrets.portalPassword}|$ua"
        val portal = synchronized(lock) {
            val existing = stalkerPortals[sourceId]
            if (!forceReconnect && existing != null && existing.first == signature) {
                existing.second
            } else {
                StalkerPortal(secrets, ua, httpClient).also { created ->
                    stalkerPortals[sourceId] = signature to created
                }
            }
        }
        return if (forceReconnect) portal.connectAsync() else portal.ensureConnectedAsync()
    }

    fun clearAll() {
        synchronized(lock) {
            categoriesCache.clear()
            itemsCache.clear()
            detailCache.clear()
            cachedM3uSourceId = null
            cachedM3uCatalog = null
            stalkerPortals.clear()
        }
    }

    fun clearSource(sourceId: String) {
        synchronized(lock) {
            val prefix = "$sourceId|"
            categoriesCache.keys.removeAll { it.startsWith(prefix) }
            itemsCache.keys.removeAll { it.startsWith(prefix) }
            detailCache.keys.removeAll { it.startsWith(prefix) }
            stalkerPortals.remove(sourceId)
            if (cachedM3uSourceId == sourceId) {
                cachedM3uSourceId = null
                cachedM3uCatalog = null
            }
        }
    }

    suspend fun getCategoriesAsync(
        source: PlaylistSourceEntity,
        secrets: SourceSecrets,
        kind: VodKind,
        globalDefaultUserAgent: String,
        forceRefresh: Boolean = false,
    ): List<VodCategory> {
        val sType = SourceType.fromString(source.sourceType)
        val cacheKey = if (sType == SourceType.STALKER) "${source.id}|STALKER" else "${source.id}|${kind.name}"
        if (!forceRefresh) {
            synchronized(lock) { categoriesCache[cacheKey] }?.let { cached ->
                return if (sType == SourceType.STALKER) cached.map { it.copy(kind = kind) } else cached
            }
        }
        val ua = effectiveUserAgent(source, globalDefaultUserAgent)
        val result: List<VodCategory> = when (sType) {
            SourceType.XTREAM -> {
                tryWithXtreamBackup(secrets) { dnsIndex ->
                    xtreamClient.fetchVodCategoriesAtDnsIndexAsync(secrets, ua, kind, backupDnsIndex = dnsIndex)
                }
            }
            SourceType.STALKER -> {
                val cats = stalkerSessionAsync(source.id, secrets, ua, forceReconnect = forceRefresh).vodCategoriesAsync()
                cats.map { it.copy(kind = kind) }
            }
            SourceType.M3U_PLAYLIST -> {
                val catalog = loadM3uVodCatalogAsync(source, secrets, ua, forceRefresh)
                if (kind == VodKind.MOVIE) catalog.movieCategories else catalog.seriesCategories
            }
            SourceType.HDHOMERUN, SourceType.DISPATCHARR -> emptyList()
        }
        synchronized(lock) { categoriesCache[cacheKey] = result }
        return result
    }

    suspend fun getItemsAsync(
        source: PlaylistSourceEntity,
        secrets: SourceSecrets,
        kind: VodKind,
        categoryId: String,
        categoryName: String,
        page: Int = 1,
        searchQuery: String = "",
        globalDefaultUserAgent: String,
        forceRefresh: Boolean = false,
    ): VodCategoryPageResult {
        val cleanQuery = searchQuery.trim()
        val ua = effectiveUserAgent(source, globalDefaultUserAgent)
        return when (SourceType.fromString(source.sourceType)) {
            SourceType.XTREAM -> {
                val rawCacheKey = "${source.id}|${kind.name}|$categoryId"
                val raw = if (!forceRefresh) {
                    synchronized(lock) { itemsCache[rawCacheKey] }
                } else {
                    null
                } ?: tryWithXtreamBackup(secrets) { dnsIndex ->
                    xtreamClient.fetchVodItemsByCategoryAtDnsIndexAsync(
                        sourceId = source.id,
                        secrets = secrets,
                        userAgent = ua,
                        kind = kind,
                        categoryId = categoryId,
                        categoryName = categoryName,
                        backupDnsIndex = dnsIndex,
                    )
                }.also { fetched ->
                    synchronized(lock) { itemsCache[rawCacheKey] = fetched }
                }
                if (cleanQuery.isEmpty()) {
                    raw
                } else {
                    raw.copy(items = raw.items.filter { it.title.contains(cleanQuery, ignoreCase = true) })
                }
            }
            SourceType.STALKER -> {
                val cacheKey = "${source.id}|${kind.name}|$categoryId|$page|$cleanQuery"
                if (!forceRefresh) {
                    synchronized(lock) { itemsCache[cacheKey] }?.let { return it }
                }
                stalkerSessionAsync(source.id, secrets, ua, forceReconnect = false).vodItemsPageAsync(
                    sourceId = source.id,
                    categoryId = categoryId,
                    categoryName = categoryName,
                    page = page,
                    searchQuery = cleanQuery,
                ).also { fetched ->
                    synchronized(lock) { itemsCache[cacheKey] = fetched }
                }
            }
            SourceType.M3U_PLAYLIST -> {
                val catalog = loadM3uVodCatalogAsync(source, secrets, ua, forceRefresh = forceRefresh)
                val map = if (kind == VodKind.MOVIE) catalog.moviesByCategory else catalog.seriesByCategory
                val filtered = if (categoryId == "*" || categoryId.isBlank()) {
                    ArrayList<VodCatalogItem>().also { out ->
                        for (list in map.values) {
                            for (item in list) {
                                if (cleanQuery.isEmpty() || item.title.contains(cleanQuery, ignoreCase = true)) {
                                    out.add(item)
                                }
                            }
                        }
                    }
                } else {
                    val catItems = map[categoryId].orEmpty()
                    if (cleanQuery.isEmpty()) catItems else catItems.filter { it.title.contains(cleanQuery, ignoreCase = true) }
                }
                VodCategoryPageResult(items = filtered, hasMore = false, truncated = catalog.truncated)
            }
            SourceType.HDHOMERUN, SourceType.DISPATCHARR -> VodCategoryPageResult(emptyList())
        }
    }

    suspend fun getDetailAsync(
        source: PlaylistSourceEntity,
        secrets: SourceSecrets,
        item: VodCatalogItem,
        globalDefaultUserAgent: String,
        forceRefresh: Boolean = false,
    ): VodDetailInfo {
        val cacheKey = "${source.id}|${item.id}"
        if (!forceRefresh) {
            synchronized(lock) { detailCache[cacheKey] }?.let { return it }
        }
        val ua = effectiveUserAgent(source, globalDefaultUserAgent)
        val detail = when (SourceType.fromString(source.sourceType)) {
            SourceType.XTREAM -> {
                tryWithXtreamBackup(secrets) { dnsIndex ->
                    if (item.kind == VodKind.SERIES) {
                        xtreamClient.fetchSeriesInfoAtDnsIndexAsync(item, secrets, ua, backupDnsIndex = dnsIndex)
                    } else {
                        xtreamClient.fetchMovieInfoAtDnsIndexAsync(item, secrets, ua, backupDnsIndex = dnsIndex)
                    }
                }
            }
            SourceType.STALKER -> {
                if (item.kind == VodKind.SERIES) {
                    stalkerSessionAsync(source.id, secrets, ua, forceReconnect = false).vodSeriesEpisodesAsync(item)
                } else {
                    VodDetailInfo(item = item)
                }
            }
            SourceType.M3U_PLAYLIST -> {
                val catalog = loadM3uVodCatalogAsync(source, secrets, ua, forceRefresh = forceRefresh)
                val seasons = if (item.kind == VodKind.SERIES) {
                    catalog.seriesEpisodesById[item.id].orEmpty()
                } else {
                    emptyMap()
                }
                VodDetailInfo(item = item, seasons = seasons)
            }
            SourceType.HDHOMERUN, SourceType.DISPATCHARR -> VodDetailInfo(item = item)
        }
        synchronized(lock) { detailCache[cacheKey] = detail }
        return detail
    }

    fun resolvePlayback(
        source: PlaylistSourceEntity,
        secrets: SourceSecrets,
        item: VodCatalogItem,
        episode: VodEpisodeItem? = null,
        globalDefaultUserAgent: String,
        useBackupDns: Boolean = false,
    ): ResolvedPlaybackRequest = resolvePlaybackAtDnsIndex(
        source = source,
        secrets = secrets,
        item = item,
        episode = episode,
        globalDefaultUserAgent = globalDefaultUserAgent,
        backupDnsIndex = if (useBackupDns) 1 else 0,
    )

    fun resolvePlaybackAtDnsIndex(
        source: PlaylistSourceEntity,
        secrets: SourceSecrets,
        item: VodCatalogItem,
        episode: VodEpisodeItem? = null,
        globalDefaultUserAgent: String,
        backupDnsIndex: Int = 0,
    ): ResolvedPlaybackRequest {
        val itemUa = episode?.streamUserAgent?.ifBlank { item.streamUserAgent } ?: item.streamUserAgent
        val ua = StreamUrlResolver.sanitizeHeaderValue(
            itemUa.ifBlank { effectiveUserAgent(source, globalDefaultUserAgent) },
        ).ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
        val sourceType = SourceType.fromString(source.sourceType)
        val allowPrivateLan = StreamUrlResolver.isSourceConfiguredOnPrivateLan(sourceType, secrets)

        if (sourceType == SourceType.STALKER) {
            val cmd = episode?.stalkerCmd?.ifBlank { item.stalkerCmd } ?: item.stalkerCmd
            val seriesEp = episode?.stalkerSeriesNum.orEmpty()
            return ResolvedPlaybackRequest(
                url = "stalker:${episode?.id ?: item.id}",
                userAgent = ua,
                resolvePortalLink = {
                    resolveVodPortalBlocking(source.id, secrets, ua, cmd, seriesEp)
                },
                allowPrivateLan = allowPrivateLan,
                resolvePortalLinkSuspend = {
                    stalkerSessionAsync(source.id, secrets, ua, forceReconnect = false)
                        .tuneAsync(cmd, replay = true, seriesEpisode = seriesEp)
                },
            )
        }

        val ref = episode?.streamRef?.ifBlank { item.streamRef } ?: item.streamRef
        val url = StreamUrlResolver.resolveStreamRefAtDnsIndex(ref, secrets, backupDnsIndex)
        val headers = LinkedHashMap<String, String>()
        val referer = StreamUrlResolver.sanitizeHeaderValue(
            episode?.streamReferer?.ifBlank { item.streamReferer } ?: item.streamReferer,
        )
        if (referer.isNotEmpty()) headers["Referer"] = referer
        // D-30 parity: M3U per-entry Cookie/Origin, kept only on the entry's own origin.
        val entryHeaders = StoredStreamHeaders.decode(
            episode?.streamHeadersRef?.ifBlank { item.streamHeadersRef } ?: item.streamHeadersRef,
        )
        headers.putAll(StreamUrlResolver.scopeEntryHeadersToOrigin(entryHeaders, entryStreamUrl = url, targetUrl = url))
        headers.putAll(StreamUrlResolver.safeCustomHeadersForUrl(url, secrets))
        return ResolvedPlaybackRequest(
            url = url,
            userAgent = ua,
            headers = headers,
            allowPrivateLan = allowPrivateLan,
        )
    }

    private suspend fun loadM3uVodCatalogAsync(
        source: PlaylistSourceEntity,
        secrets: SourceSecrets,
        userAgent: String,
        forceRefresh: Boolean,
    ): M3uVodCatalog {
        if (!forceRefresh) {
            synchronized(lock) {
                if (cachedM3uSourceId == source.id) {
                    cachedM3uCatalog?.let { return it }
                }
            }
        }
        val playlistUrl = secrets.playlistUrl.trim()
        if (playlistUrl.isEmpty()) {
            return M3uVodCatalog(emptyList(), emptyList(), emptyMap(), emptyMap(), emptyMap(), 0, false)
        }
        val redactionCtx = StreamUrlResolver.buildRedactionContext(source.id, secrets)
        val allowPrivateLan = StreamUrlResolver.isSourceConfiguredOnPrivateLan(SourceType.M3U_PLAYLIST, secrets)
        val parsed = if (LocalPlaylistReference.isLocal(playlistUrl)) {
            val opener = localSourceOpenerInternal ?: throw IOException("Local M3U playlist access is unavailable on this device")
            val stream = opener(playlistUrl)
                ?: throw IOException("Could not open local M3U playlist")
            stream.use { M3uStreamParser.parseVodOnDemand(it, redactionCtx, allowPrivateLan = allowPrivateLan) }
        } else {
            val headers = StreamUrlResolver.safeCustomHeadersForUrl(playlistUrl, secrets)
            httpClient.openStreamBufferedAsync(
                url = playlistUrl,
                userAgent = userAgent,
                headers = headers,
                longCatalogImport = true,
                allowPrivateLan = allowPrivateLan,
            ).use { resp ->
                M3uStreamParser.parseVodOnDemand(resp.source, redactionCtx, allowPrivateLan = allowPrivateLan)
            }
        }
        synchronized(lock) {
            if (forceRefresh) {
                val prefix = "${source.id}|"
                categoriesCache.keys.removeAll { it.startsWith(prefix) }
                itemsCache.keys.removeAll { it.startsWith(prefix) }
                detailCache.keys.removeAll { it.startsWith(prefix) }
            }
            cachedM3uSourceId = source.id
            cachedM3uCatalog = parsed
        }
        return parsed
    }

    private suspend fun <T> tryWithXtreamBackup(secrets: SourceSecrets, block: suspend (backupDnsIndex: Int) -> T): T {
        val count = maxOf(1, StreamUrlResolver.resolveXtreamBaseCandidates(secrets).size)
        var lastError: Exception? = null
        for (idx in 0 until count) {
            try {
                return block(idx)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                lastError = e
            }
        }
        throw lastError!!
    }

    private fun effectiveUserAgent(source: PlaylistSourceEntity, globalDefault: String): String =
        StreamUrlResolver.sanitizeHeaderValue(source.userAgent.ifBlank { globalDefault })
            .ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }

    companion object {
        private const val MAX_CATEGORY_CACHE_ENTRIES = 16
        private const val MAX_ITEMS_CACHE_ENTRIES = 4
        private const val MAX_DETAIL_CACHE_ENTRIES = 64

        fun withLocalSourceOpener(
            httpClient: IptvHttpClient = IptvHttpClient(),
            localSourceOpener: ((String) -> BufferedSource?)? = null,
        ): IptvVodRepository = IptvVodRepository(httpClient = httpClient).apply {
            localSourceOpenerInternal = localSourceOpener
        }
    }
}
