package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.mapping.MappedChannelCandidate
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.mapping.SportsReplayFilter
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodCategory
import com.dialbird.app.vod.VodCategoryPageResult
import com.dialbird.app.vod.VodDetailInfo
import com.dialbird.app.vod.VodEpisodeItem
import com.dialbird.app.vod.VodKind
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okio.IOException
import okio.buffer
import okio.use

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
expect open class StalkerPortalBase()

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
expect open class StalkerPortalCompanionBase()

/** Calls use the provider-assigned device identity entered in the source editor. */
class StalkerPortal(
    private val secrets: SourceSecrets,
    private val agent: String,
    internal val httpClient: IptvHttpClient = IptvHttpClient(),
) : StalkerPortalBase() {
    private val connectMutex = Mutex()
    private val endpointRef = atomic<ParsedHttpUrl?>(null)
    private val resolvedEndpointRef = atomic<ParsedHttpUrl?>(null)
    private val tokenRef = atomic("")
    private val connectedRef = atomic(false)
    private val connectingRef = atomic(false)

    suspend fun connectAsync(): StalkerPortal = connectMutex.withLock {
        connectLocked()
    }

    private suspend fun connectLocked(): StalkerPortal {
        if (connectingRef.value) throw IOException("Portal re-authentication aborted")
        connectingRef.value = true
        connectedRef.value = false
        try {
            require(validMac(secrets.portalMac)) { "Enter the MAC address assigned by your provider" }
            val cachedEndpoint = resolvedEndpointRef.value
            val baseEndpoints = endpointsParsed(secrets.portalUrl)
            val endpoints = if (cachedEndpoint != null) {
                listOf(cachedEndpoint) + baseEndpoints.filter { it != cachedEndpoint }
            } else {
                baseEndpoints
            }
            for ((index, url) in endpoints.withIndex()) {
                endpointRef.value = url
                try {
                    val tok = callAsync("stb", "handshake", mapOf("token" to ""), authenticated = false, allowReauth = false)
                        .asObject().string("token").ifBlank { throw IOException("Portal did not issue a session token") }
                    tokenRef.value = tok
                    resolvedEndpointRef.value = url
                    break
                } catch (e: MissingEndpoint) {
                    if (url == cachedEndpoint) resolvedEndpointRef.value = null
                    if (index == endpoints.lastIndex) throw IOException("Portal API endpoint was not found")
                }
            }
            if (secrets.portalUser.isNotBlank()) {
                val result = callAsync(
                    "stb",
                    "do_auth",
                    mapOf("login" to secrets.portalUser, "password" to secrets.portalPassword),
                    post = true,
                    allowReauth = false,
                )
                val approval = (result as? JsonObject)?.get("status") ?: result
                if (approval is JsonPrimitive && approval.content in listOf("0", "false")) {
                    throw IOException("Portal sign-in was declined")
                }
            }
            val profile = callAsync("stb", "get_profile", mapOf("hd" to "1", "stb_type" to "MAG254"), allowReauth = false).asObject()
            if (profile.isEmpty() || profile.string("blocked").lowercase() in setOf("1", "true")) {
                throw IOException("Portal did not authorize this device")
            }
            connectedRef.value = true
            return this
        } finally {
            connectingRef.value = false
        }
    }

    suspend fun ensureConnectedAsync(): StalkerPortal {
        if (connectedRef.value) return this
        return connectMutex.withLock {
            if (connectedRef.value) this else connectLocked()
        }
    }

    private fun lanPinForEndpoint(endpoint: ParsedHttpUrl): LanArtworkOriginPolicy.Pin? =
        if (StreamUrlResolver.isSafeHostString(endpoint.host) && StreamUrlResolver.isPrivateLanHostString(endpoint.host)) {
            LanArtworkOriginPolicy.pinOf(endpoint.host, endpoint.port)
        } else {
            null
        }

    suspend fun channelsAsync(accept: suspend (MappedChannelCandidate, String) -> Unit) =
        channelsAsync(lanOrigin = null, accept = accept)

    suspend fun channelsAsync(
        lanOrigin: LanArtworkOriginPolicy.Pin?,
        accept: suspend (MappedChannelCandidate, String) -> Unit,
    ) {
        val currentEndpoint = endpointRef.value ?: throw IOException("Portal endpoint not initialized")
        val effectiveLanPin = lanOrigin ?: lanPinForEndpoint(currentEndpoint)
        val genres = callAsync("itv", "get_genres").rows()
        val groups = genres.associate { it.string("id") to it.string("title") }
        val censoredGenres = genres.filter { isCensored(it.string("censored")) }.mapTo(HashSet()) { it.string("id") }
        var emitted = 0
        var idx = 0
        callStreamAsync("itv", "get_all_channels").use { resp ->
            val bounded = BoundedBufferedSource(resp.source, 32L * 1024L * 1024L).buffer()
            PureJsonReader(bounded, lenient = true).use { reader ->
            if (reader.peek() != PureJsonToken.BEGIN_OBJECT) throw IOException("Unexpected portal channel list")
            reader.beginObject()
            var sawJs = false
            while (reader.hasNext()) {
                if (reader.nextName() == "js") {
                    sawJs = true
                    when (reader.peek()) {
                        PureJsonToken.BEGIN_OBJECT -> {
                            reader.beginObject()
                            while (reader.hasNext()) {
                                if (reader.nextName() == "data" && reader.peek() == PureJsonToken.BEGIN_ARRAY) {
                                    reader.beginArray()
                                    while (reader.hasNext()) {
                                        val next = readChannelRow(reader, currentEndpoint, groups, censoredGenres, effectiveLanPin, idx++)
                                        if (next != null) {
                                            emitted++
                                            accept(next.first, next.second)
                                        }
                                    }
                                    reader.endArray()
                                } else {
                                    reader.skipValue()
                                }
                            }
                            reader.endObject()
                        }
                        PureJsonToken.BEGIN_ARRAY -> {
                            reader.beginArray()
                            while (reader.hasNext()) {
                                val next = readChannelRow(reader, currentEndpoint, groups, censoredGenres, effectiveLanPin, idx++)
                                if (next != null) {
                                    emitted++
                                    accept(next.first, next.second)
                                }
                            }
                            reader.endArray()
                        }
                        else -> throw IOException("Unexpected portal channel list")
                    }
                } else {
                    reader.skipValue()
                }
            }
            reader.endObject()
            if (!sawJs) throw IOException("Invalid reply to portal get_all_channels")
            }
        }
        if (emitted == 0) throw IOException("Portal returned no live channels")
    }

    private fun readChannelRow(
        reader: PureJsonReader,
        currentEndpoint: ParsedHttpUrl,
        groups: Map<String, String>,
        censoredGenres: Set<String>,
        lanOrigin: LanArtworkOriginPolicy.Pin?,
        index: Int,
    ): Pair<MappedChannelCandidate, String>? {
        if (reader.peek() != PureJsonToken.BEGIN_OBJECT) {
            reader.skipValue()
            return null
        }
        var id = ""
        var command = ""
        var title = ""
        var xmltvId = ""
        var rawLogo = ""
        var genreId = ""
        var numberStr = ""
        var censored = ""
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "id" -> id = readScalarString(reader)
                "cmd" -> command = readScalarString(reader)
                "name" -> title = readScalarString(reader)
                "xmltv_id" -> xmltvId = readScalarString(reader)
                "logo" -> rawLogo = readScalarString(reader)
                "tv_genre_id" -> genreId = readScalarString(reader)
                "number" -> numberStr = readScalarString(reader)
                "censored" -> censored = readScalarString(reader)
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        if (id.isBlank() || command.isBlank() || title.isBlank()) return null
        val logo = rawLogo.takeIf { it.isNotBlank() }?.let { currentEndpoint.resolve(it) }
            ?.toString()?.let { StreamUrlResolver.sanitizeSourceScopedLogoUrl(it, lanOrigin) }.orEmpty()
        return MappedChannelCandidate(
            streamRef = "stalker:$id",
            // The bare portal number is not a guide ID: other sources use the same numbers.
            tvgId = xmltvId,
            tvgName = title,
            title = title,
            rawGroup = groups[genreId].orEmpty(),
            channelNumber = numberStr.toIntOrNull(),
            logoUrl = logo,
            sortOrder = index,
            isAdult = isCensored(censored) || genreId in censoredGenres,
        ) to command
    }

    private fun readScalarString(reader: PureJsonReader): String = when (reader.peek()) {
        PureJsonToken.NULL -> {
            reader.nextNull()
            ""
        }
        PureJsonToken.STRING -> reader.nextStringTruncated(4096)
        PureJsonToken.NUMBER -> reader.nextStringTruncated(64)
        PureJsonToken.BOOLEAN -> reader.nextBoolean().toString()
        else -> {
            reader.skipValue()
            ""
        }
    }

    suspend fun guideAsync(sourceId: String, channelIds: Map<String, String>): List<EpgProgramEntity> {
        val collected = ArrayList<EpgProgramEntity>()
        guideStreamingAsync(sourceId = sourceId, channelIds = channelIds, batchSize = 500) { chunk ->
            collected.addAll(chunk)
        }
        return collected
    }

    suspend fun guideStreamingAsync(
        sourceId: String,
        channelIds: Map<String, String>,
        batchSize: Int = 500,
        onBatch: suspend (List<EpgProgramEntity>) -> Unit,
    ): Int {
        val effectiveBatchSize = batchSize.coerceAtLeast(1)
        val batch = ArrayList<EpgProgramEntity>(effectiveBatchSize)
        var emitted = 0

        suspend fun readChannelRows(reader: PureJsonReader, epgId: String) {
            if (reader.peek() != PureJsonToken.BEGIN_ARRAY) {
                reader.skipValue()
                return
            }
            val tvgLower = epgId.lowercase()
            reader.beginArray()
            while (reader.hasNext()) {
                if (reader.peek() != PureJsonToken.BEGIN_OBJECT) {
                    reader.skipValue()
                    continue
                }
                var startStr = ""
                var stopStr = ""
                var rawName = ""
                var rawDescr = ""
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "start_timestamp" -> startStr = readScalarString(reader)
                        "stop_timestamp" -> stopStr = readScalarString(reader)
                        "name" -> rawName = readScalarString(reader)
                        "descr" -> rawDescr = readScalarString(reader)
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
                val start = startStr.toLongOrNull() ?: continue
                val end = stopStr.toLongOrNull() ?: continue
                if (end <= start) continue
                val title = SmartChannelMapper.sanitizeMetadataField(rawName)
                if (title.isBlank()) continue
                val descr = SmartChannelMapper.sanitizeMetadataField(rawDescr).take(1200)
                batch.add(
                    EpgProgramEntity(
                        sourceId = sourceId,
                        tvgIdLower = tvgLower,
                        startEpochSec = start,
                        endEpochSec = end,
                        title = title,
                        description = descr,
                        normBlob = SmartChannelMapper.normalizeSearchBlob("$title $descr"),
                        isSpecificMatchup = IngestRegexes.MATCHUP_HINT_RE.containsMatchIn(title),
                    ),
                )
                emitted++
                if (batch.size >= effectiveBatchSize) {
                    onBatch(batch.toList())
                    batch.clear()
                }
            }
            reader.endArray()
        }

        suspend fun readChannelMap(reader: PureJsonReader) {
            reader.beginObject()
            while (reader.hasNext()) {
                val chId = reader.nextName()
                val epgId = channelIds[chId]
                if (epgId == null) {
                    reader.skipValue()
                } else {
                    readChannelRows(reader, epgId)
                }
            }
            reader.endObject()
        }

        callStreamAsync("itv", "get_epg_info", mapOf("period" to "24")).use { resp ->
            val bounded = BoundedBufferedSource(resp.source, MAX_GUIDE_STREAM_BYTES).buffer()
            PureJsonReader(bounded, lenient = true).use { reader ->
                if (reader.peek() != PureJsonToken.BEGIN_OBJECT) {
                    throw IOException("Unexpected portal guide reply")
                }
                reader.beginObject()
                var sawJs = false
                while (reader.hasNext()) {
                    if (reader.nextName() == "js") {
                        sawJs = true
                        if (reader.peek() == PureJsonToken.BEGIN_OBJECT) {
                            reader.beginObject()
                            while (reader.hasNext()) {
                                val key = reader.nextName()
                                if (key == "data" && reader.peek() == PureJsonToken.BEGIN_OBJECT) {
                                    readChannelMap(reader)
                                } else if (reader.peek() == PureJsonToken.BEGIN_ARRAY) {
                                    val epgId = channelIds[key]
                                    if (epgId == null) reader.skipValue() else readChannelRows(reader, epgId)
                                } else {
                                    reader.skipValue()
                                }
                            }
                            reader.endObject()
                        } else {
                            reader.skipValue()
                        }
                    } else {
                        reader.skipValue()
                    }
                }
                reader.endObject()
                if (!sawJs) throw IOException("Invalid reply to portal get_epg_info")
            }
        }
        if (batch.isNotEmpty()) {
            onBatch(batch.toList())
            batch.clear()
        }
        return emitted
    }

    suspend fun sportsReplaysAsync(sourceId: String, seal: (String) -> String): List<SportsReplayEntity> {
        val result = LinkedHashMap<String, SportsReplayEntity>()
        for (group in callAsync("vod", "get_categories").rows()) {
            val category = group.string("title")
            if (isCensored(group.string("censored")) || !SportsReplayFilter.isSportsReplayCategory(category)) continue
            val categoryId = group.string("id").takeIf { it.isNotBlank() && it != "*" } ?: continue
            var seen = 0
            val pageKeys = mutableSetOf<String>()
            for (page in 1..200) {
                val reply = callAsync("vod", "get_ordered_list", mapOf("category" to categoryId, "p" to page.toString()))
                val rows = reply.rows()
                val pageInfo = reply as? JsonObject
                val total = pageInfo?.string("total_items")?.toIntOrNull()
                val pageSize = pageInfo?.string("max_page_items")?.toIntOrNull()
                if (rows.isEmpty()) {
                    if (total != null && seen < total) throw IOException("Incomplete portal replay catalog")
                    break
                }
                if (!pageKeys.add(rows.first().string("id"))) throw IOException("Portal repeated a replay page")
                for (row in rows) {
                    val id = row.string("id")
                    val title = row.string("name")
                    val command = row.string("cmd")
                    if (id.isBlank() || command.isBlank() || isCensored(row.string("censored")) || row.string("is_series") == "1" ||
                        (row["series"] as? JsonArray)?.isNotEmpty() == true ||
                        !SportsReplayFilter.isReplayItem(category, title)
                    ) {
                        continue
                    }
                    val key = SmartChannelMapper.makeDeterministicChannelId(sourceId, "stalker-replay:$id")
                    result[key] = SportsReplayEntity(
                        replayId = key,
                        sourceId = sourceId,
                        title = title,
                        categoryName = category,
                        streamRef = seal(command),
                        normBlob = SmartChannelMapper.normalizeSearchBlob(title),
                    )
                }
                seen += rows.size
                if (result.size > 2000) throw IOException("Portal replay catalog exceeds the import limit")
                if ((total != null && seen >= total) || (total == null && (pageSize == null || rows.size < pageSize))) break
                if (page == 200) throw IOException("Incomplete portal replay catalog")
            }
        }
        return result.values.toList()
    }

    /** Strictly on-demand VOD category listing — NEVER called during Live TV sync. */
    suspend fun vodCategoriesAsync(): List<VodCategory> {
        val out = ArrayList<VodCategory>()
        val seenIds = HashSet<String>()
        for (group in callAsync("vod", "get_categories").rows()) {
            val id = group.string("id").trim()
            val title = SmartChannelMapper.sanitizeMetadataField(group.string("title")).trim()
            if (id.isNotEmpty() && id != "*" && title.isNotEmpty() && seenIds.add(id)) {
                out.add(VodCategory(id = id, name = title, kind = VodKind.MOVIE))
            }
        }
        return out
    }

    /** Strictly on-demand single-page Stalker VOD listing — never scans all pages up front. */
    suspend fun vodItemsPageAsync(
        sourceId: String,
        categoryId: String,
        categoryName: String,
        page: Int = 1,
        searchQuery: String = "",
        lanOrigin: LanArtworkOriginPolicy.Pin? = null,
        rowsBefore: Long? = null,
    ): VodCategoryPageResult {
        val currentEndpoint = endpointRef.value ?: throw IOException("Portal endpoint not initialized")
        val effectiveLanPin = lanOrigin ?: lanPinForEndpoint(currentEndpoint)
        val params = LinkedHashMap<String, String>().apply {
            put("category", categoryId.ifBlank { "*" })
            put("p", page.coerceAtLeast(1).toString())
            if (searchQuery.isNotBlank()) put("search", searchQuery.trim())
        }
        val reply = callAsync("vod", "get_ordered_list", params)
        val rows = reply.rows()
        val pageInfo = reply as? JsonObject
        val total = pageInfo?.string("total_items")?.toIntOrNull()
        val pageSize = pageInfo?.string("max_page_items")?.toIntOrNull()?.takeIf { it > 0 }
        val items = ArrayList<VodCatalogItem>(rows.size)
        val seenIds = HashSet<String>(rows.size)
        for (row in rows) {
            val id = row.string("id").trim()
            val title = SmartChannelMapper.sanitizeMetadataField(row.string("name")).trim()
            val cmd = row.string("cmd").trim()
            if (id.isEmpty() || title.isEmpty()) continue
            val fullId = "st_vod:$sourceId:$id"
            if (!seenIds.add(fullId)) continue
            val isSeries = row.string("is_series") == "1" || (row["series"] as? JsonArray)?.isNotEmpty() == true
            val poster = row.string("screenshot_uri").takeIf { it.isNotBlank() }?.let { currentEndpoint.resolve(it) }
                ?.toString()?.let { StreamUrlResolver.sanitizeSourceScopedLogoUrl(it, effectiveLanPin) }.orEmpty()
            val year = row.string("year").trim().take(4)
            val rating = row.string("rating_imdb").trim().takeIf { it.isNotEmpty() && it != "0" && it != "N/A" }.orEmpty()
            items.add(
                VodCatalogItem(
                    id = fullId,
                    sourceId = sourceId,
                    kind = if (isSeries) VodKind.SERIES else VodKind.MOVIE,
                    title = title,
                    categoryId = categoryId,
                    categoryName = categoryName,
                    posterUrl = poster,
                    rating = rating,
                    year = year,
                    streamRef = "",
                    stalkerCmd = cmd,
                    providerItemId = id,
                    isAdult = isCensored(row.string("censored")),
                ),
            )
        }
        val consumed = (rowsBefore ?: (page - 1).coerceAtLeast(0).toLong() * (pageSize ?: rows.size)) + rows.size
        val more = if (total != null) consumed < total
            else computeVodHasMore(page = page, rowCount = rows.size, pageSize = pageSize, total = null)
        val stalled = more && (page >= 1000 || rows.isEmpty())
        return VodCategoryPageResult(
            items, hasMore = more && !stalled, truncated = stalled,
            rowsConsumed = consumed, firstProviderId = rows.firstOrNull()?.string("id").orEmpty().trim(),
        )
    }

    /** Fetches Stalker series seasons/episodes lazily when a user opens a series item. */
    suspend fun vodSeriesEpisodesAsync(item: VodCatalogItem): VodDetailInfo {
        val seasonsMap = LinkedHashMap<Int, MutableList<VodEpisodeItem>>()
        val seenEpisodeIds = HashSet<String>()
        val seenEpisodePages = HashSet<Int>()
        val nextEpisodeBySeason = HashMap<Int, Int>()
        fun episodeNumber(season: Int, declared: String?): Int {
            val next = nextEpisodeBySeason[season] ?: 1
            val value = declared?.toIntOrNull()?.takeIf { it >= 0 } ?: next
            nextEpisodeBySeason[season] = maxOf(next, value.coerceAtMost(Int.MAX_VALUE - 1) + 1)
            return value
        }
        var seenRows = 0
        for (page in 1..MAX_SERIES_EPISODE_PAGES) {
            val reply = callAsync(
                "vod",
                "get_ordered_list",
                mapOf("movie_id" to item.providerItemId, "season_id" to "0", "p" to page.toString()),
            )
            val rows = reply.rows()
            if (rows.isEmpty()) break
            // Flat seasons often start with the same unnamed, ID-less episode.
            // Include the full set of provider fields when detecting stuck pages.
            if (!seenEpisodePages.add(rows.hashCode())) break

            val pageInfo = reply as? JsonObject
            val total = pageInfo?.string("total_items")?.toIntOrNull()
            val pageSize = pageInfo?.string("max_page_items")?.toIntOrNull()?.takeIf { it > 0 }

            for (row in rows) {
                if (seenEpisodeIds.size >= MAX_SERIES_EPISODES) break
                val epId = row.string("id").ifBlank { "${item.providerItemId}_${page}_${seenEpisodeIds.size}" }
                val epCmd = row.string("cmd").ifBlank { item.stalkerCmd }
                val seriesNums = (row["series"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
                    .orEmpty()
                if (seriesNums.isNotEmpty()) {
                    val seasonNum = row.string("season_number").toIntOrNull()
                        ?: Regex("""\b\d{1,3}\b""").find(row.string("name"))?.value?.toIntOrNull()
                        ?: 1
                    for (numStr in seriesNums) {
                        if (seenEpisodeIds.size >= MAX_SERIES_EPISODES) break
                        val fullId = "st_ep:${item.sourceId}:${epId}_$numStr"
                        if (!seenEpisodeIds.add(fullId)) continue
                        val epNum = episodeNumber(seasonNum, numStr)
                        seasonsMap.getOrPut(seasonNum) { ArrayList() }.add(
                            VodEpisodeItem(
                                id = fullId,
                                seasonNumber = seasonNum,
                                episodeNumber = epNum,
                                title = "Episode $numStr",
                                stalkerCmd = epCmd,
                                stalkerSeriesNum = numStr,
                            ),
                        )
                    }
                } else {
                    val declared = row.string("series_number").trim().takeIf { (it.toIntOrNull() ?: -1) >= 0 }
                    val seasonNum = row.string("season_number").trim().toIntOrNull()?.coerceAtLeast(0) ?: 1
                    val fullId = "st_ep:${item.sourceId}:$epId"
                    if (!seenEpisodeIds.add(fullId)) continue
                    val epNum = episodeNumber(seasonNum, declared)
                    val epTitle = SmartChannelMapper.sanitizeMetadataField(row.string("name")).ifBlank { "Episode $epNum" }
                    seasonsMap.getOrPut(seasonNum) { ArrayList() }.add(
                        VodEpisodeItem(
                            id = fullId,
                            seasonNumber = seasonNum,
                            episodeNumber = epNum,
                            title = epTitle,
                            stalkerCmd = epCmd,
                            stalkerSeriesNum = declared.orEmpty(),
                        ),
                    )
                }
            }
            seenRows += rows.size
            if (seenEpisodeIds.size >= MAX_SERIES_EPISODES) break
            if (total != null && seenRows >= total) break
            if (total == null && (pageSize == null || rows.size < pageSize)) break
        }
        val sortedSeasons = LinkedHashMap<Int, List<VodEpisodeItem>>(seasonsMap.size)
        for (seasonNum in seasonsMap.keys.sorted()) {
            sortedSeasons[seasonNum] = seasonsMap[seasonNum]!!.sortedBy { it.episodeNumber }
        }
        return VodDetailInfo(
            item = item,
            seasons = sortedSeasons,
        )
    }

    suspend fun tuneAsync(command: String, replay: Boolean = false, seriesEpisode: String = ""): ResolvedPlaybackRequest {
        val currentEndpoint = endpointRef.value ?: throw IOException("Portal endpoint not initialized")
        val reply = callAsync(
            if (replay) "vod" else "itv",
            "create_link",
            mapOf("cmd" to command, "series" to seriesEpisode, "forced_storage" to "0", "disable_ad" to "0", "download" to "0"),
        ).asObject()
        val link = reply.string("cmd").trim().replaceFirst(CMD_PREFIX_RE, "").trim()
        val parsedLink = link.toParsedHttpUrlOrNull()
        if (parsedLink == null || !StreamUrlResolver.isSafeHttpUrl(link)) {
            throw IOException("Portal did not return a playable HTTP stream")
        }
        val allowLan = StreamUrlResolver.isPrivateLanHostString(currentEndpoint.host)
        if (!allowLan && StreamUrlResolver.isPrivateLanHostString(parsedLink.host)) {
            throw IOException("Portal returned a blocked cross-zone private network stream")
        }
        if (currentEndpoint.isHttps && !parsedLink.isHttps &&
            (StreamUrlResolver.isStrictHttpsCredentialsEnabled() ||
                !StreamUrlResolver.isCredentialSafeTransport(link, credentialed = false))
        ) {
            throw CredentialTransportException(downgraded = true)
        }
        // The streaming URL is a separate grant. Portal cookies and session tokens stay at the control endpoint.
        return ResolvedPlaybackRequest(link, agent, allowPrivateLan = allowLan)
    }

    private suspend fun callStreamAsync(
        type: String,
        action: String,
        params: Map<String, String> = emptyMap(),
        authenticated: Boolean = true,
        post: Boolean = false,
        allowReauth: Boolean = true,
        callTimeoutMs: Long = 10L * 60_000L,
    ): HttpBufferedResponse {
        val currentEndpoint = endpointRef.value ?: throw IOException("Portal endpoint not initialized")
        val fields = mapOf("type" to type, "action" to action, "JsHttpRequest" to "1-xml") + params
        val allowLan = StreamUrlResolver.isPrivateLanHostString(currentEndpoint.host)
        val usedToken = tokenRef.value
        val hdrs = LinkedHashMap<String, String>().apply {
            put("User-Agent", agent)
            put("X-User-Agent", "Model: MAG254; Link: Ethernet")
            if (authenticated) put("Authorization", "Bearer $usedToken")
        }
        val targetUrl = if (post) {
            currentEndpoint.toString()
        } else {
            currentEndpoint.newBuilder().apply {
                fields.forEach { (k, v) -> addQueryParameter(k, v) }
            }.build().toString()
        }

        val resp = httpClient.openRawStreamAsync(
            HttpRequestSpec(
                url = targetUrl,
                method = if (post) "POST" else "GET",
                headers = hdrs,
                userAgent = null,
                formBody = if (post) fields.entries.map { it.key to it.value } else null,
                zonePolicy = IptvHttpClient.OriginZonePolicy(
                    allowPrivateLan = allowLan,
                    lanOnly = allowLan,
                    rootOriginHost = currentEndpoint.host,
                ),
                callTimeoutMs = callTimeoutMs,
                cookieHeader = "mac=" + secrets.portalMac.uppercase() + "; stb_lang=en; timezone=UTC",
            ),
        )
        val canReauth = authenticated && allowReauth
        var keepOpen = false
        try {
            if (resp.code == 404 || resp.code == 405) throw MissingEndpoint()
            if ((resp.code == 401 || resp.code == 403) && canReauth) {
                runCatching { resp.close() }
                connectMutex.withLock {
                    if (!connectedRef.value || tokenRef.value == usedToken) connectLocked()
                }
                return callStreamAsync(
                    type = type,
                    action = action,
                    params = params,
                    authenticated = true,
                    post = post,
                    allowReauth = false,
                    callTimeoutMs = callTimeoutMs,
                )
            }
            if (resp.code !in 200..299) throw IOException("Portal $action failed (HTTP ${resp.code})")
            val peek = resp.source.peek()
            if (peek.exhausted()) throw IOException("Empty portal reply")
            if (authenticated && !peek.request(4097L)) {
                val headText = peek.readUtf8().trimStart('\uFEFF', ' ', '\r', '\n', '\t')
                val isAuthErr = headText.contains("Authorization failed", ignoreCase = true) ||
                    runCatching {
                        val obj = Json.parseToJsonElement(headText) as? JsonObject ?: return@runCatching false
                        val js = obj["js"]
                        js == null || js is JsonNull
                    }.getOrDefault(false)
                if (isAuthErr) {
                    if (canReauth) {
                        runCatching { resp.close() }
                        connectMutex.withLock {
                            if (!connectedRef.value || tokenRef.value == usedToken) connectLocked()
                        }
                        return callStreamAsync(
                            type = type,
                            action = action,
                            params = params,
                            authenticated = true,
                            post = post,
                            allowReauth = false,
                            callTimeoutMs = callTimeoutMs,
                        )
                    }
                    throw IOException("Portal did not authorize this device")
                }
            }
            keepOpen = true
            return resp
        } finally {
            if (!keepOpen) runCatching { resp.close() }
        }
    }

    private suspend fun callRawBytesAsync(
        type: String,
        action: String,
        params: Map<String, String> = emptyMap(),
        authenticated: Boolean = true,
        post: Boolean = false,
        allowReauth: Boolean = true,
    ): ByteArray {
        val currentEndpoint = endpointRef.value ?: throw IOException("Portal endpoint not initialized")
        val fields = mapOf("type" to type, "action" to action, "JsHttpRequest" to "1-xml") + params
        val allowLan = StreamUrlResolver.isPrivateLanHostString(currentEndpoint.host)
        val usedToken = tokenRef.value
        val hdrs = LinkedHashMap<String, String>().apply {
            put("User-Agent", agent)
            put("X-User-Agent", "Model: MAG254; Link: Ethernet")
            if (authenticated) put("Authorization", "Bearer $usedToken")
        }
        val targetUrl = if (post) {
            currentEndpoint.toString()
        } else {
            currentEndpoint.newBuilder().apply {
                fields.forEach { (k, v) -> addQueryParameter(k, v) }
            }.build().toString()
        }

        val resp = httpClient.executeRawAsync(
            HttpRequestSpec(
                url = targetUrl,
                method = if (post) "POST" else "GET",
                headers = hdrs,
                userAgent = null,
                formBody = if (post) fields.entries.map { it.key to it.value } else null,
                zonePolicy = IptvHttpClient.OriginZonePolicy(
                    allowPrivateLan = allowLan,
                    lanOnly = allowLan,
                    rootOriginHost = currentEndpoint.host,
                ),
                maxResponseBytes = 32L * 1024L * 1024L,
                cookieHeader = "mac=" + secrets.portalMac.uppercase() + "; stb_lang=en; timezone=UTC",
            ),
        )
        val canReauth = authenticated && allowReauth
        if (resp.code == 404 || resp.code == 405) throw MissingEndpoint()
        if ((resp.code == 401 || resp.code == 403) && canReauth) {
            connectMutex.withLock {
                if (!connectedRef.value || tokenRef.value == usedToken) connectLocked()
            }
            return callRawBytesAsync(type, action, params, authenticated = true, post = post, allowReauth = false)
        }
        if (resp.code !in 200..299) throw IOException("Portal $action failed (HTTP ${resp.code})")
        if (resp.bodyBytes.isEmpty()) throw IOException("Empty portal reply")
        // Detect small HTTP 200 JSON / text auth-failure replies without materializing giant 32 MiB payloads as String.
        if (authenticated && resp.bodyBytes.size <= 4096) {
            val headText = resp.bodyBytes.decodeToString().trimStart('\uFEFF', ' ', '\r', '\n', '\t')
            val isAuthErr = headText.contains("Authorization failed", ignoreCase = true) ||
                runCatching {
                    val obj = Json.parseToJsonElement(headText) as? JsonObject ?: return@runCatching false
                    val js = obj["js"]
                    js == null || js is JsonNull
                }.getOrDefault(false)
            if (isAuthErr) {
                if (canReauth) {
                    connectMutex.withLock {
                        if (!connectedRef.value || tokenRef.value == usedToken) connectLocked()
                    }
                    return callRawBytesAsync(type, action, params, authenticated = true, post = post, allowReauth = false)
                }
                throw IOException("Portal did not authorize this device")
            }
        }
        return resp.bodyBytes
    }

    private suspend fun callAsync(
        type: String,
        action: String,
        params: Map<String, String> = emptyMap(),
        authenticated: Boolean = true,
        post: Boolean = false,
        allowReauth: Boolean = true,
    ): JsonElement {
        val currentEndpoint = endpointRef.value ?: throw IOException("Portal endpoint not initialized")
        val fields = mapOf("type" to type, "action" to action, "JsHttpRequest" to "1-xml") + params
        val allowLan = StreamUrlResolver.isPrivateLanHostString(currentEndpoint.host)
        val usedToken = tokenRef.value
        val hdrs = LinkedHashMap<String, String>().apply {
            put("User-Agent", agent)
            put("X-User-Agent", "Model: MAG254; Link: Ethernet")
            if (authenticated) put("Authorization", "Bearer $usedToken")
        }
        val targetUrl = if (post) {
            currentEndpoint.toString()
        } else {
            currentEndpoint.newBuilder().apply {
                fields.forEach { (k, v) -> addQueryParameter(k, v) }
            }.build().toString()
        }

        val resp = httpClient.executeRawAsync(
            HttpRequestSpec(
                url = targetUrl,
                method = if (post) "POST" else "GET",
                headers = hdrs,
                userAgent = null,
                formBody = if (post) fields.entries.map { it.key to it.value } else null,
                zonePolicy = IptvHttpClient.OriginZonePolicy(
                    allowPrivateLan = allowLan,
                    lanOnly = allowLan,
                    rootOriginHost = currentEndpoint.host,
                ),
                maxResponseBytes = 32L * 1024L * 1024L,
                cookieHeader = "mac=" + secrets.portalMac.uppercase() + "; stb_lang=en; timezone=UTC",
            ),
        )
        val canReauth = authenticated && allowReauth
        var needsReauth = false
        if (resp.code == 404 || resp.code == 405) throw MissingEndpoint()
        if ((resp.code == 401 || resp.code == 403) && canReauth) {
            needsReauth = true
        } else {
            if (resp.code !in 200..299) throw IOException("Portal $action failed (HTTP ${resp.code})")
            if (resp.bodyBytes.isEmpty()) throw IOException("Empty portal reply")
            val raw = resp.bodyText.trimStart('\uFEFF', ' ', '\r', '\n', '\t')
            val root = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
            if (root == null && !authenticated && raw.startsWith("<")) throw MissingEndpoint()
            val js = root?.get("js")?.takeUnless { it is JsonNull }
            val textErr = root?.string("text").orEmpty()
            val isJsonAuthFailure = authenticated && (
                (root == null && raw.contains("Authorization failed", ignoreCase = true)) ||
                    (js == null && (
                        textErr.contains("Authorization failed", ignoreCase = true) ||
                            textErr.contains("Unauthorized", ignoreCase = true) ||
                            raw.contains("Authorization failed", ignoreCase = true) ||
                            (root != null && "js" in root && root["js"] is JsonNull)
                        ))
                )
            if (isJsonAuthFailure) {
                if (canReauth) {
                    needsReauth = true
                } else {
                    throw IOException("Portal did not authorize this device")
                }
            } else {
                return js ?: throw IOException("Invalid reply to portal $action")
            }
        }
        if (needsReauth) {
            connectMutex.withLock {
                if (!connectedRef.value || tokenRef.value == usedToken) connectLocked()
            }
            return callAsync(type, action, params, authenticated = true, post = post, allowReauth = false)
        }
        throw IOException("Invalid reply to portal $action")
    }

    private fun isCensored(flag: String): Boolean =
        flag.trim().let { it.equals("true", ignoreCase = true) || (it.toDoubleOrNull() ?: 0.0) > 0.0 }

    private class MissingEndpoint : IOException()
    private fun JsonElement.asObject() = this as? JsonObject ?: throw IOException("Unexpected portal reply")
    private fun JsonObject.string(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
    private fun JsonElement.rows(): List<JsonObject> =
        ((this as? JsonObject)?.get("data") as? JsonArray ?: this as? JsonArray
            ?: throw IOException("Unexpected portal channel list")).filterIsInstance<JsonObject>()

    companion object : StalkerPortalCompanionBase() {
        private val CMD_PREFIX_RE = Regex("""^(?:ffmpeg|ffrt\d*|auto)\s+""", RegexOption.IGNORE_CASE)
        private const val MAX_SERIES_EPISODE_PAGES = 50
        private const val MAX_SERIES_EPISODES = 2_000
        private const val MAX_GUIDE_STREAM_BYTES = 256L * 1024L * 1024L
        private const val MAX_SHARED_SESSIONS = 32

        internal val defaultHttpClient: IptvHttpClient by lazy { IptvHttpClient() }
        private val sharedSessionLock = SynchronizedObject()
        private val sharedSessions = LinkedHashMap<String, Pair<String, StalkerPortal>>()

        fun sessionSignature(secrets: SourceSecrets, userAgent: String): String {
            val raw = "${secrets.portalUrl}\u0000${secrets.portalMac}\u0000${secrets.portalUser}\u0000${secrets.portalPassword}\u0000$userAgent"
            val digest = PlatformCrypto.sha256(raw.encodeToByteArray())
            val hex = "0123456789abcdef"
            return buildString(digest.size * 2) {
                for (b in digest) {
                    val v = b.toInt() and 0xFF
                    append(hex[v ushr 4])
                    append(hex[v and 0x0F])
                }
            }
        }

        fun getOrCreateSharedSession(
            cacheKey: String,
            secrets: SourceSecrets,
            userAgent: String,
            httpClient: IptvHttpClient? = null,
            forceReconnect: Boolean = false,
        ): StalkerPortal {
            val sig = sessionSignature(secrets, userAgent)
            val key = cacheKey.ifBlank { sig }
            return synchronized(sharedSessionLock) {
                val existing = sharedSessions[key]
                val clientMatches = httpClient == null || existing?.second?.httpClient === httpClient
                if (!forceReconnect && existing != null && existing.first == sig && clientMatches) {
                    existing.second
                } else {
                    if (sharedSessions.size >= MAX_SHARED_SESSIONS && key !in sharedSessions) {
                        val oldest = sharedSessions.keys.firstOrNull()
                        if (oldest != null) sharedSessions.remove(oldest)
                    }
                    StalkerPortal(secrets, userAgent, httpClient ?: defaultHttpClient).also { created ->
                        sharedSessions[key] = sig to created
                    }
                }
            }
        }

        suspend fun acquireSharedSessionAsync(
            cacheKey: String,
            secrets: SourceSecrets,
            userAgent: String,
            httpClient: IptvHttpClient? = null,
            forceReconnect: Boolean = false,
        ): StalkerPortal {
            val portal = getOrCreateSharedSession(cacheKey, secrets, userAgent, httpClient, forceReconnect)
            return if (forceReconnect) portal.connectAsync() else portal.ensureConnectedAsync()
        }

        fun invalidateSharedSession(cacheKey: String) {
            synchronized(sharedSessionLock) {
                sharedSessions.remove(cacheKey)
            }
        }

        fun clearSharedSessions() {
            synchronized(sharedSessionLock) {
                sharedSessions.clear()
            }
        }

        internal fun sharedSessionSignatureForTest(cacheKey: String): String? =
            synchronized(sharedSessionLock) { sharedSessions[cacheKey]?.first }

        fun validMac(mac: String) = StreamUrlResolver.isValidMacAddress(mac)

        fun computeVodHasMore(page: Int, rowCount: Int, pageSize: Int?, total: Int?): Boolean = when {
            rowCount <= 0 -> false
            pageSize != null && total != null -> (page.toLong() * pageSize) < total
            pageSize != null -> rowCount >= pageSize
            total != null -> page.toLong() * rowCount < total
            else -> false
        }

        fun endpointsParsed(raw: String): List<ParsedHttpUrl> {
            val url = raw.trim().toParsedHttpUrlOrNull()
            require(
                url != null && url.isHttps && url.encodedUsername.isEmpty() && url.encodedPassword.isEmpty() &&
                    StreamUrlResolver.isSafeHttpUrl(url.toString()),
            ) { "Enter an HTTPS portal URL" }
            val path = url.encodedPath.trimEnd('/')
            if (path.endsWith(".php")) return listOf(url)
            val root = path.removeSuffix("/c")
            return listOf("portal.php", "server/load.php").map { leaf ->
                val joined = "${root.trimEnd('/')}/$leaf"
                url.newBuilder().query(null).fragment(null).encodedPath(joined).build()
            }
        }
    }
}
