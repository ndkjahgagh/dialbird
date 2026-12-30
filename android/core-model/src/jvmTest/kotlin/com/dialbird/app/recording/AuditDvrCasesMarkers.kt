package com.dialbird.app.recording
import kotlin.test.*
class AuditDvrCasesMarkers {
    @Test fun plannedBreaksFreeTrackingSlots() {
        val scanner = Scte35TsScanner(0L)
        repeat(65) {
            scanner.recordSegmentation(it.toLong(),0x30,it*120_000L,30_000L)
        }
        assertEquals(65,scanner.finish(65*120_000L).size)
    }
}
