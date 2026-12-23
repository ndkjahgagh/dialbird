package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.CatchupTemplateEngine
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.mapping.MappedChannelCandidate
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.mapping.SportsReplayFilter
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.data.net.urlEncodeFormUtf8
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodCategory
import com.dialbird.app.vod.VodCategoryPageResult
import com.dialbird.app.vod.VodDetailInfo
import com.dialbird.app.vod.VodEpisodeItem
import com.dialbird.app.vod.VodKind
import kotlinx.coroutines.CancellationException
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import okio.BufferedSource
import okio.IOException
import okio.buffer
import okio.use
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
expect open class XtreamClientBase()

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
expect open class XtreamClientCompanionBase()

data class XtreamAccountInfo(
    val active: Boolean = true,
    val maxConnections: Int = 1,
    val expiryEpochSec: Long? = null,
    val serverTimezone: String = "",
    val allowedOutputFormats: List<String> = emptyList(),
)

data class XtreamFetchResult(
    val accountInfo: XtreamAccountInfo,
    val liveCandidates: List<MappedChannelCandidate>,
    val sportsReplays: List<SportsReplayEntity>,
)

data class XtreamStreamingStats(
    val accountInfo: XtreamAccountInfo,
    val liveParsedCount: Int,
    val sportsReplays: List<SportsReplayEntity>,
    val replayRefreshFailed: Boolean = false,
)

/** A provider rejected a category request or returned an empty or unscoped response. */
internal class UnsupportedLiveCategory : IOException("Xtream live category unavailable")

class XtreamClient(
    internal val httpClient: IptvHttpClient,
) : XtreamClientBase() {
    /** Account metadata only. Uses the same endpoint, encoding and network policy as catalog sync. */
    suspend fun checkAccount(secrets: SourceSecrets, userAgent: String): XtreamAccountInfo {
        val base = StreamUrlResolver.resolveXtreamApiUrlAtDnsIndex(secrets, 0)
        return readAccount(
            "$base?${authQuery(secrets)}",
            userAgent.ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT },
            StreamUrlResolver.isSourceConfiguredOnPrivateLan(SourceType.XTREAM, secrets),
        )
    }

    private fun authQuery(secrets: SourceSecrets): String {
        val user = urlEncodeFormUtf8(secrets.xtreamUsername)
        val password = urlEncodeFormUtf8(secrets.xtreamPassword)
        return "username=$user&password=$password"
    }

    private suspend fun readAccount(url: String, userAgent: String, allowLan: Boolean): XtreamAccountInfo =
        httpClient.openStreamBufferedAsync(
            url = url,
            userAgent = userAgent,
            allowPrivateLan = allowLan,
        ).use { parseAccountInfo(it.source) }

    suspend fun fetchXtreamSourceAsync(
        sourceId: String,
        secrets: SourceSecrets,
        userAgent: String,
        includeSportsReplayVod: Boolean,
        useBackupDns: Boolean = false,
    ): XtreamFetchResult {
        val candidates = ArrayList<MappedChannelCandidate>(512)
        val stats = fetchXtreamSourceStreamingAsync(
            sourceId = sourceId,
            secrets = secrets,
            userAgent = userAgent,
            includeSportsReplayVod = includeSportsReplayVod,
            useBackupDns = useBackupDns,
        ) { cand -> candidates.add(cand) }
        return XtreamFetchResult(
            accountInfo = stats.accountInfo,
            liveCandidates = candidates,
            sportsReplays = stats.sportsReplays,
        )
    }

    suspend fun fetchXtreamSourceStreamingAsync(
        sourceId: String,
        secrets: SourceSecrets,
        userAgent: String,
        includeSportsReplayVod: Boolean,
        useBackupDns: Boolean = false,
        maxEntries: Int = M3uStreamParser.DEFAULT_MAX_ENTRIES,
        onAuthenticated: suspend (XtreamAccountInfo) -> Unit = {},
        onLiveCandidate: suspend (MappedChannelCandidate) -> Unit,
    ): XtreamStreamingStats = fetchXtreamSourceStreamingAtDnsIndexAsync(
        sourceId = sourceId,
        secrets = secrets,
        userAgent = userAgent,
        includeSportsReplayVod = includeSportsReplayVod,
        backupDnsIndex = if (useBackupDns) 1 else 0,
        maxEntries = maxEntries,
        onAuthenticated = onAuthenticated,
        onLiveCandidate = onLiveCandidate,
    )

    private suspend fun readLiveIndex(
        apiBase: String,
        authQs: String,
        userAgent: String,
        allowLan: Boolean,
        onAuthenticated: suspend (XtreamAccountInfo) -> Unit = {},
    ): Pair<XtreamAccountInfo, Map<String, String>> {
        val account = readAccount("$apiBase?$authQs", userAgent, allowLan)
        if (!account.active) throw IOException("Xtream account authentication failed, expired, or inactive")
        onAuthenticated(account)
        val categories = httpClient.openStreamBufferedAsync(
            url = "$apiBase?$authQs&action=get_live_categories",
            userAgent = userAgent,
            allowPrivateLan = allowLan,
        ).use { parseCategoriesMap(it.source) }
        return account to categories
    }

    internal suspend fun fetchLiveCategoryNames(
        secrets: SourceSecrets,
        userAgent: String,
        backupDnsIndex: Int,
    ): Collection<String> = readLiveIndex(
        StreamUrlResolver.resolveXtreamApiUrlAtDnsIndex(secrets, backupDnsIndex),
        authQuery(secrets),
        userAgent.ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT },
        StreamUrlResolver.isSourceConfiguredOnPrivateLan(SourceType.XTREAM, secrets),
    ).second.values

    suspend fun fetchXtreamSourceStreamingAtDnsIndexAsync(
        sourceId: String,
        secrets: SourceSecrets,
        userAgent: String,
        includeSportsReplayVod: Boolean,
        backupDnsIndex: Int = 0,
        maxEntries: Int = M3uStreamParser.DEFAULT_MAX_ENTRIES,
        allowedGroupKeys: Set<String> = emptySet(),
        onAuthenticated: suspend (XtreamAccountInfo) -> Unit = {},
        onLiveCandidate: suspend (MappedChannelCandidate) -> Unit,
    ): XtreamStreamingStats {
        val apiBase = StreamUrlResolver.resolveXtreamApiUrlAtDnsIndex(secrets, backupDnsIndex)
        val authQs = authQuery(secrets)
        val effectiveUa = userAgent.ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
        val allowLan = StreamUrlResolver.isSourceConfiguredOnPrivateLan(SourceType.XTREAM, secrets)
        val lanPin = if (allowLan) lanPinForUrl(apiBase) else null

        val (accountInfo, liveCats) = readLiveIndex(apiBase, authQs, effectiveUa, allowLan, onAuthenticated)
        val scopedIds = selectedCategoryIds(liveCats, allowedGroupKeys)

        val preferredExt = pickPreferredLiveExtension(accountInfo.allowedOutputFormats)
        val liveUrl = "$apiBase?$authQs&action=get_live_streams"
        suspend fun fetchLiveBatch(emit: suspend (MappedChannelCandidate, Boolean) -> Unit): Pair<Int, Int> {
            var total = 0
            var nonRadio = 0
            for (id in scopedIds.ifEmpty { listOf(null) }) {
                SyncRequests.checkActiveSuspend()
                val response = try {
                    httpClient.openStreamBufferedAsync(
                        url = if (id == null) liveUrl else "$liveUrl&category_id=${urlEncodeFormUtf8(id)}",
                        userAgent = effectiveUa,
                        longCatalogImport = true,
                        allowPrivateLan = allowLan,
                    )
                } catch (e: IOException) {
                    // Both HTTP transports report status as "HTTP <code>". Do not retry auth,
                    // rate limits, timeouts or failures from the parser or staging callback here.
                    if (id != null && e.message in UNSUPPORTED_CATEGORY_RESPONSES) throw UnsupportedLiveCategory()
                    throw e
                }
                val (count, tvCount) = response.use { resp ->
                    parseLiveItemsStreamingAsync(
                        source = resp.source,
                        categoriesById = liveCats,
                        maxEntries = maxEntries - total,
                        liveExtension = preferredExt,
                        lanOrigin = lanPin,
                        expectedCategory = id,
                        orderOffset = total,
                        onItem = emit,
                    )
                }
                total += count
                nonRadio += tvCount
            }
            return total to nonRadio
        }

        // Some Xtream edge caches transiently return only the radio_streams slice on a cold request
        // even when dozens of live TV categories exist. Buffer small radio-only prefixes (<= 500)
        // so normal TV responses still stream with near-zero RAM, and retry once before emitting.
        val radioBufferCap = 500
        var sawNonRadio = false
        val radioOnlyBuffer = ArrayList<MappedChannelCandidate>(64)
        var emittedCount = 0
        val (firstTotal, firstNonRadio) = fetchLiveBatch { cand, isRadio ->
            if (!sawNonRadio && isRadio && radioOnlyBuffer.size < radioBufferCap) {
                radioOnlyBuffer.add(cand)
            } else {
                if (!sawNonRadio) {
                    sawNonRadio = true
                    for (buffered in radioOnlyBuffer) {
                        emittedCount++
                        onLiveCandidate(buffered)
                    }
                    radioOnlyBuffer.clear()
                }
                emittedCount++
                onLiveCandidate(cand)
            }
        }
        val liveCount = if (scopedIds.isEmpty() && firstNonRadio == 0 && firstTotal > 0 && radioOnlyBuffer.isNotEmpty() && !sawNonRadio && liveCats.size >= 20) {
            kotlinx.coroutines.delay(300L)
            var retrySawNonRadio = false
            val retryRadioBuffer = ArrayList<MappedChannelCandidate>(64)
            var retryEmitted = 0
            // A failed confirmation must abort staging, even before any retry rows were
            // emitted. The first radio-only response may be a provider's incomplete TV catalog.
            val (retryTotal, retryTv) = fetchLiveBatch { cand, isRadio ->
                if (!retrySawNonRadio && isRadio && retryRadioBuffer.size < radioBufferCap) {
                    retryRadioBuffer.add(cand)
                } else {
                    if (!retrySawNonRadio) {
                        retrySawNonRadio = true
                        for (buffered in retryRadioBuffer) {
                            retryEmitted++
                            onLiveCandidate(buffered)
                        }
                        retryRadioBuffer.clear()
                    }
                    retryEmitted++
                    onLiveCandidate(cand)
                }
            }
            // Two different radio slices do not establish that either list is complete.
            // The first buffer is bounded, so compare stable stream references only when
            // the confirmation is also radio-only. A response with TV can recover normally.
            if (retryTv == 0 && (retryTotal != firstTotal ||
                    retryRadioBuffer.mapTo(hashSetOf()) { it.streamRef } != radioOnlyBuffer.mapTo(hashSetOf()) { it.streamRef })
            ) throw IOException("Xtream radio-only catalog could not be confirmed")
            for (buffered in retryRadioBuffer) {
                retryEmitted++
                onLiveCandidate(buffered)
            }
            retryEmitted
        } else {
            if (radioOnlyBuffer.isNotEmpty()) {
                for (buffered in radioOnlyBuffer) {
                    emittedCount++
                    onLiveCandidate(buffered)
                }
                radioOnlyBuffer.clear()
            }
            emittedCount
        }

        var replayRefreshFailed = false
        val sportsReplays = if (includeSportsReplayVod) {
            try {
                fetchSportsReplayVodAsync(sourceId, apiBase, authQs, effectiveUa, allowLan, lanPin)
            } catch (e: Exception) {
                SyncRequests.checkActiveSuspend()
                if (e is CancellationException) throw e
                replayRefreshFailed = true
                emptyList()
            }
        } else {
            emptyList()
        }

        return XtreamStreamingStats(
            accountInfo = accountInfo,
            liveParsedCount = liveCount,
            sportsReplays = sportsReplays,
            replayRefreshFailed = replayRefreshFailed,
        )
    }

    private suspend fun fetchSportsReplayVodAsync(
        sourceId: String,
        apiBase: String,
        authQs: String,
        userAgent: String,
        allowPrivateLan: Boolean,
        lanOrigin: LanArtworkOriginPolicy.Pin? = null,
    ): List<SportsReplayEntity> {
        val vodCats = httpClient.openStreamBufferedAsync(
            url = "$apiBase?$authQs&action=get_vod_categories",
            userAgent = userAgent,
            allowPrivateLan = allowPrivateLan,
        ).use { resp ->
            parseCategoriesMap(resp.source)
        }

        val replayCats = vodCats.filterValues { SportsReplayFilter.isSportsReplayCategory(it) }
        if (replayCats.isEmpty()) return emptyList()

        val out = ArrayList<SportsReplayEntity>()
        val seenIds = HashSet<String>()
        for ((catId, catName) in replayCats) {
            if (out.size >= MAX_TOTAL_REPLAY_VOD) break
            val url = "$apiBase?$authQs&action=get_vod_streams&category_id=${urlEncodeFormUtf8(catId)}"
            httpClient.openStreamBufferedAsync(
                url = url,
                userAgent = userAgent,
                longCatalogImport = true,
                allowPrivateLan = allowPrivateLan,
            ).use { resp ->
                parseReplayVodStreams(resp.source, sourceId, catName, out, seenIds, MAX_TOTAL_REPLAY_VOD, lanOrigin = lanOrigin)
            }
        }
        return out
    }

    /** Strictly on-demand VOD category listing — NEVER called during Live TV / EPG sync. */
    suspend fun fetchVodCategoriesAsync(
        secrets: SourceSecrets,
        userAgent: String,
        kind: VodKind,
        useBackupDns: Boolean = false,
    ): List<VodCategory> = fetchVodCategoriesAtDnsIndexAsync(
        secrets = secrets,
        userAgent = userAgent,
        kind = kind,
        backupDnsIndex = if (useBackupDns) 1 else 0,
    )

    /** Strictly on-demand VOD category listing — NEVER called during Live TV / EPG sync. */
    suspend fun fetchVodCategoriesAtDnsIndexAsync(
        secrets: SourceSecrets,
        userAgent: String,
        kind: VodKind,
        backupDnsIndex: Int = 0,
    ): List<VodCategory> {
        val apiBase = StreamUrlResolver.resolveXtreamApiUrlAtDnsIndex(secrets, backupDnsIndex)
        val u = urlEncodeFormUtf8(secrets.xtreamUsername)
        val p = urlEncodeFormUtf8(secrets.xtreamPassword)
        val action = if (kind == VodKind.MOVIE) "get_vod_categories" else "get_series_categories"
        val effectiveUa = userAgent.ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
        val allowLan = StreamUrlResolver.isSourceConfiguredOnPrivateLan(SourceType.XTREAM, secrets)
        return httpClient.openStreamBufferedAsync(
            url = "$apiBase?username=$u&password=$p&action=$action",
            userAgent = effectiveUa,
            allowPrivateLan = allowLan,
        ).use { resp ->
            parseCategoriesMap(resp.source).map { (id, name) -> VodCategory(id = id, name = name, kind = kind) }
        }
    }

    /** Strictly on-demand per-category VOD / Series listing — NEVER called during Live TV / EPG sync. */
    suspend fun fetchVodItemsByCategoryAsync(
        sourceId: String,
        secrets: SourceSecrets,
        userAgent: String,
        kind: VodKind,
        categoryId: String,
        categoryName: String,
        maxItems: Int = DEFAULT_MAX_VOD_PER_CATEGORY,
        useBackupDns: Boolean = false,
    ): VodCategoryPageResult = fetchVodItemsByCategoryAtDnsIndexAsync(
        sourceId = sourceId,
        secrets = secrets,
        userAgent = userAgent,
        kind = kind,
        categoryId = categoryId,
        categoryName = categoryName,
        maxItems = maxItems,
        backupDnsIndex = if (useBackupDns) 1 else 0,
    )

    /** Strictly on-demand per-category VOD / Series listing — NEVER called during Live TV / EPG sync. */
    suspend fun fetchVodItemsByCategoryAtDnsIndexAsync(
        sourceId: String,
        secrets: SourceSecrets,
        userAgent: String,
        kind: VodKind,
        categoryId: String,
        categoryName: String,
        maxItems: Int = DEFAULT_MAX_VOD_PER_CATEGORY,
        backupDnsIndex: Int = 0,
        wantedId: String? = null,
    ): VodCategoryPageResult {
        val apiBase = StreamUrlResolver.resolveXtreamApiUrlAtDnsIndex(secrets, backupDnsIndex)
        val u = urlEncodeFormUtf8(secrets.xtreamUsername)
        val p = urlEncodeFormUtf8(secrets.xtreamPassword)
        val action = if (kind == VodKind.MOVIE) "get_vod_streams" else "get_series"
        val catParam = if (categoryId.isNotBlank() && categoryId != "*") "&category_id=${urlEncodeFormUtf8(categoryId)}" else ""
        val effectiveUa = userAgent.ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
        val allowLan = StreamUrlResolver.isSourceConfiguredOnPrivateLan(SourceType.XTREAM, secrets)
        val lanPin = if (allowLan) lanPinForUrl(apiBase) else null
        return httpClient.openStreamBufferedAsync(
            url = "$apiBase?username=$u&password=$p&action=$action$catParam",
            userAgent = effectiveUa,
            allowPrivateLan = allowLan,
        ).use { resp ->
            if (kind == VodKind.MOVIE) {
                parseVodStreams(resp.source, sourceId, categoryId, categoryName, maxItems, lanOrigin = lanPin, wantedId = wantedId)
            } else {
                parseSeriesList(resp.source, sourceId, categoryId, categoryName, maxItems, lanOrigin = lanPin, wantedId = wantedId)
            }
        }
    }

    /** Strictly on-demand movie metadata fetch. */
    suspend fun fetchMovieInfoAsync(
        item: VodCatalogItem,
        secrets: SourceSecrets,
        userAgent: String,
        useBackupDns: Boolean = false,
    ): VodDetailInfo = fetchMovieInfoAtDnsIndexAsync(
        item = item,
        secrets = secrets,
        userAgent = userAgent,
        backupDnsIndex = if (useBackupDns) 1 else 0,
    )

    /** Strictly on-demand movie metadata fetch. */
    suspend fun fetchMovieInfoAtDnsIndexAsync(
        item: VodCatalogItem,
        secrets: SourceSecrets,
        userAgent: String,
        backupDnsIndex: Int = 0,
    ): VodDetailInfo {
        val vodId = item.providerItemId.ifBlank { return VodDetailInfo(item = item) }
        val apiBase = StreamUrlResolver.resolveXtreamApiUrlAtDnsIndex(secrets, backupDnsIndex)
        val u = urlEncodeFormUtf8(secrets.xtreamUsername)
        val p = urlEncodeFormUtf8(secrets.xtreamPassword)
        val effectiveUa = userAgent.ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
        val allowLan = StreamUrlResolver.isSourceConfiguredOnPrivateLan(SourceType.XTREAM, secrets)
        val lanPin = if (allowLan) lanPinForUrl(apiBase) else null
        return httpClient.openStreamBufferedAsync(
            url = "$apiBase?username=$u&password=$p&action=get_vod_info&vod_id=${urlEncodeFormUtf8(vodId)}",
            userAgent = effectiveUa,
            allowPrivateLan = allowLan,
        ).use { resp ->
            parseMovieInfo(resp.source, item, lanOrigin = lanPin)
        }
    }

    /** Strictly on-demand series seasons & episodes fetch. */
    suspend fun fetchSeriesInfoAsync(
        item: VodCatalogItem,
        secrets: SourceSecrets,
        userAgent: String,
        useBackupDns: Boolean = false,
    ): VodDetailInfo = fetchSeriesInfoAtDnsIndexAsync(
        item = item,
        secrets = secrets,
        userAgent = userAgent,
        backupDnsIndex = if (useBackupDns) 1 else 0,
    )

    /** Strictly on-demand series seasons & episodes fetch. */
    suspend fun fetchSeriesInfoAtDnsIndexAsync(
        item: VodCatalogItem,
        secrets: SourceSecrets,
        userAgent: String,
        backupDnsIndex: Int = 0,
    ): VodDetailInfo {
        val seriesId = item.providerItemId.ifBlank { return VodDetailInfo(item = item) }
        val apiBase = StreamUrlResolver.resolveXtreamApiUrlAtDnsIndex(secrets, backupDnsIndex)
        val u = urlEncodeFormUtf8(secrets.xtreamUsername)
        val p = urlEncodeFormUtf8(secrets.xtreamPassword)
        val effectiveUa = userAgent.ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
        val allowLan = StreamUrlResolver.isSourceConfiguredOnPrivateLan(SourceType.XTREAM, secrets)
        val lanPin = if (allowLan) lanPinForUrl(apiBase) else null
        return httpClient.openStreamBufferedAsync(
            url = "$apiBase?username=$u&password=$p&action=get_series_info&series_id=${urlEncodeFormUtf8(seriesId)}",
            userAgent = effectiveUa,
            allowPrivateLan = allowLan,
        ).use { resp ->
            parseSeriesInfo(resp.source, item, lanOrigin = lanPin)
        }
    }

    /** Lazy single-channel short EPG fallback when bulk XMLTV has no programs for an Xtream stream. */
    suspend fun fetchShortEpgAsync(
        sourceId: String,
        secrets: SourceSecrets,
        streamId: String,
        userAgent: String,
        limit: Int = 8,
        useBackupDns: Boolean = false,
        serverTimezone: String = "",
    ): List<EpgProgramEntity> = fetchShortEpgAtDnsIndexAsync(
        sourceId = sourceId,
        secrets = secrets,
        streamId = streamId,
        userAgent = userAgent,
        limit = limit,
        backupDnsIndex = if (useBackupDns) 1 else 0,
        serverTimezone = serverTimezone,
    )

    /** Lazy single-channel short EPG fallback when bulk XMLTV has no programs for an Xtream stream. */
    suspend fun fetchShortEpgAtDnsIndexAsync(
        sourceId: String,
        secrets: SourceSecrets,
        streamId: String,
        userAgent: String,
        limit: Int = 8,
        backupDnsIndex: Int = 0,
        serverTimezone: String = "",
    ): List<EpgProgramEntity> {
        val cleanId = streamId.trim()
        if (cleanId.isEmpty()) return emptyList()
        val apiBase = StreamUrlResolver.resolveXtreamApiUrlAtDnsIndex(secrets, backupDnsIndex)
        val u = urlEncodeFormUtf8(secrets.xtreamUsername)
        val p = urlEncodeFormUtf8(secrets.xtreamPassword)
        val idEnc = urlEncodeFormUtf8(cleanId)
        val effectiveUa = userAgent.ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
        val allowLan = StreamUrlResolver.isSourceConfiguredOnPrivateLan(SourceType.XTREAM, secrets)
        return httpClient.openStreamBufferedAsync(
            url = "$apiBase?username=$u&password=$p&action=get_short_epg&stream_id=$idEnc&limit=${limit.coerceIn(1, 20)}",
            userAgent = effectiveUa,
            allowPrivateLan = allowLan,
        ).use { resp ->
            parseShortEpg(resp.source, sourceId, fallbackTvgIdLower = "xtream:$cleanId", serverTimezone = serverTimezone)
        }
    }

    suspend fun fetchShortEpgWithFailoverAsync(
        sourceId: String,
        secrets: SourceSecrets,
        streamId: String,
        userAgent: String,
        limit: Int = 8,
        preferredDnsIndex: Int = 0,
        serverTimezone: String = "",
    ): List<EpgProgramEntity> {
        val candidates = StreamUrlResolver.resolveXtreamBaseCandidates(secrets)
        val totalCount = maxOf(1, candidates.size)
        val startIdx = preferredDnsIndex.coerceIn(0, totalCount - 1)
        val order = (startIdx until totalCount) + (0 until startIdx)
        var lastError: Exception? = null
        var receivedEmptySchedule = false
        for (dnsIdx in order) {
            try {
                val programs = fetchShortEpgAtDnsIndexAsync(
                    sourceId = sourceId,
                    secrets = secrets,
                    streamId = streamId,
                    userAgent = userAgent,
                    limit = limit,
                    backupDnsIndex = dnsIdx,
                    serverTimezone = serverTimezone,
                )
                if (programs.isNotEmpty()) return programs
                receivedEmptySchedule = true
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (e: Exception) {
                lastError = e
            }
        }
        if (!receivedEmptySchedule) lastError?.let { throw it }
        return emptyList()
    }

    companion object : XtreamClientCompanionBase() {
        const val DEFAULT_MAX_VOD_PER_CATEGORY = 2_500
        private const val MAX_JSON_SMALL_BYTES = 16L * 1024L * 1024L
        private const val MAX_JSON_STREAM_BYTES = 128L * 1024L * 1024L
        private const val MAX_CATEGORIES = 10_000
        // Limit serial requests on throttled panels. Larger selections use one streaming
        // download with the same local group filter, before the provider has to reject us.
        private const val MAX_CATEGORY_REQUESTS = 4
        private val UNSUPPORTED_CATEGORY_RESPONSES = setOf("HTTP 400", "HTTP 404", "HTTP 405", "HTTP 422", "HTTP 501")
        private val CATEGORY_REJECTION = Regex(
            """(?:(?:unsupported|unknown|invalid|unrecognized) category[_ ]id|category[_ ]id (?:is )?(?:unsupported|not supported|not implemented|invalid|unknown|unrecognized))[.!]?""",
            RegexOption.IGNORE_CASE,
        )
        private val RATE_LIMIT_MESSAGE = Regex(
            """(?:HTTP 429|too many requests|rate limit(?: exceeded| reached)?)[.!]?""",
            RegexOption.IGNORE_CASE,
        )

        internal fun selectedCategoryIds(categories: Map<String, String>, keys: Set<String>): List<String> {
            if (keys.isEmpty() || keys.size > MAX_CATEGORY_REQUESTS || keys.any(SourceGroupFilter::isUngrouped)) {
                return emptyList()
            }
            val ids = mutableListOf<String>()
            val matched = mutableSetOf<String>()
            for ((id, name) in categories) {
                val key = SourceGroupFilter.normalizeKey(providerGroupLabel(name))
                if (key !in keys) continue
                // A provider may give several distinct categories the same display name.
                if (ids.size == MAX_CATEGORY_REQUESTS || id == "0") return emptyList()
                ids.add(id)
                matched.add(key)
            }
            return if (matched == keys && ids.size < categories.size) ids else emptyList()
        }
        private const val MAX_TOTAL_REPLAY_VOD = M3uStreamParser.MAX_REPLAYS
        private val SAFE_EXT_RE = Regex("""^[a-z0-9]{1,8}$""")
        private val SAFE_EPISODE_ID_RE = Regex("""^[A-Za-z0-9_-]{1,64}$""")
        private val ISO_TIMESTAMP_RE = Regex("""^(\d{4})-(\d{2})-(\d{2})[T\s](\d{2}):(\d{2})(?::(\d{2}))?(?:\.\d+)?(?:\s*(Z|[+-]\d{2}:?\d{2}))?$""", RegexOption.IGNORE_CASE)

        internal fun lanPinForUrl(rawUrl: String): LanArtworkOriginPolicy.Pin? {
            val parsed = rawUrl.trim().toParsedHttpUrlOrNull() ?: return null
            if (!StreamUrlResolver.isSafeHostString(parsed.host) || !StreamUrlResolver.isPrivateLanHostString(parsed.host)) {
                return null
            }
            return LanArtworkOriginPolicy.pinOf(parsed.host, parsed.port)
        }

        private inline fun forEachArrayOrObjectItemWhile(
            reader: PureJsonReader,
            allowEmptyObject: Boolean = false,
            handleObjectEntry: (String) -> Boolean = { false },
            onItem: () -> Boolean,
        ): Boolean = when (reader.peek()) {
            PureJsonToken.BEGIN_ARRAY -> {
                reader.beginArray()
                var keepReading = true
                while (keepReading && reader.hasNext()) {
                    keepReading = onItem()
                }
                if (keepReading) reader.endArray()
                true
            }
            PureJsonToken.BEGIN_OBJECT -> {
                reader.beginObject()
                var sawObjectEntry = false
                var keepReading = true
                while (keepReading && reader.hasNext()) {
                    if (handleObjectEntry(reader.nextName())) continue
                    if (reader.peek() == PureJsonToken.BEGIN_OBJECT) sawObjectEntry = true
                    keepReading = onItem()
                }
                if (keepReading) reader.endObject()
                allowEmptyObject || sawObjectEntry
            }
            else -> false
        }

        private inline fun forEachArrayOrObjectItem(
            reader: PureJsonReader,
            allowEmptyObject: Boolean = false,
            handleObjectEntry: (String) -> Boolean = { false },
            onItem: () -> Unit,
        ): Boolean = forEachArrayOrObjectItemWhile(reader, allowEmptyObject, handleObjectEntry) {
            onItem()
            true
        }

        /** Timestamps without a zone suffix are wall-clock times in the panel's own zone. */
        private fun parseIsoTimestampEpochSec(raw: String, serverZone: TimeZone): Long? {
            val clean = raw.trim()
            if (clean.isEmpty()) return null
            val m = ISO_TIMESTAMP_RE.matchEntire(clean) ?: return null
            val sec = m.groupValues[6].ifEmpty { "00" }
            val tz = m.groupValues[7]
            if (tz.isEmpty()) {
                return runCatching {
                    LocalDateTime(
                        m.groupValues[1].toInt(),
                        m.groupValues[2].toInt(),
                        m.groupValues[3].toInt(),
                        m.groupValues[4].toInt(),
                        m.groupValues[5].toInt(),
                        sec.toInt(),
                    ).toInstant(serverZone).epochSeconds
                }.getOrNull()
            }
            val compact = "${m.groupValues[1]}${m.groupValues[2]}${m.groupValues[3]}${m.groupValues[4]}${m.groupValues[5]}$sec $tz"
            return XmltvStreamParser.parseXmltvTimestampOrNull(compact)
        }

        fun pickPreferredLiveExtension(allowedFormats: List<String>): String {
            if (allowedFormats.isEmpty()) return "ts"
            val norm = allowedFormats.map { it.trim().lowercase() }
            return when {
                "ts" in norm || "mpegts" in norm -> "ts"
                "m3u8" in norm || "hls" in norm -> "m3u8"
                else -> "ts"
            }
        }

        fun parseAccountInfo(source: BufferedSource): XtreamAccountInfo {
            var hasUserInfo = false
            var auth = 0
            var status = "Active"
            var maxConn = 1
            var expEpoch: Long? = null
            var serverTz = ""
            val allowedFormats = ArrayList<String>(4)

            val bounded = BoundedBufferedSource(source, MAX_JSON_SMALL_BYTES).buffer()
            PureJsonReader(bounded, lenient = true).use { reader ->
                if (reader.peek() != PureJsonToken.BEGIN_OBJECT) {
                    return XtreamAccountInfo(active = false)
                }
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "user_info" -> {
                            if (reader.peek() == PureJsonToken.BEGIN_OBJECT) {
                                hasUserInfo = true
                                reader.beginObject()
                                while (reader.hasNext()) {
                                    when (reader.nextName()) {
                                        "auth" -> auth = readFlexibleInt(reader, 0)
                                        "status" -> status = readFlexibleString(reader, "")
                                        "max_connections" -> maxConn = readFlexibleInt(reader, 1).coerceIn(1, 32)
                                        "exp_date" -> {
                                            val rawExp = readFlexibleString(reader, "")
                                            expEpoch = rawExp.toLongOrNull()?.takeIf { it > 0L }
                                        }
                                        "allowed_output_formats" -> {
                                            if (reader.peek() == PureJsonToken.BEGIN_ARRAY) {
                                                reader.beginArray()
                                                while (reader.hasNext()) {
                                                    val fmt = readFlexibleString(reader, "").trim().lowercase()
                                                    if (SAFE_EXT_RE.matches(fmt) && fmt !in allowedFormats) {
                                                        allowedFormats.add(fmt)
                                                    }
                                                }
                                                reader.endArray()
                                            } else {
                                                reader.skipValue()
                                            }
                                        }
                                        else -> reader.skipValue()
                                    }
                                }
                                reader.endObject()
                            } else {
                                reader.skipValue()
                            }
                        }
                        "server_info" -> {
                            if (reader.peek() == PureJsonToken.BEGIN_OBJECT) {
                                reader.beginObject()
                                while (reader.hasNext()) {
                                    when (reader.nextName()) {
                                        "timezone" -> serverTz = readFlexibleString(reader, "").trim()
                                        else -> reader.skipValue()
                                    }
                                }
                                reader.endObject()
                            } else {
                                reader.skipValue()
                            }
                        }
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
            }
            val lowStatus = status.trim().lowercase()
            val isActive = hasUserInfo && auth != 0 && lowStatus !in setOf("disabled", "banned", "expired", "inactive")
            return XtreamAccountInfo(
                active = isActive,
                maxConnections = maxConn.coerceAtLeast(1),
                expiryEpochSec = expEpoch,
                serverTimezone = serverTz,
                allowedOutputFormats = allowedFormats,
            )
        }

        fun parseShortEpg(
            source: BufferedSource,
            sourceId: String,
            fallbackTvgIdLower: String,
            serverTimezone: String = "",
        ): List<EpgProgramEntity> {
            val out = ArrayList<EpgProgramEntity>(8)
            val serverZone = CatchupTemplateEngine.resolveCatchupServerTimeZone(serverTimezone)
            val bounded = BoundedBufferedSource(source, MAX_JSON_SMALL_BYTES).buffer()
            PureJsonReader(bounded, lenient = true).use { reader ->
                if (reader.peek() != PureJsonToken.BEGIN_OBJECT) return emptyList()
                reader.beginObject()
                while (reader.hasNext()) {
                    if (reader.nextName() == "epg_listings" &&
                        (reader.peek() == PureJsonToken.BEGIN_ARRAY || reader.peek() == PureJsonToken.BEGIN_OBJECT)
                    ) {
                        forEachArrayOrObjectItem(reader, allowEmptyObject = true) {
                            if (out.size >= 24 || reader.peek() != PureJsonToken.BEGIN_OBJECT) {
                                reader.skipValue()
                                return@forEachArrayOrObjectItem
                            }
                            var rawTitle = ""
                            var rawDesc = ""
                            var startTs = 0L
                            var stopTs = 0L
                            var rawStartIso = ""
                            var rawEndIso = ""
                            var chId = ""
                            reader.beginObject()
                            while (reader.hasNext()) {
                                when (reader.nextName()) {
                                    "title" -> rawTitle = readFlexibleString(reader, "")
                                    "description" -> rawDesc = readFlexibleString(reader, "")
                                    "start_timestamp" -> startTs = readFlexibleString(reader, "").toLongOrNull() ?: 0L
                                    "stop_timestamp" -> stopTs = readFlexibleString(reader, "").toLongOrNull() ?: 0L
                                    "start" -> rawStartIso = readFlexibleString(reader, "")
                                    "end", "stop" -> if (rawEndIso.isEmpty()) rawEndIso = readFlexibleString(reader, "") else reader.skipValue()
                                    "channel_id" -> chId = readFlexibleString(reader, "").trim().lowercase()
                                    else -> reader.skipValue()
                                }
                            }
                            reader.endObject()
                            if (startTs <= 0L && rawStartIso.isNotBlank()) {
                                startTs = parseIsoTimestampEpochSec(rawStartIso, serverZone) ?: 0L
                            }
                            if (stopTs <= 0L && rawEndIso.isNotBlank()) {
                                stopTs = parseIsoTimestampEpochSec(rawEndIso, serverZone) ?: 0L
                            }
                            val decodedTitle = decodeXtreamBase64OrPlain(rawTitle)
                            val title = SmartChannelMapper.sanitizeMetadataField(decodedTitle)
                            if (title.isEmpty() || startTs <= 0L || stopTs <= startTs) return@forEachArrayOrObjectItem
                            val desc = SmartChannelMapper.sanitizeMetadataField(decodeXtreamBase64OrPlain(rawDesc)).take(1200)
                            val tvg = chId.ifBlank { fallbackTvgIdLower }
                            out.add(
                                EpgProgramEntity(
                                    sourceId = sourceId,
                                    tvgIdLower = tvg,
                                    startEpochSec = startTs,
                                    endEpochSec = stopTs,
                                    title = title,
                                    description = desc,
                                    normBlob = SmartChannelMapper.normalizeSearchBlob("$title $desc"),
                                    isSpecificMatchup = IngestRegexes.MATCHUP_HINT_RE.containsMatchIn(title),
                                ),
                            )
                        }
                    } else {
                        reader.skipValue()
                    }
                }
                reader.endObject()
            }
            return out
        }

        @OptIn(ExperimentalEncodingApi::class)
        internal fun decodeXtreamBase64OrPlain(raw: String): String {
            val clean = raw.trim()
            if (clean.isEmpty()) return ""
            // Xtream get_short_epg normally base64-encodes title & description.
            // Require canonical base64 round-trip and guard short unpadded plain titles (e.g. "M3U8", "M2M2")
            // from being garbled into ASCII symbol/digit gibberish.
            if (clean.length >= 4 && clean.length % 4 == 0 && !clean.contains(' ') &&
                clean.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '+' || it == '/' || it == '=' }
            ) {
                val hasPadding = clean.endsWith('=')
                runCatching {
                    val bytes = Base64.Default.decode(clean)
                    if (Base64.Default.encode(bytes) != clean) return@runCatching
                    val decoded = bytes.decodeToString().trim()
                    if (decoded.isEmpty()) return@runCatching
                    val validChars = decoded.none {
                        it == '\uFFFD' ||
                            (it.code < 0x20 && it != '\n' && it != '\r' && it != '\t') ||
                            it.code in 0x7F..0x9F
                    }
                    if (!validChars) return@runCatching
                    if (!hasPadding) {
                        val hasSuspiciousSymbol = decoded.any { it in "<>^`{}|~\\" }
                        if (hasSuspiciousSymbol) return@runCatching
                        if (clean.length <= 8 && decoded.none(Char::isWhitespace)) {
                            // Unpadded 4-8 char base64 (3-6 bytes) with no spaces must decode to natural letters
                            // so short plain tokens like "M3U8" -> "3u<" or "M2M2" -> "3c6" are left intact.
                            if (!decoded.all(Char::isLetter)) return@runCatching
                        }
                    }
                    return decoded
                }
            }
            return clean
        }

        fun parseCategoriesMap(source: BufferedSource): Map<String, String> {
            val map = LinkedHashMap<String, String>()
            val bounded = BoundedBufferedSource(source, MAX_JSON_SMALL_BYTES).buffer()
            PureJsonReader(bounded, lenient = true).use { reader ->
                val ok = forEachArrayOrObjectItem(reader, handleObjectEntry = { key ->
                    if (key == "error" || key == "user_info") throw IOException("Invalid Xtream categories response")
                    false
                }) {
                    if (map.size >= MAX_CATEGORIES) throw IOException("Xtream category limit exceeded")
                    if (reader.peek() != PureJsonToken.BEGIN_OBJECT) {
                        reader.skipValue()
                        return@forEachArrayOrObjectItem
                    }
                    var catId = ""
                    var catName = ""
                    reader.beginObject()
                    while (reader.hasNext()) {
                        when (reader.nextName()) {
                            "category_id" -> catId = readFlexibleString(reader, "").trim()
                            "category_name" -> catName = IngestRegexes.CR_LF_RE.replace(readFlexibleString(reader, ""), " ").trim()
                            else -> reader.skipValue()
                        }
                    }
                    reader.endObject()
                    if (catId.isNotEmpty() && catName.isNotEmpty()) {
                        map[catId] = catName
                    }
                }
                if (!ok) throw IOException("Invalid Xtream category list")
            }
            return map
        }

        fun parseLiveStreams(
            source: BufferedSource,
            categoriesById: Map<String, String>,
            maxEntries: Int = M3uStreamParser.DEFAULT_MAX_ENTRIES,
            lanOrigin: LanArtworkOriginPolicy.Pin? = null,
        ): List<MappedChannelCandidate> {
            val out = ArrayList<MappedChannelCandidate>(512)
            parseLiveStreamsStreaming(source, categoriesById, maxEntries, lanOrigin = lanOrigin) { out.add(it) }
            return out
        }

        private data class ParsedLiveItem(
            val candidate: MappedChannelCandidate,
            val isRadio: Boolean,
            val categoryId: String,
        )

        private fun readNextLiveItem(
            reader: PureJsonReader,
            categoriesById: Map<String, String>,
            safeExt: String,
            orderIdx: Int,
            lanOrigin: LanArtworkOriginPolicy.Pin? = null,
        ): ParsedLiveItem? {
            if (reader.peek() != PureJsonToken.BEGIN_OBJECT) {
                reader.skipValue()
                return null
            }
            var streamId = ""
            var num: Int? = null
            var name = ""
            var catId = ""
            var icon = ""
            var epgId = ""
            var added = 0L
            var tvArchive = 0
            var tvArchiveDuration = 0
            var isAdult = false
            var streamType = ""

            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "stream_id" -> streamId = readProviderId(reader)
                    "num" -> num = readFlexibleInt(reader, -1).takeIf { it >= 1 }
                    "name" -> name = IngestRegexes.CR_LF_RE.replace(readFlexibleString(reader, ""), " ").trim()
                    "category_id" -> catId = readFlexibleString(reader, "").trim()
                    "stream_icon" -> icon = readFlexibleString(reader, "").trim()
                    "epg_channel_id" -> epgId = readFlexibleString(reader, "").trim()
                    "stream_type" -> streamType = readFlexibleString(reader, "").trim().lowercase()
                    "added" -> added = (readFlexibleString(reader, "").toLongOrNull() ?: 0L).coerceAtLeast(0L)
                    "tv_archive" -> tvArchive = readFlexibleInt(reader, 0)
                    "tv_archive_duration" -> tvArchiveDuration = readFlexibleInt(reader, 0)
                    "is_adult" -> isAdult = readFlexibleInt(reader, 0) > 0
                    else -> reader.skipValue()
                }
            }
            reader.endObject()

            if (streamId.isEmpty() || name.isEmpty()) return null

            val groupName = categoriesById[catId] ?: ""
            val safeIcon = StreamUrlResolver.sanitizeSourceScopedLogoUrl(icon, lanOrigin)
            val hasCatchup = tvArchive > 0
            val rawDays = tvArchiveDuration.coerceAtLeast(0)
            val normalizedDays = if (rawDays > 30) ((rawDays + 12) / 24).coerceIn(1, 30) else rawDays
            val isRadio = streamType == "radio_streams" || streamType == "radio"

            return ParsedLiveItem(
                candidate = MappedChannelCandidate(
                    streamRef = "xtream:live:${streamId}.$safeExt",
                    tvgId = epgId,
                    tvgName = name,
                    title = name,
                    rawGroup = groupName,
                    channelNumber = num,
                    logoUrl = safeIcon,
                    hasCatchup = hasCatchup,
                    catchupType = if (hasCatchup) "xc" else "",
                    catchupDays = normalizedDays,
                    addedEpochSec = added,
                    sortOrder = orderIdx,
                    isAdult = isAdult,
                ),
                isRadio = isRadio,
                categoryId = catId,
            )
        }

        private inline fun parseLiveItemsCore(
            source: BufferedSource,
            categoriesById: Map<String, String>,
            maxEntries: Int,
            liveExtension: String,
            lanOrigin: LanArtworkOriginPolicy.Pin?,
            expectedCategory: String? = null,
            orderOffset: Int = 0,
            emit: (MappedChannelCandidate, Boolean) -> Unit,
        ): Pair<Int, Int> {
            val safeExt = if (SAFE_EXT_RE.matches(liveExtension)) liveExtension else "ts"
            var orderIdx = 0
            var nonRadioCount = 0
            val bounded = BoundedBufferedSource(source, MAX_JSON_STREAM_BYTES).buffer()
            PureJsonReader(bounded, lenient = true).use { reader ->
                val isArray = reader.peek() == PureJsonToken.BEGIN_ARRAY
                var sawItem = false
                var sawOtherCategory = false
                val envelope = mutableMapOf<String, String>()
                var ambiguousEnvelope = false
                val ok = forEachArrayOrObjectItem(reader, handleObjectEntry = { key ->
                    if (key !in LIVE_ENVELOPE_FIELDS) false else {
                        val value = when (reader.peek()) {
                            PureJsonToken.STRING, PureJsonToken.NUMBER -> reader.nextStringTruncated(256).trim()
                            PureJsonToken.BOOLEAN -> reader.nextBoolean().toString()
                            else -> {
                                reader.skipValue()
                                ambiguousEnvelope = true
                                ""
                            }
                        }
                        val previous = envelope.put(key, value)
                        if (previous != null) ambiguousEnvelope = true
                        if (RATE_LIMIT_MESSAGE.matches(value) ||
                            ((key == "status" || key == "code") && value == "429")
                        ) throw IOException("HTTP 429")
                        true
                    }
                }) {
                    sawItem = true
                    if ((orderIdx and 0xFF) == 0) SyncRequests.checkActive()
                    if (orderIdx >= maxEntries) throw IOException("Live catalog exceeds $maxEntries channels")
                    val item = readNextLiveItem(reader, categoriesById, safeExt, orderOffset + orderIdx, lanOrigin)
                    if (item != null) {
                        orderIdx++
                        if (!item.isRadio) nonRadioCount++
                        if (expectedCategory != null && item.categoryId != expectedCategory) sawOtherCategory = true
                        if (!sawOtherCategory) emit(item.candidate, item.isRadio)
                    }
                }
                if (expectedCategory != null && reader.peek() != PureJsonToken.END_DOCUMENT) {
                    throw IOException("Xtream live category returned trailing data")
                }
                val failed = "error" in envelope || envelope["success"] == "false" ||
                    listOfNotNull(envelope["status"], envelope["code"]).any { (it.toIntOrNull() ?: 0) in 400..599 }
                if (expectedCategory != null && !sawItem && (isArray || isCategoryRejection(envelope, ambiguousEnvelope))) {
                    throw UnsupportedLiveCategory()
                }
                if (!ok || failed || (expectedCategory != null && orderIdx == 0)) {
                    throw IOException("Xtream get_live_streams did not return a valid live catalog")
                }
                if (sawOtherCategory) throw UnsupportedLiveCategory()
            }
            return orderIdx to nonRadioCount
        }

        private val LIVE_ENVELOPE_FIELDS = setOf("error", "message", "status", "code", "success")

        private fun isCategoryRejection(envelope: Map<String, String>, ambiguous: Boolean): Boolean {
            if (ambiguous || envelope["success"]?.let { it != "false" } == true) return false
            val descriptions = listOfNotNull(envelope["error"], envelope["message"])
            return descriptions.isNotEmpty() && descriptions.all(CATEGORY_REJECTION::matches) &&
                listOfNotNull(envelope["status"], envelope["code"]).all { "HTTP $it" in UNSUPPORTED_CATEGORY_RESPONSES }
        }

        internal suspend fun parseLiveItemsStreamingAsync(
            source: BufferedSource,
            categoriesById: Map<String, String>,
            maxEntries: Int = M3uStreamParser.DEFAULT_MAX_ENTRIES,
            liveExtension: String = "ts",
            lanOrigin: LanArtworkOriginPolicy.Pin? = null,
            expectedCategory: String? = null,
            orderOffset: Int = 0,
            onItem: suspend (MappedChannelCandidate, Boolean) -> Unit,
        ): Pair<Int, Int> = parseLiveItemsCore(source, categoriesById, maxEntries, liveExtension, lanOrigin, expectedCategory, orderOffset) { cand, isRadio ->
            onItem(cand, isRadio)
        }

        suspend fun parseLiveStreamsStreamingAsync(
            source: BufferedSource,
            categoriesById: Map<String, String>,
            maxEntries: Int = M3uStreamParser.DEFAULT_MAX_ENTRIES,
            liveExtension: String = "ts",
            lanOrigin: LanArtworkOriginPolicy.Pin? = null,
            onCandidate: suspend (MappedChannelCandidate) -> Unit,
        ): Int = parseLiveItemsCore(source, categoriesById, maxEntries, liveExtension, lanOrigin) { cand, _ ->
            onCandidate(cand)
        }.first

        fun parseLiveStreamsStreaming(
            source: BufferedSource,
            categoriesById: Map<String, String>,
            maxEntries: Int = M3uStreamParser.DEFAULT_MAX_ENTRIES,
            liveExtension: String = "ts",
            lanOrigin: LanArtworkOriginPolicy.Pin? = null,
            onCandidate: (MappedChannelCandidate) -> Unit,
        ): Int = parseLiveItemsCore(source, categoriesById, maxEntries, liveExtension, lanOrigin) { cand, _ ->
            onCandidate(cand)
        }.first

        fun parseReplayVodStreams(
            source: BufferedSource,
            sourceId: String,
            categoryName: String,
            out: MutableList<SportsReplayEntity>,
            seenIds: MutableSet<String>,
            maxItems: Int = MAX_TOTAL_REPLAY_VOD,
            lanOrigin: LanArtworkOriginPolicy.Pin? = null,
        ) {
            if (!SportsReplayFilter.isSportsReplayCategory(categoryName)) return
            val bounded = BoundedBufferedSource(source, MAX_JSON_STREAM_BYTES).buffer()
            PureJsonReader(bounded, lenient = true).use { reader ->
                val ok = forEachArrayOrObjectItem(reader) {
                    if (out.size >= maxItems || reader.peek() != PureJsonToken.BEGIN_OBJECT) {
                        reader.skipValue()
                        return@forEachArrayOrObjectItem
                    }
                    var vodId = ""
                    var episodic = false
                    var name = ""
                    var ext = "mp4"
                    var added = 0L
                    var icon = ""
                    var isAdult = false

                    reader.beginObject()
                    while (reader.hasNext()) {
                        when (reader.nextName()) {
                            "stream_id" -> vodId = readProviderId(reader)
                            "stream_type" -> {
                                if (readFlexibleString(reader, "").lowercase() in setOf("series", "episode", "tv_series")) {
                                    episodic = true
                                }
                            }
                            "series_id", "episode_id" -> {
                                if (readFlexibleInt(reader, 0) > 0) episodic = true
                            }
                            "name" -> name = IngestRegexes.CR_LF_RE.replace(readFlexibleString(reader, ""), " ").trim()
                            "container_extension" -> {
                                val candidate = readFlexibleString(reader, "mp4").trim().lowercase()
                                ext = if (SAFE_EXT_RE.matches(candidate)) candidate else "mp4"
                            }
                            "added" -> added = (readFlexibleString(reader, "").toLongOrNull() ?: 0L).coerceAtLeast(0L)
                            "stream_icon" -> icon = readFlexibleString(reader, "").trim()
                            "is_adult" -> isAdult = readFlexibleInt(reader, 0) > 0
                            else -> reader.skipValue()
                        }
                    }
                    reader.endObject()

                    if (isAdult || episodic || vodId.isEmpty() || !SportsReplayFilter.isReplayItem(categoryName, name)) return@forEachArrayOrObjectItem
                    val cleanTitle = SmartChannelMapper.sanitizeMetadataField(SmartChannelMapper.normalizeDisplayText(name))
                    val streamRef = "xtream:vod:${vodId}.$ext"
                    val replayId = makeReplayId(sourceId, streamRef)
                    if (!seenIds.add(replayId)) return@forEachArrayOrObjectItem
                    out.add(
                        SportsReplayEntity(
                            replayId = replayId,
                            sourceId = sourceId,
                            categoryName = categoryName,
                            title = cleanTitle,
                            streamRef = streamRef,
                            containerExt = ext,
                            addedEpochSec = added,
                            iconUrl = StreamUrlResolver.sanitizeSourceScopedLogoUrl(icon, lanOrigin),
                            normBlob = SmartChannelMapper.normalizeSearchBlob(cleanTitle),
                        ),
                    )
                }
                if (!ok) throw IOException("Invalid Xtream replay list")
            }
        }

        fun parseVodStreams(
            source: BufferedSource,
            sourceId: String,
            categoryId: String,
            categoryName: String,
            maxItems: Int = DEFAULT_MAX_VOD_PER_CATEGORY,
            lanOrigin: LanArtworkOriginPolicy.Pin? = null,
            wantedId: String? = null,
        ): VodCategoryPageResult {
            val out = ArrayList<VodCatalogItem>(minOf(maxItems, 256))
            val seenIds = HashSet<String>()
            var truncated = false
            val bounded = BoundedBufferedSource(source, MAX_JSON_STREAM_BYTES).buffer()
            PureJsonReader(bounded, lenient = true).use { reader ->
                val ok = forEachArrayOrObjectItemWhile(reader, handleObjectEntry = { key ->
                if (key.equals("error", ignoreCase = true)) throw IOException("Xtream catalog request failed")
                false
            }) {
                    if (out.size >= maxItems) {
                        truncated = true
                        return@forEachArrayOrObjectItemWhile false
                    }
                    if (reader.peek() != PureJsonToken.BEGIN_OBJECT) {
                        reader.skipValue()
                        return@forEachArrayOrObjectItemWhile true
                    }
                    var streamId = ""
                    var name = ""
                    var icon = ""
                    var rating = ""
                    var year = ""
                    var added = 0L
                    var ext = "mp4"
                    var itemCatId = categoryId
                    var isAdult = false

                    reader.beginObject()
                    while (reader.hasNext()) {
                        when (reader.nextName()) {
                            "stream_id" -> streamId = readProviderId(reader)
                            "name" -> name = IngestRegexes.CR_LF_RE.replace(readFlexibleString(reader, ""), " ").trim()
                            "stream_icon" -> icon = readFlexibleString(reader, "").trim()
                            "rating" -> {
                                val r = readFlexibleString(reader, "").trim()
                                if (r.isNotEmpty() && r != "0" && r != "0.0") rating = r
                            }
                            "rating_5based" -> {
                                val r = readFlexibleString(reader, "").trim()
                                if (rating.isEmpty() && r.isNotEmpty() && r != "0" && r != "0.0") rating = r
                            }
                            "year", "releaseDate", "release_date" -> {
                                val raw = readFlexibleString(reader, "").trim()
                                if (year.isEmpty()) year = IngestRegexes.YEAR_HINT_RE.find(raw)?.groupValues?.getOrNull(1).orEmpty()
                            }
                            "added" -> added = (readFlexibleString(reader, "").toLongOrNull() ?: 0L).coerceAtLeast(0L)
                            "container_extension" -> {
                                val candidate = readFlexibleString(reader, "mp4").trim().lowercase()
                                ext = if (SAFE_EXT_RE.matches(candidate)) candidate else "mp4"
                            }
                            "category_id" -> {
                                val c = readFlexibleString(reader, "").trim()
                                if (c.isNotEmpty()) itemCatId = c
                            }
                            "is_adult" -> isAdult = readFlexibleInt(reader, 0) > 0
                            else -> reader.skipValue()
                        }
                    }
                    reader.endObject()

                    if (streamId.isEmpty() || name.isEmpty()) return@forEachArrayOrObjectItemWhile true
                    val id = "xc_vod:$sourceId:$streamId"
                    if (wantedId != null && wantedId != id && wantedId != streamId) return@forEachArrayOrObjectItemWhile true
                    if (!seenIds.add(id)) return@forEachArrayOrObjectItemWhile true
                    val cleanTitle = SmartChannelMapper.sanitizeMetadataField(SmartChannelMapper.normalizeDisplayText(name))
                    val effectiveYear = year.ifEmpty { IngestRegexes.YEAR_HINT_RE.find(cleanTitle)?.groupValues?.getOrNull(1).orEmpty() }
                    out.add(
                        VodCatalogItem(
                            id = id,
                            sourceId = sourceId,
                            kind = VodKind.MOVIE,
                            title = cleanTitle,
                            categoryId = itemCatId,
                            categoryName = categoryName,
                            posterUrl = StreamUrlResolver.sanitizeSourceScopedLogoUrl(icon, lanOrigin),
                            rating = rating,
                            year = effectiveYear,
                            addedEpochSec = added,
                            streamRef = "xtream:vod:$streamId.$ext",
                            containerExt = ext,
                            providerItemId = streamId.toString(),
                            isAdult = isAdult,
                        ),
                    )
                    wantedId == null
                }
                if (!ok) throw IOException("Invalid Xtream on-demand catalog response")
            }
            return VodCategoryPageResult(items = out, hasMore = false, truncated = truncated)
        }

        fun parseSeriesList(
            source: BufferedSource,
            sourceId: String,
            categoryId: String,
            categoryName: String,
            maxItems: Int = DEFAULT_MAX_VOD_PER_CATEGORY,
            lanOrigin: LanArtworkOriginPolicy.Pin? = null,
            wantedId: String? = null,
        ): VodCategoryPageResult {
            val out = ArrayList<VodCatalogItem>(minOf(maxItems, 256))
            val seenIds = HashSet<String>()
            var truncated = false
            val bounded = BoundedBufferedSource(source, MAX_JSON_STREAM_BYTES).buffer()
            PureJsonReader(bounded, lenient = true).use { reader ->
                val ok = forEachArrayOrObjectItemWhile(reader, handleObjectEntry = { key ->
                if (key.equals("error", ignoreCase = true)) throw IOException("Xtream catalog request failed")
                false
            }) {
                    if (out.size >= maxItems) {
                        truncated = true
                        return@forEachArrayOrObjectItemWhile false
                    }
                    if (reader.peek() != PureJsonToken.BEGIN_OBJECT) {
                        reader.skipValue()
                        return@forEachArrayOrObjectItemWhile true
                    }
                    var seriesId = ""
                    var name = ""
                    var cover = ""
                    var rating = ""
                    var year = ""
                    var lastMod = 0L
                    var itemCatId = categoryId
                    var isAdult = false

                    reader.beginObject()
                    while (reader.hasNext()) {
                        when (reader.nextName()) {
                            "series_id" -> seriesId = readProviderId(reader)
                            "name" -> name = IngestRegexes.CR_LF_RE.replace(readFlexibleString(reader, ""), " ").trim()
                            "cover" -> cover = readFlexibleString(reader, "").trim()
                            "rating" -> {
                                val r = readFlexibleString(reader, "").trim()
                                if (r.isNotEmpty() && r != "0" && r != "0.0") rating = r
                            }
                            "rating_5based" -> {
                                val r = readFlexibleString(reader, "").trim()
                                if (rating.isEmpty() && r.isNotEmpty() && r != "0" && r != "0.0") rating = r
                            }
                            "releaseDate", "release_date", "year" -> {
                                val raw = readFlexibleString(reader, "").trim()
                                if (year.isEmpty()) year = IngestRegexes.YEAR_HINT_RE.find(raw)?.groupValues?.getOrNull(1).orEmpty()
                            }
                            "last_modified" -> lastMod = (readFlexibleString(reader, "").toLongOrNull() ?: 0L).coerceAtLeast(0L)
                            "category_id" -> {
                                val c = readFlexibleString(reader, "").trim()
                                if (c.isNotEmpty()) itemCatId = c
                            }
                            "is_adult" -> isAdult = readFlexibleInt(reader, 0) > 0
                            else -> reader.skipValue()
                        }
                    }
                    reader.endObject()

                    if (seriesId.isEmpty() || name.isEmpty()) return@forEachArrayOrObjectItemWhile true
                    val id = "xc_ser:$sourceId:$seriesId"
                    if (wantedId != null && wantedId != id && wantedId != seriesId) return@forEachArrayOrObjectItemWhile true
                    if (!seenIds.add(id)) return@forEachArrayOrObjectItemWhile true
                    val cleanTitle = SmartChannelMapper.sanitizeMetadataField(SmartChannelMapper.normalizeDisplayText(name))
                    val effectiveYear = year.ifEmpty { IngestRegexes.YEAR_HINT_RE.find(cleanTitle)?.groupValues?.getOrNull(1).orEmpty() }
                    out.add(
                        VodCatalogItem(
                            id = id,
                            sourceId = sourceId,
                            kind = VodKind.SERIES,
                            title = cleanTitle,
                            categoryId = itemCatId,
                            categoryName = categoryName,
                            posterUrl = StreamUrlResolver.sanitizeSourceScopedLogoUrl(cover, lanOrigin),
                            rating = rating,
                            year = effectiveYear,
                            addedEpochSec = lastMod,
                            streamRef = "",
                            containerExt = "mp4",
                            providerItemId = seriesId.toString(),
                            isAdult = isAdult,
                        ),
                    )
                    wantedId == null
                }
                if (!ok) throw IOException("Invalid Xtream on-demand catalog response")
            }
            return VodCategoryPageResult(items = out, hasMore = false, truncated = truncated)
        }

        private data class XtreamInfoFields(
            val plot: String = "",
            val genre: String = "",
            val director: String = "",
            val cast: String = "",
            val durationSec: Int = 0,
            val backdrop: String = "",
        )

        private fun readXtreamInfoObject(reader: PureJsonReader, readDuration: Boolean): XtreamInfoFields {
            if (reader.peek() != PureJsonToken.BEGIN_OBJECT) {
                reader.skipValue()
                return XtreamInfoFields()
            }
            var plot = ""
            var genre = ""
            var director = ""
            var cast = ""
            var durationSec = 0
            var backdrop = ""
            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "plot", "description" -> {
                        val p = SmartChannelMapper.sanitizeMetadataField(readFlexibleString(reader, "")).take(2000)
                        if (plot.isEmpty()) plot = p
                    }
                    "genre" -> genre = SmartChannelMapper.sanitizeMetadataField(readFlexibleString(reader, "")).take(200)
                    "director" -> director = SmartChannelMapper.sanitizeMetadataField(readFlexibleString(reader, "")).take(200)
                    "cast", "actors" -> {
                        val c = SmartChannelMapper.sanitizeMetadataField(readFlexibleString(reader, "")).take(400)
                        if (cast.isEmpty()) cast = c
                    }
                    "duration_secs" -> {
                        if (readDuration) {
                            val s = readFlexibleInt(reader, 0)
                            if (s > 0) durationSec = s
                        } else {
                            reader.skipValue()
                        }
                    }
                    "duration" -> {
                        if (readDuration) {
                            val d = readFlexibleString(reader, "")
                            if (durationSec <= 0) durationSec = parseDurationToSeconds(d)
                        } else {
                            reader.skipValue()
                        }
                    }
                    "backdrop_path" -> backdrop = readFirstBackdropUrl(reader).ifEmpty { backdrop }
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            return XtreamInfoFields(
                plot = plot,
                genre = genre,
                director = director,
                cast = cast,
                durationSec = durationSec,
                backdrop = backdrop,
            )
        }

        fun parseMovieInfo(
            source: BufferedSource,
            item: VodCatalogItem,
            lanOrigin: LanArtworkOriginPolicy.Pin? = null,
        ): VodDetailInfo {
            var info = XtreamInfoFields()
            var updatedExt = item.containerExt
            val bounded = BoundedBufferedSource(source, MAX_JSON_SMALL_BYTES).buffer()
            PureJsonReader(bounded, lenient = true).use { reader ->
                if (reader.peek() != PureJsonToken.BEGIN_OBJECT) return VodDetailInfo(item = item)
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "info" -> info = readXtreamInfoObject(reader, readDuration = true)
                        "movie_data" -> {
                            if (reader.peek() == PureJsonToken.BEGIN_OBJECT) {
                                reader.beginObject()
                                while (reader.hasNext()) {
                                    when (reader.nextName()) {
                                        "container_extension" -> {
                                            val candidate = readFlexibleString(reader, "").trim().lowercase()
                                            if (SAFE_EXT_RE.matches(candidate)) updatedExt = candidate
                                        }
                                        else -> reader.skipValue()
                                    }
                                }
                                reader.endObject()
                            } else {
                                reader.skipValue()
                            }
                        }
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
            }
            val updatedItem = if (updatedExt != item.containerExt && item.providerItemId.isNotBlank()) {
                item.copy(containerExt = updatedExt, streamRef = "xtream:vod:${item.providerItemId}.$updatedExt")
            } else {
                item
            }
            return VodDetailInfo(
                item = updatedItem,
                plot = info.plot,
                genre = info.genre,
                director = info.director,
                cast = info.cast,
                durationSec = info.durationSec,
                backdropUrl = StreamUrlResolver.sanitizeSourceScopedLogoUrl(info.backdrop, lanOrigin),
            )
        }

        fun parseSeriesInfo(
            source: BufferedSource,
            item: VodCatalogItem,
            lanOrigin: LanArtworkOriginPolicy.Pin? = null,
        ): VodDetailInfo {
            var info = XtreamInfoFields()
            val seasonsMap = LinkedHashMap<Int, MutableList<VodEpisodeItem>>()
            val seenEpisodeIds = HashSet<String>()
            val bounded = BoundedBufferedSource(source, MAX_JSON_SMALL_BYTES).buffer()
            PureJsonReader(bounded, lenient = true).use { reader ->
                if (reader.peek() != PureJsonToken.BEGIN_OBJECT) return VodDetailInfo(item = item)
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "info" -> info = readXtreamInfoObject(reader, readDuration = false)
                        "episodes" -> {
                            when (reader.peek()) {
                                PureJsonToken.BEGIN_OBJECT -> {
                                    reader.beginObject()
                                    while (reader.hasNext()) {
                                        val seasonKey = reader.nextName().trim().toIntOrNull() ?: 1
                                        if (reader.peek() == PureJsonToken.BEGIN_ARRAY || reader.peek() == PureJsonToken.BEGIN_OBJECT) {
                                            readEpisodeCollection(reader, item.sourceId, seasonKey, seasonsMap, seenEpisodeIds, lanOrigin)
                                        } else {
                                            reader.skipValue()
                                        }
                                    }
                                    reader.endObject()
                                }
                                PureJsonToken.BEGIN_ARRAY -> {
                                    reader.beginArray()
                                    var idx = 1
                                    var flatEpFallback = 1
                                    while (reader.hasNext()) {
                                        when (reader.peek()) {
                                            PureJsonToken.BEGIN_ARRAY -> {
                                                readEpisodeCollection(reader, item.sourceId, idx++, seasonsMap, seenEpisodeIds, lanOrigin)
                                            }
                                            PureJsonToken.BEGIN_OBJECT -> {
                                                flatEpFallback = readEpisodeObject(
                                                    reader = reader,
                                                    sourceId = item.sourceId,
                                                    fallbackSeason = 1,
                                                    epFallback = flatEpFallback,
                                                    seasonsMap = seasonsMap,
                                                    seenEpisodeIds = seenEpisodeIds,
                                                    lanOrigin = lanOrigin,
                                                )
                                            }
                                            else -> reader.skipValue()
                                        }
                                    }
                                    reader.endArray()
                                }
                                else -> reader.skipValue()
                            }
                        }
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
            }
            val sortedSeasons = LinkedHashMap<Int, List<VodEpisodeItem>>(seasonsMap.size)
            for (seasonNum in seasonsMap.keys.sorted()) {
                val eps = seasonsMap[seasonNum] ?: continue
                sortedSeasons[seasonNum] = eps.sortedWith(compareBy<VodEpisodeItem> { it.episodeNumber }.thenBy { it.title })
            }
            return VodDetailInfo(
                item = item,
                plot = info.plot,
                genre = info.genre,
                director = info.director,
                cast = info.cast,
                backdropUrl = StreamUrlResolver.sanitizeSourceScopedLogoUrl(info.backdrop, lanOrigin),
                seasons = sortedSeasons,
            )
        }

        private fun readEpisodeCollection(
            reader: PureJsonReader,
            sourceId: String,
            fallbackSeason: Int,
            seasonsMap: MutableMap<Int, MutableList<VodEpisodeItem>>,
            seenEpisodeIds: MutableSet<String>,
            lanOrigin: LanArtworkOriginPolicy.Pin? = null,
        ) {
            var epFallback = 1
            forEachArrayOrObjectItem(reader) {
                if (reader.peek() != PureJsonToken.BEGIN_OBJECT) {
                    reader.skipValue()
                    return@forEachArrayOrObjectItem
                }
                epFallback = readEpisodeObject(
                    reader = reader,
                    sourceId = sourceId,
                    fallbackSeason = fallbackSeason,
                    epFallback = epFallback,
                    seasonsMap = seasonsMap,
                    seenEpisodeIds = seenEpisodeIds,
                    lanOrigin = lanOrigin,
                )
            }
        }

        private fun readEpisodeObject(
            reader: PureJsonReader,
            sourceId: String,
            fallbackSeason: Int,
            epFallback: Int,
            seasonsMap: MutableMap<Int, MutableList<VodEpisodeItem>>,
            seenEpisodeIds: MutableSet<String>,
            lanOrigin: LanArtworkOriginPolicy.Pin? = null,
        ): Int {
            var epId = ""
            var epNum = 0
            var seasonNum = fallbackSeason
            var title = ""
            var ext = "mp4"
            var overview = ""
            var durationSec = 0
            var poster = ""
            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "id" -> epId = readFlexibleString(reader, "").trim()
                    "episode_num" -> epNum = readFlexibleInt(reader, 0)
                    "season" -> {
                        val s = readFlexibleInt(reader, -1)
                        if (s >= 0) seasonNum = s
                    }
                    "title" -> title = IngestRegexes.CR_LF_RE.replace(readFlexibleString(reader, ""), " ").trim()
                    "container_extension" -> {
                        val candidate = readFlexibleString(reader, "mp4").trim().lowercase()
                        ext = if (SAFE_EXT_RE.matches(candidate)) candidate else "mp4"
                    }
                    "info" -> {
                        if (reader.peek() == PureJsonToken.BEGIN_OBJECT) {
                            reader.beginObject()
                            while (reader.hasNext()) {
                                when (reader.nextName()) {
                                    "plot", "overview" -> {
                                        val p = SmartChannelMapper.sanitizeMetadataField(readFlexibleString(reader, "")).take(1200)
                                        if (overview.isEmpty()) overview = p
                                    }
                                    "duration_secs" -> {
                                        val s = readFlexibleInt(reader, 0)
                                        if (s > 0) durationSec = s
                                    }
                                    "duration" -> {
                                        val d = readFlexibleString(reader, "")
                                        if (durationSec <= 0) durationSec = parseDurationToSeconds(d)
                                    }
                                    "movie_image" -> poster = readFlexibleString(reader, "").trim()
                                    else -> reader.skipValue()
                                }
                            }
                            reader.endObject()
                        } else {
                            reader.skipValue()
                        }
                    }
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            if (epId.isEmpty() || epId == "0" || !SAFE_EPISODE_ID_RE.matches(epId)) return epFallback
            val fullId = "xc_ep:$sourceId:$epId"
            if (!seenEpisodeIds.add(fullId)) return epFallback
            val resolvedEpNum = if (epNum > 0) epNum else epFallback
            val nextFallback = resolvedEpNum + 1
            val cleanTitle = SmartChannelMapper.sanitizeMetadataField(SmartChannelMapper.normalizeDisplayText(title))
                .ifBlank { "Episode $resolvedEpNum" }
            seasonsMap.getOrPut(seasonNum) { ArrayList() }.add(
                VodEpisodeItem(
                    id = fullId,
                    seasonNumber = seasonNum,
                    episodeNumber = resolvedEpNum,
                    title = cleanTitle,
                    overview = overview,
                    durationSec = durationSec,
                    posterUrl = StreamUrlResolver.sanitizeSourceScopedLogoUrl(poster, lanOrigin),
                    streamRef = "xtream:series:$epId.$ext",
                    containerExt = ext,
                ),
            )
            return nextFallback
        }

        private fun readFirstBackdropUrl(reader: PureJsonReader): String {
            return when (reader.peek()) {
                PureJsonToken.BEGIN_ARRAY -> {
                    var found = ""
                    reader.beginArray()
                    while (reader.hasNext()) {
                        val candidate = readFlexibleString(reader, "").trim()
                        if (found.isEmpty() && candidate.isNotEmpty()) found = candidate
                    }
                    reader.endArray()
                    found
                }
                else -> readFlexibleString(reader, "").trim()
            }
        }

        private fun parseDurationToSeconds(raw: String): Int {
            val clean = raw.trim()
            if (clean.isEmpty()) return 0
            clean.toIntOrNull()?.let { return it.coerceAtLeast(0) }
            val parts = clean.split(':').mapNotNull { it.trim().toIntOrNull() }
            return when (parts.size) {
                3 -> (parts[0] * 3600 + parts[1] * 60 + parts[2]).coerceAtLeast(0)
                2 -> (parts[0] * 60 + parts[1]).coerceAtLeast(0)
                else -> 0
            }
        }

        private fun makeReplayId(sourceId: String, streamRef: String): String =
            "rep_${SmartChannelMapper.sha256Hex16(sourceId, streamRef)}"

        private fun readFlexibleString(
            reader: PureJsonReader,
            defaultValue: String,
            maxChars: Int = 4096,
        ): String {
            return when (reader.peek()) {
                PureJsonToken.NULL -> {
                    reader.nextNull()
                    defaultValue
                }
                PureJsonToken.STRING -> reader.nextStringTruncated(maxChars)
                PureJsonToken.NUMBER -> reader.nextStringTruncated(64)
                PureJsonToken.BOOLEAN -> reader.nextBoolean().toString()
                else -> {
                    reader.skipValue()
                    defaultValue
                }
            }
        }

        // IDs are opaque decimal strings. A saturating number conversion aliases
        // distinct provider rows, so only bounded decimal tokens are accepted.
        private fun readProviderId(reader: PureJsonReader): String {
            if (reader.peek() != PureJsonToken.NUMBER && reader.peek() != PureJsonToken.STRING) {
                reader.skipValue()
                return ""
            }
            val raw = reader.nextStringTruncated(65)
            if (raw.length > 64) return ""
            return raw.trim().takeIf { value ->
                value.all { it in '0'..'9' } && value.any { it != '0' }
            }.orEmpty()
        }

        private fun readFlexibleInt(reader: PureJsonReader, defaultValue: Int): Int {
            return when (reader.peek()) {
                PureJsonToken.NULL -> {
                    reader.nextNull()
                    defaultValue
                }
                PureJsonToken.NUMBER -> {
                    val raw = try {
                        reader.nextStringTruncated(64).trim()
                    } catch (c: CancellationException) {
                        throw c
                    } catch (_: Exception) {
                        runCatching { reader.skipValue() }
                        return defaultValue
                    }
                    raw.toIntOrNull()
                        ?: raw.toLongOrNull()?.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())?.toInt()
                        ?: raw.toDoubleOrNull()?.takeIf { it.isFinite() }?.toInt()
                        ?: defaultValue
                }
                PureJsonToken.STRING -> {
                    val raw = reader.nextStringTruncated(64).trim()
                    raw.toIntOrNull()
                        ?: raw.toDoubleOrNull()?.takeIf { it.isFinite() }?.toInt()
                        ?: defaultValue
                }
                PureJsonToken.BOOLEAN -> if (reader.nextBoolean()) 1 else 0
                else -> {
                    reader.skipValue()
                    defaultValue
                }
            }
        }
    }
}
