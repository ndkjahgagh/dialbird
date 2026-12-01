package com.dialbird.app.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundRecordingStartPolicyTest {

    @Test
    fun futureWindow_neverStartsImmediately_regardlessOfCaller() {
        for (mode in RecordingStartMode.values()) {
            for (exact in listOf(true, false)) {
                assertEquals(
                    ImmediateStartPath.NONE,
                    RecordingStartPolicy.immediateStartPath(future = true, startMode = mode, exactAlarmsAllowed = exact),
                )
            }
        }
    }

    @Test
    fun foregroundCaller_keepsDirectServiceStart() {
        assertEquals(
            ImmediateStartPath.DIRECT_START,
            RecordingStartPolicy.immediateStartPath(false, RecordingStartMode.FOREGROUND, exactAlarmsAllowed = true),
        )
        assertEquals(
            ImmediateStartPath.DIRECT_START,
            RecordingStartPolicy.immediateStartPath(false, RecordingStartMode.FOREGROUND, exactAlarmsAllowed = false),
        )
    }

    @Test
    fun backgroundCaller_withExactAlarms_usesExemptExactAlarm() {
        assertEquals(
            ImmediateStartPath.EXACT_ALARM,
            RecordingStartPolicy.immediateStartPath(false, RecordingStartMode.BACKGROUND, exactAlarmsAllowed = true),
        )
    }

    @Test
    fun backgroundCaller_withoutExactAlarms_fallsBackToBestEffortStart() {
        assertEquals(
            ImmediateStartPath.BEST_EFFORT_DIRECT_START,
            RecordingStartPolicy.immediateStartPath(false, RecordingStartMode.BACKGROUND, exactAlarmsAllowed = false),
        )
    }

    @Test
    fun androidLimitFailure_isRetryable() {
        assertTrue(RecordingStartPolicy.isRetryableFailure(Recording.FAILED, RecordingDetailCodes.ANDROID_LIMIT, "any"))
        // Legacy rows written before detail codes existed carry only the English message.
        assertTrue(RecordingStartPolicy.isRetryableFailure(Recording.FAILED, null, RecordingScheduler.ANDROID_LIMIT))
    }

    @Test
    fun otherFailuresAndRealRecordings_areNotRetryable() {
        assertFalse(RecordingStartPolicy.isRetryableFailure(Recording.FAILED, RecordingDetailCodes.STOPPED_BY_USER, ""))
        assertFalse(RecordingStartPolicy.isRetryableFailure(Recording.FAILED, RecordingDetailCodes.STREAM_ERROR, ""))
        assertFalse(RecordingStartPolicy.isRetryableFailure(Recording.FAILED, RecordingDetailCodes.MISSED_WINDOW, ""))
        assertFalse(RecordingStartPolicy.isRetryableFailure(Recording.FAILED, null, "something else"))
        assertFalse(RecordingStartPolicy.isRetryableFailure(Recording.PARTIAL, RecordingDetailCodes.ANDROID_LIMIT, ""))
        assertFalse(RecordingStartPolicy.isRetryableFailure(Recording.SCHEDULED, RecordingDetailCodes.ANDROID_LIMIT, ""))
    }

    @Test
    fun existingSlotAction_insertsReplacesOrConflicts() {
        assertEquals(ExistingSlotAction.INSERT, RecordingStartPolicy.existingSlotAction(null, null, null))
        assertEquals(
            ExistingSlotAction.REPLACE_RETRYABLE,
            RecordingStartPolicy.existingSlotAction(Recording.FAILED, RecordingDetailCodes.ANDROID_LIMIT, "denied"),
        )
        assertEquals(
            ExistingSlotAction.REPLACE_RETRYABLE,
            RecordingStartPolicy.existingSlotAction(Recording.FAILED, null, RecordingScheduler.ANDROID_LIMIT),
        )
        for (status in listOf(Recording.SCHEDULED, Recording.ACTIVE, Recording.COMPLETE, Recording.PARTIAL, Recording.DELETING, Recording.SKIPPED)) {
            assertEquals(status, ExistingSlotAction.CONFLICT, RecordingStartPolicy.existingSlotAction(status, null, null))
        }
        assertEquals(
            ExistingSlotAction.CONFLICT,
            RecordingStartPolicy.existingSlotAction(Recording.FAILED, RecordingDetailCodes.STOPPED_BY_USER, ""),
        )
    }
}
