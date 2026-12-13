package com.dialbird.app.data.mapping

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DedupRow
import com.dialbird.app.data.db.PlaylistSourceEntity
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

class ChannelWinnerTest {
    private fun source(id: String, priority: Int, original: Boolean = false) = PlaylistSourceEntity(
        id, id, "M3U_PLAYLIST",
        if (original) ClassificationMode.CURATED_PASSTHROUGH.name else ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
        priority,
    )

    private fun channel(id: String, source: String) = ChannelEntity(
        id, source, "fixture", title = "Local", rawGroup = "Local", bucket = "Local",
        canonicalKey = "key", visibility = "visible",
    )

    @Test
    fun stableTiesExemptRowsAndPreferredStandby() {
        val sources = listOf(source("b", 0), source("a", 0)).associateBy { it.id }
        val all = listOf(
            channel("hidden", "a").copy(visibility = "hidden_pool"),
            channel("event", "a").copy(bucket = "Live Events"),
            channel("first", "b"),
            channel("second", "a").copy(visibility = "standby"),
        )
        val mapper = SmartChannelMapper
        assertEquals(all, mapper.deduplicateAcrossSources(all, sources))
        val swapped = mapper.deduplicateAcrossSources(all, sources, setOf("second"))
        assertEquals(listOf("hidden_pool", "visible", "standby", "visible"), swapped.map { it.visibility })
        assertEquals(all.take(3), mapper.deduplicateAcrossSources(swapped.take(3), sources))
    }

    @Test
    fun lightweightAndFullRowsMatchStableRankingAcrossSourceModes() {
        val random = Random(344)
        repeat(36) { trial ->
            val sources = listOf(source("a", trial % 3), source("b", 1, trial % 2 == 0)).associateBy { it.id }
            val all = List(500) { n ->
                channel(n.toString(), if (random.nextBoolean()) "a" else "b").copy(
                    canonicalKey = random.nextInt(120).toString(),
                    bucket = if (n % 17 == 0) "Live Events" else "Local",
                    visibility = when (n % 7) { 0 -> "hidden_pool"; 1 -> "standby"; else -> "visible" },
                    fpsTier = random.nextInt(3), heightPx = if (random.nextBoolean()) 720 else 1080,
                    channelNumber = if (random.nextBoolean()) random.nextInt(10) else null,
                    title = listOf("West", "east", "EAST")[random.nextInt(3)],
                )
            }
            val preferred = all.filter { random.nextInt(9) == 0 }.mapTo(mutableSetOf()) { it.channelId }
            fun eligible(c: ChannelEntity) = c.visibility in setOf("visible", "standby") && c.bucket != "Live Events"
            val winners = all.filter(::eligible).sortedWith(compareBy(
                { it.channelId !in preferred }, { sources.getValue(it.sourceId).priority }, { -it.fpsTier },
                { -it.heightPx }, { it.channelNumber ?: Int.MAX_VALUE }, { it.title.uppercase() },
            )).distinctBy { it.canonicalKey }.associateBy { it.canonicalKey }
            val expected = all.map { c ->
                if (!eligible(c)) return@map c
                val best = winners.getValue(c.canonicalKey)
                val keep = c.channelId == best.channelId || (c.sourceId == best.sourceId &&
                    sources.getValue(c.sourceId).classificationMode == ClassificationMode.CURATED_PASSTHROUGH.name)
                c.copy(visibility = if (keep) "visible" else "standby")
            }
            val rows = all.map { c ->
                DedupRow(c.channelId, c.sourceId, c.canonicalKey, c.visibility, c.bucket,
                    c.fpsTier, c.heightPx, c.channelNumber, c.title)
            }
            val diff = expected.filterIndexed { i, c -> c.visibility != all[i].visibility }.map { it.channelId to it.visibility }
            assertEquals(expected, SmartChannelMapper.deduplicateAcrossSources(all, sources, preferred))
            assertEquals(diff, SmartChannelMapper.computeDeduplicationRowDiffs(rows, sources, preferred))
        }
    }
}
