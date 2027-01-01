package com.dialbird.app.data.mapping

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.RecordingChannelRow

/**
 * Compares feed keys stored in bookings and parental locks with current channel keys.
 *
 * [SmartChannelMapper.canonicalChannelIdentity] appends `@CC` for channels tagged with a non-US country,
 * and 3.8.1 (A8) refined prefix stripping, noise words, subchannel suffixes, and `SPORT`/`SPORTS` folding.
 * Keys stored by 3.8.0 and earlier have to stay recognised without risking cross-country substitutions.
 */
object ChannelFeedKeys {
    private const val REGION_SUFFIX_LENGTH = 3
    private val REGION_KEY_PREFIXES = listOf("lin:", "cs:", "ev:", "id:")

    /** The key an older release stored for [canonicalKey], or null when the key carries no country suffix. */
    fun withoutRegion(canonicalKey: String): String? {
        val end = canonicalKey.length - REGION_SUFFIX_LENGTH
        if (end <= 0 || canonicalKey[end] != '@') return null
        if (canonicalKey[end + 1] !in 'A'..'Z' || canonicalKey[end + 2] !in 'A'..'Z') return null
        if (REGION_KEY_PREFIXES.none { canonicalKey.startsWith(it) }) return null
        return canonicalKey.substring(0, end)
    }

    /** The canonical key that Dialbird 3.8.0 computed for [channel]. */
    fun previousCanonicalKey(channel: ChannelEntity): String =
        SmartChannelMapper.legacyCanonicalKey380(channel)

    /** The canonical key that Dialbird 3.8.0 computed for [row] without allocating a full [ChannelEntity]. */
    fun previousCanonicalKey(row: RecordingChannelRow): String =
        SmartChannelMapper.legacyCanonicalKey380(
            channelId = row.channelId,
            title = row.title,
            tvgName = row.tvgName,
            bucket = row.bucket,
            rawGroup = row.rawGroup,
            callSign = row.callSign,
            canonicalKey = row.canonicalKey,
        )

    /** True when [feedKey] matches [channel]'s current key, its 3.8.0 key, or either form without `@CC`. */
    fun matchesLegacyOrCurrent(channel: ChannelEntity, feedKey: String): Boolean {
        if (feedKey.isEmpty()) return false
        if (channel.canonicalKey == feedKey || withoutRegion(channel.canonicalKey) == feedKey) return true
        val prev = previousCanonicalKey(channel)
        return prev == feedKey || withoutRegion(prev) == feedKey
    }

    /**
     * True when [channel] is still the station booked under [feedKey]. The suffix-free and 3.8.0 forms are
     * accepted only for the booked row itself, so a same-named station from another country is never substituted.
     */
    fun isBookedChannel(channel: ChannelEntity, channelId: String, sourceId: String, feedKey: String): Boolean =
        channel.channelId == channelId && channel.sourceId == sourceId && matchesLegacyOrCurrent(channel, feedKey)
}
