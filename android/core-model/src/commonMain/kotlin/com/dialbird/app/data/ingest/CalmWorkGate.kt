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
    ): Boolean =
        lastInputUptimeMs <= 0L ||
            nowUptimeMs < lastInputUptimeMs ||
            (nowUptimeMs - lastInputUptimeMs) >= quietMs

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
        if (quietMs <= 0L || maxPauseMs <= 0L) return
        val startUptimeMs = uptimeProvider()
        var syntheticWaitedMs = 0L
        while (true) {
            val nowUptimeMs = uptimeProvider()
            val realElapsedMs = (nowUptimeMs - startUptimeMs).coerceAtLeast(0L)
            val waitedMs = maxOf(realElapsedMs, syntheticWaitedMs)
            if (!shouldWait(nowUptimeMs, quietMs = quietMs, waitedMs = waitedMs, maxPauseMs = maxPauseMs)) {
                return
            }
            val stepMs = minOf(POLL_STEP_MS, (maxPauseMs - waitedMs).coerceAtLeast(1L))
            delay(stepMs)
            syntheticWaitedMs += stepMs
        }
    }

    private const val POLL_STEP_MS = 250L
}
