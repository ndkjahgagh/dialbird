package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.UrlSecurityPolicy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Clean-room adapter for community `TXT #genre#` and JSON channel-array playlists (Tier 2A #32).
 * Applies SSRF/URL safety checks and folds duplicate `(group, name)` entries into ordered URI lists.
 */
object CommunityPlaylistAdapter {
    data class CommunityChannelEntry(
        val group: String,
        val name: String,
        val uris: List<String>,
    )

    private val json = Json { ignoreUnknownKeys = true }

    fun parseAuto(rawText: String, allowPrivateLan: Boolean = false): List<CommunityChannelEntry> {
        val trimmed = rawText.trim { it == '\uFEFF' || it.isWhitespace() }
        if (trimmed.isEmpty()) return emptyList()
        return if (trimmed.startsWith("[")) {
            parseJsonArray(trimmed, allowPrivateLan)
        } else {
            parseGenreText(trimmed, allowPrivateLan)
        }
    }

    fun parseGenreText(rawText: String, allowPrivateLan: Boolean = false): List<CommunityChannelEntry> {
        var currentGroup = "General"
        val folded = LinkedHashMap<Pair<String, String>, LinkedHashSet<String>>()
        for (rawLine in rawText.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val commaIdx = line.indexOf(',')
            if (commaIdx <= 0) continue
            val left = line.substring(0, commaIdx).trim()
            val right = line.substring(commaIdx + 1).trim()
            if (right.equals("#genre#", ignoreCase = true)) {
                if (left.isNotEmpty()) currentGroup = left.take(80)
                continue
            }
            val safeName = left.take(120)
            if (safeName.isEmpty()) continue
            val urls = right.split('#').map { it.trim() }.filter { isAllowedStreamUrl(it, allowPrivateLan) }
            if (urls.isEmpty()) continue
            val set = folded.getOrPut(currentGroup to safeName) { LinkedHashSet() }
            set.addAll(urls)
        }
        return folded.map { (key, uris) ->
            CommunityChannelEntry(group = key.first, name = key.second, uris = uris.toList())
        }
    }

    fun parseJsonArray(rawJson: String, allowPrivateLan: Boolean = false): List<CommunityChannelEntry> {
        val arr = runCatching { json.parseToJsonElement(rawJson) }.getOrNull() as? JsonArray ?: return emptyList()
        val folded = LinkedHashMap<Pair<String, String>, LinkedHashSet<String>>()
        for (el in arr) {
            val obj = el as? JsonObject ?: continue
            val name = (obj["name"] ?: obj["title"]).textValue()?.take(120).orEmpty()
            if (name.isEmpty()) continue
            val group = (obj["group"] ?: obj["category"]).textValue()?.take(80).orEmpty().ifEmpty { "General" }
            val candidates = ArrayList<String>()
            (obj["url"] ?: obj["uri"]).textValue()?.let(candidates::add)
            (obj["urls"] as? JsonArray)?.forEach { item ->
                item.textValue()?.let(candidates::add)
            }
            val valid = candidates.filter { isAllowedStreamUrl(it, allowPrivateLan) }
            if (valid.isEmpty()) continue
            val set = folded.getOrPut(group to name) { LinkedHashSet() }
            set.addAll(valid)
        }
        return folded.map { (key, uris) ->
            CommunityChannelEntry(group = key.first, name = key.second, uris = uris.toList())
        }
    }

    private fun JsonElement?.textValue(): String? = (this as? JsonPrimitive)?.contentOrNull?.trim()

    private fun isAllowedStreamUrl(url: String, allowPrivateLan: Boolean): Boolean {
        val cleanUrl = url.substringBefore('|').trim()
        return if (allowPrivateLan) UrlSecurityPolicy.isSafeHttpUrl(cleanUrl) else UrlSecurityPolicy.isPublicNonLanHttpUrl(cleanUrl)
    }
}
