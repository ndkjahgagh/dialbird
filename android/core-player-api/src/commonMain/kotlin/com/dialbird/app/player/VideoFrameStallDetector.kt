package com.dialbird.app.player

/**
 * One instance per output, sampled on the slot owner thread using a monotonic clock.
 * [frameCounter] is an output token (rendered-buffer count or a fresh GPU pass sample),
 * never media position. Inactive periods and unavailable measurements cannot count as stalls.
 */
class VideoFrameStallDetector(
    private val timeoutMs: Long = 12_000L,
    private val requireProgressBeforeArming: Boolean = false,
    /** Continuous progress after which a later freeze counts as a new incident. Null waits for [reset]. */
    private val rearmAfterMs: Long? = null,
) {
    private var lastToken: Long? = null
    private var unchangedSinceMs = 0L
    private var witnessedProgress = false
    private var reported = false
    private var progressSinceMs: Long? = null

    init { require(timeoutMs > 0L) }

    /** Reports an incident once, even if the output briefly resumes or is detached. */
    fun sample(nowMs: Long, frameCounter: Long?, eligible: Boolean): Boolean {
        if (!eligible || frameCounter == null) {
            suspendObservation()
            return false
        }
        if (nowMs < unchangedSinceMs) suspendObservation()
        if (lastToken != frameCounter) {
            if (lastToken != null) witnessedProgress = true
            val since = progressSinceMs ?: nowMs.also { progressSinceMs = it }
            if (rearmAfterMs != null && nowMs - since >= rearmAfterMs) reported = false
            lastToken = frameCounter
            unchangedSinceMs = nowMs
            return false
        }
        // A token that repeats for longer than one slow frame is no longer continuous progress.
        if (nowMs - unchangedSinceMs >= PROGRESS_GAP_MS) progressSinceMs = null
        if (reported) return false
        if (requireProgressBeforeArming && !witnessedProgress) return false
        if (nowMs - unchangedSinceMs < timeoutMs) return false
        reported = true
        return true
    }

    fun suspendObservation() {
        lastToken = null
        witnessedProgress = false
        unchangedSinceMs = 0L
        progressSinceMs = null
    }

    fun reset() {
        suspendObservation()
        reported = false
    }

    companion object {
        private const val PROGRESS_GAP_MS = 3_000L
        private const val CLOSING_AUDIO_MS = 60_000L

        /** Closing music can outlast the picture, so a still picture this near the end of a file is not a fault. */
        fun isNearEnd(positionMs: Long?, durationMs: Long?): Boolean =
            positionMs != null && durationMs != null && durationMs > 0L && durationMs - positionMs <= CLOSING_AUDIO_MS
    }
}
