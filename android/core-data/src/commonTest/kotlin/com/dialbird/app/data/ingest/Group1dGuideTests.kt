package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.ProgramOffsetSampleRow
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.mapping.EffectiveGuideIdResolver
import okio.Buffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Group1dGuideTests {
    @Test
    fun a7_parserClipsSameSpellingFillerSkipsDuplicateStartsAndFillsGapsAcrossSpellings() {
        val xml = """
            <tv>
              <programme start="20261224100000 +0000" stop="20261224140000 +0000" channel="BabyTV.nl"><title>No Game Today</title></programme>
              <programme start="20261224100000 +0000" stop="20261224140000 +0000" channel="BabyTV.nl"><title>Duplicate Start</title></programme>
              <programme start="20261224110000 +0000" stop="20261224150000 +0000" channel="BabyTV.nl"><title>Next Hour</title></programme>
              <programme start="20261224113000 +0000" stop="20261224123000 +0000" channel="babytv.nl"><title>Overlaps First Spelling</title></programme>
              <programme start="20261224150000 +0000" stop="20261224160000 +0000" channel="babytv.nl"><title>Fills Gap</title></programme>
            </tv>
        """.trimIndent()
        val rows = ArrayList<EpgProgramEntity>()
        val stats = XmltvStreamParser.parseAndStreamBatches(
            source = Buffer().writeUtf8(xml),
            sourceId = "s1",
            activeTvgIdsLower = setOf("babytv.nl"),
            windowStartEpochSec = 0L,
            windowEndEpochSec = Long.MAX_VALUE / 2,
        ) { rows.addAll(it) }
        val sorted = rows.sortedBy { it.startEpochSec }
        assertEquals(listOf("No Game Today", "Next Hour", "Fills Gap"), sorted.map { it.title })
        assertEquals(sorted[1].startEpochSec, sorted[0].endEpochSec)
        assertTrue(stats.programsSkipped >= 2)
    }

    @Test
    fun a7_perChannelCatchupDaysDropsOldRowsOnlyForNonCatchupChannels() {
        val now = XmltvStreamParser.parseXmltvTimestamp("20261224120000 +0000")
        val xml = """
            <tv>
              <programme start="20261220120000 +0000" stop="20261220130000 +0000" channel="plain.us"><title>Old Plain</title></programme>
              <programme start="20261220120000 +0000" stop="20261220130000 +0000" channel="catchup.us"><title>Old Catchup</title></programme>
              <programme start="20261224110000 +0000" stop="20261224120000 +0000" channel="plain.us"><title>Recent Plain</title></programme>
            </tv>
        """.trimIndent()
        val rows = ArrayList<EpgProgramEntity>()
        kotlinx.coroutines.runBlocking {
            XmltvStreamParser.parseAndStreamBatchesAsync(
                source = Buffer().writeUtf8(xml),
                sourceId = "s1",
                activeTvgIdsLower = setOf("plain.us", "catchup.us"),
                windowStartEpochSec = now - 14L * 86_400L,
                windowEndEpochSec = now + 48L * 3600L,
                catchupDaysById = mapOf("catchup.us" to 7),
                nowEpochSec = now,
            ) { rows.addAll(it) }
        }
        assertEquals(listOf("Old Catchup", "Recent Plain"), rows.sortedBy { it.title }.map { it.title })
    }

    @Test
    fun a9_offsetSuggesterNeedsFiftyIdsEightyPercentAndTwoAgreeingPeers() {
        val base = 1_700_000_000L
        val samples = ArrayList<ProgramOffsetSampleRow>()
        for (i in 0 until 55) {
            val id = "ch$i.us"
            samples.add(ProgramOffsetSampleRow("a", id, "Show $i", base + i * 100L + 3600L))
            samples.add(ProgramOffsetSampleRow("b", id, "Show $i", base + i * 100L))
            samples.add(ProgramOffsetSampleRow("c", id, "Show $i", base + i * 100L))
        }
        val suggested = GuideOffsetSuggester.suggestOffsets(samples)
        assertEquals(-60, suggested["a"])
        assertNull(suggested["b"])
        assertNull(suggested["c"])

        // With only two sources total, no suggestion may be emitted.
        assertTrue(GuideOffsetSuggester.suggestOffsets(samples.filter { it.sourceId != "c" }).isEmpty())
        // With fewer than 50 comparable IDs, no suggestion may be emitted.
        assertTrue(GuideOffsetSuggester.suggestOffsets(samples.filter { it.tvgIdLower.removePrefix("ch").substringBefore('.').toInt() < 40 }).isEmpty())
    }

    @Test
    fun a3_effectiveGuideIdResolverMatchesCallSignAndCountryNameAndRespectsGuards() {
        val local = ChannelEntity("loc", "s1", "r1", title = "WNEP ABC 16", rawGroup = "US Local TV", tvgIdLower = "dialbird-name:loc", callSign = "WNEP", network = "ABC")
        val amcEast = ChannelEntity("amc", "s1", "r2", title = "US| AMC HD", rawGroup = "US Entertainment", tvgIdLower = "dialbird-name:amc")
        val amcWest = ChannelEntity("amcw", "s1", "r3", title = "US| AMC West HD", rawGroup = "US Entertainment", tvgIdLower = "dialbird-name:amcw")
        val dsp = ChannelEntity("dsp1", "dsp", "r4", title = "US| AMC HD", rawGroup = "Movies", tvgIdLower = "dialbird-name:dsp1")
        val blockedOwner = ChannelEntity("blk", "s1", "r5", title = "Blocked", rawGroup = "Adult", tvgIdLower = "blocked.us", isAdult = true)
        val borrower = ChannelEntity("bor", "s2", "r6", title = "Blocked", rawGroup = "Movies", tvgIdLower = "dialbird-name:bor", canonicalKey = "lin:BLOCKED")

        val available = setOf("abc16wnep.us", "amc.us", "blocked.us")
        val sourceTypes = mapOf("s1" to SourceType.M3U_PLAYLIST.name, "s2" to SourceType.M3U_PLAYLIST.name, "dsp" to SourceType.DISPATCHARR.name)
        val rules = ParentRules(enabled = true, unlocked = false, blockAdult = true)

        val resolved = EffectiveGuideIdResolver.resolveAll(
            channels = listOf(local, amcEast, amcWest, dsp, blockedOwner.copy(canonicalKey = "lin:BLOCKED"), borrower),
            channelPrefs = emptyMap(),
            availableTvgIds = available,
            sourceTypeById = sourceTypes,
            parentRules = rules,
        )
        assertEquals("abc16wnep.us", resolved["loc"])
        assertEquals("amc.us", resolved["amc"])
        assertEquals("dialbird-name:amcw", resolved["amcw"]) // West must not receive East schedule.
        assertEquals("dialbird-name:dsp1", resolved["dsp1"]) // Dispatcharr stays untouched.
        assertEquals("dialbird-name:bor", resolved["bor"]) // Never borrows from parental-blocked channel.
    }

    @Test
    fun a6_fullyMergedSourceWithZeroVisibleChannelsIsNotReportedAsPlaylistFailure() {
        val mergedSrc = PlaylistSourceEntity(
            id = "s_clone",
            name = "Clone",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
            lastSyncChannelCount = 0,
            lastSyncReadCount = 500,
            lastSyncError = "Guide warning",
        )
        val primary = PlaylistSourceEntity(
            id = "s_main",
            name = "Main",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
            lastSyncChannelCount = 500,
            lastSyncReadCount = 500,
        )
        val health = mapOf(
            "s_clone" to SourceGuideHealthEntry(
                sourceId = "s_clone",
                sourceName = "Clone",
                lastGuideError = "Guide warning",
                matchedChannels = 0,
                guideChannels = 0,
                mergedChannels = 500,
            ),
        )
        val summary = GuideHealthPolicy.evaluate(
            enabledSources = listOf(primary, mergedSrc),
            entriesBySourceId = health,
            extraEpgSources = emptyList(),
            totalVisibleChannels = 500,
            totalGuidePrograms = 100,
            isSyncing = false,
            nowEpochSec = 1000L,
        )
        assertFalse(summary.hasPlaylistSyncError)
    }
}
