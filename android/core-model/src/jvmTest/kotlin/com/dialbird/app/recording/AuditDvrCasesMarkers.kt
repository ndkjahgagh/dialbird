package com.dialbird.app.recording
import kotlin.test.*
class AuditDvrCasesMarkers {
    @Test fun reusedIdKeepsBothBreaksDespiteLateEnd() {
        val scanner = Scte35TsScanner(0L)
        scanner.recordSegmentation(42L, 0x30, 0L, 30_000L)
        scanner.recordSegmentation(42L, 0x30, 120_000L, 30_000L)
        scanner.recordSegmentation(42L, 0x31, 30_000L, null)
        assertEquals(2, scanner.finish(180_000L).size)
    }

    @Test fun plannedBreaksFreeTrackingSlots() {
        val scanner = Scte35TsScanner(0L)
        repeat(65) {
            scanner.recordSegmentation(it.toLong(),0x30,it*120_000L,30_000L)
        }
        assertEquals(65,scanner.finish(65*120_000L).size)
    }
}
