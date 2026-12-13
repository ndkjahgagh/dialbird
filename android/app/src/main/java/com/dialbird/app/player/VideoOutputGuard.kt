package com.dialbird.app.player

/** Main-thread state for one logical selection. A decoder restart never renews its retry budget. */
internal class VideoOutputGuard(private val timingProbe: Boolean = false) {
    enum class Action { NONE, RESTART, FAIL }

    private var detector = VideoFrameStallDetector(requireProgressBeforeArming = timingProbe)
    var attemptedRestart = false
        private set

    fun suspendObservation() = detector.suspendObservation()

    fun sample(nowMs: Long, token: Long?, eligible: Boolean): Action {
        if (!detector.sample(nowMs, token, eligible)) return Action.NONE
        if (attemptedRestart) return Action.FAIL
        attemptedRestart = true
        // The output has already demonstrated that this device exposes a working signal.
        detector = VideoFrameStallDetector()
        return Action.RESTART
    }
}
