package com.dialbird.app.data.mapping

import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.mapping.ChannelGrouping.Edit
import com.dialbird.app.player.MultiViewBudgetPolicy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ChannelGroupingTest {
    private val sources = listOf("a", "b", "c", "d").mapIndexed { priority, id ->
        PlaylistSourceEntity(id, id, "M3U_PLAYLIST", "RAW_PROVIDER_SMART_FILTER", priority)
    }
    private val bySource = sources.associateBy { it.id }
    private val eligible = ChannelGrouping.eligibleSources(sources)
    private val a = ChannelEntity("one", "a", "ref1", title = "News", bucket = "TV",
        canonicalKey = "news", secondaryNetworkKey = "network")
    private val b = a.copy(channelId = "two", sourceId = "b", streamRef = "ref2", canonicalKey = "local", title = "Local")
    private val c = a.copy(channelId = "three", sourceId = "c", streamRef = "ref3", visibility = "standby")
    private val d = b.copy(channelId = "four", sourceId = "d", streamRef = "ref4", visibility = "standby")

    private fun ChannelGrouping.change(edit: Edit, rows: List<ChannelEntity>) =
        requireNotNull(edited(edit, rows.associateBy { it.channelId }, eligible))

    private fun visible(rows: List<ChannelEntity>) =
        CatalogSortPolicy.filterAndSortVisible(rows, emptySet(), emptyMap(), emptyMap(), sourcePriorityById = emptyMap()).first.map { it.channelId }.toSet()

    @Test
    fun mergedFeedIsAnActualStandbyAndResetRestoresTheOriginalRows() {
        val rows = listOf(a, b)
        val rules = ChannelGrouping.EMPTY.change(Edit.Merge("one", "two"), rows)
        val grouped = rules.project(rows, sources)
        assertEquals(setOf("one"), visible(grouped))
        assertEquals("standby", grouped.last().visibility)
        assertEquals(grouped.first().canonicalKey, grouped.last().canonicalKey)
        assertEquals(listOf(grouped.last()), SmartChannelMapper.selectFailoverPeers(grouped.first(), grouped, bySource))
        assertEquals(listOf(grouped.last()), MultiViewBudgetPolicy.assignChannelsRespectingSourceLimits(
            listOf(grouped.first()), grouped, bySource, 1, reservedByAccount = mapOf("a" to 1),
        ))
        val reset = rules.change(Edit.Reset("one"), grouped)
        assertSame(rows, reset.project(rows, sources))
        assertEquals(setOf("one", "two"), visible(rows))
    }

    @Test
    fun splitSurvivesAutomaticWinnerChangesAndCannotRematchByNetworkOrTitle() {
        val rows = listOf(a, c)
        val rules = ChannelGrouping.EMPTY.change(Edit.Split("one", "three"), rows)
        for (refresh in listOf(rows, listOf(a.copy(visibility = "standby"), c.copy(visibility = "visible")))) {
            val separate = rules.project(refresh, sources)
            assertEquals(setOf("one", "three"), visible(separate))
            assertNotEquals(separate.first().canonicalKey, separate.last().canonicalKey)
            assertTrue(separate.last().secondaryNetworkKey.isEmpty())
            assertFalse(ChannelGrouping.allowsAutomaticPeer(separate.first(), separate.last()))
            for (row in separate) {
                assertTrue(SmartChannelMapper.selectFailoverPeers(row, separate, bySource).isEmpty())
            }
            assertTrue(MultiViewBudgetPolicy.assignChannelsRespectingSourceLimits(
                listOf(separate.first()), separate, bySource, 1, reservedByAccount = mapOf("a" to 1),
            ).isEmpty())
        }
        assertSame(rows, rules.change(Edit.Reset("three"), rules.project(rows, sources)).project(rows, sources))
    }

    @Test
    fun movingOneWinnerPreservesNaturalStandbysAndPromotesTheOtherGroupsRemainder() {
        val rows = listOf(a, b, c, d)
        val rules = ChannelGrouping.EMPTY.change(Edit.Merge("one", "two"), rows)
        val grouped = rules.project(rows, sources)
        assertEquals(setOf("one", "four"), visible(grouped))
        assertEquals(setOf("two", "three"),
            SmartChannelMapper.selectFailoverPeers(grouped.first(), grouped, bySource).map { it.channelId }.toSet())
        val separate = rules.change(Edit.Split("one", "two"), grouped).project(rows, sources)
        assertEquals(setOf("one", "two", "four"), visible(separate))
        assertFalse(ChannelGrouping.allowsAutomaticPeer(separate[0], separate[1]))
    }

    @Test
    fun profileRulesPersistIndependentlyAndDoNotInjectMissingOrBlockedRows() {
        val prefs = InMemoryPreferencesStore()
        val rows = listOf(a, b)
        val rules = ChannelGrouping.EMPTY.change(Edit.Merge("one", "two"), rows)
        assertTrue(rules.save(prefs, "first"))
        assertEquals(rules, ChannelGrouping.read(prefs, "first"))
        assertSame(rows, ChannelGrouping.read(prefs, "second").project(rows, sources))
        assertEquals(listOf(b), rules.project(listOf(b), sources))
        assertEquals(listOf(a), rules.project(listOf(a), sources))
        assertEquals(rows, rules.project(rows, sources.drop(1)))
        assertEquals(rows, rules.project(rows, sources.map { if (it.id == "b") it.copy(enabled = false) else it }))
        assertTrue(ChannelGrouping.EMPTY.save(prefs, "first"))
        assertTrue(ChannelGrouping.read(prefs, "first").isEmpty)
    }

    @Test
    fun rejectsInvalidPairsChainsAndStaleChoices() {
        val rules = ChannelGrouping.EMPTY
        assertNull(rules.choice(a, a, eligible))
        assertNull(rules.choice(a, b.copy(sourceId = "a"), eligible))
        assertNull(rules.choice(a, b.copy(bucket = "Live Events"), eligible))
        assertNull(rules.choice(a, b.copy(visibility = "hidden_pool"), eligible))
        val managed = ChannelGrouping.eligibleSources(sources.map { if (it.id == "b") it.copy(sourceType = "DISPATCHARR") else it })
        assertNull(rules.choice(a, b, managed))
        assertNull(rules.edited(Edit.Merge("one", "three"), listOf(a, c).associateBy { it.channelId }, eligible))
        val merged = rules.change(Edit.Merge("one", "two"), listOf(a, b))
        assertNull(merged.choice(b, c, eligible))
        assertNull(merged.choice(c, a, eligible))
    }
}
