package com.dialbird.app.ui.recording

import com.dialbird.app.data.ingest.DispatcharrRecordingStatus
import com.dialbird.app.data.ingest.DispatcharrServerRecording
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DispatcharrRefreshScheduleTest {
    private val recording = DispatcharrServerRecording(
        id = 1,
        channelId = 13,
        startEpochSec = 900,
        endEpochSec = 1100,
        status = DispatcharrRecordingStatus.RECORDING,
    )

    @Test
    fun refreshesAtEarliestScheduledTransition() {
        val next = recording.copy(id = 2, startEpochSec = 1015, status = DispatcharrRecordingStatus.SCHEDULED)
        assertEquals(18L, nextDispatcharrRefreshSeconds(listOf(recording, next), 1000))
        assertEquals(103L, nextDispatcharrRefreshSeconds(listOf(recording), 1000))
    }

    @Test
    fun waitsForFinalizationWithoutPollingObsoleteRowsForever() {
        val rows = listOf(recording)
        assertEquals(10L, nextDispatcharrRefreshSeconds(rows, 1105))
        assertEquals(30L, nextDispatcharrRefreshSeconds(rows, 1250))
        assertNull(nextDispatcharrRefreshSeconds(rows, 1401))
    }

    @Test
    fun openEndedActiveRecordingPollsAtBoundedFallbackCadence() {
        val openEnded = recording.copy(endEpochSec = 0L)
        assertEquals(DISPATCHARR_OPEN_ENDED_POLL_SEC, nextDispatcharrRefreshSeconds(listOf(openEnded), 1000))
        assertEquals(DISPATCHARR_OPEN_ENDED_POLL_SEC, nextDispatcharrRefreshSeconds(listOf(recording.copy(endEpochSec = -1L)), 1000))

        // Earlier finite transition still wins over the open-ended fallback interval.
        val scheduledSoon = recording.copy(id = 2, startEpochSec = 1015, status = DispatcharrRecordingStatus.SCHEDULED)
        assertEquals(18L, nextDispatcharrRefreshSeconds(listOf(openEnded, scheduledSoon), 1000))
    }

    @Test
    fun scheduledRowPastStartFallsBackToEndEpochUntilGraceEnds() {
        val lateScheduled = DispatcharrServerRecording(
            id = 5,
            channelId = 13,
            startEpochSec = 1000,
            endEpochSec = 2800,
            status = DispatcharrRecordingStatus.SCHEDULED,
        )
        assertEquals(23L, nextDispatcharrRefreshSeconds(listOf(lateScheduled), 980))
        assertEquals(10L, nextDispatcharrRefreshSeconds(listOf(lateScheduled), 1050))
        assertEquals(30L, nextDispatcharrRefreshSeconds(listOf(lateScheduled), 1250))
        // >300s past start while endEpochSec is still in the future -> bounded 30s cadence.
        assertEquals(DISPATCHARR_STALE_SCHEDULED_POLL_SEC, nextDispatcharrRefreshSeconds(listOf(lateScheduled), 1400))
        // Still within 300s after endEpochSec -> bounded 30s cadence.
        assertEquals(DISPATCHARR_STALE_SCHEDULED_POLL_SEC, nextDispatcharrRefreshSeconds(listOf(lateScheduled), 2800))
        assertEquals(DISPATCHARR_STALE_SCHEDULED_POLL_SEC, nextDispatcharrRefreshSeconds(listOf(lateScheduled), 3100))
        // Past endEpochSec + 300s -> stops polling.
        assertNull(nextDispatcharrRefreshSeconds(listOf(lateScheduled), 3101))

        // SCHEDULED row >300s past start without a valid endEpochSec stops polling.
        assertNull(nextDispatcharrRefreshSeconds(listOf(lateScheduled.copy(endEpochSec = 0L)), 1301))
    }

    @Test
    fun terminalRowsAndEmptyListsDoNotScheduleWork() {
        assertNull(nextDispatcharrRefreshSeconds(emptyList(), 1000))
        for (status in listOf(
            DispatcharrRecordingStatus.COMPLETED,
            DispatcharrRecordingStatus.STOPPED,
            DispatcharrRecordingStatus.FAILED,
            DispatcharrRecordingStatus.UNKNOWN,
        )) {
            assertNull(nextDispatcharrRefreshSeconds(listOf(recording.copy(status = status)), 1000))
        }
    }
}
