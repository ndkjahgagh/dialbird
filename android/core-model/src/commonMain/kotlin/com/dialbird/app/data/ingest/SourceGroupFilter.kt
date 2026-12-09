package com.dialbird.app.data.ingest

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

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
    const val MAX_ALLOWED_GROUPS = 500
    const val UNGROUPED_LABEL = "(No group)"
    const val UNCATEGORIZED_LABEL = "Uncategorized"
    private const val UNGROUPED_KEY = "__dialbird_ungrouped__"
    private val json = Json { ignoreUnknownKeys = true }

    fun normalizeKey(rawGroup: String): String {
        val clean = rawGroup.trim()
        if (clean.isEmpty() ||
            clean.equals(UNGROUPED_LABEL, ignoreCase = true) ||
            clean.equals(UNCATEGORIZED_LABEL, ignoreCase = true) ||
            clean == UNGROUPED_KEY
        ) {
            return UNGROUPED_KEY
        }
        return clean.lowercase()
    }

    fun isUngrouped(rawGroup: String): Boolean = normalizeKey(rawGroup) == UNGROUPED_KEY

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
