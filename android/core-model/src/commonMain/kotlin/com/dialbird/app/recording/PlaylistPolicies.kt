package com.dialbird.app.recording

import kotlin.math.ceil

/**
 * Decides when an in-progress (EVENT) HLS track playlist is rewritten. Rewriting the whole playlist after
 * every segment makes total flash I/O grow quadratically over long recordings, so non-final writes are
 * batched.
 *
 * The staleness bound must stay tight for chase-play: Media3's HLS playlist tracker raises a
 * PlaylistStuckException (fatal for the single-variant local playlist under the fail-fast policy) when an
 * EVENT playlist has not changed for 3.5 target durations. Writes only happen on capture polls (every
 * target/2) and the player re-reads an unchanged playlist every target/2, so the observed gap between
 * changes is about bound + 1 target duration. Bounding staleness at 1.5 target durations (capped at
 * [MAX_STALENESS_MS]) keeps that gap at ~2.5 target durations, a full target duration below the stuck limit.
 * Finalizing (stop, session rotation, end of capture) always writes, regardless of this policy.
 */
object PlaylistWriteThrottle {
    const val MAX_PENDING_SEGMENTS = 10
    const val MAX_STALENESS_MS = 6_000L

    /** Media3 DefaultHlsPlaylistTracker's default playlist-stuck coefficient (in target durations). */
    const val PLAYER_STUCK_TARGET_DURATIONS = 3.5

    /** Longest a pending segment may stay unpublished for a playlist with [targetDurationMs]. */
    fun stalenessBoundMs(targetDurationMs: Long): Long = when {
        targetDurationMs <= 0L -> MAX_STALENESS_MS
        targetDurationMs >= MAX_STALENESS_MS -> MAX_STALENESS_MS
        else -> minOf(MAX_STALENESS_MS, targetDurationMs * 3L / 2L)
    }

    /**
     * @param pendingSegments segments appended since the last playlist write.
     * @param writtenSegments segments contained in the last written playlist (0 = never written).
     * @param msSinceLastWrite monotonic milliseconds since the last write.
     * @param targetDurationMs the playlist's #EXT-X-TARGETDURATION in ms (<= 0 = unknown, uses [MAX_STALENESS_MS]).
     * @param forced true for structural changes (discontinuity, new init map, failover/reopen) that must land promptly.
     */
    fun shouldWrite(
        pendingSegments: Int,
        writtenSegments: Int,
        msSinceLastWrite: Long,
        targetDurationMs: Long,
        forced: Boolean = false,
    ): Boolean {
        if (pendingSegments <= 0) return false
        if (forced) return true
        // The first segment is always published so chase-play can start promptly.
        if (writtenSegments <= 0) return true
        if (pendingSegments >= MAX_PENDING_SEGMENTS) return true
        // A negative delta means the clock source is unreliable; prefer freshness over savings.
        return msSinceLastWrite < 0L || msSinceLastWrite >= stalenessBoundMs(targetDurationMs)
    }
}

object HlsPlaylistDurationPolicy {
    private fun ceilDurationSec(durationUs: Long): Int =
        if (durationUs > 0L) ceil(durationUs / 1_000_000.0).toInt().coerceAtLeast(1) else 1

    fun initialTargetDurationSec(targetDurationUs: Long): Int = ceilDurationSec(targetDurationUs)

    fun effectiveSegmentDurationSec(segmentDurationUs: Long): Int = ceilDurationSec(segmentDurationUs)

    fun requiresPlaylistRotationForLargerTarget(
        publishedTargetDurationSec: Int,
        writtenSegments: Int,
        incomingDurationSec: Int,
    ): Boolean = writtenSegments > 0 && publishedTargetDurationSec > 0 && incomingDurationSec > publishedTargetDurationSec
}
