package com.dialbird.app.vm.core

import com.dialbird.app.recording.ProviderQuota
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/** D-45: LAN DVR Companion error codes become typed failures, so Apple shows localized text instead of the English body. */
class DvrScheduleFailureCodeTest {
    @Test
    fun companionErrorCodesMapToTypedLocalizableFailures() {
        val osTask = dvrScheduleFailureForCode("OS_SCHEDULER_FAILED", "Failed to schedule OS DVR task")
        assertIs<DvrScheduleUnavailableException>(osTask)
        assertEquals(DvrScheduleErrorReason.OS_SCHEDULER_FAILED, osTask.reason)
        assertEquals("Failed to schedule OS DVR task", osTask.message, "the English text stays for logs only")

        val disabled = dvrScheduleFailureForCode("SOURCE_DISABLED", "Playlist source is disabled")
        assertIs<DvrScheduleRejectedException>(disabled)
        assertEquals(DvrScheduleErrorReason.SOURCE_DISABLED, disabled.reason)

        val deviceLimit = dvrScheduleFailureForCode(" DEVICE_LIMIT ", "At most 5 concurrent recordings are supported")
        assertIs<DvrScheduleRejectedException>(deviceLimit)
        assertEquals(DvrScheduleErrorReason.DEVICE_LIMIT, deviceLimit.reason)
        assertEquals(ProviderQuota.DEVICE_LIMIT, deviceLimit.limit, "the localized device-limit text needs the cap")

        assertIs<DvrScheduleRejectedException>(dvrScheduleFailureForCode("CONNECTION_OVERLAP", "overlap"))
        assertIs<DvrScheduleRejectedException>(dvrScheduleFailureForCode("CHANNEL_SLOT_TAKEN", "slot"))
    }

    @Test
    fun absentOrUnknownCodesStayUntyped() {
        // Older companions send no code; unknown codes from newer ones fall back to the server text.
        assertNull(dvrScheduleFailureForCode(null, "Recording id is currently busy"))
        assertNull(dvrScheduleFailureForCode("", "x"))
        assertNull(dvrScheduleFailureForCode("SOMETHING_NEW", "x"))
        assertNull(dvrScheduleFailureForCode("source_disabled", "x"), "codes are exact enum names")
    }
}
