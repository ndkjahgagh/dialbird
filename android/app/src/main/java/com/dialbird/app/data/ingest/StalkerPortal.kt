package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.mapping.MappedChannelCandidate
import com.dialbird.app.data.mapping.SportsReplayFilter
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.db.SportsReplayEntity
import kotlinx.serialization.json.*
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.Locale

/** Calls use the provider-assigned device identity entered in the source editor. */
internal class StalkerPortal(
    private val secrets: SourceSecrets,
    private val agent: String,
    private val http: OkHttpClient = IptvHttpClient.sharedBaseClient,
) {
    private lateinit var endpoint: HttpUrl
    private lateinit var token: String

    fun connect(): StalkerPortal {
        require(validMac(secrets.portalMac)) { "Enter the MAC address assigned by your provider" }
        val endpoints = endpoints(secrets.portalUrl)
        for ((index, url) in endpoints.withIndex()) {
            endpoint = url
            try {
                token = call("stb", "handshake", mapOf("token" to ""), authenticated = false)
                    .asObject().string("token").ifBlank { throw IOException("Portal did not issue a session token") }
                break
            } catch (e: MissingEndpoint) {
                if (index == endpoints.lastIndex) throw IOException("Portal API endpoint was not found")
            }
        }
        if (secrets.portalUser.isNotBlank()) {
            val result = call("stb", "do_auth", mapOf("login" to secrets.portalUser, "password" to secrets.portalPassword), post = true)
            val approval = (result as? JsonObject)?.get("status") ?: result
            if (approval is JsonPrimitive && approval.content in listOf("0", "false")) throw IOException("Portal sign-in was declined")
        }
        val profile = call("stb", "get_profile", mapOf("hd" to "1", "stb_type" to "MAG254")).asObject()
        if (profile.isEmpty() || profile.string("blocked").lowercase() in setOf("1", "true")) throw IOException("Portal did not authorize this device")
        return this
    }

    fun channels(accept: (MappedChannelCandidate, String) -> Unit) {
        val groups = call("itv", "get_genres").rows().associate { it.string("id") to it.string("title") }
        val rows = call("itv", "get_all_channels").rows()
        if (rows.isEmpty()) throw IOException("Portal returned no live channels")
        for ((index, row) in rows.withIndex()) {
            val id = row.string("id")
            val command = row.string("cmd")
            val title = row.string("name")
            if (id.isBlank() || command.isBlank() || title.isBlank()) continue
            val epgId = row.string("xmltv_id").ifBlank { id }
            val logo = row.string("logo").takeIf { it.isNotBlank() }?.let { endpoint.resolve(it) }
                ?.toString()?.takeIf(StreamUrlResolver::isSafeHttpUrl).orEmpty()
            accept(MappedChannelCandidate(
                streamRef = "stalker:$id", tvgId = epgId, tvgName = title, title = title,
                rawGroup = groups[row.string("tv_genre_id")].orEmpty(), channelNumber = row.string("number").toIntOrNull(),
                logoUrl = logo, sortOrder = index,
            ), command)
        }
    }

    fun guide(sourceId: String, channelIds: Map<String, String>): List<EpgProgramEntity> {
        val guide = call("itv", "get_epg_info", mapOf("period" to "24")).asObject()
        val data = guide["data"] as? JsonObject ?: guide
        return buildList {
            for ((channelId, entries) in data) {
                val epgId = channelIds[channelId] ?: continue
                for (row in (entries as? JsonArray).orEmpty().filterIsInstance<JsonObject>()) {
                    val start = row.string("start_timestamp").toLongOrNull() ?: continue
                    val end = row.string("stop_timestamp").toLongOrNull() ?: continue
                    val title = row.string("name")
                    if (end > start && title.isNotBlank()) add(EpgProgramEntity(sourceId = sourceId,
                        tvgIdLower = epgId.lowercase(Locale.US), startEpochSec = start, endEpochSec = end, title = title,
                        description = row.string("descr"), normBlob = title.lowercase(Locale.US)))
                }
            }
        }
    }

    fun sportsReplays(sourceId: String, seal: (String) -> String): List<SportsReplayEntity> {
        val result = LinkedHashMap<String, SportsReplayEntity>()
        for (group in call("vod", "get_categories").rows()) {
            val category = group.string("title")
            if (!SportsReplayFilter.isSportsReplayCategory(category)) continue
            val categoryId = group.string("id").takeIf { it.isNotBlank() && it != "*" } ?: continue
            var seen = 0
            val pageKeys = mutableSetOf<String>()
            for (page in 1..200) {
                val reply = call("vod", "get_ordered_list", mapOf("category" to categoryId, "p" to page.toString()))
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
                    if (id.isBlank() || command.isBlank() || row.string("is_series") == "1" ||
                        (row["series"] as? JsonArray)?.isNotEmpty() == true || !SportsReplayFilter.isReplayItem(category, title)) continue
                    val key = SmartChannelMapper.makeDeterministicChannelId(sourceId, "stalker-replay:$id")
                    result[key] = SportsReplayEntity(replayId = key, sourceId = sourceId, title = title, categoryName = category,
                        streamRef = seal(command), normBlob = SmartChannelMapper.normalizeSearchBlob(title))
                }
                seen += rows.size
                if (result.size > 2000) throw IOException("Portal replay catalog exceeds the import limit")
                if ((total != null && seen >= total) || (total == null && (pageSize == null || rows.size < pageSize))) break
                if (page == 200) throw IOException("Incomplete portal replay catalog")
            }
        }
        return result.values.toList()
    }

    fun tune(command: String, replay: Boolean = false): ResolvedPlaybackRequest {
        val reply = call(if (replay) "vod" else "itv", "create_link", mapOf("cmd" to command, "series" to "", "forced_storage" to "0",
            "disable_ad" to "0", "download" to "0")).asObject()
        val link = reply.string("cmd").trim().removePrefix("ffmpeg ").removePrefix("ffrt ").removePrefix("auto ").trim()
        if (!StreamUrlResolver.isSafeHttpUrl(link)) throw IOException("Portal did not return a playable HTTP stream")
        // The streaming URL is a separate grant. Portal cookies and session tokens stay at the control endpoint.
        return ResolvedPlaybackRequest(link, agent)
    }

    private fun call(type: String, action: String, params: Map<String, String> = emptyMap(),
                     authenticated: Boolean = true, post: Boolean = false): JsonElement {
        val fields = mapOf("type" to type, "action" to action, "JsHttpRequest" to "1-xml") + params
        val builder = Request.Builder().header("User-Agent", agent)
            .header("Cookie", "mac=" + secrets.portalMac.uppercase(Locale.US) + "; stb_lang=en; timezone=UTC")
            .header("X-User-Agent", "Model: MAG254; Link: Ethernet")
        if (authenticated) builder.header("Authorization", "Bearer $token")
        if (post) {
            builder.url(endpoint).post(FormBody.Builder().apply { fields.forEach { (k,v) -> add(k,v) } }.build())
        } else builder.url(endpoint.newBuilder().apply { fields.forEach { (k,v) -> addQueryParameter(k,v) } }.build())
        val request = http.newCall(builder.build())
        SyncRequests.register(request)
        request.execute().use { response ->
            if (response.code == 404 || response.code == 405) throw MissingEndpoint()
            if (!response.isSuccessful) throw IOException("Portal $action failed (HTTP ${response.code})")
            val stream = response.body?.source() ?: throw IOException("Empty portal reply")
            if (stream.request(32L * 1024 * 1024 + 1)) throw IOException("Portal reply exceeds 32 MiB")
            val raw = stream.readUtf8().trimStart('\uFEFF', ' ', '\r', '\n', '\t')
            val root = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
            if (root == null && !authenticated && raw.startsWith("<")) throw MissingEndpoint()
            return root?.get("js")?.takeUnless { it is JsonNull } ?: throw IOException("Invalid reply to portal $action")
        }
    }

    private class MissingEndpoint : IOException()
    private fun JsonElement.asObject() = this as? JsonObject ?: throw IOException("Unexpected portal reply")
    private fun JsonObject.string(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
    private fun JsonElement.rows(): List<JsonObject> =
        ((this as? JsonObject)?.get("data") as? JsonArray ?: this as? JsonArray
            ?: throw IOException("Unexpected portal channel list")).filterIsInstance<JsonObject>()

    companion object {
        fun validMac(mac: String) = mac.matches(Regex("(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}"))
        fun endpoints(raw: String): List<HttpUrl> {
            val url = raw.trim().toHttpUrlOrNull()
            require(url != null && url.isHttps && url.username.isEmpty() && url.password.isEmpty() &&
                StreamUrlResolver.isSafeHttpUrl(url.toString())) { "Enter an HTTPS portal URL" }
            val path = url.encodedPath.trimEnd('/')
            if (path.endsWith(".php")) return listOf(url)
            val root = path.removeSuffix("/c")
            return listOf("portal.php", "server/load.php").map { url.newBuilder().encodedPath("$root/$it").build() }
        }
    }
}
