package com.dialbird.app.data.sync

import android.os.SystemClock

/**
 * Process-wide playback activity gate so background sync workers and launch syncs defer heavy
 * XMLTV/SQLite writes while video playback or Cast is actively streaming (or just stopped).
 */
object PlaybackActivityGate {
    const val DEFAULT_COOLDOWN_MS = 30_000L

    private val lock = Any()
    private var localPlaying = false
    private var castPlaying = false
    private var lastActiveElapsedMs = Long.MIN_VALUE

    @Volatile
    internal var elapsedClockMs: () -> Long = {
        runCatching { SystemClock.elapsedRealtime() }.getOrElse { System.nanoTime() / 1_000_000L }
    }

    fun setLocalPlaybackActive(active: Boolean) {
        synchronized(lock) {
            val prev = localPlaying
            if (active || prev) {
                val now = elapsedClockMs()
                lastActiveElapsedMs = if (lastActiveElapsedMs == Long.MIN_VALUE) now else maxOf(lastActiveElapsedMs, now)
            }
            localPlaying = active
        }
    }

    fun setCastPlaybackActive(active: Boolean) {
        synchronized(lock) {
            val prev = castPlaying
            if (active || prev) {
                val now = elapsedClockMs()
                lastActiveElapsedMs = if (lastActiveElapsedMs == Long.MIN_VALUE) now else maxOf(lastActiveElapsedMs, now)
            }
            castPlaying = active
        }
    }

    fun isPlaybackActiveNow(): Boolean = synchronized(lock) { localPlaying || castPlaying }

    fun isPlaybackActiveOrRecent(cooldownMs: Long = DEFAULT_COOLDOWN_MS): Boolean = synchronized(lock) {
        if (localPlaying || castPlaying) return true
        if (lastActiveElapsedMs == Long.MIN_VALUE) return false
        val delta = elapsedClockMs() - lastActiveElapsedMs
        delta in 0L until cooldownMs
    }

    internal fun resetForTests() {
        synchronized(lock) {
            localPlaying = false
            castPlaying = false
            lastActiveElapsedMs = Long.MIN_VALUE
            elapsedClockMs = {
                runCatching { SystemClock.elapsedRealtime() }.getOrElse { System.nanoTime() / 1_000_000L }
            }
        }
    }
}
