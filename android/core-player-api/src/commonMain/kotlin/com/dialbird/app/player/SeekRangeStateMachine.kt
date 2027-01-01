package com.dialbird.app.player

import com.dialbird.app.player.api.LibMpvLiveEdgeMath
import com.dialbird.app.player.api.SlotPlaybackStatus

/**
 * Optimistic in-flight seek target tagged with `(openGen, seekSeq)` so stale pre-seek decoder
 * samples and superseded restarts cannot settle or overwrite confirmed presentation time.
 */
data class PendingSeek(
    val openGen: Long,
    val seekSeq: Long,
    val targetMs: Long,
    val requestedAtMs: Long,
    val restartObserved: Boolean = false,
)

/**
 * Confirmed post-seek position emitted once playback restart and a post-seek clock sample agree.
 */
data class SeekCompleted(
    val openGen: Long,
    val confirmedPositionMs: Long,
)

/**
 * Pure confirmed-vs-pending seek and seekable-range state machine shared by Android and Desktop
 * libmpv playback engines (P06, T04, D18).
 *
 * Never mutates [confirmedPositionMs] optimistically on seek dispatch; only updates it on real
 * decoder progress or post-seek confirmation for matching `(openGen, seekSeq)` where
 * `dispatchedSeekSeq == pending.seekSeq`.
 */
class SeekRangeStateMachine(
    private val pendingTimeoutMs: Long = PENDING_SEEK_TIMEOUT_MS,
    private val rangePollIntervalMs: Long = SEEKABLE_RANGE_POLL_INTERVAL_MS,
) {
    var openGen: Long = 0L
        private set
    var confirmedPositionMs: Long = 0L
        private set
    var confirmedTimePosSec: Double = Double.NaN
        private set
    var pendingSeek: PendingSeek? = null
        private set
    private var nextSeekSeq: Long = 0L
    var dispatchedSeekSeq: Long = 0L
        private set
    var seekableRangeMs: SeekableRangeMs? = null
        private set
    private var hasPolledRange: Boolean = false
    private var lastRangePollMs: Long = 0L

    fun resetForOpen(newOpenGen: Long) {
        openGen = newOpenGen
        confirmedPositionMs = 0L
        confirmedTimePosSec = Double.NaN
        pendingSeek = null
        dispatchedSeekSeq = 0L
        seekableRangeMs = null
        hasPolledRange = false
        lastRangePollMs = 0L
    }

    fun clearPendingAndRange() {
        pendingSeek = null
        dispatchedSeekSeq = 0L
        seekableRangeMs = null
        hasPolledRange = false
        lastRangePollMs = 0L
    }

    fun beginSeek(
        currentOpenGen: Long,
        targetMs: Long,
        status: SlotPlaybackStatus,
        hasMediaItem: Boolean,
        nowMs: Long,
    ): PendingSeek? {
        if (!hasMediaItem ||
            status == SlotPlaybackStatus.ENDED ||
            status == SlotPlaybackStatus.ERROR ||
            status == SlotPlaybackStatus.IDLE
        ) {
            return null
        }
        openGen = currentOpenGen
        val safeTarget = targetMs.coerceAtLeast(0L)
        val seq = ++nextSeekSeq
        val next = PendingSeek(
            openGen = currentOpenGen,
            seekSeq = seq,
            targetMs = safeTarget,
            requestedAtMs = nowMs,
            restartObserved = false,
        )
        pendingSeek = next
        return next
    }

    fun markSeekDispatched(currentOpenGen: Long, seekSeq: Long) {
        val pending = pendingSeek ?: return
        if (pending.openGen == currentOpenGen && pending.seekSeq == seekSeq) {
            dispatchedSeekSeq = seekSeq
        }
    }

    fun cancelPendingSeek(currentOpenGen: Long, seekSeq: Long) {
        val pending = pendingSeek ?: return
        if (pending.openGen == currentOpenGen && pending.seekSeq == seekSeq) {
            pendingSeek = null
            if (dispatchedSeekSeq == seekSeq) {
                dispatchedSeekSeq = 0L
            }
        }
    }

    fun onTimePosSample(currentOpenGen: Long, timePosSec: Double, nowMs: Long): SeekCompleted? {
        if (!timePosSec.isFinite() || timePosSec < 0.0) return null
        val posMs = (timePosSec * 1000.0).toLong().coerceAtLeast(0L)
        val pending = pendingSeek
        if (pending == null) {
            openGen = currentOpenGen
            confirmedTimePosSec = timePosSec
            confirmedPositionMs = posMs
            return null
        }
        if (pending.openGen != currentOpenGen) {
            openGen = currentOpenGen
            pendingSeek = null
            dispatchedSeekSeq = 0L
            confirmedTimePosSec = timePosSec
            confirmedPositionMs = posMs
            return null
        }
        if (pending.restartObserved) {
            pendingSeek = null
            dispatchedSeekSeq = 0L
            confirmedTimePosSec = timePosSec
            confirmedPositionMs = posMs
            return SeekCompleted(openGen = currentOpenGen, confirmedPositionMs = posMs)
        }
        if (nowMs - pending.requestedAtMs >= pendingTimeoutMs) {
            pendingSeek = null
            dispatchedSeekSeq = 0L
            confirmedTimePosSec = timePosSec
            confirmedPositionMs = posMs
            return null
        }
        // Ignore stale pre-seek time-pos samples until MPV_EVENT_PLAYBACK_RESTART confirms the seek.
        return null
    }

    fun onPlaybackRestart(
        currentOpenGen: Long,
        liveTimePosSec: Double?,
        observedSeekSeq: Long = dispatchedSeekSeq,
    ): SeekCompleted? {
        val pending = pendingSeek ?: return null
        if (pending.openGen != currentOpenGen) {
            pendingSeek = null
            dispatchedSeekSeq = 0L
            return null
        }
        if (observedSeekSeq != pending.seekSeq || dispatchedSeekSeq != pending.seekSeq) {
            // Restart belongs to an earlier or not-yet-dispatched seek.
            return null
        }
        if (liveTimePosSec != null && liveTimePosSec.isFinite() && liveTimePosSec >= 0.0) {
            val posMs = (liveTimePosSec * 1000.0).toLong().coerceAtLeast(0L)
            confirmedTimePosSec = liveTimePosSec
            confirmedPositionMs = posMs
            pendingSeek = null
            dispatchedSeekSeq = 0L
            return SeekCompleted(openGen = currentOpenGen, confirmedPositionMs = posMs)
        }
        pendingSeek = pending.copy(restartObserved = true)
        return null
    }

    fun pendingSeekPositionMs(currentOpenGen: Long, nowMs: Long): Long? {
        val pending = pendingSeek ?: return null
        if (pending.openGen != currentOpenGen || nowMs - pending.requestedAtMs >= pendingTimeoutMs) {
            pendingSeek = null
            dispatchedSeekSeq = 0L
            return null
        }
        return pending.targetMs
    }

    fun currentPositionMs(currentOpenGen: Long, nowMs: Long): Long =
        pendingSeekPositionMs(currentOpenGen, nowMs) ?: confirmedPositionMs

    fun updateSeekableRangeFromJson(cacheStateJson: String?, currentTimeSec: Double?) {
        val parsed = LibMpvLiveEdgeMath.parseSeekableRangeSec(cacheStateJson, currentTimeSec)
        seekableRangeMs = parsed?.let { (startSec, endSec) ->
            val startMs = (startSec * 1000.0).toLong().coerceAtLeast(0L)
            val endMs = (endSec * 1000.0).toLong().coerceAtLeast(0L)
            SeekableRangeMs(startMs, endMs).takeIf { it.isValid }
        }
    }

    fun shouldPollSeekableRange(nowMs: Long, force: Boolean = false): Boolean {
        if (!force && hasPolledRange && nowMs - lastRangePollMs < rangePollIntervalMs) {
            return false
        }
        hasPolledRange = true
        lastRangePollMs = nowMs
        return true
    }

    companion object {
        const val PENDING_SEEK_TIMEOUT_MS: Long = 10_000L
        const val SEEKABLE_RANGE_POLL_INTERVAL_MS: Long = 1_000L
    }
}
