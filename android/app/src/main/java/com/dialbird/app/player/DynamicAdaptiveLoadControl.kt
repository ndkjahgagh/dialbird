package com.dialbird.app.player

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator
import androidx.media3.exoplayer.upstream.DefaultAllocator
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToLong

/**
 * Single-instance dynamic [LoadControl] that updates live/VOD/MultiView buffering policies in place
 * without tearing down or rebuilding [androidx.media3.exoplayer.ExoPlayer].
 *
 * Strictly enforces conservative [DeviceProfile] RAM ceilings (<= 22% heap forward, <= 18% heap
 * back-buffer) and avoids dual-delegate null-allocator bugs by owning one [DefaultAllocator] and
 * one per-[PlayerId] state map across all transitions.
 */
@UnstableApi
class DynamicAdaptiveLoadControl(
    initialPolicy: BufferPolicy,
    private val allocator: DefaultAllocator = DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE),
) : LoadControl {

    data class BufferPolicy(
        val minBufferUs: Long,
        val maxBufferUs: Long,
        val bufferForPlaybackUs: Long,
        val bufferForPlaybackAfterRebufferUs: Long,
        val targetBufferBytes: Int,
        val backBufferDurationUs: Long,
        val retainBackBufferFromKeyframe: Boolean,
    )

    private class PlayerLoadingState(
        @Volatile var isLoading: Boolean = false,
        @Volatile var selectedBitrateBps: Long = 0L,
    )

    private val stateLock = Any()

    @Volatile
    private var activePolicy: BufferPolicy = initialPolicy

    private val playerStates = ConcurrentHashMap<PlayerId, PlayerLoadingState>()

    fun currentPolicy(): BufferPolicy = activePolicy

    fun updatePolicy(newPolicy: BufferPolicy) {
        synchronized(stateLock) {
            activePolicy = newPolicy
            updateAllocatorTargetBufferSizeLocked()
        }
    }

    override fun onPrepared(playerId: PlayerId) {
        synchronized(stateLock) {
            playerStates[playerId] = PlayerLoadingState()
            updateAllocatorTargetBufferSizeLocked()
        }
    }

    override fun onTracksSelected(
        parameters: LoadControl.Parameters,
        trackGroups: TrackGroupArray,
        trackSelections: Array<out ExoTrackSelection?>,
    ) {
        val selectedTracks = ArrayList<Pair<Int, Long>>(trackSelections.size)
        for (sel in trackSelections) {
            if (sel == null) continue
            val fmt = sel.selectedFormat ?: continue
            val bps = when {
                fmt.bitrate != Format.NO_VALUE && fmt.bitrate > 0 -> fmt.bitrate.toLong()
                fmt.averageBitrate != Format.NO_VALUE && fmt.averageBitrate > 0 -> fmt.averageBitrate.toLong()
                fmt.peakBitrate != Format.NO_VALUE && fmt.peakBitrate > 0 -> fmt.peakBitrate.toLong()
                else -> 0L
            }
            selectedTracks.add(sel.trackGroup.type to bps)
        }
        val effectiveBps = resolveEffectiveBitrateBps(selectedTracks)
        synchronized(stateLock) {
            val state = playerStates.getOrPut(parameters.playerId) { PlayerLoadingState() }
            state.selectedBitrateBps = effectiveBps
            updateAllocatorTargetBufferSizeLocked()
        }
    }

    override fun onStopped(playerId: PlayerId) {
        synchronized(stateLock) {
            playerStates.remove(playerId)
            updateAllocatorTargetBufferSizeLocked()
            if (playerStates.isEmpty()) {
                allocator.reset()
            }
        }
    }

    override fun onReleased(playerId: PlayerId) {
        synchronized(stateLock) {
            playerStates.remove(playerId)
            updateAllocatorTargetBufferSizeLocked()
            if (playerStates.isEmpty()) {
                allocator.reset()
            }
        }
    }

    override fun getAllocator(): Allocator = allocator

    override fun getBackBufferDurationUs(playerId: PlayerId): Long = activePolicy.backBufferDurationUs

    override fun retainBackBufferFromKeyframe(playerId: PlayerId): Boolean =
        activePolicy.retainBackBufferFromKeyframe

    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean {
        val state = playerStates.getOrPut(parameters.playerId) { PlayerLoadingState() }
        val policy = activePolicy
        val totalTargetBytes = totalTargetBufferBytes(policy)
        val allocatedBytes = allocator.totalBytesAllocated.toLong()
        val targetBufferSizeReached = allocatedBytes >= totalTargetBytes
        var minBufferUs = policy.minBufferUs
        if (parameters.playbackSpeed > 1f) {
            val scaledMinUs = Util.getMediaDurationForPlayoutDuration(minBufferUs, parameters.playbackSpeed)
            minBufferUs = minOf(scaledMinUs, policy.maxBufferUs)
        }
        val effectiveMinBufferUs = minOf(maxOf(minBufferUs, 500_000L), policy.maxBufferUs)
        val bufferedUs = parameters.bufferedDurationUs
        val starvationFloorUs = minOf(maxOf(policy.bufferForPlaybackAfterRebufferUs, 1_000_000L), policy.maxBufferUs)
        val starvationHeadroomBytes = maxOf(EMERGENCY_STARVATION_HEADROOM_BYTES, policy.targetBufferBytes.toLong() / 2L)
        val canLoadUnderStarvation = policy.backBufferDurationUs > 0L &&
            bufferedUs < starvationFloorUs &&
            allocatedBytes < totalTargetBytes + starvationHeadroomBytes
        if (bufferedUs < effectiveMinBufferUs) {
            // Respect device RAM ceiling, while granting bounded emergency headroom when retained
            // back-buffer samples fill the allocator so forward playback can never livelock at 0s.
            state.isLoading = !targetBufferSizeReached || canLoadUnderStarvation
        } else if (bufferedUs >= policy.maxBufferUs || targetBufferSizeReached) {
            state.isLoading = false
        }
        return state.isLoading
    }

    override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean {
        playerStates.getOrPut(parameters.playerId) { PlayerLoadingState() }
        val policy = activePolicy
        val bufferedDurationUs = Util.getPlayoutDurationForMediaDuration(
            parameters.bufferedDurationUs,
            parameters.playbackSpeed,
        )
        var minBufferDurationUs = if (parameters.rebuffering) {
            policy.bufferForPlaybackAfterRebufferUs
        } else {
            policy.bufferForPlaybackUs
        }
        if (parameters.targetLiveOffsetUs != C.TIME_UNSET) {
            minBufferDurationUs = minOf(parameters.targetLiveOffsetUs / 2L, minBufferDurationUs)
        }
        val allocatorFull = allocator.totalBytesAllocated.toLong() >= totalTargetBufferBytes(policy)
        return minBufferDurationUs <= 0L ||
            bufferedDurationUs >= minBufferDurationUs ||
            (bufferedDurationUs > 0L && allocatorFull)
    }

    override fun shouldContinuePreloading(
        timeline: Timeline,
        mediaPeriodId: MediaSource.MediaPeriodId,
        bufferedDurationUs: Long,
    ): Boolean = false

    private fun effectiveTargetBytes(state: PlayerLoadingState, policy: BufferPolicy): Int {
        val maxTarget = policy.targetBufferBytes.toLong().coerceAtLeast(2L * MIB)
        val bps = state.selectedBitrateBps
        if (bps <= 0L) return maxTarget.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        // Recompute dynamically from activePolicy so in-place updatePolicy() rescales target bytes immediately.
        val windowSec = ((policy.maxBufferUs + policy.backBufferDurationUs) / 1_000_000.0).coerceIn(4.0, 180.0)
        val estimatedBytes = ((bps / 8.0) * windowSec * 1.35).roundToLong()
        val minFloor = minOf(4L * MIB, maxTarget)
        return estimatedBytes.coerceIn(minFloor, maxTarget).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    private fun totalTargetBufferBytes(policy: BufferPolicy): Long {
        var total = 0L
        for (state in playerStates.values) {
            total += effectiveTargetBytes(state, policy).toLong()
        }
        return if (total > 0L) total else policy.targetBufferBytes.toLong().coerceAtLeast(2L * MIB)
    }

    private fun updateAllocatorTargetBufferSizeLocked() {
        val total = totalTargetBufferBytes(activePolicy)
        allocator.setTargetBufferSize(total.coerceIn(2L * MIB, Int.MAX_VALUE.toLong()).toInt())
    }

    companion object {
        private const val MIB = 1024 * 1024
        private const val EMERGENCY_STARVATION_HEADROOM_BYTES = 8L * MIB

        /**
         * Sums declared track bitrates unless any selected video track omits bitrate (`<= 0L`), in
         * which case returns `0L` so [effectiveTargetBytes] falls back to `policy.targetBufferBytes`
         * instead of collapsing video buffer budgets to an audio-only 4 MiB estimate (common in MPEG-TS).
         */
        internal fun resolveEffectiveBitrateBps(trackTypeAndBitrateBps: List<Pair<Int, Long>>): Long {
            var total = 0L
            for ((trackType, bps) in trackTypeAndBitrateBps) {
                if (bps > 0L) {
                    total += bps
                } else if (trackType == C.TRACK_TYPE_VIDEO) {
                    return 0L
                }
            }
            return total
        }

        fun computePolicy(
            isMultiView: Boolean,
            multiViewTileCount: Int,
            isLiveContent: Boolean,
            liveBufferProfile: LiveBufferProfile,
            effectiveLiveBackBufferMs: Int,
            forwardCapBytes: Int,
            backCapBytes: Int,
        ): BufferPolicy {
            val safeForwardCap = forwardCapBytes.coerceAtLeast(6 * MIB)
            val safeBackCap = backCapBytes.coerceAtLeast(4 * MIB)
            return when {
                isMultiView -> {
                    val tiles = multiViewTileCount.coerceIn(2, 4)
                    val desiredMb = if (tiles <= 2) 10 else 6
                    val perTileCap = (safeForwardCap / tiles).coerceAtLeast(4 * MIB)
                    BufferPolicy(
                        minBufferUs = 1_500_000L,
                        maxBufferUs = 4_000_000L,
                        bufferForPlaybackUs = 450_000L,
                        bufferForPlaybackAfterRebufferUs = 1_200_000L,
                        targetBufferBytes = minOf(desiredMb * MIB, perTileCap),
                        backBufferDurationUs = 0L,
                        retainBackBufferFromKeyframe = false,
                    )
                }
                !isLiveContent -> {
                    val forwardBytes = minOf(32 * MIB, safeForwardCap)
                    val backHeadroomBytes = minOf(15 * MIB, safeBackCap)
                    val targetBytes = (forwardBytes + backHeadroomBytes)
                        .coerceAtMost(safeForwardCap + safeBackCap)
                    BufferPolicy(
                        minBufferUs = 4_000_000L,
                        maxBufferUs = 35_000_000L,
                        bufferForPlaybackUs = 800_000L,
                        bufferForPlaybackAfterRebufferUs = 2_000_000L,
                        targetBufferBytes = targetBytes,
                        backBufferDurationUs = 15_000_000L,
                        retainBackBufferFromKeyframe = true,
                    )
                }
                else -> {
                    // Cap retained RAM back-buffer duration proportionally to safeBackCap (~1 MiB/s / 8.4 Mbps floor)
                    // so Media3's time-retained back-buffer never exhausts the RAM allocator on HD/4K/OTA streams.
                    val maxBackMsForRam = ((safeBackCap.toLong() * 1_000L) / (1L * MIB))
                        .coerceIn(0L, IptvPlayerPool.MAX_LIVE_BACK_BUFFER_MS.toLong())
                        .toInt()
                    val clampedBackMs = effectiveLiveBackBufferMs.coerceIn(0, maxBackMsForRam)
                    val forwardBytes = minOf(liveBufferProfile.targetBytes, safeForwardCap)
                    val backHeadroomBytes = if (clampedBackMs > 0) {
                        minOf((clampedBackMs.toLong() * MIB / 1_000L).toInt(), safeBackCap)
                    } else {
                        0
                    }
                    val totalTarget = (forwardBytes + backHeadroomBytes)
                        .coerceAtMost(safeForwardCap + if (clampedBackMs > 0) safeBackCap else 0)
                    BufferPolicy(
                        minBufferUs = liveBufferProfile.minMs * 1_000L,
                        maxBufferUs = liveBufferProfile.maxMs * 1_000L,
                        bufferForPlaybackUs = liveBufferProfile.playMs * 1_000L,
                        bufferForPlaybackAfterRebufferUs = liveBufferProfile.rebufferMs * 1_000L,
                        targetBufferBytes = totalTarget,
                        backBufferDurationUs = clampedBackMs * 1_000L,
                        retainBackBufferFromKeyframe = clampedBackMs > 0,
                    )
                }
            }
        }
    }
}
