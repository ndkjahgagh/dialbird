package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.mapping.MappedChannelCandidate
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.mapping.SportsReplayFilter
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodCategory
import com.dialbird.app.vod.VodCategoryPageResult
import com.dialbird.app.vod.VodDetailInfo
import com.dialbird.app.vod.VodEpisodeItem
import com.dialbird.app.vod.VodKind
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.net.URLEncoder
import java.util.Base64
import java.util.Locale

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
    private val httpClient: IptvHttpClient,
) {
    fun fetchXtreamSource(
        sourceId: String,
        secrets: SourceSecrets,
        userAgent: String,
        includeSportsReplayVod: Boolean,
        useBackupDns: Boolean = false,
    ): XtreamFetchResult {
        val candidates = ArrayList<MappedChannelCandidate>(512)
        val stats = fetchXtreamSourceStreaming(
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

    fun fetchXtreamSourceStreaming(
        sourceId: String,
        secrets: SourceSecrets,
        userAgent: String,
        includeSportsReplayVod: Boolean,
        useBackupDns: Boolean = false,
        maxEntries: Int = M3uStreamParser.DEFAULT_MAX_ENTRIES,
        onAuthenticated: (XtreamAccountInfo) -> Unit = {},
        onLiveCandidate: (MappedChannelCandidate) -> Unit,
    ): XtreamStreamingStats {
        val apiBase = StreamUrlResolver.resolveXtreamApiUrl(secrets, useBackupDns)
        val u = URLEncoder.encode(secrets.xtreamUsername, "UTF-8")
        val p = URLEncoder.encode(secrets.xtreamPassword, "UTF-8")
        val authQs = "username=$u&password=$p"
        val effectiveUa = userAgent.ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
        val allowLan = StreamUrlResolver.isSourceConfiguredOnPrivateLan(SourceType.XTREAM, secrets)

        val accountInfo = httpClient.openStream("$apiBase?$authQs", effectiveUa, allowPrivateLan = allowLan).use { resp ->
            val stream = resp.body?.byteStream() ?: throw IOException("Empty Xtream auth response")
            parseAccountInfo(stream)
        }
        if (!accountInfo.active) {
            throw IOException("Xtream account authentication failed, expired, or inactive")
        }
        onAuthenticated(accountInfo)

        val liveCats = httpClient.openStream("$apiBase?$authQs&action=get_live_categories", effectiveUa, allowPrivateLan = allowLan).use { resp ->
            val stream = resp.body?.byteStream() ?: throw IOException("Empty Xtream live categories")
            parseCategoriesMap(stream)
        }

        val liveCount = httpClient.openStream("$apiBase?$authQs&action=get_live_streams", effectiveUa, longCatalogImport = true, allowPrivateLan = allowLan).use { resp ->
            val stream = resp.body?.byteStream() ?: throw IOException("Empty Xtream live streams")
            val preferredExt = pickPreferredLiveExtension(accountInfo.allowedOutputFormats)
            parseLiveStreamsStreaming(stream, liveCats, maxEntries, liveExtension = preferredExt, onCandidate = onLiveCandidate)
        }

        var replayRefreshFailed = false
        val sportsReplays = if (includeSportsReplayVod) {
            try {
                fetchSportsReplayVod(sourceId, apiBase, authQs, effectiveUa, allowLan)
            } catch (e: Exception) {
                SyncRequests.checkActive()
                if (e is kotlinx.coroutines.CancellationException) throw e
                replayRefreshFailed = true
                emptyList()
            }
        } else emptyList()

        return XtreamStreamingStats(
            accountInfo = accountInfo,
            liveParsedCount = liveCount,
            sportsReplays = sportsReplays,
            replayRefreshFailed = replayRefreshFailed,
        )
    }

    private fun fetchSportsReplayVod(
        sourceId: String,
        apiBase: String,
        authQs: String,
        userAgent: String,
        allowPrivateLan: Boolean,
    ): List<SportsReplayEntity> {
        val vodCats = httpClient.openStream("$apiBase?$authQs&action=get_vod_categories", userAgent, allowPrivateLan = allowPrivateLan).use { resp ->
            val stream = resp.body?.byteStream() ?: throw IOException("Empty Xtream replay categories")
            parseCategoriesMap(stream)
        }

        val replayCats = vodCats.filterValues { SportsReplayFilter.isSportsReplayCategory(it) }
        if (replayCats.isEmpty()) return emptyList()

        val out = ArrayList<SportsReplayEntity>()
        val seenIds = HashSet<String>()
        for ((catId, catName) in replayCats) {
            if (out.size >= MAX_TOTAL_REPLAY_VOD) break
            val url = "$apiBase?$authQs&action=get_vod_streams&category_id=${URLEncoder.encode(catId, "UTF-8")}"
            httpClient.openStream(url, userAgent, longCatalogImport = true, allowPrivateLan = allowPrivateLan).use { resp ->
                val stream = resp.body?.byteStream() ?: throw IOException("Empty Xtream replay response")
                parseReplayVodStreams(stream, sourceId, catName, out, seenIds, MAX_TOTAL_REPLAY_VOD)
            }
        }
        return out
    }

    /** Strictly on-demand VOD category listing — NEVER called during Live TV / EPG sync. */
    fun fetchVodCategories(
        secrets: SourceSecrets,
        userAgent: String,
        kind: VodKind,
        useBackupDns: Boolean = false,
    ): List<VodCategory> {
        val apiBase = StreamUrlResolver.resolveXtreamApiUrl(secrets, useBackupDns)
        val u = URLEncoder.encode(secrets.xtreamUsername, "UTF-8")
        val p = URLEncoder.encode(secrets.xtreamPassword, "UTF-8")
        val action = if (kind == VodKind.MOVIE) "get_vod_categories" else "get_series_categories"
        val effectiveUa = userAgent.ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
        val allowLan = StreamUrlResolver.isSourceConfiguredOnPrivateLan(SourceType.XTREAM, secrets)
        return httpClient.openStream("$apiBase?username=$u&password=$p&action=$action", effectiveUa, allowPrivateLan = allowLan).use { resp ->
            val stream = resp.body?.byteStream() ?: throw IOException("Empty Xtream VOD categories")
            parseCategoriesMap(stream).map { (id, name) -> VodCategory(id = id, name = name, kind = kind) }
        }
    }

    /** Strictly on-demand per-category VOD / Series listing — NEVER called during Live TV / EPG sync. */
    fun fetchVodItemsByCategory(
        sourceId: String,
        secrets: SourceSecrets,
        userAgent: String,
        kind: VodKind,
        categoryId: String,
        categoryName: String,
        maxItems: Int = DEFAULT_MAX_VOD_PER_CATEGORY,
        useBackupDns: Boolean = false,
    ): VodCategoryPageResult {
        val apiBase = StreamUrlResolver.resolveXtreamApiUrl(secrets, useBackupDns)
        val u = URLEncoder.encode(secrets.xtreamUsername, "UTF-8")
        val p = URLEncoder.encode(secrets.xtreamPassword, "UTF-8")
        val action = if (kind == VodKind.MOVIE) "get_vod_streams" else "get_series"
        val catParam = if (categoryId.isNotBlank() && categoryId != "*") "&category_id=${URLEncoder.encode(categoryId, "UTF-8")}" else ""
        val effectiveUa = userAgent.ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
        val allowLan = StreamUrlResolver.isSourceConfiguredOnPrivateLan(SourceType.XTREAM, secrets)
        return httpClient.openStream("$apiBase?username=$u&password=$p&action=$action$catParam", effectiveUa, allowPrivateLan = allowLan).use { resp ->
            val stream = resp.body?.byteStream() ?: throw IOException("Empty Xtream VOD list")
            if (kind == VodKind.MOVIE) {
                parseVodStreams(stream, sourceId, categoryId, categoryName, maxItems)
            } else {
                parseSeriesList(stream, sourceId, categoryId, categoryName, maxItems)
            }
        }
    }

    /** Strictly on-demand movie metadata fetch. */
    fun fetchMovieInfo(
        item: VodCatalogItem,
        secrets: SourceSecrets,
        userAgent: String,
        useBackupDns: Boolean = false,
    ): VodDetailInfo {
        val vodId = item.providerItemId.ifBlank { return VodDetailInfo(item = item) }
        val apiBase = StreamUrlResolver.resolveXtreamApiUrl(secrets, useBackupDns)
        val u = URLEncoder.encode(secrets.xtreamUsername, "UTF-8")
        val p = URLEncoder.encode(secrets.xtreamPassword, "UTF-8")
        val effectiveUa = userAgent.ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
        val allowLan = StreamUrlResolver.isSourceConfiguredOnPrivateLan(SourceType.XTREAM, secrets)
        return httpClient.openStream(
            "$apiBase?username=$u&password=$p&action=get_vod_info&vod_id=${URLEncoder.encode(vodId, "UTF-8")}",
            effectiveUa,
            allowPrivateLan = allowLan,
        ).use { resp ->
            val stream = resp.body?.byteStream() ?: throw IOException("Empty Xtream movie info")
            parseMovieInfo(stream, item)
        }
    }

    /** Strictly on-demand series seasons & episodes fetch. */
    fun fetchSeriesInfo(
        item: VodCatalogItem,
        secrets: SourceSecrets,
        userAgent: String,
        useBackupDns: Boolean = false,
    ): VodDetailInfo {
        val seriesId = item.providerItemId.ifBlank { return VodDetailInfo(item = item) }
        val apiBase = StreamUrlResolver.resolveXtreamApiUrl(secrets, useBackupDns)
        val u = URLEncoder.encode(secrets.xtreamUsername, "UTF-8")
        val p = URLEncoder.encode(secrets.xtreamPassword, "UTF-8")
        val effectiveUa = userAgent.ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
        val allowLan = StreamUrlResolver.isSourceConfiguredOnPrivateLan(SourceType.XTREAM, secrets)
        return httpClient.openStream(
            "$apiBase?username=$u&password=$p&action=get_series_info&series_id=${URLEncoder.encode(seriesId, "UTF-8")}",
            effectiveUa,
            allowPrivateLan = allowLan,
        ).use { resp ->
            val stream = resp.body?.byteStream() ?: throw IOException("Empty Xtream series info")
            parseSeriesInfo(stream, item)
        }
    }

    /** Lazy single-channel short EPG fallback when bulk XMLTV has no programs for an Xtream stream. */
    fun fetchShortEpg(
        sourceId: String,
        secrets: SourceSecrets,
        streamId: String,
        userAgent: String,
        limit: Int = 8,
        useBackupDns: Boolean = false,
    ): List<EpgProgramEntity> {
        val cleanId = streamId.trim()
        if (cleanId.isEmpty()) return emptyList()
        val apiBase = StreamUrlResolver.resolveXtreamApiUrl(secrets, useBackupDns)
        val u = URLEncoder.encode(secrets.xtreamUsername, "UTF-8")
        val p = URLEncoder.encode(secrets.xtreamPassword, "UTF-8")
        val idEnc = URLEncoder.encode(cleanId, "UTF-8")
        val effectiveUa = userAgent.ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
        val allowLan = StreamUrlResolver.isSourceConfiguredOnPrivateLan(SourceType.XTREAM, secrets)
        return httpClient.openStream(
            "$apiBase?username=$u&password=$p&action=get_short_epg&stream_id=$idEnc&limit=${limit.coerceIn(1, 20)}",
            effectiveUa,
            allowPrivateLan = allowLan,
        ).use { resp ->
            val stream = resp.body?.byteStream() ?: return emptyList()
            parseShortEpg(stream, sourceId, fallbackTvgIdLower = "xtream:$cleanId")
        }
    }

    companion object {
        const val DEFAULT_MAX_VOD_PER_CATEGORY = 2_500
        private const val MAX_JSON_SMALL_BYTES = 16L * 1024L * 1024L
        private const val MAX_JSON_STREAM_BYTES = 128L * 1024L * 1024L
        private const val MAX_CATEGORIES = 10_000
        private const val MAX_TOTAL_REPLAY_VOD = M3uStreamParser.MAX_REPLAYS
        private val SAFE_EXT_RE = Regex("""^[a-z0-9]{1,8}$""")

        fun pickPreferredLiveExtension(allowedFormats: List<String>): String {
            if (allowedFormats.isEmpty()) return "ts"
            val norm = allowedFormats.map { it.trim().lowercase(Locale.US) }
            return when {
                "ts" in norm || "mpegts" in norm -> "ts"
                "m3u8" in norm || "hls" in norm -> "m3u8"
                else -> "ts"
            }
        }

        fun parseAccountInfo(stream: InputStream): XtreamAccountInfo {
            var hasUserInfo = false
            var auth = 1
            var status = "Active"
            var maxConn = 1
            var expEpoch: Long? = null
            var serverTz = ""
            val allowedFormats = ArrayList<String>(4)

            val bounded = BoundedInputStream(stream, MAX_JSON_SMALL_BYTES)
            JsonReader(InputStreamReader(bounded, Charsets.UTF_8)).use { reader ->
                reader.strictness = Strictness.LENIENT
                if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                    return XtreamAccountInfo(active = false)
                }
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "user_info" -> {
                            if (reader.peek() == JsonToken.BEGIN_OBJECT) {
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
                                            if (reader.peek() == JsonToken.BEGIN_ARRAY) {
                                                reader.beginArray()
                                                while (reader.hasNext()) {
                                                    val fmt = readFlexibleString(reader, "").trim().lowercase(Locale.US)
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
                            if (reader.peek() == JsonToken.BEGIN_OBJECT) {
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
            val lowStatus = status.trim().lowercase(Locale.US)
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
            stream: InputStream,
            sourceId: String,
            fallbackTvgIdLower: String,
        ): List<EpgProgramEntity> {
            val out = ArrayList<EpgProgramEntity>(8)
            val bounded = BoundedInputStream(stream, MAX_JSON_SMALL_BYTES)
            JsonReader(InputStreamReader(bounded, Charsets.UTF_8)).use { reader ->
                reader.strictness = Strictness.LENIENT
                if (reader.peek() != JsonToken.BEGIN_OBJECT) return emptyList()
                reader.beginObject()
                while (reader.hasNext()) {
                    if (reader.nextName() == "epg_listings" && reader.peek() == JsonToken.BEGIN_ARRAY) {
                        reader.beginArray()
                        while (reader.hasNext()) {
                            if (out.size >= 24 || reader.peek() != JsonToken.BEGIN_OBJECT) {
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
                                    "channel_id" -> chId = readFlexibleString(reader, "").trim().lowercase(Locale.US)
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

        private fun decodeXtreamBase64OrPlain(raw: String): String {
            val clean = raw.trim()
            if (clean.isEmpty()) return ""
            // Xtream get_short_epg normally base64-encodes title & description.
            if (clean.length >= 4 && clean.length % 4 == 0 && !clean.contains(' ') &&
                clean.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '+' || it == '/' || it == '=' }
            ) {
                runCatching {
                    val decoded = String(Base64.getDecoder().decode(clean), Charsets.UTF_8).trim()
                    if (decoded.isNotEmpty() && decoded.none { it == '\uFFFD' || it.code < 0x20 && it != '\n' && it != '\t' }) {
                        return decoded
                    }
                }
            }
            return clean
        }

        fun parseCategoriesMap(stream: InputStream): Map<String, String> {
            val map = LinkedHashMap<String, String>()
            val bounded = BoundedInputStream(stream, MAX_JSON_SMALL_BYTES)
            JsonReader(InputStreamReader(bounded, Charsets.UTF_8)).use { reader ->
                reader.strictness = Strictness.LENIENT
                if (reader.peek() != JsonToken.BEGIN_ARRAY) throw IOException("Invalid Xtream category list")
                reader.beginArray()
                while (reader.hasNext()) {
                    if (map.size >= MAX_CATEGORIES) throw IOException("Xtream category limit exceeded")
                    if (reader.peek() != JsonToken.BEGIN_OBJECT) {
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
            stream: InputStream,
            categoriesById: Map<String, String>,
            maxEntries: Int = M3uStreamParser.DEFAULT_MAX_ENTRIES,
        ): List<MappedChannelCandidate> {
            val out = ArrayList<MappedChannelCandidate>(512)
            parseLiveStreamsStreaming(stream, categoriesById, maxEntries) { out.add(it) }
            return out
        }

        fun parseLiveStreamsStreaming(
            stream: InputStream,
            categoriesById: Map<String, String>,
            maxEntries: Int = M3uStreamParser.DEFAULT_MAX_ENTRIES,
            liveExtension: String = "ts",
            onCandidate: (MappedChannelCandidate) -> Unit,
        ): Int {
            val safeExt = if (SAFE_EXT_RE.matches(liveExtension)) liveExtension else "ts"
            var orderIdx = 0
            val bounded = BoundedInputStream(stream, MAX_JSON_STREAM_BYTES)
            JsonReader(InputStreamReader(bounded, Charsets.UTF_8)).use { reader ->
                reader.strictness = Strictness.LENIENT
                if (reader.peek() != JsonToken.BEGIN_ARRAY) {
                    throw IOException("Xtream get_live_streams did not return a JSON array")
                }
                reader.beginArray()
                while (reader.hasNext()) {
                    if (orderIdx >= maxEntries) throw IOException("Live catalog exceeds $maxEntries channels")
                    if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                        reader.skipValue()
                        continue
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

                    if (streamId < 1 || name.isEmpty()) continue

                    val groupName = categoriesById[catId] ?: ""
                    val safeIcon = StreamUrlResolver.sanitizePublicLogoUrl(icon)
                    val hasCatchup = tvArchive > 0
                    // Some panels report archive duration in hours (e.g. 72/168) instead of days
                    val rawDays = tvArchiveDuration.coerceAtLeast(0)
                    val normalizedDays = if (rawDays > 30) ((rawDays + 12) / 24).coerceIn(1, 30) else rawDays

                    onCandidate(
                        MappedChannelCandidate(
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
                            sortOrder = orderIdx++,
                        ),
                    )
                }
            }
            return orderIdx
        }

        fun parseReplayVodStreams(
            stream: InputStream,
            sourceId: String,
            categoryName: String,
            out: MutableList<SportsReplayEntity>,
            seenIds: MutableSet<String>,
            maxItems: Int = MAX_TOTAL_REPLAY_VOD,
        ) {
            if (!SportsReplayFilter.isSportsReplayCategory(categoryName)) return
            val bounded = BoundedInputStream(stream, MAX_JSON_STREAM_BYTES)
            JsonReader(InputStreamReader(bounded, Charsets.UTF_8)).use { reader ->
                reader.strictness = Strictness.LENIENT
                if (reader.peek() != JsonToken.BEGIN_ARRAY) throw IOException("Invalid Xtream replay list")
                reader.beginArray()
                while (reader.hasNext()) {
                    if (out.size >= maxItems) {
                        break
                    }
                    if (reader.peek() != JsonToken.BEGIN_OBJECT) {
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
                            "stream_type" -> { if (readFlexibleString(reader, "").lowercase(Locale.US) in setOf("series", "episode", "tv_series")) episodic = true }
                            "series_id", "episode_id" -> { if (readFlexibleInt(reader, 0) > 0) episodic = true }
                            "name" -> name = IngestRegexes.CR_LF_RE.replace(readFlexibleString(reader, ""), " ").trim()
                            "container_extension" -> {
                                val candidate = readFlexibleString(reader, "mp4").trim().lowercase(Locale.US)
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
            stream: InputStream,
            sourceId: String,
            categoryId: String,
            categoryName: String,
            maxItems: Int = DEFAULT_MAX_VOD_PER_CATEGORY,
        ): VodCategoryPageResult {
            val out = ArrayList<VodCatalogItem>(minOf(maxItems, 256))
            val seenIds = HashSet<String>()
            var truncated = false
            val bounded = BoundedInputStream(stream, MAX_JSON_STREAM_BYTES)
            JsonReader(InputStreamReader(bounded, Charsets.UTF_8)).use { reader ->
                reader.strictness = Strictness.LENIENT
                if (reader.peek() != JsonToken.BEGIN_ARRAY) return VodCategoryPageResult(emptyList())
                reader.beginArray()
                while (reader.hasNext()) {
                    if (out.size >= maxItems) {
                        truncated = true
                        break
                    }
                    if (reader.peek() != JsonToken.BEGIN_OBJECT) {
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
                                val candidate = readFlexibleString(reader, "mp4").trim().lowercase(Locale.US)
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
            stream: InputStream,
            sourceId: String,
            categoryId: String,
            categoryName: String,
            maxItems: Int = DEFAULT_MAX_VOD_PER_CATEGORY,
        ): VodCategoryPageResult {
            val out = ArrayList<VodCatalogItem>(minOf(maxItems, 256))
            val seenIds = HashSet<String>()
            var truncated = false
            val bounded = BoundedInputStream(stream, MAX_JSON_STREAM_BYTES)
            JsonReader(InputStreamReader(bounded, Charsets.UTF_8)).use { reader ->
                reader.strictness = Strictness.LENIENT
                if (reader.peek() != JsonToken.BEGIN_ARRAY) return VodCategoryPageResult(emptyList())
                reader.beginArray()
                while (reader.hasNext()) {
                    if (out.size >= maxItems) {
                        truncated = true
                        break
                    }
                    if (reader.peek() != JsonToken.BEGIN_OBJECT) {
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

        fun parseMovieInfo(stream: InputStream, item: VodCatalogItem): VodDetailInfo {
            var plot = ""
            var genre = ""
            var director = ""
            var cast = ""
            var durationSec = 0
            var backdrop = ""
            var updatedExt = item.containerExt
            val bounded = BoundedInputStream(stream, MAX_JSON_SMALL_BYTES)
            JsonReader(InputStreamReader(bounded, Charsets.UTF_8)).use { reader ->
                reader.strictness = Strictness.LENIENT
                if (reader.peek() != JsonToken.BEGIN_OBJECT) return VodDetailInfo(item = item)
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "info" -> {
                            if (reader.peek() == JsonToken.BEGIN_OBJECT) {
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
                            if (reader.peek() == JsonToken.BEGIN_OBJECT) {
                                reader.beginObject()
                                while (reader.hasNext()) {
                                    when (reader.nextName()) {
                                        "container_extension" -> {
                                            val candidate = readFlexibleString(reader, "").trim().lowercase(Locale.US)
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

        fun parseSeriesInfo(stream: InputStream, item: VodCatalogItem): VodDetailInfo {
            var plot = ""
            var genre = ""
            var director = ""
            var cast = ""
            var backdrop = ""
            val seasonsMap = sortedMapOf<Int, MutableList<VodEpisodeItem>>()
            val seenEpisodeIds = HashSet<String>()
            val bounded = BoundedInputStream(stream, MAX_JSON_SMALL_BYTES)
            JsonReader(InputStreamReader(bounded, Charsets.UTF_8)).use { reader ->
                reader.strictness = Strictness.LENIENT
                if (reader.peek() != JsonToken.BEGIN_OBJECT) return VodDetailInfo(item = item)
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "info" -> {
                            if (reader.peek() == JsonToken.BEGIN_OBJECT) {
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
                                JsonToken.BEGIN_OBJECT -> {
                                    reader.beginObject()
                                    while (reader.hasNext()) {
                                        val seasonKey = reader.nextName().trim().toIntOrNull() ?: 1
                                        if (reader.peek() == JsonToken.BEGIN_ARRAY) {
                                            readEpisodeArray(reader, item.sourceId, seasonKey, seasonsMap, seenEpisodeIds)
                                        } else {
                                            reader.skipValue()
                                        }
                                    }
                                    reader.endObject()
                                }
                                JsonToken.BEGIN_ARRAY -> {
                                    reader.beginArray()
                                    var idx = 1
                                    while (reader.hasNext()) {
                                        if (reader.peek() == JsonToken.BEGIN_ARRAY) {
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
            for ((seasonNum, eps) in seasonsMap) {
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
            reader: JsonReader,
            sourceId: String,
            fallbackSeason: Int,
            seasonsMap: MutableMap<Int, MutableList<VodEpisodeItem>>,
            seenEpisodeIds: MutableSet<String>,
        ) {
            reader.beginArray()
            var epFallback = 1
            while (reader.hasNext()) {
                if (reader.peek() != JsonToken.BEGIN_OBJECT) {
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
                            val candidate = readFlexibleString(reader, "mp4").trim().lowercase(Locale.US)
                            ext = if (SAFE_EXT_RE.matches(candidate)) candidate else "mp4"
                        }
                        "info" -> {
                            if (reader.peek() == JsonToken.BEGIN_OBJECT) {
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

        private fun readFirstBackdropUrl(reader: JsonReader): String {
            return when (reader.peek()) {
                JsonToken.BEGIN_ARRAY -> {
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

        private fun readFlexibleString(reader: JsonReader, defaultValue: String): String {
            return when (reader.peek()) {
                JsonToken.NULL -> {
                    reader.nextNull()
                    defaultValue
                }
                JsonToken.STRING -> reader.nextString().take(4096)
                JsonToken.NUMBER -> reader.nextString().take(64)
                JsonToken.BOOLEAN -> reader.nextBoolean().toString()
                else -> {
                    reader.skipValue()
                    defaultValue
                }
            }
        }

        private fun readFlexibleInt(reader: JsonReader, defaultValue: Int): Int {
            return when (reader.peek()) {
                JsonToken.NULL -> {
                    reader.nextNull()
                    defaultValue
                }
                JsonToken.NUMBER -> {
                    // Always consume the token cleanly even for floats ("1.5") or >Int.MAX_VALUE (D-L1).
                    val raw = runCatching { reader.nextString().trim() }.getOrElse {
                        runCatching { reader.skipValue() }
                        return defaultValue
                    }
                    raw.toIntOrNull()
                        ?: raw.toLongOrNull()?.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())?.toInt()
                        ?: raw.toDoubleOrNull()?.takeIf { it.isFinite() }?.toInt()
                        ?: defaultValue
                }
                JsonToken.STRING -> {
                    val raw = reader.nextString().trim()
                    raw.toIntOrNull()
                        ?: raw.toDoubleOrNull()?.takeIf { it.isFinite() }?.toInt()
                        ?: defaultValue
                }
                JsonToken.BOOLEAN -> if (reader.nextBoolean()) 1 else 0
                else -> {
                    reader.skipValue()
                    defaultValue
                }
            }
        }
    }
}
