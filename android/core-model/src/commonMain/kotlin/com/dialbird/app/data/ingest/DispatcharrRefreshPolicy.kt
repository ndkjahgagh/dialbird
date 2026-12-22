package com.dialbird.app.data.ingest

import com.dialbird.app.recording.ProviderQuota

/**
 * Dispatcharr advertises a server-wide TunerCount. It cannot tell us the streams
 * available for a given channel, so only an explicit user choice limits a source.
 */
object DispatcharrConnectionBudget {
    /** Persisted only in Dispatcharr source rows. The editor stores null for this mode. */
    const val SERVER_MANAGED = 0

    fun effective(userOverride: Int?): Int =
        userOverride?.coerceIn(1, ProviderQuota.DEVICE_LIMIT) ?: SERVER_MANAGED
}

enum class DispatcharrRefreshAction { NONE, FULL_SOURCE_SYNC, EPG_ONLY, DEFER }

/** Decides what a cheap M3U fingerprint check should trigger for one Dispatcharr source. */
object DispatcharrRefreshPolicy {
    const val FOREGROUND_CHECK_INTERVAL_MS: Long = 5 * 60_000L
    const val FIRST_CHECK_DELAY_MS: Long = 3_000L
    const val EPG_MAX_AGE_SEC: Long = 3 * 3600L

    /**
     * The catalog counts as changed only when the fingerprint differs, or when the source was never synced
     * (blank stored fingerprint and no rows). A source that legitimately synced to zero channels (empty profile,
     * every stream rejected as foreign-origin) keeps its fingerprint and is NOT re-synced every tick; it also
     * skips the guide refresh because there is nothing to attach programmes to.
     */
    fun decide(
        storedFingerprint: String,
        freshFingerprint: String,
        hasChannels: Boolean,
        lastSyncEpochSec: Long,
        nowSec: Long,
        busy: Boolean,
        guideFailedLastSync: Boolean = false,
        lastGuideAttemptEpochSec: Long = 0L,
        consecutiveGuideFailures: Int = 0,
    ): DispatcharrRefreshAction {
        val changed = storedFingerprint != freshFingerprint || (!hasChannels && storedFingerprint.isBlank())
        if (changed) return if (busy) DispatcharrRefreshAction.DEFER else DispatcharrRefreshAction.FULL_SOURCE_SYNC
        if (!hasChannels) return DispatcharrRefreshAction.NONE
        if (guideFailedLastSync && lastGuideAttemptEpochSec > 0L) {
            val delaySec = (1800L shl (consecutiveGuideFailures - 1).coerceIn(0, 5)).coerceAtMost(21_600L)
            if (nowSec - lastGuideAttemptEpochSec in 0L until delaySec) return DispatcharrRefreshAction.NONE
        }
        val guideStale = guideFailedLastSync ||
            lastSyncEpochSec <= 0L ||
            nowSec < lastSyncEpochSec ||
            nowSec - lastSyncEpochSec >= EPG_MAX_AGE_SEC
        if (guideStale) return if (busy) DispatcharrRefreshAction.DEFER else DispatcharrRefreshAction.EPG_ONLY
        return DispatcharrRefreshAction.NONE
    }
}
