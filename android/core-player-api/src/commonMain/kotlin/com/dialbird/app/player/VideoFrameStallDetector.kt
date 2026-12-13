package com.dialbird.app.player

/**
 * One instance per output, sampled on the slot owner thread using a monotonic clock.
 * [frameCounter] is an output token (rendered-buffer count or a fresh GPU pass sample),
 * never media position. Inactive periods and unavailable measurements cannot count as stalls.
 */
class VideoFrameStallDetector(
    private val timeoutMs: Long = 12_000L,
    private val requireProgressBeforeArming: Boolean = false,
) {
    private var lastToken: Long? = null
    private var unchangedSinceMs = 0L
    private var witnessedProgress = false
    private var reported = false

    init { require(timeoutMs > 0L) }

    /** Reports at most once until [reset], even if the output resumes or is detached. */
    fun sample(nowMs: Long, frameCounter: Long?, eligible: Boolean): Boolean {
        if (reported) return false
        if (!eligible || frameCounter == null) {
            suspendObservation()
            return false
        }
        if (nowMs < unchangedSinceMs) suspendObservation()
        if (lastToken != frameCounter) {
            if (lastToken != null) witnessedProgress = true
            lastToken = frameCounter
            unchangedSinceMs = nowMs
            return false
        }
        if (requireProgressBeforeArming && !witnessedProgress) return false
        if (nowMs - unchangedSinceMs < timeoutMs) return false
        reported = true
        return true
    }

    fun suspendObservation() {
        lastToken = null
        witnessedProgress = false
        unchangedSinceMs = 0L
    }

    fun reset() {
        suspendObservation()
        reported = false
    }
}
