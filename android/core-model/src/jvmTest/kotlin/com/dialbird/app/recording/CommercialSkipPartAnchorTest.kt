package com.dialbird.app.recording

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CommercialSkipPartAnchorTest {
    @Test
    fun partAnchoredMarkersResolveAgainstPrecedingMediaDurationNotWallDowntime() {
        // Part 1 = 20 minutes of recorded media; 3 minutes of downtime before Part 2;
        // SCTE-35 cue at +2:00..+3:00 inside Part 2 must land at cumulative 22:00..23:00 (not 2:00 and not 25:00).
        val part2Marker = AdBreakMarker(startMs = 120_000L, endMs = 180_000L, partIndex = 1)
        val encoded = CommercialSkipMarkers.encode(listOf(part2Marker))
        assertNotNull(encoded)
        val decoded = CommercialSkipMarkers.decode(encoded)
        assertEquals(1, decoded.size)
        assertEquals(1, decoded.single().partIndex)

        // While Part 1 duration is unknown, Part 2 marker is withheld from auto-skip.
        val unknownOffsets = CommercialSkipMarkers.resolveForTimeline(decoded, listOf(0L, null))
        assertTrue(unknownOffsets.isEmpty())

        // Once Part 1 duration (20 min = 1_200_000 ms) is known, Part 2 marker resolves to 22:00..23:00.
        val resolved = CommercialSkipMarkers.resolveForTimeline(decoded, listOf(0L, 1_200_000L))
        assertEquals(1, resolved.size)
        assertEquals(1_320_000L, resolved.single().startMs)
        assertEquals(1_380_000L, resolved.single().endMs)
        assertNull(CommercialSkipMarkers.findActiveBreak(resolved, 130_000L))
        assertNotNull(CommercialSkipMarkers.findActiveBreak(resolved, 1_330_000L))
    }

    @Test
    fun legacyCumulativeMarkersWithoutPartIndexStillResolveDirectly() {
        val legacy = CommercialSkipMarkers.decode("""[{"startMs":60000,"endMs":120000,"source":"scte35"}]""")
        assertEquals(1, legacy.size)
        assertNull(legacy.single().partIndex)
        val resolved = CommercialSkipMarkers.resolveForTimeline(legacy, listOf(0L))
        assertEquals(60_000L, resolved.single().startMs)
        assertEquals(120_000L, resolved.single().endMs)
    }
}
