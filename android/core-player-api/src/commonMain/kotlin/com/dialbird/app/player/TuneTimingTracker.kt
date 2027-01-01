package com.dialbird.app.player

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlin.time.TimeSource

/**
 * Pipeline stage recorded by [TuneTimingTracker] for a single `(slotId, openToken)` playback open.
 */
enum class TuneTimingStage {
    RESPONSE_HEADERS,
    FIRST_PACKET,
    FIRST_KEYFRAME,
    FIRST_DECODED_FRAME,
    FIRST_RENDERED_FRAME,
}

/**
 * Shared, thread-safe, monotonic tune-latency state machine keyed strictly by `(slotId, openToken)`
 * so late callbacks from superseded opens or seeks never contaminate an active measurement.
 *
 * Guarantees:
 * - Default clock uses [TimeSource.Monotonic] anchored to `>= 1L` (immune to NTP/wall-clock jumps).
 * - Never backfills earlier missing stages with later timestamps.
 * - Rejects [TuneTimingStage.FIRST_KEYFRAME], [TuneTimingStage.FIRST_DECODED_FRAME], and
 *   [TuneTimingStage.FIRST_RENDERED_FRAME] when `hasConfirmedVideoDims` is `false`.
 * - Ignores stale tokens and non-monotonic timestamps (`now < requestStartMs`).
 */
class TuneTimingTracker(
    private val clockNowMs: () -> Long = ::defaultMonotonicMs,
) {
    private data class SlotEntry(
        val openToken: Long,
        val breakdown: TuneTimingBreakdown,
        val metric: LatencyMetric,
        val revision: Long,
    )

    // Operational definition: the first open or 30+ seconds between requests on this engine.
    private val previousRequest = MutableStateFlow<Long?>(null)
    private val slots = MutableStateFlow<Map<Int, SlotEntry>>(emptyMap())

    /**
     * Begins timing a new open attempt identified by [openToken] on [slotId], replacing any prior entry.
     */
    fun start(slotId: Int, openToken: Long): TuneTimingBreakdown {
        val now = clockNowMs()
        val startMs = if (now > 0L) now else 1L
        val breakdown = TuneTimingBreakdown(requestStartMs = startMs)
        val previous = previousRequest.getAndUpdate { startMs }
        val metric = if (previous == null || startMs - previous >= 30_000L) {
            LatencyMetric.COLD_OPEN
        } else LatencyMetric.WARM_OPEN
        val entry = SlotEntry(openToken, breakdown, metric, SessionPerformance.local.revision)
        slots.update { cur -> cur + (slotId to entry) }
        return breakdown
    }

    /**
     * Records [stage] for `(slotId, openToken)` if it is still the active open and the stage is unset.
     * Video output stages ([TuneTimingStage.FIRST_KEYFRAME], [TuneTimingStage.FIRST_DECODED_FRAME],
     * [TuneTimingStage.FIRST_RENDERED_FRAME]) require [hasConfirmedVideoDims] == `true`.
     */
    fun mark(
        slotId: Int,
        openToken: Long,
        stage: TuneTimingStage,
        hasConfirmedVideoDims: Boolean = true,
    ): Boolean {
        if (!hasConfirmedVideoDims && stage.requiresConfirmedVideoDims()) return false
        val now = clockNowMs()
        var elapsed: Long? = null
        var winner: SlotEntry? = null
        slots.update { cur ->
            // update may retry after a competing callback. Only count the winning transition.
            elapsed = null
            val entry = cur[slotId] ?: return@update cur
            if (entry.openToken != openToken) return@update cur
            val b = entry.breakdown
            if (now < b.requestStartMs) return@update cur
            val updated = when (stage) {
                TuneTimingStage.RESPONSE_HEADERS ->
                    if (b.responseHeadersMs == null) b.copy(responseHeadersMs = now) else b
                TuneTimingStage.FIRST_PACKET ->
                    if (b.firstPacketMs == null) b.copy(firstPacketMs = now) else b
                TuneTimingStage.FIRST_KEYFRAME ->
                    if (b.firstKeyframeMs == null) b.copy(firstKeyframeMs = now) else b
                TuneTimingStage.FIRST_DECODED_FRAME ->
                    if (b.firstDecodedFrameMs == null) b.copy(firstDecodedFrameMs = now) else b
                TuneTimingStage.FIRST_RENDERED_FRAME ->
                    if (b.firstRenderedFrameMs == null) b.copy(firstRenderedFrameMs = now) else b
            }
            if (updated === b) {
                cur
            } else {
                winner = entry
                elapsed = now - b.requestStartMs
                cur + (slotId to entry.copy(breakdown = updated))
            }
        }
        val latency = elapsed ?: return false
        if (stage == TuneTimingStage.FIRST_RENDERED_FRAME) {
            winner?.let { SessionPerformance.local.record(it.metric, latency, it.revision) }
        }
        return true
    }

    /** Returns `true` when [openToken] matches the currently tracked open on [slotId]. */
    fun isCurrent(slotId: Int, openToken: Long): Boolean =
        slots.value[slotId]?.openToken == openToken

    /**
     * Clears timing state for [slotId]. When [openToken] is provided, clears only if it matches the
     * active token so a delayed stop from a superseded open cannot erase a newer measurement.
     */
    fun clear(slotId: Int, openToken: Long? = null) {
        slots.update { cur ->
            val existing = cur[slotId] ?: return@update cur
            if (openToken != null && existing.openToken != openToken) return@update cur
            cur - slotId
        }
    }

    /** Returns an immutable snapshot of the active timing breakdown for [slotId], or `null` if none. */
    fun snapshot(slotId: Int): TuneTimingBreakdown? =
        slots.value[slotId]?.breakdown

    /** Returns an immutable snapshot only if [openToken] is still current on [slotId]. */
    fun snapshot(slotId: Int, openToken: Long): TuneTimingBreakdown? =
        slots.value[slotId]?.takeIf { it.openToken == openToken }?.breakdown

    companion object {
        private val bootMark = TimeSource.Monotonic.markNow()

        /** Process-monotonic timestamp in milliseconds, guaranteed `>= 1L`. */
        fun defaultMonotonicMs(): Long =
            bootMark.elapsedNow().inWholeMilliseconds.coerceAtLeast(0L) + 1L

        private fun TuneTimingStage.requiresConfirmedVideoDims(): Boolean =
            this == TuneTimingStage.FIRST_KEYFRAME ||
                this == TuneTimingStage.FIRST_DECODED_FRAME ||
                this == TuneTimingStage.FIRST_RENDERED_FRAME
    }
}
