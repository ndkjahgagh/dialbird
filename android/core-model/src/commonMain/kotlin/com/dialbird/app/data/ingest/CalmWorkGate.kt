package com.dialbird.app.data.ingest

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.delay

internal expect fun platformUptimeMs(): Long

/**
 * Monotonic calm-moment throttle for background CPU/IO indexing tasks on Android TV so rapid
 * D-pad scrolling never competes with non-urgent catalog/EPG work, bounded by [MAX_PAUSE_MS].
 */
object CalmWorkGate {

    const val DEFAULT_QUIET_MS: Long = 2_500L
    const val MAX_PAUSE_MS: Long = 30_000L

    private val lastUserInputUptimeMs = atomic(0L)

    fun recordUserInput(uptimeMs: Long) {
        if (uptimeMs <= 0L) return
        while (true) {
            val prev = lastUserInputUptimeMs.value
            if (uptimeMs <= prev || lastUserInputUptimeMs.compareAndSet(prev, uptimeMs)) return
        }
    }

    fun resetForTest() {
        lastUserInputUptimeMs.value = 0L
    }

    fun isCalm(
        nowUptimeMs: Long,
        lastInputUptimeMs: Long = lastUserInputUptimeMs.value,
        quietMs: Long = DEFAULT_QUIET_MS,
    ): Boolean = lastInputUptimeMs <= 0L || (nowUptimeMs - lastInputUptimeMs) >= quietMs

    fun shouldWait(
        nowUptimeMs: Long,
        lastInputUptimeMs: Long = lastUserInputUptimeMs.value,
        quietMs: Long = DEFAULT_QUIET_MS,
        waitedMs: Long = 0L,
        maxPauseMs: Long = MAX_PAUSE_MS,
    ): Boolean = !isCalm(nowUptimeMs, lastInputUptimeMs, quietMs) && waitedMs < maxPauseMs

    suspend fun awaitCalm(
        quietMs: Long = DEFAULT_QUIET_MS,
        maxPauseMs: Long = MAX_PAUSE_MS,
        uptimeProvider: () -> Long = ::platformUptimeMs,
    ) {
        var waited = 0L
        while (shouldWait(uptimeProvider(), quietMs = quietMs, waitedMs = waited, maxPauseMs = maxPauseMs)) {
            delay(POLL_STEP_MS)
            waited += POLL_STEP_MS
        }
    }

    private const val POLL_STEP_MS = 250L
}
