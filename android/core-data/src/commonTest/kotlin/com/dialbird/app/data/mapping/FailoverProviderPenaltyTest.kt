package com.dialbird.app.data.mapping

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.sports.SportsChannelMatcher
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FailoverProviderPenaltyTest {
    private val sources = listOf("primary", "first", "second", "third").mapIndexed { priority, source ->
        PlaylistSourceEntity(source, source, "M3U_PLAYLIST", "RAW_PROVIDER_SMART_FILTER", priority)
    }
    private val bySource = sources.associateBy { it.id }
    private fun feed(source: String) = ChannelEntity(
        channelId = "channel-$source",
        sourceId = source,
        streamRef = "ref-$source",
        title = "City Weather",
        bucket = "Local",
        canonicalKey = "city-weather",
        secondaryNetworkKey = "weather",
    )
    private val current = feed("primary")
    private val first = feed("first").copy(heightPx = 2160)
    private val second = feed("second")
    private val third = feed("third")
    private val penalties = mapOf("first" to 2, "second" to 1, "third" to 0)

    @Test
    fun reliabilityIsAppliedBeforeThePerBucketCapAndOverallLimit() {
        val candidates = listOf(current, first, second, third)
        assertEquals(listOf(first, second), SmartChannelMapper.selectFailoverPeers(current, candidates, bySource))
        // The reliable provider would be discarded if the first two were selected before sorting.
        assertEquals(listOf(third, second), SmartChannelMapper.selectFailoverPeers(
            current, candidates, bySource, providerPenalties = penalties,
        ))
        assertEquals(listOf(second), SmartChannelMapper.selectFailoverPeers(
            current, candidates, bySource, triedChannelIds = setOf(third.channelId),
            limit = 1, providerPenalties = penalties,
        ))
    }

    @Test
    fun healthyChannelWinsOverTheMoreReliableProvider() {
        assertEquals(listOf(first, third), SmartChannelMapper.selectFailoverPeers(
            current, listOf(third, first), bySource,
            healthTiers = mapOf(third.channelId to (1 to 0)), providerPenalties = penalties,
        ))
    }

    @Test
    fun exactMatchBeatsATitleCopyWhichBeatsANetworkOnlyMatch() {
        val copy = second.copy(canonicalKey = "other")
        val network = third.copy(canonicalKey = "another", title = "Regional Forecast")
        assertEquals(listOf(first, copy, network), SmartChannelMapper.selectFailoverPeers(
            current, listOf(network, copy, first), bySource, providerPenalties = penalties,
        ))
    }

    @Test
    fun refreshedCatalogRanksMergedStandbysWithoutRejoiningASplitFeed() {
        val raw = listOf(
            current, first.copy(canonicalKey = "local", title = "Local Weather"),
            second.copy(visibility = "standby"), third.copy(visibility = "standby"),
        )
        val enabled = ChannelGrouping.eligibleSources(sources)
        val merged = requireNotNull(ChannelGrouping.EMPTY.edited(
            ChannelGrouping.Edit.Merge(current.channelId, first.channelId), raw.associateBy { it.channelId }, enabled,
        ))
        val separate = requireNotNull(merged.edited(
            ChannelGrouping.Edit.Split(current.channelId, third.channelId),
            merged.project(raw, sources).associateBy { it.channelId }, enabled,
        ))
        val projected = separate.project(raw.reversed(), sources)
        val rows = projected.associateBy { it.channelId }
        val visible = CatalogSortPolicy.filterAndSortVisible(projected, emptySet(), emptyMap(), emptyMap(), sourcePriorityById = emptyMap()).first
        assertEquals(setOf(current.channelId, third.channelId), visible.map { it.channelId }.toSet())

        val index = SportsChannelMatcher.CatalogIndex(projected, bySource, emptyMap(), emptyMap())
        val standbys = index.getFailoverPeers(rows.getValue(current.channelId), emptySet(), providerPenalties = penalties)
        assertEquals(listOf(second.channelId, first.channelId), standbys.map { it.channelId })
        assertTrue(standbys.all { it.visibility == "standby" })
        assertTrue(index.getFailoverPeers(rows.getValue(third.channelId), emptySet(), providerPenalties = penalties).isEmpty())
    }
}
