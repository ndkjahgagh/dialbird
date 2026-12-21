package com.dialbird.app.data.ingest

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

data class SourceGroupSummary(
    val groupName: String,
    /** -1 when the provider exposes category names without channel counts. */
    val channelCount: Int,
)

/**
 * Selective channel-group import filter persisted per source (`PlaylistSourceEntity.includedGroupsJson`).
 * When null or empty, all groups from the source are imported. When non-empty, only channels whose
 * trimmed `rawGroup` matches one of the selected group names (case-insensitively) are ingested into Room.
 */
object SourceGroupFilter {
    // M27: High DoS-guard ceiling well above real IPTV provider group counts (~500-2,000) so selective imports never silently drop groups.
    const val MAX_ALLOWED_GROUPS = 5_000
    const val UNGROUPED_LABEL = "(No group)"
    const val UNCATEGORIZED_LABEL = "Uncategorized"
    private const val UNGROUPED_KEY = "__dialbird_ungrouped__"
    /**
     * Sentinel key emitted by [parseAllowedKeys] when a non-blank `includedGroupsJson` payload fails
     * JSON decoding, ensuring [shouldInclude] fails CLOSED instead of importing all excluded groups.
     */
    const val INVALID_FILTER_SENTINEL = "\u0000__dialbird_invalid_filter__"
    private val json = Json { ignoreUnknownKeys = true }

    fun normalizeKey(rawGroup: String): String {
        val clean = rawGroup.trim()
        if (clean.isEmpty() ||
            clean.equals(UNGROUPED_LABEL, ignoreCase = true) ||
            clean.equals(UNCATEGORIZED_LABEL, ignoreCase = true) ||
            clean.equals(UNGROUPED_KEY, ignoreCase = true)
        ) {
            return UNGROUPED_KEY
        }
        return clean.lowercase()
    }

    fun isUngrouped(rawGroup: String): Boolean = normalizeKey(rawGroup) == UNGROUPED_KEY

    fun isCorruptFilter(includedGroupsJson: String?): Boolean {
        val raw = includedGroupsJson?.trim().orEmpty()
        if (raw.isEmpty()) return false
        return INVALID_FILTER_SENTINEL in parseAllowedKeys(raw)
    }

    fun parseDisplayGroups(includedGroupsJson: String?): List<String> {
        val raw = includedGroupsJson?.trim().orEmpty()
        if (raw.isEmpty()) return emptyList()
        return runCatching {
            json.decodeFromString<List<String>>(raw)
                .map { it.trim() }
                .filter { it.isNotEmpty() && it != INVALID_FILTER_SENTINEL }
                .distinctBy { normalizeKey(it) }
                .take(MAX_ALLOWED_GROUPS)
        }.getOrDefault(emptyList())
    }

    fun parseAllowedKeys(includedGroupsJson: String?): Set<String> {
        val raw = includedGroupsJson?.trim().orEmpty()
        if (raw.isEmpty()) return emptySet()
        val parsed = runCatching { json.decodeFromString<List<String>>(raw) }.getOrNull()
            ?: return setOf(INVALID_FILTER_SENTINEL)
        val keys = parsed
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != INVALID_FILTER_SENTINEL }
            .map { normalizeKey(it) }
            .distinct()
            .take(MAX_ALLOWED_GROUPS + 1)
            .toCollection(LinkedHashSet())
        // A nonempty list of invalid values must not silently turn into Import All.
        if ((parsed.isNotEmpty() && keys.isEmpty()) || keys.size > MAX_ALLOWED_GROUPS) {
            return setOf(INVALID_FILTER_SENTINEL)
        }
        return keys
    }

    fun encodeAllowedGroups(groups: Collection<String>): String? {
        val clean = groups
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != INVALID_FILTER_SENTINEL }
            .distinctBy { normalizeKey(it) }
            .take(MAX_ALLOWED_GROUPS)
        if (clean.isEmpty()) return null
        return json.encodeToString(clean)
    }

    fun shouldInclude(rawGroup: String, allowedKeys: Set<String>): Boolean {
        if (allowedKeys.isEmpty()) return true
        if (INVALID_FILTER_SENTINEL in allowedKeys) return false
        return normalizeKey(rawGroup) in allowedKeys
    }
}
