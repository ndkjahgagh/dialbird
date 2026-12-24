package com.dialbird.app.recording

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelDao
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.mapping.ChannelFeedKeys
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.player.MultiViewBudgetPolicy

/** Stream numbers are provider-local. Keep the primary account fixed across admission, tuning and mirrors. */
internal class RecordingProvider(
    val channel: ChannelEntity,
    sources: List<PlaylistSourceEntity>,
    private val readSecrets: (String) -> SourceSecrets,
) {
    val source = sources.single { it.enabled && it.id == channel.sourceId }
    val secrets = readSecrets(source.id)
    val groups = MultiViewBudgetPolicy.groupAccounts(sources, ::secretsFor)
    val quota = ProviderQuota.forSource(source.id, sources, groups)

    fun secretsFor(id: String) = if (id == source.id) secrets else readSecrets(id)

    fun playbackRequest(userAgent: String) =
        StreamUrlResolver.resolveLivePlayback(channel, source, secrets, userAgent)
}

internal const val RECORDING_FEED_PAGE_SIZE = 32

internal suspend fun resolveRecordingChannel(
    booking: Recording,
    sources: List<PlaylistSourceEntity>,
    direct: ChannelEntity?,
    replacements: suspend (offset: Int) -> List<ChannelEntity>,
    allowed: suspend (ChannelEntity) -> Boolean,
): ChannelEntity? {
    val enabled = sources.filter { it.enabled }.mapTo(HashSet()) { it.id }
    if (booking.sourceId !in enabled) return null
    val feed = booking.feedKey
    fun matchesTitle(channel: ChannelEntity) =
        booking.channelTitle.isNotBlank() && channel.title.trim().equals(booking.channelTitle.trim(), ignoreCase = true)

    // The booking was approved when scheduled. A profile switch alone must not prevent its capture.
    if (direct != null && direct.channelId == booking.channelId && direct.sourceId == booking.sourceId) {
        val matches = if (feed.isBlank()) {
            matchesTitle(direct)
        } else {
            ChannelFeedKeys.isBookedChannel(direct, booking.channelId, booking.sourceId, feed)
        }
        if (matches) return direct
    }

    // A lineup refresh can recycle IDs. A conflicting feed cannot be rescued by a similar title.
    if (feed.isBlank()) {
        if (booking.channelTitle.isBlank()) return null
        return replacements(0).singleOrNull {
            it.sourceId == booking.sourceId && matchesTitle(it)
        }?.takeIf { allowed(it) }
    }
    // The DAO puts the booked provider first. A whole page of blocked peers is
    // not evidence that every matching station is unavailable.
    val bookedNet = if (feed.startsWith("cs:") && booking.channelTitle.isNotBlank()) {
        SmartChannelMapper.detectSubchannelNetwork(booking.channelTitle)
    } else ""
    var offset = 0
    while (true) {
        val page = replacements(offset)
        val candidates = page.filter { cand ->
            if (cand.canonicalKey != feed || cand.sourceId !in enabled) return@filter false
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

internal suspend fun ChannelDao.recordingBackupCandidates(
    feed: String,
    excludeSourceId: String,
    limit: Int,
    targetTitle: String = "",
): List<ChannelEntity> {
    val ids = getBackupCandidateIdsByCanonicalKey(feed, excludeSourceId, limit)
    val rows = getByIds(ids).associateBy { it.channelId }
    val targetNet = if (feed.startsWith("cs:") && targetTitle.isNotBlank()) {
        SmartChannelMapper.detectSubchannelNetwork(targetTitle)
    } else ""
    // Recheck the rows in case another sync ran between the indexed lookup and hydration.
    return ids.mapNotNull { rows[it] }.filter { cand ->
        if (cand.canonicalKey != feed || cand.sourceId == excludeSourceId) return@filter false
        if (targetNet.isNotEmpty()) {
            val candNet = SmartChannelMapper.detectSubchannelNetwork(cand.title)
            if (candNet.isNotEmpty() && candNet != targetNet) return@filter false
        }
        true
    }
}
