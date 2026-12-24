package com.dialbird.app.data.db

/**
 * Guardrails for Settings -> Storage Breakdown, Quick-Clean & Safe DB `VACUUM` (Tier 2A #1).
 */
object StorageMaintenancePolicy {
    const val SUGGEST_VACUUM_RECLAIMABLE_BYTES = 32L * 1024L * 1024L // 32 MiB
    const val VACUUM_RAM_HEADROOM_BYTES = 32L * 1024L * 1024L // 32 MiB

    enum class VacuumEligibility {
        ELIGIBLE,
        INSUFFICIENT_FREE_SPACE,
        INSUFFICIENT_MEMORY,
        BELOW_SUGGESTION_THRESHOLD,
    }

    enum class QuickCleanResult {
        CLEARED,

        /** Artwork and startup data were cleared; playback files were in use. */
        PLAYBACK_FILES_KEPT,
    }

    data class StorageBreakdown(
        val databaseBytes: Long,
        val walBytes: Long,
        val freelistBytes: Long,
        val artworkCacheBytes: Long,
        val playbackCacheBytes: Long,
        val offlineDownloadsBytes: Long,
        val recordingsBytes: Long,
        val usableDiskBytes: Long,
        val availableRamBytes: Long = -1L,
    ) {
        val totalAppManagedBytes: Long
            get() = databaseBytes + walBytes + artworkCacheBytes + playbackCacheBytes +
                offlineDownloadsBytes + recordingsBytes

        val shouldSuggestVacuum: Boolean
            get() = freelistBytes >= SUGGEST_VACUUM_RECLAIMABLE_BYTES &&
                (usableDiskBytes < 0L || usableDiskBytes >= databaseBytes)
    }

    /** Minimum available RAM required before attempting `VACUUM` safely, including safety headroom. */
    fun requiredVacuumMemoryBytes(databaseBytes: Long, freelistBytes: Long): Long {
        val dbBytes = databaseBytes.coerceAtLeast(0L)
        val expectedCompactBytes = (dbBytes - freelistBytes.coerceAtLeast(0L)).coerceAtLeast(0L)
        val headroom = if (expectedCompactBytes >= SUGGEST_VACUUM_RECLAIMABLE_BYTES) VACUUM_RAM_HEADROOM_BYTES else 0L
        return if (Long.MAX_VALUE - expectedCompactBytes < headroom) Long.MAX_VALUE else expectedCompactBytes + headroom
    }

    /**
     * P07-03: Dialbird opens SQLite with `PRAGMA temp_store = MEMORY` (and bundled SQLite uses
     * `TEMP_STORE=3`), so `VACUUM` buffers its temporary copy in RAM rather than on disk.
     * Callers that know free/available heap memory pass [availableRamBytes] to avoid OOM kills on TV sticks.
     */
    fun evaluateVacuumEligibility(
        databaseBytes: Long,
        freelistBytes: Long,
        usableDiskBytes: Long,
        force: Boolean = false,
        availableRamBytes: Long = -1L,
    ): VacuumEligibility {
        val dbBytes = databaseBytes.coerceAtLeast(0L)
        if (usableDiskBytes in 0L until dbBytes) {
            return VacuumEligibility.INSUFFICIENT_FREE_SPACE
        }
        val requiredRamBytes = requiredVacuumMemoryBytes(dbBytes, freelistBytes)
        if (availableRamBytes in 0L until requiredRamBytes) {
            return VacuumEligibility.INSUFFICIENT_MEMORY
        }
        if (!force && freelistBytes < SUGGEST_VACUUM_RECLAIMABLE_BYTES) {
            return VacuumEligibility.BELOW_SUGGESTION_THRESHOLD
        }
        return VacuumEligibility.ELIGIBLE
    }
}
