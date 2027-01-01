package com.dialbird.app.recording

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity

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
