package com.dialbird.app.recording

import com.dialbird.app.data.db.ChannelDao
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.mapping.ChannelFeedKeys
import com.dialbird.app.data.mapping.SmartChannelMapper

const val RECORDING_FEED_PAGE_SIZE = 32

/**
 * Resolves the live [ChannelEntity] to record for [booking], supporting direct ID validation,
 * paginated feed-key rescue with subchannel network compatibility, and blank-feed title fallback.
 *
 * When [sources] is non-null, verifies [booking.sourceId] and every replacement candidate belong
 * to an enabled source and prioritizes same-source candidates within each page.
 * When [allowNormalizedTitleFallback] is true (Desktop/companion), blank-feed rescues fall back
 * to [normalizeTitle] matching with `distinctBy(canonicalKey)` disambiguation when exact title
 * matching finds no row; when false (Android), blank-feed rescues require a unique exact title.
 */
suspend fun resolveRecordingChannel(
    booking: Recording,
    sources: List<PlaylistSourceEntity>? = null,
    direct: ChannelEntity?,
    replacements: suspend (offset: Int) -> List<ChannelEntity>,
    allowNormalizedTitleFallback: Boolean = false,
    normalizeTitle: (String) -> String = { it.trim().lowercase() },
    allowed: suspend (ChannelEntity) -> Boolean,
): ChannelEntity? {
    val enabled = sources?.filter { it.enabled }?.mapTo(HashSet()) { it.id }
    if (enabled != null && booking.sourceId !in enabled) return null
    val feed = booking.feedKey.trim()
    val title = booking.channelTitle.trim()
    fun matchesTitle(channel: ChannelEntity) =
        title.isNotEmpty() && channel.title.trim().equals(title, ignoreCase = true)

    // The booking was approved when scheduled. A profile switch alone must not prevent its capture.
    if (direct != null && direct.channelId == booking.channelId && direct.sourceId == booking.sourceId) {
        val matches = if (feed.isEmpty()) {
            matchesTitle(direct)
        } else {
            ChannelFeedKeys.isBookedChannel(direct, booking.channelId, booking.sourceId, feed)
        }
        if (matches) return direct
    }

    // A lineup refresh can recycle IDs. A conflicting feed cannot be rescued by a similar title.
    if (feed.isEmpty()) {
        if (title.isEmpty()) return null
        val sameSource = replacements(0).filter { it.sourceId == booking.sourceId }
        if (!allowNormalizedTitleFallback) {
            return sameSource.singleOrNull(::matchesTitle)?.takeIf { allowed(it) }
        }
        val exact = sameSource.filter(::matchesTitle)
        val matches = exact.ifEmpty {
            val target = normalizeTitle(title)
            if (target.isEmpty()) return null
            sameSource.filter { normalizeTitle(it.title) == target }
        }
        if (matches.distinctBy { it.canonicalKey.ifBlank { it.channelId } }.size != 1) return null
        return matches.firstOrNull { allowed(it) }
    }

    // The DAO puts the booked provider first. A whole page of blocked peers is
    // not evidence that every matching station is unavailable.
    val bookedNet = if (feed.startsWith("cs:") && title.isNotEmpty()) {
        SmartChannelMapper.detectSubchannelNetwork(title)
    } else {
        ""
    }
    var offset = 0
    while (true) {
        val page = replacements(offset)
        val candidates = page.filter { cand ->
            if (cand.canonicalKey != feed) return@filter false
            if (enabled != null && cand.sourceId !in enabled) return@filter false
            if (bookedNet.isNotEmpty()) {
                val candNet = SmartChannelMapper.detectSubchannelNetwork(cand.title)
                if (candNet.isNotEmpty() && candNet != bookedNet) return@filter false
            }
            true
        }
        val match = candidates.firstOrNull { it.sourceId == booking.sourceId && allowed(it) }
            ?: candidates.firstOrNull { it.sourceId != booking.sourceId && allowed(it) }
        if (match != null || page.size < RECORDING_FEED_PAGE_SIZE) return match
        offset += page.size
    }
}

/**
 * Loads ranked canonical backup failover candidates for [feed] from other enabled sources,
 * rechecking hydrated rows against concurrent playlist sync races and subchannel-network mismatches.
 */
suspend fun ChannelDao.recordingBackupCandidates(
    feed: String,
    excludeSourceId: String,
    limit: Int,
    targetTitle: String = "",
    excludeChannelIds: Set<String> = emptySet(),
): List<ChannelEntity> {
    val rawIds = getBackupCandidateIdsByCanonicalKey(feed, excludeSourceId, limit)
    val ids = if (excludeChannelIds.isEmpty()) rawIds else rawIds.filterNot { it in excludeChannelIds }
    if (ids.isEmpty()) return emptyList()
    val rows = getByIds(ids).associateBy { it.channelId }
    val targetNet = if (feed.startsWith("cs:") && targetTitle.isNotBlank()) {
        SmartChannelMapper.detectSubchannelNetwork(targetTitle)
    } else {
        ""
    }
    // Recheck the rows in case another sync ran between the indexed lookup and hydration.
    return ids.mapNotNull(rows::get).filter { cand ->
        if (cand.canonicalKey != feed || cand.sourceId == excludeSourceId) return@filter false
        if (targetNet.isNotEmpty()) {
            val candNet = SmartChannelMapper.detectSubchannelNetwork(cand.title)
            if (candNet.isNotEmpty() && candNet != targetNet) return@filter false
        }
        true
    }
}

/** Blocked pins never re-enter as automatic candidates. Source priority cannot override a saved choice. */
suspend fun orderedRecordingPeers(
    primaryId: String,
    sources: List<PlaylistSourceEntity>,
    pinnedIds: List<String>,
    lookup: suspend (String) -> ChannelEntity?,
    canonical: List<ChannelEntity>,
    allows: suspend (ChannelEntity) -> Boolean,
): List<Pair<ChannelEntity, PlaylistSourceEntity>> {
    val enabled = sources.filter { it.enabled }.associateBy { it.id }
    val seen = hashSetOf(primaryId)
    val peers = mutableListOf<Pair<ChannelEntity, PlaylistSourceEntity>>()
    suspend fun consider(channel: ChannelEntity) {
        val source = enabled[channel.sourceId] ?: return
        if (allows(channel)) peers.add(channel to source)
    }
    for (id in pinnedIds) {
        if (seen.add(id)) lookup(id)?.let { consider(it) }
    }
    val limit = peers.size + 2
    for (channel in canonical) {
        if (peers.size >= limit) break
        if (seen.add(channel.channelId)) consider(channel)
    }
    return peers
}
