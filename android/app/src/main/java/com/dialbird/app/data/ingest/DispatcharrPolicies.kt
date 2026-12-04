package com.dialbird.app.data.ingest

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.recording.ProviderQuota

/** Simultaneous-stream budget for a Dispatcharr source: min(user override, Dispatcharr TunerCount), device-clamped. */
object DispatcharrConnectionBudget {
    const val UNKNOWN_DEFAULT: Int = 2

    /**
     * Dispatcharr's discover.json TunerCount is the SUM of max_streams over all active provider profiles (or 10 +
     * custom streams when any profile is unlimited) and ignores the channel profile, so it is an aggregate, not
     * the capacity one channel can draw on. Only a count within 1..[ProviderQuota.DEVICE_LIMIT] is treated as a
     * real limit; a larger count is "unknown" and Auto falls back to the conservative [UNKNOWN_DEFAULT].
     */
    fun usableTunerCount(tunerCount: Int?): Int? = tunerCount?.takeIf { it in 1..ProviderQuota.DEVICE_LIMIT }

    /**
     * override (1..DEVICE_LIMIT) capped by a usable tunerCount; a usable tunerCount alone; an aggregate tunerCount
     * (> DEVICE_LIMIT) alone -> [UNKNOWN_DEFAULT]; else previous (or UNKNOWN_DEFAULT); always within 1..DEVICE_LIMIT.
     */
    fun effective(userOverride: Int?, tunerCount: Int?, previous: Int?): Int {
        val limit = ProviderQuota.DEVICE_LIMIT
        val o = userOverride?.coerceIn(1, limit)
        val t = usableTunerCount(tunerCount)
        return when {
            o != null && t != null -> minOf(o, t)
            o != null -> o
            t != null -> t
            tunerCount != null && tunerCount > limit -> UNKNOWN_DEFAULT
            else -> (previous ?: UNKNOWN_DEFAULT).coerceIn(1, limit)
        }
    }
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
    ): DispatcharrRefreshAction {
        val changed = storedFingerprint != freshFingerprint || (!hasChannels && storedFingerprint.isBlank())
        if (changed) return if (busy) DispatcharrRefreshAction.DEFER else DispatcharrRefreshAction.FULL_SOURCE_SYNC
        if (!hasChannels) return DispatcharrRefreshAction.NONE
        val guideStale = guideFailedLastSync ||
            lastSyncEpochSec <= 0L ||
            nowSec < lastSyncEpochSec ||
            nowSec - lastSyncEpochSec >= EPG_MAX_AGE_SEC
        if (guideStale) return if (busy) DispatcharrRefreshAction.DEFER else DispatcharrRefreshAction.EPG_ONLY
        return DispatcharrRefreshAction.NONE
    }
}

/** Dispatcharr already fails over between its own provider streams; Dialbird must not hop between its channels. */
object DispatcharrFailoverPolicy {
    /** true when [from] is on a DISPATCHARR source and [to] is on any DISPATCHARR source (same server already failed over). */
    fun isRedundantHop(from: ChannelEntity, to: ChannelEntity, sourceTypeBySourceId: Map<String, String>): Boolean =
        isDispatcharr(sourceTypeBySourceId[from.sourceId]) && isDispatcharr(sourceTypeBySourceId[to.sourceId])

    private fun isDispatcharr(rawType: String?): Boolean =
        rawType != null && SourceType.fromString(rawType) == SourceType.DISPATCHARR
}
