package com.dialbird.app.recording

/**
 * Proactive free-disk guard for active recordings so captures warn early and stop cleanly as
 * `PARTIAL` before hitting reactive `ENOSPC` write failures.
 */
object RecordingDiskSpacePolicy {
    enum class Status {
        OK,
        WARN,
        STOP_PARTIAL,
    }

    const val POLL_INTERVAL_MS = 45_000L
    const val DEFAULT_WARN_THRESHOLD_BYTES = 1_536L * 1024L * 1024L // 1.5 GiB
    const val DEFAULT_STOP_THRESHOLD_BYTES = 512L * 1024L * 1024L // 512 MiB

    fun evaluate(
        usableBytes: Long,
        warnThresholdBytes: Long = DEFAULT_WARN_THRESHOLD_BYTES,
        stopThresholdBytes: Long = DEFAULT_STOP_THRESHOLD_BYTES,
    ): Status {
        if (usableBytes < 0L) return Status.OK // Unknown filesystem capacity; fall back to reactive ENOSPC.
        return when {
            usableBytes <= stopThresholdBytes -> Status.STOP_PARTIAL
            usableBytes <= warnThresholdBytes -> Status.WARN
            else -> Status.OK
        }
    }
}
