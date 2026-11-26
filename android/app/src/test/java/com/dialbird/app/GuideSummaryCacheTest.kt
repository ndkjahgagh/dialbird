package com.dialbird.app

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.sports.GuideSummaryCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GuideSummaryCacheTest {
    private fun channel(id: String) = ChannelEntity(channelId = id, sourceId = "s", title = id, streamRef = id)
    private fun program(start: Long, end: Long) = EpgProgramEntity(
        sourceId = "s", tvgIdLower = "schedule", startEpochSec = start, endEpochSec = end, title = start.toString(),
    )

    @Test fun gapsAndOverlapsReloadOnlyTheChannelsWhoseSelectionCanChange() {
        val shows = listOf(program(100, 130), program(120, 145), program(130, 160), program(165, 180))
        val stable = listOf(program(1, 500), program(500, 600))
        val cache = GuideSummaryCache(listOf(channel("a"), channel("b")))
        val reads = mutableListOf<List<String>>()
        val load = { channels: List<ChannelEntity>, from: Long, to: Long ->
            reads += channels.map { it.channelId }
            channels.associate { c -> c.channelId to (if (c.channelId == "a") shows else stable)
                .filter { it.endEpochSec > from && it.startEpochSec < to } }
        }
        assertEquals(listOf(shows[0]), cache.refresh(90, load)?.get("a"))
        assertNull(cache.refresh(99, load))
        assertEquals(listOf(shows[0], shows[2]), cache.refresh(100, load)?.get("a"))
        assertEquals(listOf(shows[1], shows[3]), cache.refresh(130, load)?.get("a"))
        assertEquals(listOf(shows[2], shows[3]), cache.refresh(145, load)?.get("a"))
        assertEquals(listOf(shows[3]), cache.refresh(160, load)?.get("a"))
        assertEquals(listOf("a", "b"), reads.first())
        assertEquals(List(4) { listOf("a") }, reads.drop(1))
        // Wall time can also move back while the app stays in the foreground.
        assertEquals(listOf(shows[0], shows[2]), cache.refresh(105, load)?.get("a"))
        assertEquals(listOf("a", "b"), reads.last())
    }

    @Test fun anEmptyGuideRechecksTheLookaheadWithoutFrequentQueries() {
        val cache = GuideSummaryCache(listOf(channel("a")))
        val later = program(65_800, 66_000)
        var calls = 0
        val load = { _: List<ChannelEntity>, from: Long, to: Long ->
            calls++
            mapOf("a" to listOf(later).filter { it.endEpochSec > from && it.startEpochSec < to })
        }
        assertEquals(emptyMap<String, List<EpgProgramEntity>>(), cache.refresh(1, load))
        assertNull(cache.refresh(3600, load))
        assertEquals(listOf(later), cache.refresh(3601, load)?.get("a"))
        assertEquals(2, calls)
    }
}
