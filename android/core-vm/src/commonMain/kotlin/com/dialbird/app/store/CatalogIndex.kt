package com.dialbird.app.store

import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.db.ChannelEntity
import kotlin.concurrent.Volatile

/**
 * One list of channels with every lookup built from that same list. It never changes, so a reader that keeps one
 * instance cannot mix two catalogues. Loaded catalogues include channels that parental rules block.
 */
class CatalogIndex(val channels: List<ChannelEntity>) {
    val byId: Map<String, ChannelEntity> = channels.associateBy { it.channelId }
    private val byFeedKeyLazy: Lazy<Map<String, List<ChannelEntity>>> =
        lazy { channels.groupedBy { it.canonicalKey.trim() } }
    private val byTvgIdLowerLazy: Lazy<Map<String, List<ChannelEntity>>> =
        lazy { channels.groupedBy { it.tvgIdLower } }

    /** Built once on first use, because normalizing every title of a large catalogue is slow. */
    private val byNormTitleLazy: Lazy<Map<String, List<ChannelEntity>>> =
        lazy { channels.groupedBy { ParentalGate.normalizeTitleForMatch(it.title) } }

    private val dispatcharrByKey by lazy {
        channels.groupedBy { ch ->
            com.dialbird.app.data.ingest.DispatcharrUrls.channelKeyFromStreamUrl(ch.streamRef)
                ?.let { ch.sourceId + "|" + it }.orEmpty()
        }
    }

    internal fun dispatcharrChannels(sourceId: String, key: String): List<ChannelEntity> =
        dispatcharrByKey[sourceId + "|" + key].orEmpty()

    val byFeedKey: Map<String, List<ChannelEntity>> get() = byFeedKeyLazy.value
    val byTvgIdLower: Map<String, List<ChannelEntity>> get() = byTvgIdLowerLazy.value
    val byNormTitle: Map<String, List<ChannelEntity>> get() = byNormTitleLazy.value

    internal val isByFeedKeyInitialized: Boolean get() = byFeedKeyLazy.isInitialized()
    internal val isByTvgIdLowerInitialized: Boolean get() = byTvgIdLowerLazy.isInitialized()
    internal val isByNormTitleInitialized: Boolean get() = byNormTitleLazy.isInitialized()

    /** Pre-warms live-tune lookup maps off Main without eagerly normalizing all channel titles. */
    internal fun prewarmPlaybackLookups() {
        if (channels.isEmpty()) return
        byFeedKeyLazy.value
        byTvgIdLowerLazy.value
    }

    /** This index, or one for [fallback] while no catalogue has loaded. */
    fun ifEmpty(fallback: List<ChannelEntity>): CatalogIndex = if (channels.isEmpty()) CatalogIndex(fallback) else this

    companion object {
        val EMPTY = CatalogIndex(emptyList())

        /** Build expensive title groups on the catalogue worker before the first interactive tune. */
        internal fun forPlayback(channels: List<ChannelEntity>): CatalogIndex = CatalogIndex(channels).also {
            if (channels.size >= 500) {
                it.prewarmPlaybackLookups()
                it.byNormTitle
            }
        }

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

    // Keep navigation slices with the list that produced them. A refreshed catalogue
    // can release all the old rows even if the user never visits that bucket again.
    @Volatile private var favoriteSlice: Pair<Set<String>, List<ChannelEntity>>? = null
    @Volatile private var bucketSlice: Pair<String, List<ChannelEntity>>? = null

    fun favorites(ids: Set<String>): List<ChannelEntity> {
        favoriteSlice?.let { if (it.first === ids) return it.second }
        // Preserve favorite order and use the first visible row for duplicate IDs.
        val result = ids.mapNotNull { id -> positions[id]?.let { channels[it] } }
        favoriteSlice = ids to result
        return result
    }

    fun inBucket(bucket: String): List<ChannelEntity> {
        bucketSlice?.let { if (it.first == bucket) return it.second }
        val result = channels.filter { it.bucket == bucket }
        bucketSlice = bucket to result
        return result
    }
}

/** Each channel's position in [channels]; a repeated id keeps its first position. */
fun channelPositions(channels: List<ChannelEntity>): Map<String, Int> {
    val positions = HashMap<String, Int>(channels.size * 4 / 3 + 1)
    for (i in channels.indices.reversed()) positions[channels[i].channelId] = i
    return positions
}
