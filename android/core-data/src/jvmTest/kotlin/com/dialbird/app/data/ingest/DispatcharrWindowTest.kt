package com.dialbird.app.data.ingest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DispatcharrWindowTest {
    private val first = DispatcharrServerRecording(
        id = 1L, channelId = 42, title = "Show", startEpochSec = 1000L, endEpochSec = 1300L,
        status = DispatcharrRecordingStatus.SCHEDULED,
    )

    private fun match(start: Long, end: Long, title: String = "Show", vararg jobs: DispatcharrServerRecording) =
        DispatcharrDvrReconciler.findMatchingActiveRecording(
            jobs.toList().ifEmpty { listOf(first) }, 42, start, end, title,
        )

    @Test fun retriesPreferExactWindowOverNearbyMatch() {
        val rounded = first.copy(id = 2L, startEpochSec = 1020L, endEpochSec = 1320L)
        assertEquals(first, match(1000, 1300, "Show", rounded, first))
        assertNull(match(1000, 1300, "Show", rounded))
        assertEquals(first, match(1000, 1300, "Server renamed this recording"))
    }

    @Test fun neighboringShowsAreSeparateEvenWithBriefPaddingOverlap() {
        assertNull(match(1300, 1600))
        assertNull(match(1290, 1610))
        assertNull(match(700, 1000))
    }

    @Test fun twoMinuteProgramsAreNotRoundingErrors() {
        assertNull(match(1120, 1240, "Weather", first.copy(endEpochSec = 1120)))
        val padded = first.copy(endEpochSec = 1420)
        assertNull(match(1120, 1540, "Weather", padded))
        assertNull(match(1120, 1540, "Show", padded))
        assertNull(match(1300, 2200, "Show", first.copy(endEpochSec = 1900)))
    }
}
