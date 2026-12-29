package com.dialbird.app.apple

import com.dialbird.app.MainUiState
import com.dialbird.app.data.mapping.CatalogSortPolicy

data class AppleGuideGroupRow(val name: String, val folded: String, val channelCount: Int)
data class AppleGuideHiddenRow(val channelId: String, val title: String, val bucket: String)

/** Project on Kotlin's side. Swift should receive only row data, never stream URLs or the complete preference map. */
object AppleGuideRows {
    fun groupPrefCount(state: MainUiState): Int = state.groupPrefs.size

    fun groups(state: MainUiState, cancelled: () -> Boolean): List<AppleGuideGroupRow> {
        val counts = mutableMapOf<String, Int>()
        for ((index, channel) in state.allEnabledChannels.withIndex()) {
            if (index % 1024 == 0 && cancelled()) return emptyList()
            val group = state.channelPrefs[channel.channelId]?.customGroup?.trim()?.ifEmpty { null } ?: channel.bucket
            if (group.isNotEmpty()) counts[group] = counts.getOrElse(group) { 0 } + 1
        }
        if (cancelled()) return emptyList()
        val rows = ArrayList<AppleGuideGroupRow>(counts.size)
        fun append(name: String) {
            val count = counts.remove(name) ?: return
            rows.add(AppleGuideGroupRow(name, CatalogSortPolicy.foldGroupKey(name), count))
        }
        state.buckets.forEach(::append)
        // Retain the visible catalog order and append hidden group names in deterministic order.
        counts.keys.sorted().forEach(::append)
        return rows
    }

    fun hidden(state: MainUiState, cancelled: () -> Boolean): List<AppleGuideHiddenRow> {
        if (state.channelPrefs.isEmpty()) return emptyList()
        val rows = mutableListOf<AppleGuideHiddenRow>()
        for ((index, channel) in state.allEnabledChannels.withIndex()) {
            if (index % 1024 == 0 && cancelled()) return emptyList()
            val pref = state.channelPrefs[channel.channelId] ?: continue
            if (!pref.hidden) continue
            val title = pref.customTitle?.trim()?.ifEmpty { null } ?: channel.title
            rows.add(AppleGuideHiddenRow(channel.channelId, title, channel.bucket))
        }
        return rows
    }
}
