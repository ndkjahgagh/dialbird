package com.dialbird.app.data.db

/**
 * Guardrails for Settings -> Storage Breakdown, Quick-Clean & Safe DB `VACUUM` (Tier 2A #1).
 */
object StorageMaintenancePolicy {
    const val SUGGEST_VACUUM_RECLAIMABLE_BYTES = 32L * 1024L * 1024L // 32 MiB

    enum class VacuumEligibility {
        ELIGIBLE,
        INSUFFICIENT_FREE_SPACE,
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
    ) {
        val totalAppManagedBytes: Long
            get() = databaseBytes + walBytes + artworkCacheBytes + playbackCacheBytes +
                offlineDownloadsBytes + recordingsBytes

        val shouldSuggestVacuum: Boolean
            get() = freelistBytes >= SUGGEST_VACUUM_RECLAIMABLE_BYTES &&
                (usableDiskBytes < 0L || usableDiskBytes >= databaseBytes)
    }

    fun evaluateVacuumEligibility(
        databaseBytes: Long,
        freelistBytes: Long,
        usableDiskBytes: Long,
        force: Boolean = false,
    ): VacuumEligibility {
        if (usableDiskBytes in 0L until databaseBytes.coerceAtLeast(0L)) {
            return VacuumEligibility.INSUFFICIENT_FREE_SPACE
        }
        if (!force && freelistBytes < SUGGEST_VACUUM_RECLAIMABLE_BYTES) {
            return VacuumEligibility.BELOW_SUGGESTION_THRESHOLD
        }
        return VacuumEligibility.ELIGIBLE
    }
}
