package com.dialbird.app.recording

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RecordingPostCommitStartTest {
    private val booking = Recording(
        id = "booking", channelId = "channel", sourceId = "source", channelTitle = "Channel",
        groupKey = "group", feedKey = "feed", title = "Event", startMs = 9_000L, endMs = 17_000L,
    )

    @Test fun foregroundCommitPastStartUsesRemainingTimeWithoutWaitingForAlarm() = runTest {
        // With a five-second minimum alarm lead, an alarm armed here would arrive at 17.5s.
        advanceTimeBy(12_500L)
        val starts = mutableListOf<Pair<String, Long>>()
        RecordingScheduler.guardForegroundStart(
            this, booking, RecordingStartMode.FOREGROUND, { booking }, { currentTime },
        ) { starts.add(it to currentTime) }
        runCurrent()
        assertEquals(listOf(booking.id to 12_500L), starts)
    }

    @Test fun nearStartWaitsUntilTheBookedBoundary() = runTest {
        advanceTimeBy(4_000L)
        val starts = mutableListOf<Long>()
        RecordingScheduler.guardForegroundStart(
            this, booking, RecordingStartMode.FOREGROUND, { booking }, { currentTime },
        ) { starts.add(currentTime) }
        advanceTimeBy(4_999L)
        assertEquals(emptyList<Long>(), starts)
        advanceUntilIdle()
        assertEquals(listOf(booking.startMs), starts)
    }

    @Test fun backgroundDistantAndExpiredBookingsLeaveTheAlarmAlone() = runTest {
        var reads = 0
        fun checkBooking(mode: RecordingStartMode) {
            RecordingScheduler.guardForegroundStart(
                this, booking, mode, { reads++; booking }, { currentTime },
            ) { error("Unexpected start") }
        }
        checkBooking(RecordingStartMode.FOREGROUND)
        advanceTimeBy(booking.startMs)
        checkBooking(RecordingStartMode.BACKGROUND)
        advanceTimeBy(booking.endMs - booking.startMs)
        checkBooking(RecordingStartMode.FOREGROUND)
        advanceUntilIdle()
        assertEquals(0, reads)
    }

    @Test fun rechecksEligibilityAndDeadlineAfterReadingTheCommittedRow() = runTest {
        advanceTimeBy(8_000L)
        var starts = 0
        val staleRows = listOf(
            null,
            booking.copy(status = Recording.ACTIVE),
            booking.copy(status = Recording.DISMISSED),
            booking.copy(startMs = 11_000L),
            booking.copy(sourceId = Recording.NAS_SHARED_SOURCE_ID),
            booking.copy(detailCode = RecordingDetailCodes.AFTER_BOOT),
        )
        for (row in staleRows) {
            RecordingScheduler.guardForegroundStart(
                this, booking, RecordingStartMode.FOREGROUND, { row }, { currentTime },
            ) { starts++ }
        }
        RecordingScheduler.guardForegroundStart(
            this, booking, RecordingStartMode.FOREGROUND, { delay(8_000L); booking }, { currentTime },
        ) { starts++ }
        advanceUntilIdle()
        assertEquals(0, starts)
    }
}
