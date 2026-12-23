package com.dialbird.app.recording

/**
 * Keeps the CPU awake for one recording. The lock can only be released through [releaseAfter],
 * so finalization and persistence always complete before the device may sleep.
 */
internal class RecordingWakeLock(private val create: () -> Handle?) {
    interface Handle {
        val isHeld: Boolean
        fun acquire(timeoutMs: Long)
        fun release()
    }

    private var handle: Handle? = null

    /** Acquires the lock, or extends the one already held. A lock that failed to acquire is retried. */
    fun acquire(timeoutMs: Long) {
        val current = handle
        if (current != null) {
            runCatching { current.acquire(timeoutMs) }
        } else {
            handle = runCatching { create()?.also { it.acquire(timeoutMs) } }.getOrNull()
        }
    }

    suspend fun releaseAfter(finish: suspend () -> Unit) {
        try {
            finish()
        } finally {
            runCatching { handle?.takeIf { it.isHeld }?.release() }
        }
    }
}
