package com.dialbird.app.player

/** Main-thread state for one logical selection. A decoder restart never renews its retry budget. */
internal class VideoOutputGuard(
    private val timingProbe: Boolean = false,
    private val stallTimeoutMs: Long = DEFAULT_STALL_TIMEOUT_MS,
) {
    companion object {
        const val DEFAULT_STALL_TIMEOUT_MS: Long = 12_000L
    }

    enum class Action { NONE, RESTART, FAIL }

    private var detector = VideoFrameStallDetector(
        timeoutMs = stallTimeoutMs,
        requireProgressBeforeArming = timingProbe,
    )
    var attemptedRestart = false
        private set

    private var lastPositionMs: Long? = null

    fun suspendObservation() {
        lastPositionMs = null
        detector.suspendObservation()
    }

    fun sample(
        nowMs: Long, token: Long?, eligible: Boolean,
        isLive: Boolean = true, positionMs: Long? = null, durationMs: Long? = null,
    ): Action {
        val previous = lastPositionMs
        lastPositionMs = positionMs.takeIf { eligible }
        // An audio tail can continue past the last frame. A frozen clock, live media
        // or an unknown duration must still get the normal stall check.
        val closingAudio = !isLive && previous != null && positionMs != null && positionMs > previous &&
            VideoFrameStallDetector.isNearEnd(positionMs, durationMs)
        if (!detector.sample(nowMs, token, eligible && !closingAudio)) return Action.NONE
        if (attemptedRestart) return Action.FAIL
        attemptedRestart = true
        // The output has already demonstrated that this device exposes a working signal.
        detector = VideoFrameStallDetector(timeoutMs = stallTimeoutMs)
        return Action.RESTART
    }
}
