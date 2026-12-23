package com.dialbird.app.data.mapping

import com.dialbird.app.data.db.ChannelEntity

/**
 * Compares feed keys stored in bookings and parental locks with current channel keys.
 *
 * [SmartChannelMapper.canonicalChannelIdentity] appends `@CC` for channels tagged with a non-US country.
 * Keys stored by older releases have no such suffix, so both forms have to be recognised.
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

    /**
     * True when [channel] is still the station booked under [feedKey]. The suffix-free form is accepted only
     * for the booked row itself, so a same-named station from another country is never substituted.
     */
    fun isBookedChannel(channel: ChannelEntity, channelId: String, sourceId: String, feedKey: String): Boolean =
        channel.channelId == channelId && channel.sourceId == sourceId && feedKey.isNotEmpty() &&
            (channel.canonicalKey == feedKey || withoutRegion(channel.canonicalKey) == feedKey)
}
