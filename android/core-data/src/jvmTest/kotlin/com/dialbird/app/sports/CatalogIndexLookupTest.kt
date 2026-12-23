package com.dialbird.app.sports

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import kotlin.test.Test
import kotlin.test.assertEquals

class CatalogIndexLookupTest {
    /** Counts full passes over the catalogue. */
    private class CountingChannels(private val rows: List<ChannelEntity>) : AbstractList<ChannelEntity>() {
        var passes = 0
        override val size: Int get() = rows.size
        override fun get(index: Int): ChannelEntity = rows[index]
        override fun iterator(): Iterator<ChannelEntity> {
            passes++
            return rows.iterator()
        }
    }

    private fun source(id: String, priority: Int) = PlaylistSourceEntity(
        id = id, name = id, sourceType = SourceType.M3U_PLAYLIST.name,
        classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name, priority = priority,
    )

    private fun channel(id: String, sourceId: String) = ChannelEntity(
        channelId = id, sourceId = sourceId, streamRef = "https://example.com/$id.ts", title = "WABC New York",
        canonicalKey = "wabc", callSign = "WABC", network = "ABC", bucket = "Local TV",
        normBlob = "WABC NEW YORK", paddedBlob = " WABC NEW YORK ",
    )

    @Test
    fun failoverDoesNotBuildTheGameMatchingLookups() {
        val target = channel("target", "a")
        val channels = CountingChannels(listOf(target, channel("peer-b", "b"), channel("peer-c", "c")))
        val index = SportsChannelMatcher.CatalogIndex(
            channels = channels,
            sourcesById = listOf(source("a", 1), source("b", 2), source("c", 3)).associateBy { it.id },
            epgBySourceAndTvgIdLower = emptyMap(),
            epgByTvgIdLower = emptyMap(),
            queryProgramsOnDemand = true,
        )
        assertEquals(listOf("peer-b", "peer-c"), index.getFailoverPeers(target, setOf("target")).map { it.channelId })
        assertEquals(1, channels.passes)

        val ids = listOf("target", "peer-b", "peer-c")
        assertEquals(ids, index.byCallSign.getValue("WABC").map { it.channelId })
        assertEquals(ids, index.visibleByNetwork.values.single().map { it.channelId })
        assertEquals(ids, index.channelsByWord.getValue("YORK").map { it.channelId })
        assertEquals("Local TV", index.matchBucket(target))
        assertEquals(2, channels.passes)

        index.sourcesById = listOf(source("a", 1), source("b", 3), source("c", 2)).associateBy { it.id }
        assertEquals(listOf("peer-c", "peer-b"), index.getFailoverPeers(target, setOf("target")).map { it.channelId })
        assertEquals(2, channels.passes)
    }
}
