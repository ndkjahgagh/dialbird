package com.dialbird.app

import com.dialbird.app.recording.PlaylistWriteThrottle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaylistWriteThrottleTest {

    private val twoSecondTarget = 2_000L

    @Test
    fun nothingPendingNeverWrites() {
        assertFalse(PlaylistWriteThrottle.shouldWrite(pendingSegments = 0, writtenSegments = 5, msSinceLastWrite = 60_000L, targetDurationMs = twoSecondTarget))
        assertFalse(PlaylistWriteThrottle.shouldWrite(pendingSegments = 0, writtenSegments = 0, msSinceLastWrite = 0L, targetDurationMs = twoSecondTarget, forced = true))
    }

    @Test
    fun firstSegmentIsAlwaysWrittenForPromptChasePlay() {
        assertTrue(PlaylistWriteThrottle.shouldWrite(pendingSegments = 1, writtenSegments = 0, msSinceLastWrite = 0L, targetDurationMs = twoSecondTarget))
    }

    @Test
    fun freshPlaylistWithFewPendingSegmentsIsThrottled() {
        assertFalse(PlaylistWriteThrottle.shouldWrite(pendingSegments = 1, writtenSegments = 1, msSinceLastWrite = 2_000L, targetDurationMs = twoSecondTarget))
        assertFalse(
            PlaylistWriteThrottle.shouldWrite(
                pendingSegments = PlaylistWriteThrottle.MAX_PENDING_SEGMENTS - 1,
                writtenSegments = 40,
                msSinceLastWrite = PlaylistWriteThrottle.MAX_STALENESS_MS - 1,
                targetDurationMs = 10_000L,
            ),
        )
    }

    @Test
    fun segmentCountBoundTriggersWrite() {
        assertTrue(
            PlaylistWriteThrottle.shouldWrite(
                pendingSegments = PlaylistWriteThrottle.MAX_PENDING_SEGMENTS,
                writtenSegments = 1,
                msSinceLastWrite = 100L,
                targetDurationMs = twoSecondTarget,
            ),
        )
    }

    @Test
    fun stalenessBoundScalesWithTargetDurationAndIsCapped() {
        assertEquals(1_500L, PlaylistWriteThrottle.stalenessBoundMs(1_000L))
        assertEquals(3_000L, PlaylistWriteThrottle.stalenessBoundMs(2_000L))
        assertEquals(PlaylistWriteThrottle.MAX_STALENESS_MS, PlaylistWriteThrottle.stalenessBoundMs(6_000L))
        assertEquals(PlaylistWriteThrottle.MAX_STALENESS_MS, PlaylistWriteThrottle.stalenessBoundMs(0L))
        assertTrue(PlaylistWriteThrottle.MAX_STALENESS_MS in 1L..10_000L)
        assertTrue(PlaylistWriteThrottle.shouldWrite(pendingSegments = 1, writtenSegments = 3, msSinceLastWrite = 3_000L, targetDurationMs = twoSecondTarget))
        assertFalse(PlaylistWriteThrottle.shouldWrite(pendingSegments = 1, writtenSegments = 3, msSinceLastWrite = 2_999L, targetDurationMs = twoSecondTarget))
    }

    @Test
    fun structuralChangesForceImmediateWrite() {
        assertTrue(PlaylistWriteThrottle.shouldWrite(pendingSegments = 1, writtenSegments = 10, msSinceLastWrite = 0L, targetDurationMs = twoSecondTarget, forced = true))
    }

    @Test
    fun negativeClockDeltaPrefersFreshness() {
        assertTrue(PlaylistWriteThrottle.shouldWrite(pendingSegments = 1, writtenSegments = 10, msSinceLastWrite = -5L, targetDurationMs = twoSecondTarget))
    }

    /**
     * Simulates LiveCapture's poll loop (a capture poll every target/2, segments every target duration) and
     * the player re-reading the playlist every target/2. The gap between playlist changes the player sees
     * must stay below Media3's playlist-stuck limit of 3.5 target durations, or chase-play fails.
     */
    @Test
    fun chasePlayNeverSeesAStuckPlaylist() {
        for (targetMs in listOf(1_000L, 2_000L, 4_000L, 6_000L, 10_000L)) {
            val pollMs = maxOf(500L, targetMs / 2)
            val endMs = 2 * 60 * 60 * 1000L
            var segments = 0
            var written = 0
            var lastWriteMs = 0L
            var maxGapMs = 0L
            var t = 0L
            while (t <= endMs) {
                segments = (t / targetMs).toInt()
                if (PlaylistWriteThrottle.shouldWrite(segments - written, written, t - lastWriteMs, targetMs)) {
                    if (written > 0) maxGapMs = maxOf(maxGapMs, t - lastWriteMs)
                    written = segments
                    lastWriteMs = t
                }
                t += pollMs
            }
            // The player notices a change up to one unchanged-reload interval (target/2) late.
            val observedGapMs = maxGapMs + targetMs / 2
            assertTrue(
                "target=$targetMs gap=$observedGapMs",
                observedGapMs < (targetMs * PlaylistWriteThrottle.PLAYER_STUCK_TARGET_DURATIONS).toLong(),
            )
        }
    }

    @Test
    fun fourHourRecordingOfTwoSecondSegmentsWritesFarLessOften() {
        // Simulate 4 h of 2 s segments arriving on a monotonic clock.
        val segmentMs = 2_000L
        val total = (4 * 60 * 60 * 1000L / segmentMs).toInt()
        var written = 0
        var lastWriteMs = 0L
        var writes = 0
        var maxLagSegments = 0
        for (i in 1..total) {
            val now = i * segmentMs
            val pending = i - written
            maxLagSegments = maxOf(maxLagSegments, pending)
            if (PlaylistWriteThrottle.shouldWrite(pending, written, now - lastWriteMs, segmentMs)) {
                written = i
                lastWriteMs = now
                writes++
            }
        }
        assertEquals(7_200, total)
        // Unthrottled: one rewrite per segment. Throttled: at least ~2x fewer.
        assertTrue("writes=$writes", writes <= total / 2 + 1)
        // The on-disk playlist never lags more than the staleness bound.
        assertTrue(maxLagSegments * segmentMs <= PlaylistWriteThrottle.stalenessBoundMs(segmentMs) + segmentMs)
    }
}
