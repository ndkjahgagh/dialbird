package com.dialbird.app.store

import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.db.ChannelEntity

/**
 * One list of channels with every lookup built from that same list. It never changes, so a reader that keeps one
 * instance cannot mix two catalogues. Loaded catalogues include channels that parental rules block.
 */
class CatalogIndex(val channels: List<ChannelEntity>) {
    val byId: Map<String, ChannelEntity> = channels.associateBy { it.channelId }
    val byFeedKey: Map<String, List<ChannelEntity>> by lazy { channels.groupedBy { it.canonicalKey.trim() } }
    val byTvgIdLower: Map<String, List<ChannelEntity>> by lazy { channels.groupedBy { it.tvgIdLower } }

    /** Built once on first use, because normalizing every title of a large catalogue is slow. */
    val byNormTitle: Map<String, List<ChannelEntity>> by lazy {
        channels.groupedBy { ParentalGate.normalizeTitleForMatch(it.title) }
    }

    /** This index, or one for [fallback] while no catalogue has loaded. */
    fun ifEmpty(fallback: List<ChannelEntity>): CatalogIndex = if (channels.isEmpty()) CatalogIndex(fallback) else this

    companion object {
        val EMPTY = CatalogIndex(emptyList())

        private inline fun List<ChannelEntity>.groupedBy(key: (ChannelEntity) -> String): Map<String, List<ChannelEntity>> {
            val groups = HashMap<String, MutableList<ChannelEntity>>()
            for (ch in this) key(ch).let { if (it.isNotEmpty()) groups.getOrPut(it) { ArrayList(2) }.add(ch) }
            return groups
        }
    }
}

/** The shown channel list with each channel's position in it, published together. */
internal class VisibleIndex(val channels: List<ChannelEntity>) {
    val positions: Map<String, Int> = channelPositions(channels)
}

/** Each channel's position in [channels]; a repeated id keeps its first position. */
fun channelPositions(channels: List<ChannelEntity>): Map<String, Int> {
    val positions = HashMap<String, Int>(channels.size * 4 / 3 + 1)
    for (i in channels.indices.reversed()) positions[channels[i].channelId] = i
    return positions
}
