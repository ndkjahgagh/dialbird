package com.dialbird.app.data.ingest

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.Locale

data class SourceGroupSummary(
    val groupName: String,
    val channelCount: Int,
)

/**
 * Selective channel-group import filter persisted per source (`PlaylistSourceEntity.includedGroupsJson`).
 * When null or empty, all groups from the source are imported. When non-empty, only channels whose
 * trimmed `rawGroup` matches one of the selected group names (case-insensitively) are ingested into Room.
 */
object SourceGroupFilter {
    private const val MAX_ALLOWED_GROUPS = 500
    private val json = Json { ignoreUnknownKeys = true }

    fun normalizeKey(rawGroup: String): String =
        rawGroup.trim().lowercase(Locale.US)

    fun parseDisplayGroups(includedGroupsJson: String?): List<String> {
        val raw = includedGroupsJson?.trim().orEmpty()
        if (raw.isEmpty()) return emptyList()
        return runCatching {
            json.decodeFromString<List<String>>(raw)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinctBy { normalizeKey(it) }
                .take(MAX_ALLOWED_GROUPS)
        }.getOrDefault(emptyList())
    }

    fun parseAllowedKeys(includedGroupsJson: String?): Set<String> =
        parseDisplayGroups(includedGroupsJson)
            .mapTo(LinkedHashSet()) { normalizeKey(it) }

    fun encodeAllowedGroups(groups: Collection<String>): String? {
        val clean = groups
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { normalizeKey(it) }
            .take(MAX_ALLOWED_GROUPS)
        if (clean.isEmpty()) return null
        return json.encodeToString(clean)
    }

    fun shouldInclude(rawGroup: String, allowedKeys: Set<String>): Boolean {
        if (allowedKeys.isEmpty()) return true
        return normalizeKey(rawGroup) in allowedKeys
    }
}
