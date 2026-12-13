package com.dialbird.app.recording

import com.dialbird.app.recording.StreamCapacity.RecordingAvailability.FREE
import com.dialbird.app.recording.StreamCapacity.RecordingAvailability.FULL
import com.dialbird.app.recording.StreamCapacity.RecordingAvailability.WOULD_PAUSE
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RecordingAvailabilityTest {
    private val capacity = StreamCapacity()
    private val shared = ProviderQuota("shared", 2)
    private val other = ProviderQuota("other", 1)
    private val paused = mutableListOf<String>()

    @Test
    fun freeChecksDoNotReserveTheRemainingSlot() {
        assertTrue(capacity.record("scheduled", shared))
        repeat(3) { assertEquals(FREE, capacity.recordingAvailability(shared.copy())) }
        assertTrue(capacity.owns("scheduled"))
        assertTrue(capacity.watch("player", shared) { paused.add("player") })
        assertTrue(paused.isEmpty())
    }

    @Test
    fun sharedAccountPreviewPreservesBothViewersUntilRecordingActuallyStarts() {
        assertTrue(capacity.watch("audible", shared) { paused.add("audible") })
        assertTrue(capacity.watch("muted", shared.copy(), isAudible = { false }) { paused.add("muted") })
        repeat(3) {
            assertEquals(WOULD_PAUSE, capacity.recordingAvailability(shared.copy()))
            assertEquals(FREE, capacity.recordingAvailability(other))
            assertTrue(capacity.owns("audible"))
            assertTrue(capacity.owns("muted"))
            assertTrue(paused.isEmpty())
        }
        assertTrue(capacity.record("dvr", shared))
        assertEquals(listOf("muted"), paused)
        assertTrue(capacity.owns("audible"))
        assertFalse(capacity.owns("muted"))
        assertTrue(capacity.owns("dvr"))
    }

    @Test
    fun fullRecordingAccountCannotBorrowAnUnrelatedViewerSlot() {
        assertTrue(capacity.record("first", shared))
        assertTrue(capacity.record("second", shared.copy()))
        assertTrue(capacity.watch("unrelated", other) { paused.add("unrelated") })
        repeat(3) { assertEquals(FULL, capacity.recordingAvailability(shared)) }
        assertFalse(capacity.record("third", shared))
        assertFalse(capacity.owns("third"))
        assertTrue(capacity.owns("first"))
        assertTrue(capacity.owns("second"))
        assertTrue(capacity.owns("unrelated"))
        assertTrue(paused.isEmpty())
        capacity.release("first")
        assertEquals(FREE, capacity.recordingAvailability(shared))
    }

    @Test
    fun deviceCeilingDistinguishesAPausableViewerFromAllRecordingLeases() {
        val recorders = (1 until ProviderQuota.DEVICE_LIMIT).map { "recorder-$it" }
        recorders.forEach { assertTrue(capacity.record(it, ProviderQuota(it, 1))) }
        assertTrue(capacity.watch("viewer", other) { paused.add("viewer") })
        repeat(3) { assertEquals(WOULD_PAUSE, capacity.recordingAvailability(shared)) }
        assertTrue(capacity.owns("viewer"))
        assertTrue(paused.isEmpty())
        assertTrue(capacity.record("final", shared))
        assertEquals(listOf("viewer"), paused)
        repeat(3) { assertEquals(FULL, capacity.recordingAvailability(other)) }
        assertFalse(capacity.record("overflow", other))
        assertTrue(recorders.all { capacity.owns(it) })
        assertTrue(capacity.owns("final"))
        assertEquals(listOf("viewer"), paused)
    }
}
