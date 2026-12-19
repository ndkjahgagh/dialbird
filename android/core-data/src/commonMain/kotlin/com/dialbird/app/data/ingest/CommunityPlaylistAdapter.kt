package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.UrlSecurityPolicy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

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
        val trimmed = rawText.trim()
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
        val arr = runCatching { json.parseToJsonElement(rawJson).jsonArray }.getOrNull() ?: return emptyList()
        val folded = LinkedHashMap<Pair<String, String>, LinkedHashSet<String>>()
        for (el in arr) {
            val obj = runCatching { el.jsonObject }.getOrNull() ?: continue
            val name = (obj["name"] ?: obj["title"])?.jsonPrimitive?.content?.trim()?.take(120).orEmpty()
            val group = (obj["group"] ?: obj["category"])?.jsonPrimitive?.content?.trim()?.take(80).orEmpty().ifEmpty { "General" }
            if (name.isEmpty()) continue
            val candidates = ArrayList<String>()
            (obj["url"] ?: obj["uri"])?.jsonPrimitive?.content?.trim()?.let(candidates::add)
            obj["urls"]?.let { uEl ->
                runCatching { uEl.jsonArray }.getOrNull()?.forEach { item ->
                    runCatching { item.jsonPrimitive.content.trim() }.getOrNull()?.let(candidates::add)
                }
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

    private fun isAllowedStreamUrl(url: String, allowPrivateLan: Boolean): Boolean =
        if (allowPrivateLan) UrlSecurityPolicy.isSafeHttpUrl(url) else UrlSecurityPolicy.isPublicNonLanHttpUrl(url)
}
