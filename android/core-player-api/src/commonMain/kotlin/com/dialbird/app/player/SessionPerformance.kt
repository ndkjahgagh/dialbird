package com.dialbird.app.player

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

enum class LatencyMetric { COLD_OPEN, WARM_OPEN, ZAP, RAPID_ZAP, SEARCH, RESULTS, HIGHLIGHT, REBUFFER }

data class LatencySummary(val count: Int, val latest: Long, val median: Long, val p95: Long)

data class SessionPerformanceSnapshot(
    val timings: Map<LatencyMetric, LatencySummary>,
    val openFailures: Long,
    val playbackErrors: Long,
    val revision: Long,
)

/** Process-local numbers only. No search text, channel identifiers, URLs or profile data. */
class SessionPerformance {
    private data class Counters(
        val values: Map<LatencyMetric, List<Long>> = emptyMap(),
        val failures: Long = 0,
        val errors: Long = 0,
        val revision: Long = 0,
    )
    private val state = MutableStateFlow(Counters())
    val revision: Long get() = state.value.revision

    fun record(metric: LatencyMetric, milliseconds: Long, sinceReset: Long = revision) {
        if (milliseconds < 0) return
        state.update { old ->
            if (old.revision != sinceReset) return@update old
            val window = old.values[metric].orEmpty().takeLast(WINDOW - 1) + milliseconds
            old.copy(values = old.values + (metric to window))
        }
    }

    fun failed(beforeFirstFrame: Boolean) {
        state.update {
            if (beforeFirstFrame) it.copy(failures = it.failures + 1)
            else it.copy(errors = it.errors + 1)
        }
    }

    fun clear() = state.update { Counters(revision = it.revision + 1) }

    /** Percentiles are calculated only for a reader, never in a decoder callback. */
    fun snapshot(): SessionPerformanceSnapshot {
        val current = state.value
        val samples = current.values.mapValues { (_, values) ->
            val ordered = values.sorted()
            fun rank(percentile: Int) = ordered[(ordered.size * percentile - 1) / 100]
            LatencySummary(ordered.size, values.last(), rank(50), rank(95))
        }
        return SessionPerformanceSnapshot(samples, current.failures, current.errors, current.revision)
    }

    companion object {
        const val WINDOW = 120
        val local = SessionPerformance()
    }
}

/** Main-thread companion to the active player. IDs only live until the request ends. */
class PlaybackLatencyProbe(
    private val metrics: SessionPerformance = SessionPerformance.local,
    private val clockMs: () -> Long = TuneTimingTracker.Companion::defaultMonotonicMs,
) {
    private data class Request(val channel: String, val rapid: Boolean, val time: Long, val revision: Long, val target: Long)
    private data class Stall(val generation: Long, val time: Long, val revision: Long)
    private var pending: Request? = null
    private val stalls = mutableMapOf<Int, Stall>()

    fun pressed(channel: String, rapid: Boolean, target: Long = 0) {
        pending = Request(channel, rapid, clockMs(), metrics.revision, target)
    }

    fun rendered(channel: String, target: Long = 0) {
        val request = pending ?: return
        if (request.channel != channel || request.target != target) return
        pending = null
        val duration = clockMs() - request.time
        if (duration in 0L..90_000L) {
            metrics.record(if (request.rapid) LatencyMetric.RAPID_ZAP else LatencyMetric.ZAP, duration, request.revision)
        }
    }

    fun buffering(slot: Int, generation: Long, started: Boolean, hasPicture: Boolean) {
        val old = stalls[slot]
        if (old != null && old.generation != generation) stalls.remove(slot)
        if (!hasPicture) {
            stalls.remove(slot)
            return
        }
        if (started) {
            if (slot !in stalls) stalls[slot] = Stall(generation, clockMs(), metrics.revision)
        } else {
            val stalled = stalls.remove(slot) ?: return
            metrics.record(LatencyMetric.REBUFFER, clockMs() - stalled.time, stalled.revision)
        }
    }

    fun paused(slot: Int, generation: Long) {
        if (stalls[slot]?.generation == generation) stalls.remove(slot)
    }

    fun error(slot: Int, hasPicture: Boolean) {
        stalls.remove(slot)
        if (slot == 0) pending = null
        metrics.failed(!hasPicture)
    }

    fun cancelPress() {
        pending = null
    }

    fun clearSingle() {
        pending = null
        stalls.remove(0)
    }
}
