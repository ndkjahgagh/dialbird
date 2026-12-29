package com.dialbird.app

import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.ingest.PendingProgrammeBuffer
import com.dialbird.app.data.ingest.XmltvChannelAliasIndex
import com.dialbird.app.data.ingest.XmltvParseStats
import com.dialbird.app.data.ingest.XmltvStreamParser
import com.dialbird.app.data.mapping.SmartChannelMapper
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * XMLTV generators that interleave `<channel>` and `<programme>` blocks, or declare channels
 * after their programmes, must still resolve display-name aliases for those channels.
 */
class XmltvInterleavedChannelsTest {

    private val gammaKey = SmartChannelMapper.normalizeSearchBlob("Gamma Sports Network")
    private val deltaKey = SmartChannelMapper.normalizeSearchBlob("Delta News Channel")
    private val displayMap = mapOf(gammaKey to "gamma.us", deltaKey to "delta.us")
    private val active = setOf("gamma.us", "delta.us")

    private fun prog(channel: String, title: String, hour: Int = 18): String =
        """<programme start="20250615${"%02d".format(Locale.ROOT, hour)}0000 +0000" stop="20250615${"%02d".format(Locale.ROOT, hour + 1)}0000 +0000" channel="$channel"><title>$title</title></programme>"""

    private fun chan(id: String, displayName: String): String =
        """<channel id="$id"><display-name>$displayName</display-name></channel>"""

    private fun parse(body: String): Pair<XmltvParseStats, List<EpgProgramEntity>> {
        val xml = """<?xml version="1.0" encoding="UTF-8"?><tv>$body</tv>"""
        val out = mutableListOf<EpgProgramEntity>()
        val stats = XmltvStreamParser.parseAndStreamBatches(
            source = Buffer().write(xml.toByteArray(Charsets.UTF_8)),
            sourceId = "src",
            activeTvgIdsLower = active,
            windowStartEpochSec = 0L,
            windowEndEpochSec = Long.MAX_VALUE / 2,
            displayNameToTvgIdLower = displayMap,
            batchSize = 2,
        ) { out.addAll(it) }
        return stats to out
    }

    private fun titlesFor(rows: List<EpgProgramEntity>, tvgId: String): List<String> =
        rows.filter { it.tvgIdLower == tvgId }.map { it.title }

    @Test
    fun channelsFirstLayoutStillResolvesAliases() {
        val (stats, rows) = parse(
            chan("xml.gamma", "Gamma Sports Network") +
                chan("xml.delta", "Delta News Channel") +
                prog("xml.gamma", "Gamma One") +
                prog("xml.delta", "Delta One") +
                prog("xml.gamma", "Gamma Two", hour = 19),
        )
        assertEquals(3, stats.programsKept)
        assertEquals(0, stats.programsSkipped)
        assertEquals(listOf("Gamma One", "Gamma Two"), titlesFor(rows, "gamma.us"))
        assertEquals(listOf("Delta One"), titlesFor(rows, "delta.us"))
    }

    @Test
    fun interleavedChannelAndProgrammeBlocksResolveEveryAlias() {
        val (stats, rows) = parse(
            chan("xml.gamma", "Gamma Sports Network") +
                prog("xml.gamma", "Gamma One") +
                chan("xml.delta", "Delta News Channel") +
                prog("xml.delta", "Delta One") +
                prog("xml.delta", "Delta Two", hour = 19),
        )
        assertEquals(3, stats.programsKept)
        assertEquals(0, stats.programsSkipped)
        assertEquals(listOf("Gamma One"), titlesFor(rows, "gamma.us"))
        assertEquals(listOf("Delta One", "Delta Two"), titlesFor(rows, "delta.us"))
    }

    @Test
    fun channelDeclaredAfterItsProgrammesIsResolvedFromTheBoundedBuffer() {
        val (stats, rows) = parse(
            chan("xml.gamma", "Gamma Sports Network") +
                prog("xml.gamma", "Gamma One") +
                prog("xml.delta", "Delta Early One") +
                prog("xml.delta", "Delta Early Two", hour = 19) +
                chan("xml.delta", "Delta News Channel") +
                prog("xml.delta", "Delta Late", hour = 20),
        )
        assertEquals(4, stats.programsKept)
        assertEquals(0, stats.programsSkipped)
        assertEquals(listOf("Delta Early One", "Delta Early Two", "Delta Late"), titlesFor(rows, "delta.us"))
    }

    @Test
    fun programmesForChannelsThatNeverResolveAreCountedSkipped() {
        val (stats, rows) = parse(
            prog("xml.unknown", "Orphan One") +
                chan("xml.other", "Unmapped Channel Name") +
                prog("xml.other", "Other Early", hour = 19) +
                prog("xml.never", "Never Declared", hour = 20),
        )
        assertEquals(0, stats.programsKept)
        assertEquals(3, stats.programsSkipped)
        assertTrue(rows.isEmpty())
    }

    @Test
    fun untitledProgrammeForUndeclaredChannelIsStillCountedSkipped() {
        val (stats, rows) = parse(
            """<programme start="20250615180000 +0000" stop="20250615190000 +0000" channel="xml.never"></programme>""",
        )
        assertEquals(0, stats.programsKept)
        assertEquals(1, stats.programsSkipped)
        assertTrue(rows.isEmpty())
    }

    @Test
    fun lateRealChannelRevokesAliasForFollowingProgrammes() {
        val (stats, rows) = parse(
            chan("xml.gamma", "Gamma Sports Network") +
                prog("xml.gamma", "Alias Before") +
                """<channel id="gamma.us"><display-name>Gamma</display-name></channel>""" +
                prog("xml.gamma", "Alias After", hour = 19) +
                prog("gamma.us", "Real Channel", hour = 20),
        )
        assertEquals(listOf("Alias Before", "Real Channel"), titlesFor(rows, "gamma.us"))
        assertEquals(2, stats.programsKept)
        assertEquals(1, stats.programsSkipped)
    }

    @Test
    fun lateSecondClaimantMakesDisplayNameAmbiguous() {
        val (stats, rows) = parse(
            chan("xml.gamma.a", "Gamma Sports Network") +
                prog("xml.gamma.a", "From A") +
                chan("xml.gamma.b", "Gamma Sports Network") +
                prog("xml.gamma.a", "From A Later", hour = 19) +
                prog("xml.gamma.b", "From B", hour = 20),
        )
        assertEquals(listOf("From A"), titlesFor(rows, "gamma.us"))
        assertEquals(1, stats.programsKept)
        assertEquals(2, stats.programsSkipped)
    }

    @Test
    fun aliasIndexResolvesIncrementallyAfterFinalization() {
        val index = XmltvChannelAliasIndex(active, displayMap)
        index.declareChannel("xml.gamma")
        index.addDisplayName("xml.gamma", "Gamma Sports Network")
        assertNull(index.aliasTargets("xml.gamma"))
        index.finalizeAliases()
        assertEquals(listOf("gamma.us"), index.aliasTargets("xml.gamma"))

        assertTrue(index.mayResolveLater("xml.delta"))
        index.declareChannel("xml.delta")
        assertFalse(index.mayResolveLater("xml.delta"))
        index.addDisplayName("xml.delta", "Delta News Channel")
        assertEquals(listOf("delta.us"), index.targetsForProgramme("xml.delta"))

        // Playlist tvg-ids always map to themselves and are never buffered.
        assertEquals(listOf("gamma.us"), index.targetsForProgramme("gamma.us"))
        assertFalse(index.mayResolveLater("gamma.us"))
    }

    @Test
    fun nameFallbackOwnerKeepsTargetWhenAChannelClaimsItLater() {
        val index = XmltvChannelAliasIndex(active, displayMap)
        index.finalizeAliases()
        val byName = gammaKey.lowercase()
        // Programme references its channel by display name before any channel claims the target.
        assertEquals(listOf("gamma.us"), index.targetsForProgramme(byName))
        index.declareChannel("xml.gamma")
        index.addDisplayName("xml.gamma", "Gamma Sports Network")
        assertNull(index.aliasTargets("xml.gamma"))
        assertEquals(listOf("gamma.us"), index.targetsForProgramme(byName))
    }

    @Test
    fun pendingBufferIsBoundedAndDrainsPerChannel() {
        val buffer = PendingProgrammeBuffer(maxEntries = 2, maxChars = 1_000)
        fun p(title: String) = EpgProgramEntity(
            sourceId = "src",
            tvgIdLower = "",
            startEpochSec = 0L,
            endEpochSec = 3_600L,
            title = title,
        )
        assertTrue(buffer.add("a", p("one")))
        assertTrue(buffer.add("b", p("two")))
        assertTrue(buffer.isFull())
        assertFalse(buffer.add("a", p("three")))
        assertEquals(listOf("one"), buffer.drain("a")?.map { it.title })
        assertNull(buffer.drain("a"))
        assertFalse(buffer.isFull())
        assertFalse(buffer.add("c", p("x".repeat(1_001))))
        assertEquals(1, buffer.clearAndCount())
    }
}
