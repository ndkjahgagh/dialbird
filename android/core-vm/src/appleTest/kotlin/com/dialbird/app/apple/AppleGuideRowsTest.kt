package com.dialbird.app.apple

import com.dialbird.app.MainUiState
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AppleGuideRowsTest {
    private fun channel(id: String, group: String) = ChannelEntity(
        channelId = id, sourceId = "src", title = "Title $id", tvgIdLower = id,
        streamRef = "https://example.invalid/$id.ts", bucket = group,
    )

    @Test
    fun sideGuideSkipsHiddenRowsWithoutVisitingTheEntireLineup() {
        var reads = 0
        val catalog = object : AbstractList<ChannelEntity>() {
            override val size = 40_000
            override fun get(index: Int): ChannelEntity {
                reads++
                return channel(index.toString(), "News")
            }
        }
        val state = MainUiState(visibleChannels = catalog, showUnhealthyFeeds = false, unhealthyChannelIds = setOf("39995"))
        val result = AppleModelBuilders.sideGuideWindow(state, 39_998, 250)
        assertEquals((39_749..39_999).filter { it != 39_995 }.map { it.toString() }, result.map { it.channelId })
        assertTrue(reads <= 252)
        assertEquals("0", AppleModelBuilders.sideGuideWindow(state, 39_995, 250).first().channelId)
        assertEquals("1234", AppleModelBuilders.sideGuideWindow(state, 1234, 1).single().channelId)
        assertTrue(AppleModelBuilders.sideGuideWindow(MainUiState(), -1, 250).isEmpty())
    }

    @Test
    fun groupsKeepCatalogOrderAndHiddenRowsRespectOverridesAndEnabledChannels() {
        val snapshot = MainUiState(
            buckets = listOf("News", "Sports", "Missing"),
            allEnabledChannels = listOf(channel("a", "Sports"), channel("b", "News"), channel("c", "Sports")),
            channelPrefs = mapOf(
                "a" to ChannelPrefEntity("a", hidden = true, customGroup = "  Local  ", customTitle = "  Station  "),
                "c" to ChannelPrefEntity("c", hidden = true, customGroup = "  ", customTitle = "  "),
                "disabled" to ChannelPrefEntity("disabled", hidden = true),
            ),
        )
        val groups = AppleGuideRows.groups(snapshot) { false }
        assertEquals(listOf("News", "Sports", "Local"), groups.map { it.name })
        assertEquals(listOf(1, 1, 1), groups.map { it.channelCount })
        assertEquals(
            listOf(AppleGuideHiddenRow("a", "Station", "Sports"), AppleGuideHiddenRow("c", "Title c", "Sports")),
            AppleGuideRows.hidden(snapshot) { false },
        )
    }

    @Test
    fun fortyThousandChannelsReturnOnlyProjectedRowsAndNoPartialResultsAfterCancellation() {
        val snapshot = MainUiState(
            allEnabledChannels = List(40_000) { channel(it.toString(), "News") },
            channelPrefs = mapOf("0" to ChannelPrefEntity("0", hidden = true)),
        )
        assertEquals(40_000, AppleGuideRows.groups(snapshot) { false }.single().channelCount)
        assertEquals("0", AppleGuideRows.hidden(snapshot) { false }.single().channelId)
        var checks = 0
        assertTrue(AppleGuideRows.groups(snapshot) { ++checks == 2 }.isEmpty())
        checks = 0
        assertTrue(AppleGuideRows.hidden(snapshot) { ++checks == 2 }.isEmpty())
    }
}
