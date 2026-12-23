package com.dialbird.app.data.db

import com.dialbird.app.data.db.StorageMaintenancePolicy.StorageBreakdown
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StorageBreakdownTest {
    private val breakdown = StorageBreakdown(
        databaseBytes = 100L,
        walBytes = 20L,
        freelistBytes = StorageMaintenancePolicy.SUGGEST_VACUUM_RECLAIMABLE_BYTES,
        artworkCacheBytes = 3L,
        playbackCacheBytes = 4L,
        offlineDownloadsBytes = 5L,
        recordingsBytes = 6L,
        usableDiskBytes = 1_000L,
    )

    @Test
    fun totalCountsEveryManagedFileOnceAndLeavesOutFreeSpace() {
        assertEquals(138L, breakdown.totalAppManagedBytes)
    }

    @Test
    fun compactionIsSuggestedOnlyWhenItWouldHelpAndFits() {
        assertTrue(breakdown.shouldSuggestVacuum)
        assertTrue(breakdown.copy(usableDiskBytes = -1L).shouldSuggestVacuum)
        assertFalse(breakdown.copy(usableDiskBytes = 99L).shouldSuggestVacuum)
        assertFalse(breakdown.copy(freelistBytes = breakdown.freelistBytes - 1L).shouldSuggestVacuum)
    }
}
