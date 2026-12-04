package com.dialbird.app.player

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.datetime.Clock
import kotlin.math.roundToInt

/**
 * Pure sliding-window media bitrate estimator for streams whose container/manifest [Format] omits
 * declared bitrate metadata (`<= 0`), common on raw MPEG-TS and single-bitrate HLS feeds.
 *
 * Uses exact media segment `(bytes / mediaDuration)` samples when available (immune to download
 * bursts), falling back to an active playback throughput window from DataSource read transfers.
 */
class StreamBitrateEstimator(
    private val clockMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private val lock = SynchronizedObject()
    private var segmentEmaBps = 0.0
    private var lastSegmentSampleMs = 0L

    private val bucketSecs = LongArray(BUCKET_COUNT)
    private val bucketBytes = LongArray(BUCKET_COUNT)
    private var firstTransferMs = 0L
    private var paused = false
    private var pausedAtMs = 0L
    private var pausedShiftMs = 0L

    fun onMediaSegmentLoaded(
        bytesLoaded: Long,
        mediaDurationMs: Long,
        nowMs: Long = clockMs(),
    ) {
        if (bytesLoaded <= 0L || mediaDurationMs < MIN_SEGMENT_DURATION_MS) return
        val instantBps = (bytesLoaded.toDouble() * 8_000.0) / mediaDurationMs.toDouble()
        if (!instantBps.isFinite() || instantBps <= 0.0) return
        synchronized(lock) {
            segmentEmaBps = if (segmentEmaBps <= 0.0 || nowMs - lastSegmentSampleMs > SEGMENT_FRESH_WINDOW_MS) {
                instantBps
            } else {
                0.45 * instantBps + 0.55 * segmentEmaBps
            }
            lastSegmentSampleMs = nowMs
        }
    }

    fun onBytesTransferred(
        bytes: Long,
        nowMs: Long = clockMs(),
    ) {
        if (bytes <= 0L) return
        synchronized(lock) {
            val activeNow = activeTimeMsLocked(nowMs)
            if (firstTransferMs == 0L) {
                firstTransferMs = activeNow
            }
            val sec = activeNow / 1_000L
            val slot = ((sec % BUCKET_COUNT).toInt() + BUCKET_COUNT) % BUCKET_COUNT
            if (bucketSecs[slot] != sec) {
                bucketSecs[slot] = sec
                bucketBytes[slot] = bytes
            } else {
                bucketBytes[slot] += bytes
            }
        }
    }

    fun setPaused(
        isPaused: Boolean,
        nowMs: Long = clockMs(),
    ) {
        synchronized(lock) {
            if (isPaused == paused) return
            if (isPaused) {
                paused = true
                pausedAtMs = nowMs
            } else {
                pausedShiftMs += (nowMs - pausedAtMs).coerceAtLeast(0L)
                paused = false
                pausedAtMs = 0L
            }
        }
    }

    fun estimateKbps(nowMs: Long = clockMs()): Int {
        synchronized(lock) {
            if (lastSegmentSampleMs > 0L && nowMs - lastSegmentSampleMs <= SEGMENT_FRESH_WINDOW_MS && segmentEmaBps > 0.0) {
                return (segmentEmaBps / 1_000.0).roundToInt().coerceAtLeast(1)
            }
            val activeNow = activeTimeMsLocked(nowMs)
            if (firstTransferMs == 0L) return 0
            val activeElapsedMs = (activeNow - firstTransferMs).coerceAtLeast(0L)
            if (activeElapsedMs < MIN_ACTIVE_SPAN_MS) return 0

            val curSec = activeNow / 1_000L
            val minKeepSec = curSec - WINDOW_SEC
            var sumBytes = 0L
            var minSecSeen = Long.MAX_VALUE
            var maxSecSeen = Long.MIN_VALUE
            for (i in 0 until BUCKET_COUNT) {
                val bSec = bucketSecs[i]
                val bBytes = bucketBytes[i]
                if (bSec in minKeepSec..curSec && bBytes > 0L) {
                    sumBytes += bBytes
                    if (bSec < minSecSeen) minSecSeen = bSec
                    if (bSec > maxSecSeen) maxSecSeen = bSec
                }
            }
            if (sumBytes <= 0L) return 0

            val spanMs = minOf(activeElapsedMs, WINDOW_SEC * 1_000L)
                .coerceAtLeast(maxOf(MIN_ACTIVE_SPAN_MS, (maxSecSeen - minSecSeen + 1L) * 1_000L))
            val kbps = (sumBytes.toDouble() * 8.0) / spanMs.toDouble()
            return if (kbps.isFinite() && kbps >= 1.0) kbps.roundToInt() else 0
        }
    }

    fun reset() {
        synchronized(lock) {
            segmentEmaBps = 0.0
            lastSegmentSampleMs = 0L
            bucketSecs.fill(0L)
            bucketBytes.fill(0L)
            firstTransferMs = 0L
            paused = false
            pausedAtMs = 0L
            pausedShiftMs = 0L
        }
    }

    private fun activeTimeMsLocked(nowMs: Long): Long {
        val currentPauseMs = if (paused) (nowMs - pausedAtMs).coerceAtLeast(0L) else 0L
        return (nowMs - pausedShiftMs - currentPauseMs).coerceAtLeast(0L)
    }

    companion object {
        private const val WINDOW_SEC = 10L
        private const val BUCKET_COUNT = 12
        private const val MIN_ACTIVE_SPAN_MS = 1_500L
        private const val MIN_SEGMENT_DURATION_MS = 100L
        private const val SEGMENT_FRESH_WINDOW_MS = 15_000L
    }
}
