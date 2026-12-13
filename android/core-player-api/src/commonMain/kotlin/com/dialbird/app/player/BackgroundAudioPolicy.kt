package com.dialbird.app.player

import com.dialbird.app.player.api.SlotPlaybackStatus

/**
 * Pure platform-agnostic policy decisions for background audio continuation and playback service
 * lifecycle handoff.
 */
object BackgroundAudioPolicy {

    data class Inputs(
        val isTvDevice: Boolean,
        val backgroundAudioEnabled: Boolean,
        val castActive: Boolean,
        val parentalUnlocked: Boolean,
        val singlePlayerOpen: Boolean,
        val isLiveStream: Boolean,
        val isPaused: Boolean,
        val hasError: Boolean,
        val contentAllowedWhileLocked: Boolean,
        val hasLocalPlayer: Boolean,
        val hasMediaSession: Boolean,
        val playWhenReady: Boolean,
        val playbackEnded: Boolean,
    )

    fun shouldContinueInBackground(i: Inputs): Boolean {
        if (i.isTvDevice || !i.backgroundAudioEnabled || i.castActive) return false
        if (i.parentalUnlocked) return false
        if (!i.singlePlayerOpen || !i.isLiveStream || i.isPaused || i.hasError) return false
        if (!i.contentAllowedWhileLocked) return false
        if (!i.hasLocalPlayer || !i.hasMediaSession) return false
        return i.playWhenReady && !i.playbackEnded
    }

    enum class StartDecision { START, REFUSE_NOT_REQUESTED, REFUSE_TELEVISION, REFUSE_NO_SESSION }

    fun startDecision(startRequested: Boolean, isTelevision: Boolean, hasSession: Boolean): StartDecision = when {
        !startRequested -> StartDecision.REFUSE_NOT_REQUESTED
        isTelevision -> StartDecision.REFUSE_TELEVISION
        !hasSession -> StartDecision.REFUSE_NO_SESSION
        else -> StartDecision.START
    }

    fun isTelevisionLike(
        uiModeTelevision: Boolean,
        hasLeanback: Boolean,
        hasLegacyTelevision: Boolean,
        hasTouchscreen: Boolean,
        dpadNavigation: Boolean,
    ): Boolean = uiModeTelevision || hasLeanback || hasLegacyTelevision || (!hasTouchscreen && dpadNavigation)

    fun shouldFallbackOnPromotionFailure(
        failedAttemptId: Long,
        activeAttemptId: Long,
        isHostForeground: Boolean,
        backgroundLiveAudioActive: Boolean,
    ): Boolean = failedAttemptId > 0L &&
        failedAttemptId == activeAttemptId &&
        !isHostForeground &&
        backgroundLiveAudioActive

    fun shouldExposeSession(serviceActive: Boolean, hasSession: Boolean): Boolean = serviceActive && hasSession

    const val MISSING_SESSION_STOP_GRACE_MS = 10_000L
    const val IDLE_STOP_GRACE_MS = 30_000L
    const val ERROR_STOP_GRACE_MS = 120_000L

    fun serviceStopDelayMs(hasSession: Boolean, status: SlotPlaybackStatus, hasPlayerError: Boolean): Long? = when {
        !hasSession -> MISSING_SESSION_STOP_GRACE_MS
        status == SlotPlaybackStatus.ERROR || (status == SlotPlaybackStatus.IDLE && hasPlayerError) -> ERROR_STOP_GRACE_MS
        status == SlotPlaybackStatus.IDLE || status == SlotPlaybackStatus.ENDED -> IDLE_STOP_GRACE_MS
        else -> null
    }
}
