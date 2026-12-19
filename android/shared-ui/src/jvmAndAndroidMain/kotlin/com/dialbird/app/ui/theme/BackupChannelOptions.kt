package com.dialbird.app.ui.theme

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.sports.ChannelDirectoryPolicy

private const val BACKUP_RESULT_LIMIT = 12
private val querySeparator = Regex("\\s+")

// Names are user-editable. A pasted link must not become a label or a searchable provider.
private fun safeName(text: String): String = text.trim().takeUnless {
    "://" in it || "//" in it || it.contains("www.", ignoreCase = true) ||
        '@' in it || ('/' in it && ('.' in it || ':' in it)) || ('?' in it && '=' in it)
}.orEmpty()

internal fun backupProviderNames(sources: List<PlaylistSourceEntity>, fallback: String): Map<String, String> {
    val names = sources.filter { it.enabled }.associate { it.id to safeName(it.name).ifBlank { fallback } }
    val counts = names.values.groupingBy { it.lowercase() }.eachCount()
    val ordinals = mutableMapOf<String, Int>()
    return names.mapValues { (_, name) ->
        val key = name.lowercase()
        if (counts.getValue(key) == 1) name else {
            val index = ordinals.getOrDefault(key, 0) + 1
            ordinals[key] = index
            "$name #$index"
        }
    }
}

internal fun backupChannelLabel(channel: ChannelEntity, providers: Map<String, String>, isRtl: Boolean): String {
    val title = safeName(channel.title).ifBlank { safeName(channel.callSign) }.ifBlank { "—" }
    return buildList {
        providers[channel.sourceId]?.let { add(it) }
        add(title)
        if (channel.heightPx > 0) add(ChannelDirectoryPolicy.formatQualityBadge(channel.heightPx, channel.fpsTier))
    }.joinToString(" · ") { LocaleFormatters.bidiWrap(it, isRtl) }
}

internal fun rankedBackupChannels(
    primary: ChannelEntity,
    channels: List<ChannelEntity>,
    providers: Map<String, String>,
    query: String,
    sourceTypeById: Map<String, String> = emptyMap(),
    include: (ChannelEntity) -> Boolean = { true },
): List<ChannelEntity> {
    val words = query.trim().split(querySeparator).filter { it.isNotEmpty() }
    // Match provider words once per source, then match remaining words on the title or call sign.
    val remaining = providers.mapValues { (_, name) -> words.filterNot { name.contains(it, ignoreCase = true) } }
    val hasKey = primary.canonicalKey.isNotBlank()
    val order = compareByDescending<ChannelEntity> { hasKey && it.canonicalKey == primary.canonicalKey }
        .thenByDescending { it.sourceId != primary.sourceId }
        .thenBy { it.title }
    // Keep only the best twelve. Insert after ties to retain the original catalogue order.
    val best = ArrayList<ChannelEntity>(BACKUP_RESULT_LIMIT)
    if (words.isEmpty()) {
        val allowed = channels.filter { it.channelId != primary.channelId && include(it) }
        val suggested = com.dialbird.app.data.mapping.BackupSuggestionEngine.suggestBackups(
            target = primary,
            candidates = allowed,
            sourceTypeById = sourceTypeById,
            minScore = 0.5,
            limit = 5,
        )
        for (s in suggested) {
            if (best.none { it.channelId == s.channel.channelId }) best.add(s.channel)
        }
    }
    for (candidate in channels) {
        if (candidate.channelId == primary.channelId) continue
        if (best.any { it.channelId == candidate.channelId }) continue
        val terms = remaining[candidate.sourceId] ?: words
        if (terms.any { !candidate.title.contains(it, true) && !candidate.callSign.contains(it, true) }) continue
        if (!include(candidate)) continue
        var index = best.size
        val floor = if (words.isEmpty()) minOf(best.size, 5) else 0
        while (index > floor && order.compare(candidate, best[index - 1]) < 0) index--
        if (index == BACKUP_RESULT_LIMIT) continue
        if (best.size == BACKUP_RESULT_LIMIT) best.removeAt(best.lastIndex)
        best.add(index, candidate)
    }
    return best
}
