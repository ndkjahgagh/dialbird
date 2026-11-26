package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.mapping.MappedChannelCandidate
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.mapping.SportsReplayFilter
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale

data class XtreamAccountInfo(
    val active: Boolean = true,
    val maxConnections: Int = 1,
    val expiryEpochSec: Long? = null,
    val serverTimezone: String = "",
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

        val accountInfo = httpClient.openStream("$apiBase?$authQs", effectiveUa).use { resp ->
            val stream = resp.body?.byteStream() ?: throw IOException("Empty Xtream auth response")
            parseAccountInfo(stream)
        }
        if (!accountInfo.active) {
            throw IOException("Xtream account authentication failed, expired, or inactive")
        }
        onAuthenticated(accountInfo)

        val liveCats = httpClient.openStream("$apiBase?$authQs&action=get_live_categories", effectiveUa).use { resp ->
            val stream = resp.body?.byteStream() ?: throw IOException("Empty Xtream live categories")
            parseCategoriesMap(stream)
        }

        val liveCount = httpClient.openStream("$apiBase?$authQs&action=get_live_streams", effectiveUa).use { resp ->
            val stream = resp.body?.byteStream() ?: throw IOException("Empty Xtream live streams")
            parseLiveStreamsStreaming(stream, liveCats, maxEntries, onLiveCandidate)
        }

        var replayRefreshFailed = false
        val sportsReplays = if (includeSportsReplayVod) {
            try {
                fetchSportsReplayVod(sourceId, apiBase, authQs, effectiveUa)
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
    ): List<SportsReplayEntity> {
        val vodCats = httpClient.openStream("$apiBase?$authQs&action=get_vod_categories", userAgent).use { resp ->
            val stream = resp.body?.byteStream() ?: throw IOException("Empty Xtream replay categories")
            parseCategoriesMap(stream)
        }

        val replayCats = vodCats.filterValues { SportsReplayFilter.isSportsReplayCategory(it) }
        if (replayCats.isEmpty()) return emptyList()

        val out = ArrayList<SportsReplayEntity>()
        val seenIds = HashSet<String>()
        for ((catId, catName) in replayCats) {
            if (out.size >= MAX_TOTAL_REPLAY_VOD) throw IOException("Replay catalog exceeds size limit")
            val url = "$apiBase?$authQs&action=get_vod_streams&category_id=${URLEncoder.encode(catId, "UTF-8")}"
            httpClient.openStream(url, userAgent).use { resp ->
                val stream = resp.body?.byteStream() ?: throw IOException("Empty Xtream replay response")
                parseReplayVodStreams(stream, sourceId, catName, out, seenIds, MAX_TOTAL_REPLAY_VOD)
            }
        }
        return out
    }

    companion object {
        private const val MAX_JSON_SMALL_BYTES = 16L * 1024L * 1024L
        private const val MAX_JSON_STREAM_BYTES = 128L * 1024L * 1024L
        private const val MAX_CATEGORIES = 10_000
        private const val MAX_TOTAL_REPLAY_VOD = M3uStreamParser.MAX_REPLAYS
        private val CR_LF_RE = Regex("""[\r\n]+""")
        private val SAFE_EXT_RE = Regex("""^[a-z0-9]{1,8}$""")
        private val LOGO_BASIC_AUTH_RE = Regex("""https?://[^/@\s]+@""", RegexOption.IGNORE_CASE)

        fun parseAccountInfo(stream: InputStream): XtreamAccountInfo {
            var hasUserInfo = false
            var auth = 1
            var status = "Active"
            var maxConn = 1
            var expEpoch: Long? = null
            var serverTz = ""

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
            )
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
                            "category_name" -> catName = CR_LF_RE.replace(readFlexibleString(reader, ""), " ").trim()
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
            onCandidate: (MappedChannelCandidate) -> Unit,
        ): Int {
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
                            "name" -> name = CR_LF_RE.replace(readFlexibleString(reader, ""), " ").trim()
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
                    val safeIcon = sanitizeLogoUrl(icon)
                    val hasCatchup = tvArchive > 0
                    // Some panels report archive duration in hours (e.g. 72/168) instead of days
                    val rawDays = tvArchiveDuration.coerceAtLeast(0)
                    val normalizedDays = if (rawDays > 30) ((rawDays + 12) / 24).coerceIn(1, 30) else rawDays

                    onCandidate(
                        MappedChannelCandidate(
                            streamRef = "xtream:live:${streamId}.ts",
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
                    if (out.size >= maxItems) throw IOException("Replay catalog limit exceeded")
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
                            "name" -> name = CR_LF_RE.replace(readFlexibleString(reader, ""), " ").trim()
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
                    val cleanTitle = SmartChannelMapper.sanitizeMetadataField(SmartChannelMapper.normalizeProviderText(name))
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
                            iconUrl = sanitizeLogoUrl(icon),
                            normBlob = SmartChannelMapper.normalizeSearchBlob(cleanTitle),
                        ),
                    )
                }
            }
        }

        private fun sanitizeLogoUrl(raw: String): String {
            val t = raw.trim()
            if (t.isEmpty() || !StreamUrlResolver.isSafeHttpUrl(t)) return ""
            if (StreamUrlResolver.extractTokenFromUrl(t).isNotEmpty() || LOGO_BASIC_AUTH_RE.containsMatchIn(t)) return ""
            return t.take(1024)
        }

        private fun makeReplayId(sourceId: String, streamRef: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("$sourceId|$streamRef".toByteArray(Charsets.UTF_8))
                .take(8)
                .joinToString("") { "%02x".format(it) }
            return "rep_$digest"
        }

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
                JsonToken.NUMBER -> runCatching { reader.nextInt() }.getOrDefault(defaultValue)
                JsonToken.STRING -> reader.nextString().trim().toIntOrNull() ?: defaultValue
                JsonToken.BOOLEAN -> if (reader.nextBoolean()) 1 else 0
                else -> {
                    reader.skipValue()
                    defaultValue
                }
            }
        }
    }
}
