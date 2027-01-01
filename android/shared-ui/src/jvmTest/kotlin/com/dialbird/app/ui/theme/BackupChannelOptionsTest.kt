package com.dialbird.app.ui.theme

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupChannelOptionsTest {
    private val primary = ChannelEntity(
        "one", "a", "private-stream-reference", title = "News", callSign = "WXYZ", canonicalKey = "news",
    )
    private val other = primary.copy(channelId = "two", sourceId = "b", heightPx = 1080, fpsTier = 2)
    private val providers = mapOf("a" to "Antenna", "b" to "City Cable")

    @Test
    fun savedSlotsUseBoundedLookupsAndHiddenRowsCannotBeSuggestedOrSearched() {
        val hidden = other.copy(channelId = "hidden")
        val prefs = mapOf("hidden" to com.dialbird.app.data.db.ChannelPrefEntity("hidden", hidden = true))
        val reads = mutableListOf<String>()
        val rows = resolveBackupRows(listOf("hidden", "two", "missing"), prefs) {
            reads += it
            if (it == "two") other else null
        }
        assertEquals(listOf("two", "missing"), reads)
        assertEquals(mapOf("two" to other), rows)
        for (q in listOf("", "news")) {
            val results = rankedBackupChannels(primary, listOf(primary, hidden, other), providers, q) {
                prefs[it.channelId]?.hidden != true
            }
            assertEquals(listOf(other), results)
        }
    }

    @Test
    fun aHighRankingTierDoesNotAttestToTheProviderFrameRate() {
        val title = "Sunrise Documentary Channel UHD"
        val (tier, height) = com.dialbird.app.data.mapping.SmartChannelMapper.detectQualityMetrics(title, "")
        val feed = other.copy(title = title, heightPx = height, fpsTier = tier)
        assertEquals("City Cable · $title · 4K", backupChannelLabel(feed, providers, false))
        assertEquals("City Cable · News · FHD", backupChannelLabel(other, providers, false))
    }

    @Test
    fun sameTitleShowsSourceAndVariantAndCanBeFoundByMixedTerms() {
        val local = primary.copy(channelId = "three")
        val channels = listOf(primary, local, other)
        assertEquals("City Cable · News · FHD60", backupChannelLabel(other.copy(tvgName = "News 60fps"), providers, false))
        for (query in listOf("  city CABLE ", "City news", "wxYz cable")) {
            assertEquals(listOf(other), rankedBackupChannels(primary, channels, providers, query))
        }
        assertEquals(listOf(other, local), rankedBackupChannels(primary, channels, providers, "News"))
        assertTrue(rankedBackupChannels(primary, channels, providers, "private-stream-reference").isEmpty())
    }

    @Test
    fun duplicateAndUnsafeSourceNamesNeverRequireStreamOrSourceIdentifiers() {
        val source = PlaylistSourceEntity("a", "Cable", "M3U_PLAYLIST", "AUTO")
        val names = backupProviderNames(
            listOf(source, source.copy(id = "b"), source.copy(id = "off", enabled = false),
                source.copy(id = "private-id", name = "https://example.invalid/private")),
            "Proveedor",
        )
        assertEquals(mapOf("a" to "Cable #1", "b" to "Cable #2", "private-id" to "Proveedor"), names)
        val unsafe = other.copy(sourceId = "private-id", title = "https://example.invalid/private")
        assertEquals("Proveedor · WXYZ · FHD", backupChannelLabel(unsafe, names, false))
        assertEquals("Proveedor · WXYZ · FHD60", backupChannelLabel(unsafe.copy(tvgName = "WXYZ 60 FPS"), names, false))
        assertFalse(backupChannelLabel(unsafe, names, true).contains("private"))
    }

    @Test
    fun keepsTwelveBestInStableOrderWhenStrongestMatchArrivesLast() {
        val others = (1..100).map { other.copy(channelId = "feed-$it", title = "A", canonicalKey = "unrelated") }
        val sameSource = primary.copy(channelId = "same")
        val ranked = rankedBackupChannels(primary, others + primary + sameSource + other, providers, "")
        assertEquals(listOf(other, sameSource) + others.take(10), ranked)
    }
}
