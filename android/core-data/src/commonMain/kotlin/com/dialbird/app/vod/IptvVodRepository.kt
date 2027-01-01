package com.dialbird.app.vod

import com.dialbird.app.data.BoundedLruCache
import com.dialbird.app.data.config.LocalPlaylistReference
import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StoredStreamHeaders
import com.dialbird.app.data.config.StreamFieldCipher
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    internal val httpClient: IptvHttpClient = StalkerPortal.defaultHttpClient,
) : IptvVodRepositoryBase() {
    private data class M3uCacheKey(
        val sourceId: String,
        val playlistUrlHash: String,
        val userAgent: String,
    )

    private class RefCountedMutex(
        val mutex: Mutex = Mutex(),
        var waiters: Int = 0,
    )

    internal var localSourceOpenerInternal: ((String) -> BufferedSource?)? = null

    private val xtreamClient by lazy { XtreamClient(httpClient) }
    private val lock = SynchronizedObject()

    private val categoriesCache = BoundedLruCache<String, List<VodCategory>>(16, MAX_CATEGORY_CACHE_ENTRIES)
    private val itemsCache = BoundedLruCache<String, VodCategoryPageResult>(MAX_ITEMS_CACHE_ENTRIES, MAX_ITEMS_CACHE_ENTRIES)
    private val detailCache = BoundedLruCache<String, VodDetailInfo>(32, MAX_DETAIL_CACHE_ENTRIES)

    private val m3uCatalogCache = BoundedLruCache<M3uCacheKey, M3uVodCatalog>(3, MAX_M3U_CATALOG_CACHE_ENTRIES)
    private val m3uInFlightLocks = HashMap<String, RefCountedMutex>()
    private var clearAllCount = 0L
    private val clearSourceCounts = HashMap<String, Long>()

    // Both counts only grow, so an equal sum means that neither clear happened in between.
    private fun cacheGenerationLocked(sourceId: String): Long = clearAllCount + (clearSourceCounts[sourceId] ?: 0L)

    private fun cacheGeneration(sourceId: String): Long = synchronized(lock) { cacheGenerationLocked(sourceId) }

    internal suspend fun stalkerSessionAsync(
        sourceId: String,
        secrets: SourceSecrets,
        ua: String,
        forceReconnect: Boolean = false,
    ): StalkerPortal = StalkerPortal.acquireSharedSessionAsync(
        cacheKey = sourceId,
        secrets = secrets,
        userAgent = ua,
        httpClient = httpClient,
        forceReconnect = forceReconnect,
    )

    internal fun stalkerPortalSignatureForTest(sourceId: String): String? =
        StalkerPortal.sharedSessionSignatureForTest(sourceId)

    fun clearAll() {
        synchronized(lock) {
            clearAllCount++
            categoriesCache.clear()
            itemsCache.clear()
            detailCache.clear()
            m3uCatalogCache.clear()
        }
        StalkerPortal.clearSharedSessions()
    }

    fun clearSource(sourceId: String) {
        synchronized(lock) {
            clearSourceCounts[sourceId] = (clearSourceCounts[sourceId] ?: 0L) + 1L
            val prefix = "$sourceId|"
            categoriesCache.keys.removeAll { it.startsWith(prefix) }
            itemsCache.keys.removeAll { it.startsWith(prefix) }
            detailCache.keys.removeAll { it.startsWith(prefix) }
            m3uCatalogCache.keys.removeAll { it.sourceId == sourceId }
        }
        StalkerPortal.invalidateSharedSession(sourceId)
    }

    /** Snapshot already-loaded series for Home. No provider fetch or catalog walk. */
    fun cachedSeriesForHome(): List<VodDetailInfo> = synchronized(lock) {
        detailCache.entriesSnapshot().map { it.second }.asReversed()
            .filter { it.seasons.isNotEmpty() }.take(16)
    }

    /**
     * M77: Looks up a cached [VodCatalogItem] (and optional [VodEpisodeItem]) for [sourceId] so
     * resuming an IPTV VOD download can rebuild the full request (UA, Referer, per-entry headers, Stalker portal).
     */
    fun findCachedItemOrEpisode(
        sourceId: String,
        itemKind: String,
        itemId: String,
        seriesId: String?,
    ): Pair<VodCatalogItem, VodEpisodeItem?>? {
        val wantEpisode = itemKind.equals("iptv_episode", ignoreCase = true)
        val prefix = "$sourceId|"
        synchronized(lock) {
            if (wantEpisode) {
                for ((k, detail) in detailCache.entriesSnapshot()) {
                    if (!k.startsWith(prefix)) continue
                    if (!seriesId.isNullOrBlank() && seriesId != detail.item.id && seriesId != detail.item.providerItemId) continue
                    val ep = detail.seasons.values.asSequence().flatten().firstOrNull { it.id == itemId || it.savedItemId == itemId } ?: continue
                    val parentItem = findItemLocked(prefix, detail.item.id) ?: detail.item
                    return parentItem to ep
                }
                for ((k, m3u) in m3uCatalogCache.entriesSnapshot()) {
                    if (k.sourceId != sourceId) continue
                    for ((sId, seasonsMap) in m3u.seriesEpisodesById) {
                        if (!seriesId.isNullOrBlank() && sId != seriesId) continue
                        val ep = seasonsMap.values.asSequence().flatten().firstOrNull {
                            it.id == itemId || it.savedItemId == itemId
                        } ?: continue
                        val parentItem = m3u.seriesByCategory.values.asSequence().flatten().firstOrNull { it.id == sId }
                            ?: continue
                        return parentItem to ep
                    }
                }
                return null
            }
            val item = findItemLocked(prefix, itemId)
            return if (item != null) item to null else null
        }
    }

    private fun findItemLocked(prefix: String, itemId: String): VodCatalogItem? {
        for ((k, detail) in detailCache.entriesSnapshot()) {
            if (k.startsWith(prefix) && (detail.item.id == itemId || detail.item.savedItemId == itemId)) return detail.item
        }
        for ((k, page) in itemsCache.entriesSnapshot()) {
            if (!k.startsWith(prefix)) continue
            page.items.firstOrNull { it.id == itemId || it.savedItemId == itemId }?.let { return it }
        }
        for ((k, m3u) in m3uCatalogCache.entriesSnapshot()) {
            if ("${k.sourceId}|" != prefix) continue
            m3u.moviesByCategory.values.asSequence().flatten().firstOrNull {
                it.id == itemId || it.providerItemId == itemId
            }?.let { return it }
            m3u.seriesByCategory.values.asSequence().flatten().firstOrNull { it.id == itemId }?.let { return it }
        }
        return null
    }

    suspend fun getCategoriesAsync(
        source: PlaylistSourceEntity,
        secrets: SourceSecrets,
        kind: VodKind,
        globalDefaultUserAgent: String,
        forceRefresh: Boolean = false,
    ): List<VodCategory> {
        val sType = SourceType.fromString(source.sourceType)
        val ua = effectiveUserAgent(source, globalDefaultUserAgent)
        if (sType == SourceType.M3U_PLAYLIST) {
            val catalog = loadM3uVodCatalogAsync(source, secrets, ua, forceRefresh)
            return if (kind == VodKind.MOVIE) catalog.movieCategories else catalog.seriesCategories
        }
        val cacheKey = if (sType == SourceType.STALKER) "${source.id}|STALKER" else "${source.id}|${kind.name}"
        if (!forceRefresh) {
            synchronized(lock) { categoriesCache[cacheKey] }?.let { cached ->
                return if (sType == SourceType.STALKER) cached.map { it.copy(kind = kind) } else cached
            }
        }
        val generation = cacheGeneration(source.id)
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
            SourceType.M3U_PLAYLIST, SourceType.HDHOMERUN, SourceType.DISPATCHARR, SourceType.JELLYFIN_LIVE -> emptyList()
        }
        synchronized(lock) {
            if (cacheGenerationLocked(source.id) == generation) categoriesCache[cacheKey] = result
        }
        return result
    }

    /** Bypass the bounded first-page cache, without retaining the rest of the catalog. */
    suspend fun findXtreamItem(
        source: PlaylistSourceEntity,
        secrets: SourceSecrets,
        kind: VodKind,
        itemId: String,
        globalDefaultUserAgent: String,
    ) = tryWithXtreamBackup(secrets) { dnsIndex ->
        xtreamClient.fetchVodItemsByCategoryAtDnsIndexAsync(
            source.id, secrets, effectiveUserAgent(source, globalDefaultUserAgent), kind, "*", "",
            backupDnsIndex = dnsIndex, wantedId = itemId,
        ).items.singleOrNull()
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
        val generation = cacheGeneration(source.id)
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
                    synchronized(lock) {
                        if (cacheGenerationLocked(source.id) == generation) itemsCache[rawCacheKey] = fetched
                    }
                }
                if (cleanQuery.isEmpty()) {
                    raw
                } else {
                    raw.copy(items = raw.items.filter { it.title.contains(cleanQuery, ignoreCase = true) })
                }
            }
            SourceType.STALKER -> {
                // Stalker returns a unified VOD catalog regardless of VodKind; share one cache key
                // across MOVIE/SERIES lookups so we never double-cache or evict half the LRU.
                val cacheKey = "${source.id}|STALKER|$categoryId|$page|$cleanQuery"
                if (!forceRefresh) {
                    synchronized(lock) { itemsCache[cacheKey] }?.let { return it }
                }
                val previous = if (page <= 1) null else synchronized(lock) {
                    itemsCache["${source.id}|STALKER|$categoryId|${page - 1}|$cleanQuery"]
                }
                val raw = stalkerSessionAsync(source.id, secrets, ua, forceReconnect = false).vodItemsPageAsync(
                    sourceId = source.id,
                    categoryId = categoryId,
                    categoryName = categoryName,
                    page = page,
                    searchQuery = cleanQuery,
                    rowsBefore = previous?.rowsConsumed,
                )
                synchronized(lock) {
                    if (cacheGenerationLocked(source.id) != generation) return@synchronized raw
                    // A pinned first row is not a repeated page. Compare the full ID
                    // sequence against the bounded cache, including A/B/A cycles.
                    val prefix = "${source.id}|STALKER|$categoryId|"
                    val repeating = raw.items.isNotEmpty() && itemsCache.entriesSnapshot().any { (key, prior) ->
                        val otherPage = key.removePrefix(prefix).substringBefore('|').toIntOrNull()
                        otherPage != null && otherPage < page && key == "$prefix$otherPage|$cleanQuery" &&
                            prior.items.size == raw.items.size &&
                            raw.items.indices.all { prior.items[it].providerItemId == raw.items[it].providerItemId }
                    }
                    val fetched = if (repeating) raw.copy(items = emptyList(), hasMore = false, truncated = true) else raw
                    if (forceRefresh) {
                        itemsCache.keys.removeAll { key ->
                            val later = key.removePrefix(prefix).substringBefore('|').toIntOrNull()
                            later != null && later > page && key == "$prefix$later|$cleanQuery"
                        }
                    }
                    itemsCache[cacheKey] = fetched
                    fetched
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
            SourceType.HDHOMERUN, SourceType.DISPATCHARR, SourceType.JELLYFIN_LIVE -> VodCategoryPageResult(emptyList())
        }
    }

    suspend fun getDetailAsync(
        source: PlaylistSourceEntity,
        secrets: SourceSecrets,
        item: VodCatalogItem,
        globalDefaultUserAgent: String,
        forceRefresh: Boolean = false,
    ): VodDetailInfo {
        val sType = SourceType.fromString(source.sourceType)
        val ua = effectiveUserAgent(source, globalDefaultUserAgent)
        if (sType == SourceType.M3U_PLAYLIST) {
            val catalog = loadM3uVodCatalogAsync(source, secrets, ua, forceRefresh = forceRefresh)
            val seasons = if (item.kind == VodKind.SERIES) {
                catalog.seriesEpisodesById[item.id].orEmpty()
            } else {
                emptyMap()
            }
            return VodDetailInfo(item = item, seasons = seasons)
        }
        val cacheKey = "${source.id}|${item.kind.name}|${item.id}"
        if (!forceRefresh) {
            synchronized(lock) { detailCache[cacheKey] }?.let { return it }
        }
        val generation = cacheGeneration(source.id)
        val detail = when (sType) {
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
            SourceType.M3U_PLAYLIST, SourceType.HDHOMERUN, SourceType.DISPATCHARR, SourceType.JELLYFIN_LIVE -> VodDetailInfo(item = item)
        }
        synchronized(lock) {
            if (cacheGenerationLocked(source.id) == generation) detailCache[cacheKey] = detail
        }
        return detail
    }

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
        val primaryUrl = StreamUrlResolver.resolveStreamRefAtDnsIndex(ref, secrets, backupDnsIndex = 0)
        val url = if (backupDnsIndex == 0) {
            primaryUrl
        } else {
            StreamUrlResolver.resolveStreamRefAtDnsIndex(ref, secrets, backupDnsIndex)
        }
        val headers = LinkedHashMap<String, String>()
        val referer = StreamUrlResolver.sanitizeHeaderValue(
            episode?.streamReferer?.ifBlank { item.streamReferer } ?: item.streamReferer,
        )
        if (referer.isNotEmpty()) headers["Referer"] = referer
        // D-30 parity: M3U per-entry Cookie/Origin, scoped strictly against the primary entry origin
        // so per-entry Cookie never leaks across backup DNS failover hosts.
        val entryHeaders = StoredStreamHeaders.decode(
            episode?.streamHeadersRef?.ifBlank { item.streamHeadersRef } ?: item.streamHeadersRef,
        )
        putHeadersCaseInsensitive(
            headers,
            StreamUrlResolver.scopeEntryHeadersToOrigin(
                headers = entryHeaders,
                entryStreamUrl = primaryUrl,
                targetUrl = url,
            ),
        )
        putHeadersCaseInsensitive(headers, StreamUrlResolver.safeCustomHeadersForUrl(url, secrets))
        return ResolvedPlaybackRequest(
            url = url,
            userAgent = ua,
            headers = headers,
            allowPrivateLan = allowPrivateLan,
        )
    }

    private suspend fun <T> withM3uSourceLock(sourceId: String, block: suspend () -> T): T {
        val entry = synchronized(lock) {
            val e = m3uInFlightLocks.getOrPut(sourceId) { RefCountedMutex() }
            e.waiters++
            e
        }
        return try {
            entry.mutex.withLock { block() }
        } finally {
            synchronized(lock) {
                entry.waiters--
                if (entry.waiters <= 0 && m3uInFlightLocks[sourceId] === entry) {
                    m3uInFlightLocks.remove(sourceId)
                }
            }
        }
    }

    private suspend fun loadM3uVodCatalogAsync(
        source: PlaylistSourceEntity,
        secrets: SourceSecrets,
        userAgent: String,
        forceRefresh: Boolean,
    ): M3uVodCatalog {
        val playlistUrl = secrets.playlistUrl.trim()
        if (playlistUrl.isEmpty()) {
            return M3uVodCatalog(emptyList(), emptyList(), emptyMap(), emptyMap(), emptyMap(), 0, false)
        }
        val cacheKey = M3uCacheKey(
            sourceId = source.id,
            playlistUrlHash = sha256Hex(playlistUrl),
            userAgent = userAgent,
        )
        if (!forceRefresh) {
            synchronized(lock) {
                m3uCatalogCache[cacheKey]?.let { return it }
            }
        }
        return withM3uSourceLock(source.id) {
            if (!forceRefresh) {
                synchronized(lock) {
                    m3uCatalogCache[cacheKey]?.let { return@withM3uSourceLock it }
                }
            }
            val generation = cacheGeneration(source.id)
            val redactionCtx = StreamUrlResolver.buildRedactionContext(source.id, secrets)
            val allowPrivateLan = StreamUrlResolver.isSourceConfiguredOnPrivateLan(SourceType.M3U_PLAYLIST, secrets)
            val lanOrigin = if (allowPrivateLan) XtreamClient.lanPinForUrl(playlistUrl) else null
            val parsedRaw = if (LocalPlaylistReference.isLocal(playlistUrl)) {
                val opener = localSourceOpenerInternal
                    ?: throw IOException("Local M3U playlist access is unavailable on this device")
                val stream = opener(playlistUrl)
                    ?: throw IOException("Could not open local M3U playlist")
                stream.use {
                    M3uStreamParser.parseVodOnDemand(
                        it,
                        redactionCtx,
                        allowPrivateLan = allowPrivateLan,
                        lanOrigin = lanOrigin,
                    )
                }
            } else {
                val headers = StreamUrlResolver.safeCustomHeadersForUrl(playlistUrl, secrets)
                httpClient.openStreamBufferedAsync(
                    url = playlistUrl,
                    userAgent = userAgent,
                    headers = headers,
                    longCatalogImport = true,
                    allowPrivateLan = allowPrivateLan,
                ).use { resp ->
                    M3uStreamParser.parseVodOnDemand(
                        resp.source,
                        redactionCtx,
                        allowPrivateLan = allowPrivateLan,
                        lanOrigin = lanOrigin,
                    )
                }
            }
            val parsed = sealM3uVodCatalog(parsedRaw, secrets.streamStorageKey.trim())
            synchronized(lock) {
                if (cacheGenerationLocked(source.id) != generation) return@synchronized
                if (forceRefresh || m3uCatalogCache.keys.any { it.sourceId == source.id && it != cacheKey }) {
                    val prefix = "${source.id}|"
                    categoriesCache.keys.removeAll { it.startsWith(prefix) }
                    itemsCache.keys.removeAll { it.startsWith(prefix) }
                    detailCache.keys.removeAll { it.startsWith(prefix) }
                    if (forceRefresh) m3uCatalogCache.keys.removeAll { it.sourceId == source.id && it != cacheKey }
                }
                m3uCatalogCache[cacheKey] = parsed
            }
            parsed
        }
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

    companion object {
        fun effectiveUserAgent(source: PlaylistSourceEntity, globalDefault: String): String =
            StreamUrlResolver.sanitizeHeaderValue(source.userAgent.ifBlank { globalDefault })
                .ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }

        private const val MAX_CATEGORY_CACHE_ENTRIES = 16
        private const val MAX_ITEMS_CACHE_ENTRIES = 4
        private const val MAX_DETAIL_CACHE_ENTRIES = 64
        private const val MAX_M3U_CATALOG_CACHE_ENTRIES = 3
        private val HEX_CHARS = "0123456789abcdef".toCharArray()

        private fun sha256Hex(raw: String): String {
            val digest = PlatformCrypto.sha256(raw.encodeToByteArray())
            return buildString(digest.size * 2) {
                for (b in digest) {
                    val v = b.toInt() and 0xFF
                    append(HEX_CHARS[v ushr 4])
                    append(HEX_CHARS[v and 0x0F])
                }
            }
        }

        private fun sealM3uVodCatalog(catalog: M3uVodCatalog, storageKey: String): M3uVodCatalog {
            if (storageKey.isEmpty()) return catalog
            val cipher = StreamFieldCipher(storageKey)
            fun sealRef(ref: String): String {
                val trimmed = ref.trim()
                if (trimmed.isEmpty() || StreamFieldCipher.isSealed(trimmed)) return trimmed
                return cipher.seal(trimmed)
            }
            val sealedMovies = catalog.moviesByCategory.mapValues { (_, items) ->
                items.map { item ->
                    val nextRef = sealRef(item.streamRef)
                    if (nextRef == item.streamRef) item else item.copy(streamRef = nextRef)
                }
            }
            val sealedEpisodes = catalog.seriesEpisodesById.mapValues { (_, seasons) ->
                seasons.mapValues { (_, eps) ->
                    eps.map { ep ->
                        val nextRef = sealRef(ep.streamRef)
                        if (nextRef == ep.streamRef) ep else ep.copy(streamRef = nextRef)
                    }
                }
            }
            return catalog.copy(
                moviesByCategory = sealedMovies,
                seriesEpisodesById = sealedEpisodes,
            )
        }

        private fun putHeadersCaseInsensitive(
            target: LinkedHashMap<String, String>,
            incoming: Map<String, String>,
        ) {
            for ((k, v) in incoming) {
                target.keys.removeAll { it.equals(k, ignoreCase = true) }
                target[k] = v
            }
        }

        fun withLocalSourceOpener(
            httpClient: IptvHttpClient = IptvHttpClient(),
            localSourceOpener: ((String) -> BufferedSource?)? = null,
        ): IptvVodRepository = IptvVodRepository(httpClient = httpClient).apply {
            localSourceOpenerInternal = localSourceOpener
        }
    }
}
