package com.dialbird.app.ui.recording

import com.dialbird.app.data.ingest.DispatcharrRecordingStatus
import com.dialbird.app.data.ingest.DispatcharrServerRecording
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DispatcharrRefreshScheduleTest {
    private val recording = DispatcharrServerRecording(
        id = 1, channelId = 13, startEpochSec = 900, endEpochSec = 1100,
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
        assertNull(nextDispatcharrRefreshSeconds(listOf(recording.copy(endEpochSec = 0L)), 1000))
    }

    @Test
    fun terminalRowsAndEmptyListsDoNotScheduleWork() {
        assertNull(nextDispatcharrRefreshSeconds(emptyList(), 1000))
        for (status in listOf(DispatcharrRecordingStatus.COMPLETED, DispatcharrRecordingStatus.STOPPED,
            DispatcharrRecordingStatus.FAILED, DispatcharrRecordingStatus.UNKNOWN)) {
            assertNull(nextDispatcharrRefreshSeconds(listOf(recording.copy(status = status)), 1000))
        }
    }
}
