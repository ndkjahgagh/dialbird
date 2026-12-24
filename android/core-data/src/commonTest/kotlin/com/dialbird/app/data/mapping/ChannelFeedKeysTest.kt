package com.dialbird.app.data.mapping

import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.db.ChannelEntity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChannelFeedKeysTest {
    private val uk = channel("uk", "lin:BBC ONE@UK")
    private val ukCopy = channel("uk-copy", "lin:BBC ONE@UK", sourceId = "other")
    private val ie = channel("ie", "lin:BBC ONE@IE")
    private val untagged = channel("untagged", "lin:BBC ONE")
    private val unrelated = channel("unrelated", "lin:ITV@UK")
    private val catalog = listOf(uk, ukCopy, ie, untagged, unrelated)
    private val ids = catalog.groupBy({ it.canonicalKey }, { it.channelId }).mapValues { it.value.toSet() }

    private fun channel(id: String, key: String, sourceId: String = "source") =
        ChannelEntity(id, sourceId, "ref-$id", title = id, canonicalKey = key)

    private fun rules(vararg locks: String) = ParentRules(enabled = true, channels = locks.toSet())

    private fun ParentRules.lockedIds() = catalog.filterNot { allows(it) }.map { it.channelId }.toSet()

    @Test
    fun keysOfTaggedChannelsReduceToTheFormOlderReleasesStored() {
        fun key(title: String) =
            SmartChannelMapper.canonicalChannelIdentity(title, title, "", "Live TV", "visible", "", "").first
        assertEquals(key("US| Discovery"), ChannelFeedKeys.withoutRegion(key("UK| Discovery")))
        assertEquals("cs:WABC-D2", ChannelFeedKeys.withoutRegion("cs:WABC-D2@CA"))
        for (other in listOf("", "@UK", "lin:BBC ONE", "lin:BBC ONE@uk", "lin:BBC ONE@UKX", "dsp:row@UK")) {
            assertNull(ChannelFeedKeys.withoutRegion(other), other)
        }
    }

    @Test
    fun suffixFreeBookingMatchesOnlyItsOwnRow() {
        fun booked(channel: ChannelEntity, feed: String) =
            ChannelFeedKeys.isBookedChannel(channel, uk.channelId, uk.sourceId, feed)
        assertTrue(booked(uk, "lin:BBC ONE"))
        assertTrue(booked(uk, "lin:BBC ONE@UK"))
        assertFalse(booked(uk, "lin:BBC ONE@IE"))
        assertFalse(booked(uk, "lin:ITV"))
        assertFalse(booked(uk, ""))
        assertFalse(booked(ukCopy, "lin:BBC ONE"))
        assertFalse(booked(untagged.copy(channelId = uk.channelId), "lin:BBC ONE@UK"))
    }

    @Test
    fun suffixFreeLockStillBlocksEveryTaggedCopy() {
        val stored = rules("feed:lin:BBC ONE", "uk")
        assertEquals(setOf("uk", "uk-copy", "ie", "untagged"), stored.lockedIds())
        assertTrue(catalog.filter { it != unrelated }.all { stored.isChannelLocked(it, ids) })
        assertFalse(stored.isChannelLocked(unrelated, ids))
        assertEquals(setOf("uk", "uk-copy"), rules("feed:lin:BBC ONE@UK").lockedIds())
    }

    @Test
    fun clearingSuffixFreeLockOpensOnlyTheChosenFeed() {
        val cleared = rules("feed:lin:BBC ONE", "uk").toggleChannelLock(uk, ids)
        assertEquals(setOf("ie", "untagged"), cleared.lockedIds())
        assertFalse(cleared.isChannelLocked(uk, ids))
        val all = cleared.toggleChannelLock(ie, ids).toggleChannelLock(untagged, ids)
        assertEquals(emptySet(), all.channels)

        val fromUntagged = rules("feed:lin:BBC ONE", "uk").toggleChannelLock(untagged, ids)
        assertEquals(setOf("uk", "uk-copy", "ie"), fromUntagged.lockedIds())
    }

    @Test
    fun lockingAndClearingTheSameChannelRestoresTheRules() {
        for (channel in catalog + channel("keyless", "")) {
            val locked = rules("elsewhere").toggleChannelLock(channel, ids)
            assertTrue(locked.isChannelLocked(channel, ids))
            assertEquals(setOf("elsewhere"), locked.toggleChannelLock(channel, ids).channels)
        }
    }
}
