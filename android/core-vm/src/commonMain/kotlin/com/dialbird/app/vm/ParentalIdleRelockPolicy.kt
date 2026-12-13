package com.dialbird.app.vm

import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import kotlinx.coroutines.delay

/**
 * D-20: inactivity re-lock of an unlocked Parental Controls session or Kids-settings unlock. Used by Desktop
 * alongside its minimize, hide-to-tray and OS-session-lock re-locks; Android re-locks on background instead.
 */
object ParentalIdleRelockPolicy {
    const val PREF_KEY = "parental_idle_relock_min"

    /** 0 turns the inactivity re-lock off. */
    const val OFF = 0
    const val DEFAULT_MINUTES = 10
    val OPTIONS_MIN: List<Int> = listOf(OFF, 5, 10, 30, 60)

    /** Unknown stored values fall back to [DEFAULT_MINUTES]. */
    fun clamp(minutes: Int): Int = if (minutes in OPTIONS_MIN) minutes else DEFAULT_MINUTES

    /** Something a re-lock would take away: an unlocked parental session or unlocked Kids settings. */
    fun hasUnlockedState(parentUnlocked: Boolean, kidsSettingsUnlocked: Boolean, activeProfileIsKids: Boolean): Boolean =
        parentUnlocked || (activeProfileIsKids && kidsSettingsUnlocked)

    /**
     * Video that is actually playing, which counts as activity. A paused, failed or stalled single player, and a
     * Multi-View page whose tiles have all failed, do not: an unlocked session left on them must still re-lock.
     */
    fun isVideoPlaying(state: MainUiState): Boolean {
        val player = state.singlePlayer
        if (player.isSinglePlayerOpen) {
            return !player.isPaused && player.errorMessage == null && !player.stallDetected
        }
        val multiView = state.multiView
        return state.activeSection == NavSection.MULTI_VIEW &&
            multiView.tileChannels.indices.any { it !in multiView.tileErrors }
    }

    /**
     * Milliseconds until the re-lock is due, or null when no timer should run (off, nothing unlocked, or video is
     * playing, which counts as activity). 0 means re-lock now.
     */
    fun remainingMs(
        nowMs: Long,
        lastActivityMs: Long,
        minutes: Int,
        hasUnlockedState: Boolean,
        playbackActive: Boolean,
    ): Long? {
        val clean = clamp(minutes)
        if (clean == OFF || !hasUnlockedState || playbackActive) return null
        val timeoutMs = clean * 60_000L
        val idleMs = (nowMs - lastActivityMs).coerceAtLeast(0L)
        return (timeoutMs - idleMs).coerceAtLeast(0L)
    }

    /**
     * Runs one re-lock countdown for a fixed (setting, unlocked, playing) state: returns without re-locking when
     * no timer applies, otherwise re-checks [lastActivityMs] (moved forward by input) until the idle time reaches
     * the timeout and then calls [relock] once. The caller restarts it whenever that state changes.
     */
    suspend fun runTimer(
        minutes: Int,
        hasUnlockedState: Boolean,
        playbackActive: Boolean,
        nowMs: () -> Long,
        lastActivityMs: () -> Long,
        relock: () -> Unit,
    ) {
        while (true) {
            val remainingMs = remainingMs(
                nowMs = nowMs(),
                lastActivityMs = lastActivityMs(),
                minutes = minutes,
                hasUnlockedState = hasUnlockedState,
                playbackActive = playbackActive,
            ) ?: return
            if (remainingMs <= 0L) {
                relock()
                return
            }
            delay(remainingMs.coerceIn(1_000L, 60_000L))
        }
    }
}
