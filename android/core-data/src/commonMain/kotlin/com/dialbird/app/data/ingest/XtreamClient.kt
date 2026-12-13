package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.mapping.MappedChannelCandidate
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.mapping.SportsReplayFilter
import com.dialbird.app.data.net.urlEncodeFormUtf8
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodCategory
import com.dialbird.app.vod.VodCategoryPageResult
import com.dialbird.app.vod.VodDetailInfo
import com.dialbird.app.vod.VodEpisodeItem
import com.dialbird.app.vod.VodKind
import kotlinx.coroutines.CancellationException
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

    suspend fun fetchXtreamSourceStreamingAtDnsIndexAsync(
        sourceId: String,
        secrets: SourceSecrets,
        userAgent: String,
        includeSportsReplayVod: Boolean,
        backupDnsIndex: Int = 0,
        maxEntries: Int = M3uStreamParser.DEFAULT_MAX_ENTRIES,
        onAuthenticated: suspend (XtreamAccountInfo) -> Unit = {},
        onLiveCandidate: suspend (MappedChannelCandidate) -> Unit,
    ): XtreamStreamingStats {
        val apiBase = StreamUrlResolver.resolveXtreamApiUrlAtDnsIndex(secrets, backupDnsIndex)
        val authQs = authQuery(secrets)
        val effectiveUa = userAgent.ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
        val allowLan = StreamUrlResolver.isSourceConfiguredOnPrivateLan(SourceType.XTREAM, secrets)

        val accountInfo = readAccount("$apiBase?$authQs", effectiveUa, allowLan)
        if (!accountInfo.active) {
            throw IOException("Xtream account authentication failed, expired, or inactive")
        }
        onAuthenticated(accountInfo)

        val liveCats = httpClient.openStreamBufferedAsync(
            url = "$apiBase?$authQs&action=get_live_categories",
            userAgent = effectiveUa,
            allowPrivateLan = allowLan,
        ).use { resp ->
            parseCategoriesMap(resp.source)
        }

        val liveCount = httpClient.openStreamBufferedAsync(
            url = "$apiBase?$authQs&action=get_live_streams",
            userAgent = effectiveUa,
            longCatalogImport = true,
            allowPrivateLan = allowLan,
        ).use { resp ->
            val preferredExt = pickPreferredLiveExtension(accountInfo.allowedOutputFormats)
            parseLiveStreamsStreamingAsync(resp.source, liveCats, maxEntries, liveExtension = preferredExt, onCandidate = onLiveCandidate)
        }

        var replayRefreshFailed = false
        val sportsReplays = if (includeSportsReplayVod) {
            try {
                fetchSportsReplayVodAsync(sourceId, apiBase, authQs, effectiveUa, allowLan)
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
                parseReplayVodStreams(resp.source, sourceId, catName, out, seenIds, MAX_TOTAL_REPLAY_VOD)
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
    ): VodCategoryPageResult {
        val apiBase = StreamUrlResolver.resolveXtreamApiUrlAtDnsIndex(secrets, backupDnsIndex)
        val u = urlEncodeFormUtf8(secrets.xtreamUsername)
        val p = urlEncodeFormUtf8(secrets.xtreamPassword)
        val action = if (kind == VodKind.MOVIE) "get_vod_streams" else "get_series"
        val catParam = if (categoryId.isNotBlank() && categoryId != "*") "&category_id=${urlEncodeFormUtf8(categoryId)}" else ""
        val effectiveUa = userAgent.ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
        val allowLan = StreamUrlResolver.isSourceConfiguredOnPrivateLan(SourceType.XTREAM, secrets)
        return httpClient.openStreamBufferedAsync(
            url = "$apiBase?username=$u&password=$p&action=$action$catParam",
            userAgent = effectiveUa,
            allowPrivateLan = allowLan,
        ).use { resp ->
            if (kind == VodKind.MOVIE) {
                parseVodStreams(resp.source, sourceId, categoryId, categoryName, maxItems)
            } else {
                parseSeriesList(resp.source, sourceId, categoryId, categoryName, maxItems)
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
        return httpClient.openStreamBufferedAsync(
            url = "$apiBase?username=$u&password=$p&action=get_vod_info&vod_id=${urlEncodeFormUtf8(vodId)}",
            userAgent = effectiveUa,
            allowPrivateLan = allowLan,
        ).use { resp ->
            parseMovieInfo(resp.source, item)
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
        return httpClient.openStreamBufferedAsync(
            url = "$apiBase?username=$u&password=$p&action=get_series_info&series_id=${urlEncodeFormUtf8(seriesId)}",
            userAgent = effectiveUa,
            allowPrivateLan = allowLan,
        ).use { resp ->
            parseSeriesInfo(resp.source, item)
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
    ): List<EpgProgramEntity> = fetchShortEpgAtDnsIndexAsync(
        sourceId = sourceId,
        secrets = secrets,
        streamId = streamId,
        userAgent = userAgent,
        limit = limit,
        backupDnsIndex = if (useBackupDns) 1 else 0,
    )

    /** Lazy single-channel short EPG fallback when bulk XMLTV has no programs for an Xtream stream. */
    suspend fun fetchShortEpgAtDnsIndexAsync(
        sourceId: String,
        secrets: SourceSecrets,
        streamId: String,
        userAgent: String,
        limit: Int = 8,
        backupDnsIndex: Int = 0,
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
            parseShortEpg(resp.source, sourceId, fallbackTvgIdLower = "xtream:$cleanId")
        }
    }

    suspend fun fetchShortEpgWithFailoverAsync(
        sourceId: String,
        secrets: SourceSecrets,
        streamId: String,
        userAgent: String,
        limit: Int = 8,
        preferredDnsIndex: Int = 0,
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
        private const val MAX_TOTAL_REPLAY_VOD = M3uStreamParser.MAX_REPLAYS
        private val SAFE_EXT_RE = Regex("""^[a-z0-9]{1,8}$""")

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
            var auth = 1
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
        ): List<EpgProgramEntity> {
            val out = ArrayList<EpgProgramEntity>(8)
            val bounded = BoundedBufferedSource(source, MAX_JSON_SMALL_BYTES).buffer()
            PureJsonReader(bounded, lenient = true).use { reader ->
                if (reader.peek() != PureJsonToken.BEGIN_OBJECT) return emptyList()
                reader.beginObject()
                while (reader.hasNext()) {
                    if (reader.nextName() == "epg_listings" && reader.peek() == PureJsonToken.BEGIN_ARRAY) {
                        reader.beginArray()
                        while (reader.hasNext()) {
                            if (out.size >= 24 || reader.peek() != PureJsonToken.BEGIN_OBJECT) {
                                reader.skipValue()
                                continue
                            }
                            var rawTitle = ""
                            var rawDesc = ""
                            var startTs = 0L
                            var stopTs = 0L
                            var chId = ""
                            reader.beginObject()
                            while (reader.hasNext()) {
                                when (reader.nextName()) {
                                    "title" -> rawTitle = readFlexibleString(reader, "")
                                    "description" -> rawDesc = readFlexibleString(reader, "")
                                    "start_timestamp" -> startTs = readFlexibleString(reader, "").toLongOrNull() ?: 0L
                                    "stop_timestamp" -> stopTs = readFlexibleString(reader, "").toLongOrNull() ?: 0L
                                    "channel_id" -> chId = readFlexibleString(reader, "").trim().lowercase()
                                    else -> reader.skipValue()
                                }
                            }
                            reader.endObject()
                            val decodedTitle = decodeXtreamBase64OrPlain(rawTitle)
                            val title = SmartChannelMapper.sanitizeMetadataField(decodedTitle)
                            if (title.isEmpty() || startTs <= 0L || stopTs <= startTs) continue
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
                        reader.endArray()
                    } else {
                        reader.skipValue()
                    }
                }
                reader.endObject()
            }
            return out
        }

        @OptIn(ExperimentalEncodingApi::class)
        private fun decodeXtreamBase64OrPlain(raw: String): String {
            val clean = raw.trim()
            if (clean.isEmpty()) return ""
            // Xtream get_short_epg normally base64-encodes title & description.
            if (clean.length >= 4 && clean.length % 4 == 0 && !clean.contains(' ') &&
                clean.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '+' || it == '/' || it == '=' }
            ) {
                runCatching {
                    val decoded = Base64.Default.decode(clean).decodeToString().trim()
                    if (decoded.isNotEmpty() && decoded.none { it == '\uFFFD' || (it.code < 0x20 && it != '\n' && it != '\r' && it != '\t') }) {
                        return decoded
                    }
                }
            }
            return clean
        }

        fun parseCategoriesMap(source: BufferedSource): Map<String, String> {
            val map = LinkedHashMap<String, String>()
            val bounded = BoundedBufferedSource(source, MAX_JSON_SMALL_BYTES).buffer()
            PureJsonReader(bounded, lenient = true).use { reader ->
                if (reader.peek() != PureJsonToken.BEGIN_ARRAY) throw IOException("Invalid Xtream category list")
                reader.beginArray()
                while (reader.hasNext()) {
                    if (map.size >= MAX_CATEGORIES) throw IOException("Xtream category limit exceeded")
                    if (reader.peek() != PureJsonToken.BEGIN_OBJECT) {
                        reader.skipValue()
                        continue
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
            }
            return map
        }

        fun parseLiveStreams(
            source: BufferedSource,
            categoriesById: Map<String, String>,
            maxEntries: Int = M3uStreamParser.DEFAULT_MAX_ENTRIES,
        ): List<MappedChannelCandidate> {
            val out = ArrayList<MappedChannelCandidate>(512)
            parseLiveStreamsStreaming(source, categoriesById, maxEntries) { out.add(it) }
            return out
        }

        private fun readNextLiveCandidate(
            reader: PureJsonReader,
            categoriesById: Map<String, String>,
            safeExt: String,
            orderIdx: Int,
        ): MappedChannelCandidate? {
            if (reader.peek() != PureJsonToken.BEGIN_OBJECT) {
                reader.skipValue()
                return null
            }
            var streamId = 0
            var num: Int? = null
            var name = ""
            var catId = ""
            var icon = ""
            var epgId = ""
            var added = 0L
            var tvArchive = 0
            var tvArchiveDuration = 0

            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "stream_id" -> streamId = readFlexibleInt(reader, 0)
                    "num" -> num = readFlexibleInt(reader, -1).takeIf { it >= 1 }
                    "name" -> name = IngestRegexes.CR_LF_RE.replace(readFlexibleString(reader, ""), " ").trim()
                    "category_id" -> catId = readFlexibleString(reader, "").trim()
                    "stream_icon" -> icon = readFlexibleString(reader, "").trim()
                    "epg_channel_id" -> epgId = readFlexibleString(reader, "").trim()
                    "added" -> added = (readFlexibleString(reader, "").toLongOrNull() ?: 0L).coerceAtLeast(0L)
                    "tv_archive" -> tvArchive = readFlexibleInt(reader, 0)
                    "tv_archive_duration" -> tvArchiveDuration = readFlexibleInt(reader, 0)
                    else -> reader.skipValue()
                }
            }
            reader.endObject()

            if (streamId < 1 || name.isEmpty()) return null

            val groupName = categoriesById[catId] ?: ""
            val safeIcon = StreamUrlResolver.sanitizePublicLogoUrl(icon)
            val hasCatchup = tvArchive > 0
            val rawDays = tvArchiveDuration.coerceAtLeast(0)
            val normalizedDays = if (rawDays > 30) ((rawDays + 12) / 24).coerceIn(1, 30) else rawDays

            return MappedChannelCandidate(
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
            )
        }

        suspend fun parseLiveStreamsStreamingAsync(
            source: BufferedSource,
            categoriesById: Map<String, String>,
            maxEntries: Int = M3uStreamParser.DEFAULT_MAX_ENTRIES,
            liveExtension: String = "ts",
            onCandidate: suspend (MappedChannelCandidate) -> Unit,
        ): Int {
            val safeExt = if (SAFE_EXT_RE.matches(liveExtension)) liveExtension else "ts"
            var orderIdx = 0
            val bounded = BoundedBufferedSource(source, MAX_JSON_STREAM_BYTES).buffer()
            PureJsonReader(bounded, lenient = true).use { reader ->
                if (reader.peek() != PureJsonToken.BEGIN_ARRAY) {
                    throw IOException("Xtream get_live_streams did not return a JSON array")
                }
                reader.beginArray()
                while (reader.hasNext()) {
                    if ((orderIdx and 0xFF) == 0) SyncRequests.checkActive()
                    if (orderIdx >= maxEntries) throw IOException("Live catalog exceeds $maxEntries channels")
                    val cand = readNextLiveCandidate(reader, categoriesById, safeExt, orderIdx)
                    if (cand != null) {
                        orderIdx++
                        onCandidate(cand)
                    }
                }
            }
            return orderIdx
        }

        fun parseLiveStreamsStreaming(
            source: BufferedSource,
            categoriesById: Map<String, String>,
            maxEntries: Int = M3uStreamParser.DEFAULT_MAX_ENTRIES,
            liveExtension: String = "ts",
            onCandidate: (MappedChannelCandidate) -> Unit,
        ): Int {
            val safeExt = if (SAFE_EXT_RE.matches(liveExtension)) liveExtension else "ts"
            var orderIdx = 0
            val bounded = BoundedBufferedSource(source, MAX_JSON_STREAM_BYTES).buffer()
            PureJsonReader(bounded, lenient = true).use { reader ->
                if (reader.peek() != PureJsonToken.BEGIN_ARRAY) {
                    throw IOException("Xtream get_live_streams did not return a JSON array")
                }
                reader.beginArray()
                while (reader.hasNext()) {
                    if ((orderIdx and 0xFF) == 0) SyncRequests.checkActive()
                    if (orderIdx >= maxEntries) throw IOException("Live catalog exceeds $maxEntries channels")
                    val cand = readNextLiveCandidate(reader, categoriesById, safeExt, orderIdx)
                    if (cand != null) {
                        orderIdx++
                        onCandidate(cand)
                    }
                }
            }
            return orderIdx
        }

        fun parseReplayVodStreams(
            source: BufferedSource,
            sourceId: String,
            categoryName: String,
            out: MutableList<SportsReplayEntity>,
            seenIds: MutableSet<String>,
            maxItems: Int = MAX_TOTAL_REPLAY_VOD,
        ) {
            if (!SportsReplayFilter.isSportsReplayCategory(categoryName)) return
            val bounded = BoundedBufferedSource(source, MAX_JSON_STREAM_BYTES).buffer()
            PureJsonReader(bounded, lenient = true).use { reader ->
                if (reader.peek() != PureJsonToken.BEGIN_ARRAY) throw IOException("Invalid Xtream replay list")
                reader.beginArray()
                while (reader.hasNext()) {
                    if (out.size >= maxItems) {
                        break
                    }
                    if (reader.peek() != PureJsonToken.BEGIN_OBJECT) {
                        reader.skipValue()
                        continue
                    }
                    var vodId = 0
                    var episodic = false
                    var name = ""
                    var ext = "mp4"
                    var added = 0L
                    var icon = ""

                    reader.beginObject()
                    while (reader.hasNext()) {
                        when (reader.nextName()) {
                            "stream_id" -> vodId = readFlexibleInt(reader, 0)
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
                            else -> reader.skipValue()
                        }
                    }
                    reader.endObject()

                    if (episodic || vodId < 1 || !SportsReplayFilter.isReplayItem(categoryName, name)) continue
                    val cleanTitle = SmartChannelMapper.sanitizeMetadataField(SmartChannelMapper.normalizeDisplayText(name))
                    val streamRef = "xtream:vod:${vodId}.$ext"
                    val replayId = makeReplayId(sourceId, streamRef)
                    if (!seenIds.add(replayId)) continue
                    out.add(
                        SportsReplayEntity(
                            replayId = replayId,
                            sourceId = sourceId,
                            categoryName = categoryName,
                            title = cleanTitle,
                            streamRef = streamRef,
                            containerExt = ext,
                            addedEpochSec = added,
                            iconUrl = StreamUrlResolver.sanitizePublicLogoUrl(icon),
                            normBlob = SmartChannelMapper.normalizeSearchBlob(cleanTitle),
                        ),
                    )
                }
            }
        }

        fun parseVodStreams(
            source: BufferedSource,
            sourceId: String,
            categoryId: String,
            categoryName: String,
            maxItems: Int = DEFAULT_MAX_VOD_PER_CATEGORY,
        ): VodCategoryPageResult {
            val out = ArrayList<VodCatalogItem>(minOf(maxItems, 256))
            val seenIds = HashSet<String>()
            var truncated = false
            val bounded = BoundedBufferedSource(source, MAX_JSON_STREAM_BYTES).buffer()
            PureJsonReader(bounded, lenient = true).use { reader ->
                if (reader.peek() != PureJsonToken.BEGIN_ARRAY) return VodCategoryPageResult(emptyList())
                reader.beginArray()
                while (reader.hasNext()) {
                    if (out.size >= maxItems) {
                        truncated = true
                        break
                    }
                    if (reader.peek() != PureJsonToken.BEGIN_OBJECT) {
                        reader.skipValue()
                        continue
                    }
                    var streamId = 0
                    var name = ""
                    var icon = ""
                    var rating = ""
                    var year = ""
                    var added = 0L
                    var ext = "mp4"
                    var itemCatId = categoryId

                    reader.beginObject()
                    while (reader.hasNext()) {
                        when (reader.nextName()) {
                            "stream_id" -> streamId = readFlexibleInt(reader, 0)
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
                            else -> reader.skipValue()
                        }
                    }
                    reader.endObject()

                    if (streamId < 1 || name.isEmpty()) continue
                    val id = "xc_vod:$sourceId:$streamId"
                    if (!seenIds.add(id)) continue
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
                            posterUrl = StreamUrlResolver.sanitizePublicLogoUrl(icon),
                            rating = rating,
                            year = effectiveYear,
                            addedEpochSec = added,
                            streamRef = "xtream:vod:$streamId.$ext",
                            containerExt = ext,
                            providerItemId = streamId.toString(),
                        ),
                    )
                }
            }
            return VodCategoryPageResult(items = out, hasMore = false, truncated = truncated)
        }

        fun parseSeriesList(
            source: BufferedSource,
            sourceId: String,
            categoryId: String,
            categoryName: String,
            maxItems: Int = DEFAULT_MAX_VOD_PER_CATEGORY,
        ): VodCategoryPageResult {
            val out = ArrayList<VodCatalogItem>(minOf(maxItems, 256))
            val seenIds = HashSet<String>()
            var truncated = false
            val bounded = BoundedBufferedSource(source, MAX_JSON_STREAM_BYTES).buffer()
            PureJsonReader(bounded, lenient = true).use { reader ->
                if (reader.peek() != PureJsonToken.BEGIN_ARRAY) return VodCategoryPageResult(emptyList())
                reader.beginArray()
                while (reader.hasNext()) {
                    if (out.size >= maxItems) {
                        truncated = true
                        break
                    }
                    if (reader.peek() != PureJsonToken.BEGIN_OBJECT) {
                        reader.skipValue()
                        continue
                    }
                    var seriesId = 0
                    var name = ""
                    var cover = ""
                    var rating = ""
                    var year = ""
                    var lastMod = 0L
                    var itemCatId = categoryId

                    reader.beginObject()
                    while (reader.hasNext()) {
                        when (reader.nextName()) {
                            "series_id" -> seriesId = readFlexibleInt(reader, 0)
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
                            else -> reader.skipValue()
                        }
                    }
                    reader.endObject()

                    if (seriesId < 1 || name.isEmpty()) continue
                    val id = "xc_ser:$sourceId:$seriesId"
                    if (!seenIds.add(id)) continue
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
                            posterUrl = StreamUrlResolver.sanitizePublicLogoUrl(cover),
                            rating = rating,
                            year = effectiveYear,
                            addedEpochSec = lastMod,
                            streamRef = "",
                            containerExt = "mp4",
                            providerItemId = seriesId.toString(),
                        ),
                    )
                }
            }
            return VodCategoryPageResult(items = out, hasMore = false, truncated = truncated)
        }

        fun parseMovieInfo(source: BufferedSource, item: VodCatalogItem): VodDetailInfo {
            var plot = ""
            var genre = ""
            var director = ""
            var cast = ""
            var durationSec = 0
            var backdrop = ""
            var updatedExt = item.containerExt
            val bounded = BoundedBufferedSource(source, MAX_JSON_SMALL_BYTES).buffer()
            PureJsonReader(bounded, lenient = true).use { reader ->
                if (reader.peek() != PureJsonToken.BEGIN_OBJECT) return VodDetailInfo(item = item)
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "info" -> {
                            if (reader.peek() == PureJsonToken.BEGIN_OBJECT) {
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
                                            val s = readFlexibleInt(reader, 0)
                                            if (s > 0) durationSec = s
                                        }
                                        "duration" -> {
                                            val d = readFlexibleString(reader, "")
                                            if (durationSec <= 0) durationSec = parseDurationToSeconds(d)
                                        }
                                        "backdrop_path" -> {
                                            backdrop = readFirstBackdropUrl(reader).ifEmpty { backdrop }
                                        }
                                        else -> reader.skipValue()
                                    }
                                }
                                reader.endObject()
                            } else {
                                reader.skipValue()
                            }
                        }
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
                plot = plot,
                genre = genre,
                director = director,
                cast = cast,
                durationSec = durationSec,
                backdropUrl = StreamUrlResolver.sanitizePublicLogoUrl(backdrop),
            )
        }

        fun parseSeriesInfo(source: BufferedSource, item: VodCatalogItem): VodDetailInfo {
            var plot = ""
            var genre = ""
            var director = ""
            var cast = ""
            var backdrop = ""
            val seasonsMap = LinkedHashMap<Int, MutableList<VodEpisodeItem>>()
            val seenEpisodeIds = HashSet<String>()
            val bounded = BoundedBufferedSource(source, MAX_JSON_SMALL_BYTES).buffer()
            PureJsonReader(bounded, lenient = true).use { reader ->
                if (reader.peek() != PureJsonToken.BEGIN_OBJECT) return VodDetailInfo(item = item)
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "info" -> {
                            if (reader.peek() == PureJsonToken.BEGIN_OBJECT) {
                                reader.beginObject()
                                while (reader.hasNext()) {
                                    when (reader.nextName()) {
                                        "plot", "description" -> {
                                            val p = SmartChannelMapper.sanitizeMetadataField(readFlexibleString(reader, "")).take(2000)
                                            if (plot.isEmpty()) plot = p
                                        }
                                        "genre" -> genre = SmartChannelMapper.sanitizeMetadataField(readFlexibleString(reader, "")).take(200)
                                        "director" -> director = SmartChannelMapper.sanitizeMetadataField(readFlexibleString(reader, "")).take(200)
                                        "cast" -> cast = SmartChannelMapper.sanitizeMetadataField(readFlexibleString(reader, "")).take(400)
                                        "backdrop_path" -> backdrop = readFirstBackdropUrl(reader).ifEmpty { backdrop }
                                        else -> reader.skipValue()
                                    }
                                }
                                reader.endObject()
                            } else {
                                reader.skipValue()
                            }
                        }
                        "episodes" -> {
                            when (reader.peek()) {
                                PureJsonToken.BEGIN_OBJECT -> {
                                    reader.beginObject()
                                    while (reader.hasNext()) {
                                        val seasonKey = reader.nextName().trim().toIntOrNull() ?: 1
                                        if (reader.peek() == PureJsonToken.BEGIN_ARRAY) {
                                            readEpisodeArray(reader, item.sourceId, seasonKey, seasonsMap, seenEpisodeIds)
                                        } else {
                                            reader.skipValue()
                                        }
                                    }
                                    reader.endObject()
                                }
                                PureJsonToken.BEGIN_ARRAY -> {
                                    reader.beginArray()
                                    var idx = 1
                                    while (reader.hasNext()) {
                                        if (reader.peek() == PureJsonToken.BEGIN_ARRAY) {
                                            readEpisodeArray(reader, item.sourceId, idx++, seasonsMap, seenEpisodeIds)
                                        } else {
                                            reader.skipValue()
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
                plot = plot,
                genre = genre,
                director = director,
                cast = cast,
                backdropUrl = StreamUrlResolver.sanitizePublicLogoUrl(backdrop),
                seasons = sortedSeasons,
            )
        }

        private fun readEpisodeArray(
            reader: PureJsonReader,
            sourceId: String,
            fallbackSeason: Int,
            seasonsMap: MutableMap<Int, MutableList<VodEpisodeItem>>,
            seenEpisodeIds: MutableSet<String>,
        ) {
            reader.beginArray()
            var epFallback = 1
            while (reader.hasNext()) {
                if (reader.peek() != PureJsonToken.BEGIN_OBJECT) {
                    reader.skipValue()
                    continue
                }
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
                if (epId.isEmpty() || epId == "0") continue
                val fullId = "xc_ep:$sourceId:$epId"
                if (!seenEpisodeIds.add(fullId)) continue
                val resolvedEpNum = if (epNum > 0) epNum else epFallback
                epFallback = resolvedEpNum + 1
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
                        posterUrl = StreamUrlResolver.sanitizePublicLogoUrl(poster),
                        streamRef = "xtream:series:$epId.$ext",
                        containerExt = ext,
                    ),
                )
            }
            reader.endArray()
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

        private fun readFlexibleString(reader: PureJsonReader, defaultValue: String): String {
            return when (reader.peek()) {
                PureJsonToken.NULL -> {
                    reader.nextNull()
                    defaultValue
                }
                PureJsonToken.STRING -> reader.nextString().take(4096)
                PureJsonToken.NUMBER -> reader.nextString().take(64)
                PureJsonToken.BOOLEAN -> reader.nextBoolean().toString()
                else -> {
                    reader.skipValue()
                    defaultValue
                }
            }
        }

        private fun readFlexibleInt(reader: PureJsonReader, defaultValue: Int): Int {
            return when (reader.peek()) {
                PureJsonToken.NULL -> {
                    reader.nextNull()
                    defaultValue
                }
                PureJsonToken.NUMBER -> {
                    val raw = try {
                        reader.nextString().trim()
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
                    val raw = reader.nextString().trim()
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
