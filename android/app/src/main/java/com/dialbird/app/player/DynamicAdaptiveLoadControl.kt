package com.dialbird.app.player

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.os.SystemClock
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

    enum class BufferTier {
        MULTI_VIEW,
        LIVE,
        VOD_HIGH_BITRATE,
    }

    data class BufferPolicy(
        val minBufferUs: Long,
        val maxBufferUs: Long,
        val bufferForPlaybackUs: Long,
        val bufferForPlaybackAfterRebufferUs: Long,
        val targetBufferBytes: Int,
        val backBufferDurationUs: Long,
        val retainBackBufferFromKeyframe: Boolean,
        val tier: BufferTier = BufferTier.LIVE,
        val progressiveUhdStartUs: Long = 0L,
    ) {
        // The loading low water mark must cover the longer rebuffer threshold, even when
        // track selection changes while Media3 has paused loading.
        private fun recoveryReserveUs(repeated: Boolean): Long =
            minOf(maxBufferUs, progressiveUhdStartUs + if (repeated) 4_500_000L else 1_500_000L)

        internal fun loadingMinimumUs(uhd: Boolean, repeatedRebuffer: Boolean = false): Long =
            if (uhd && progressiveUhdStartUs > 0L) maxOf(minBufferUs, recoveryReserveUs(repeatedRebuffer) + 500_000L)
            else minBufferUs

        internal fun canStartPlayback(
            uhd: Boolean,
            rebuffering: Boolean,
            bufferedPlayoutUs: Long,
            targetLiveOffsetUs: Long,
            allocatorFull: Boolean,
            reserveWaitMs: Long = 0L,
            repeatedRebuffer: Boolean = false,
        ): Boolean {
            var requiredUs = if (rebuffering) bufferForPlaybackAfterRebufferUs else bufferForPlaybackUs
            if (uhd && progressiveUhdStartUs > 0L) {
                val reserveUs = if (rebuffering) recoveryReserveUs(repeatedRebuffer) else progressiveUhdStartUs
                // Give the stream one reserve's worth of wall time to fill it. At the
                // deadline only the extra UHD wait expires, on both tune and recovery.
                if (reserveWaitMs < reserveUs / 1_000L) {
                    requiredUs = maxOf(requiredUs, reserveUs)
                }
            }
            if (targetLiveOffsetUs != C.TIME_UNSET) {
                requiredUs = minOf(targetLiveOffsetUs / 2L, requiredUs)
            }
            if (requiredUs <= 0L || bufferedPlayoutUs >= requiredUs) return true
            // A high bitrate may fill the allocator before reaching the duration target.
            if (!allocatorFull || bufferedPlayoutUs <= 0L) return false
            return tier != BufferTier.VOD_HIGH_BITRATE || bufferedPlayoutUs >= VOD_READINESS_FLOOR_US
        }
    }

    // The playback thread starts each wait at its first readiness decision. Time spent
    // opening the stream or preparing renderers must not consume a healthy tune's reserve.
    internal class UhdReserveState {
        @Volatile
        var selectedFormat: Format? = null
            set(value) {
                // Repeated callbacks for the same video (e.g. audio selection) must
                // not keep pushing the deadline out.
                if (field != value) reset()
                field = value
            }

        private var period: MediaSource.MediaPeriodId? = null
        private var positionUs = C.TIME_UNSET
        private var recovering = false
        private var episodeMs = C.TIME_UNSET
        private var startedMs = C.TIME_UNSET
        private var resumedPeriod: MediaSource.MediaPeriodId? = null
        private var resumedAtMs = C.TIME_UNSET
        private var resumedPositionUs = C.TIME_UNSET
        var repeatedRebuffer = false
            private set

        fun elapsedMs(
            nowMs: Long,
            mediaPeriodId: MediaSource.MediaPeriodId,
            playbackPositionUs: Long,
            rebuffering: Boolean,
            lastRebufferRealtimeMs: Long,
        ): Long {
            val episode = if (rebuffering) lastRebufferRealtimeMs else C.TIME_UNSET
            if (period != mediaPeriodId || positionUs != playbackPositionUs ||
                recovering != rebuffering || episodeMs != episode || nowMs < startedMs
            ) {
                // Slow initial delivery can exhaust the first reserve again within seconds.
                // Extend only a fresh stall after a completed recovery on the same timeline.
                repeatedRebuffer = rebuffering && mediaPeriodId == resumedPeriod &&
                    episode > resumedAtMs && episode <= nowMs && episode - resumedAtMs <= 30_000L &&
                    playbackPositionUs >= resumedPositionUs && playbackPositionUs - resumedPositionUs <= 30_000_000L
                if (!repeatedRebuffer) resumedPeriod = null
                period = mediaPeriodId
                positionUs = playbackPositionUs
                recovering = rebuffering
                episodeMs = episode
                startedMs = nowMs
            }
            return nowMs - startedMs
        }

        fun reset() {
            period = null
            resumedPeriod = null
            repeatedRebuffer = false
        }

        fun resumed(nowMs: Long) {
            resumedPeriod = if (recovering) period else null
            resumedAtMs = nowMs
            resumedPositionUs = positionUs
            period = null
            repeatedRebuffer = false
        }
    }

    private class PlayerLoadingState(
        @Volatile var isLoading: Boolean = false,
        @Volatile var selectedBitrateBps: Long = 0L,
        val uhdReserve: UhdReserveState = UhdReserveState(),
    )

    private val stateLock = Any()

    // H44: Media3 reads backBufferDurationUs once at player construction into a private final field;
    // retain it here so memory-pressure shedding never drops back-buffer accounting below what Media3 holds.
    private val constructedBackBufferUs: Long = initialPolicy.backBufferDurationUs

    private var baselinePolicy: BufferPolicy = initialPolicy
    private var activeTrimLevel: Int = 0

    @Volatile
    private var activePolicy: BufferPolicy = initialPolicy

    private val playerStates = ConcurrentHashMap<PlayerId, PlayerLoadingState>()

    fun currentPolicy(): BufferPolicy = activePolicy

    fun updatePolicy(newPolicy: BufferPolicy) {
        synchronized(stateLock) {
            baselinePolicy = newPolicy
            activePolicy = if (activeTrimLevel > 0) {
                computeMemoryPressurePolicy(newPolicy, activeTrimLevel)
            } else {
                newPolicy
            }
            updateAllocatorTargetBufferSizeLocked()
        }
    }

    /**
     * Sheds forward read-ahead and retained back-buffer budgets in place under OS memory pressure
     * (`ComponentCallbacks2.onTrimMemory`), trimming the [DefaultAllocator] free pool immediately,
     * and restores the un-shed baseline policy cleanly when [trimLevel] recovers.
     */
    @Suppress("DEPRECATION")
    fun shedBuffersForMemoryPressure(trimLevel: Int): BufferPolicy {
        synchronized(stateLock) {
            activeTrimLevel = trimLevel.coerceAtLeast(0)
            val targetPolicy = computeMemoryPressurePolicy(baselinePolicy, activeTrimLevel)
            val prev = activePolicy
            if (targetPolicy != prev) {
                activePolicy = targetPolicy
                updateAllocatorTargetBufferSizeLocked()
                if (targetPolicy.targetBufferBytes < prev.targetBufferBytes) {
                    runCatching { allocator.trim() }
                }
            }
            return activePolicy
        }
    }

    /** H44: Restores the un-shed baseline buffer policy when memory pressure clears. */
    fun clearMemoryPressure(): BufferPolicy = shedBuffersForMemoryPressure(0)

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
        var selectedUhdFormat: Format? = null
        for (sel in trackSelections) {
            if (sel == null) continue
            val fmt = sel.selectedFormat ?: continue
            if (isUhdVideo(sel.trackGroup.type, fmt.width, fmt.height)) selectedUhdFormat = fmt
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
            state.uhdReserve.selectedFormat = selectedUhdFormat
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

    override fun getAllocator(playerId: PlayerId): Allocator = allocator

    override fun getBackBufferDurationUs(playerId: PlayerId): Long = activePolicy.backBufferDurationUs

    override fun retainBackBufferFromKeyframe(playerId: PlayerId): Boolean =
        activePolicy.retainBackBufferFromKeyframe

    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean {
        val state = playerStates.computeIfAbsent(parameters.playerId) { PlayerLoadingState() }
        val policy = activePolicy
        val totalTargetBytes = totalTargetBufferBytes(policy)
        val allocatedBytes = allocator.totalBytesAllocated.toLong()
        val targetBufferSizeReached = allocatedBytes >= totalTargetBytes
        var minBufferUs = policy.loadingMinimumUs(state.uhdReserve.selectedFormat != null, state.uhdReserve.repeatedRebuffer)
        if (parameters.playbackSpeed > 1f) {
            val scaledMinUs = Util.getMediaDurationForPlayoutDuration(minBufferUs, parameters.playbackSpeed)
            minBufferUs = minOf(scaledMinUs, policy.maxBufferUs)
        }
        val effectiveMinBufferUs = minOf(maxOf(minBufferUs, 500_000L), policy.maxBufferUs)
        val bufferedUs = parameters.bufferedDurationUs
        val starvationFloorUs = minOf(maxOf(policy.bufferForPlaybackAfterRebufferUs, 1_000_000L), policy.maxBufferUs)
        val starvationHeadroomBytes = minOf(
            EMERGENCY_STARVATION_HEADROOM_BYTES,
            maxOf(2L * MIB, policy.targetBufferBytes.toLong() / 2L),
        )
        val retainedBackUs = maxOf(policy.backBufferDurationUs, constructedBackBufferUs)
        val canLoadUnderStarvation = ((retainedBackUs > 0L && bufferedUs < starvationFloorUs) ||
            bufferedUs < VOD_READINESS_FLOOR_US) &&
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
        val state = playerStates.computeIfAbsent(parameters.playerId) { PlayerLoadingState() }
        val policy = activePolicy
        val uhd = state.uhdReserve.selectedFormat != null
        val timedReserve = uhd && policy.progressiveUhdStartUs > 0L
        val nowMs = if (timedReserve) SystemClock.elapsedRealtime() else 0L
        val waitedMs = if (timedReserve) {
            state.uhdReserve.elapsedMs(
                nowMs,
                parameters.mediaPeriodId,
                parameters.playbackPositionUs,
                parameters.rebuffering,
                parameters.lastRebufferRealtimeMs,
            )
        } else {
            0L
        }
        val ready = policy.canStartPlayback(
            uhd = uhd,
            rebuffering = parameters.rebuffering,
            bufferedPlayoutUs = Util.getPlayoutDurationForMediaDuration(
                parameters.bufferedDurationUs,
                parameters.playbackSpeed,
            ),
            targetLiveOffsetUs = parameters.targetLiveOffsetUs,
            allocatorFull = allocator.totalBytesAllocated.toLong() >= totalTargetBufferBytes(policy),
            reserveWaitMs = waitedMs,
            repeatedRebuffer = state.uhdReserve.repeatedRebuffer,
        )
        if (!timedReserve) state.uhdReserve.reset() else if (ready) state.uhdReserve.resumed(nowMs)
        return ready
    }

    override fun shouldContinuePreloading(
        playerId: PlayerId,
        timeline: Timeline,
        mediaPeriodId: MediaSource.MediaPeriodId,
        bufferedDurationUs: Long,
    ): Boolean = false

    private fun effectiveTargetBytes(state: PlayerLoadingState, policy: BufferPolicy): Int {
        val maxTarget = policy.targetBufferBytes.toLong().coerceAtLeast(2L * MIB)
        val bps = state.selectedBitrateBps
        if (bps <= 0L) return maxTarget.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        // Recompute dynamically from activePolicy so in-place updatePolicy() rescales target bytes immediately.
        val effectiveBackUs = maxOf(policy.backBufferDurationUs, constructedBackBufferUs)
        val windowSec = ((policy.maxBufferUs + effectiveBackUs) / 1_000_000.0).coerceIn(4.0, 180.0)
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
        private const val GIB = 1024L * 1024L * 1024L
        private const val EMERGENCY_STARVATION_HEADROOM_BYTES = 8L * MIB

        internal fun isUhdVideo(trackType: Int, width: Int, height: Int): Boolean =
            trackType == C.TRACK_TYPE_VIDEO && (width >= 3840 || height >= 2160)

        /** VOD high-bitrate ring buffer budgets by physical RAM tier (102.8 Mbps 4K remux headroom). */
        const val VOD_RING_BUFFER_LOW_RAM_BYTES: Int = 64 * MIB
        const val VOD_RING_BUFFER_MID_RAM_BYTES: Int = 112 * MIB
        const val VOD_RING_BUFFER_HIGH_RAM_BYTES: Int = 160 * MIB

        const val VOD_HIGH_BITRATE_MIN_BUFFER_US: Long = 15_000_000L
        const val VOD_HIGH_BITRATE_MAX_BUFFER_US: Long = 45_000_000L
        const val VOD_HIGH_BITRATE_PLAYBACK_US: Long = 1_500_000L
        const val VOD_HIGH_BITRATE_REBUFFER_US: Long = 3_000_000L
        const val VOD_HIGH_BITRATE_BACK_BUFFER_US: Long = 15_000_000L
        // H45: Match Media3's 500 ms PLAYBACK_BUFFER_EMPTY_THRESHOLD_US so full-allocator VOD never hangs between 0.5s and 1.0s.
        const val VOD_READINESS_FLOOR_US: Long = 500_000L
        const val VOD_BACK_BUFFER_MIN_TARGET_BYTES: Int = 96 * MIB

        @Volatile
        private var cachedDeviceTotalMemBytes: Long = -1L

        /** Queries physical device total RAM via [ActivityManager.MemoryInfo.totalMem]. */
        fun queryDeviceTotalMemBytes(context: Context): Long {
            val cached = cachedDeviceTotalMemBytes
            if (cached > 0L) return cached
            val probed = runCatching {
                val am = context.applicationContext.getSystemService(ActivityManager::class.java)
                val memInfo = ActivityManager.MemoryInfo()
                am?.getMemoryInfo(memInfo)
                memInfo.totalMem
            }.getOrDefault(-1L)
            if (probed > 0L) {
                cachedDeviceTotalMemBytes = probed
            }
            return probed
        }

        /**
         * Selects the `VOD_HIGH_BITRATE` ring buffer budget from physical device RAM:
         * - `<= 2.0 GiB` (e.g., Outside TV 2 1.86 GiB): 64 MiB
         * - `2.0..3.0 GiB` (e.g., TCL QM8L 2.29 GiB): 112 MiB
         * - `> 3.0 GiB` (e.g., Pixel 11 handheld): 160 MiB
         */
        fun vodHighBitrateBufferBytes(totalMemBytes: Long): Int = when {
            totalMemBytes <= 0L || totalMemBytes <= 2L * GIB -> VOD_RING_BUFFER_LOW_RAM_BYTES
            totalMemBytes <= 3L * GIB -> VOD_RING_BUFFER_MID_RAM_BYTES
            else -> VOD_RING_BUFFER_HIGH_RAM_BYTES
        }

        /**
         * Builds the `VOD_HIGH_BITRATE` policy keeping PSS lean (<180 MB on 2.29 GiB TVs) with
         * generous duration windows (15s min / 45s max / 1.5s play / 3s rebuffer / 15s back-buffer)
         * for stall-free 102.8 Mbps 4K Blu-ray remux playback, capped by [DeviceProfile] RAM caps
         * when provided so 1.8–2 GiB Android TV sticks never retain excessive buffers.
         */
        fun computeVodHighBitratePolicy(
            totalMemBytes: Long,
            forwardCapBytes: Int = Int.MAX_VALUE,
            backCapBytes: Int = Int.MAX_VALUE,
        ): BufferPolicy {
            val ramBudgetBytes = vodHighBitrateBufferBytes(totalMemBytes)
            val targetBytes = if (forwardCapBytes < Int.MAX_VALUE || backCapBytes < Int.MAX_VALUE) {
                val safeForward = forwardCapBytes.toLong().coerceAtLeast(6L * MIB)
                val safeBack = backCapBytes.toLong().coerceAtLeast(4L * MIB)
                val combinedCap = (safeForward + safeBack).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                minOf(ramBudgetBytes, combinedCap)
            } else {
                ramBudgetBytes
            }
            // H45: On devices with < 96 MiB VOD target budget, omit the time-retained 15s back buffer so
            // played high-bitrate samples never crowd out forward read-ahead into repeated <0.5s stalls.
            val useBackBuffer = targetBytes >= VOD_BACK_BUFFER_MIN_TARGET_BYTES
            return BufferPolicy(
                minBufferUs = VOD_HIGH_BITRATE_MIN_BUFFER_US,
                maxBufferUs = VOD_HIGH_BITRATE_MAX_BUFFER_US,
                bufferForPlaybackUs = VOD_HIGH_BITRATE_PLAYBACK_US,
                bufferForPlaybackAfterRebufferUs = VOD_HIGH_BITRATE_REBUFFER_US,
                targetBufferBytes = targetBytes,
                backBufferDurationUs = if (useBackBuffer) VOD_HIGH_BITRATE_BACK_BUFFER_US else 0L,
                retainBackBufferFromKeyframe = useBackBuffer,
                tier = BufferTier.VOD_HIGH_BITRATE,
            )
        }

        internal enum class MemoryPressureTier {
            NONE,
            MODERATE,
            LOW_OR_UI_HIDDEN,
            CRITICAL,
        }

        /** Classifies `ComponentCallbacks2` trim constants explicitly without numeric-range overlap bugs. */
        @Suppress("DEPRECATION")
        internal fun classifyTrimMemoryLevel(trimLevel: Int): MemoryPressureTier = when (trimLevel) {
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
            ComponentCallbacks2.TRIM_MEMORY_BACKGROUND,
            ComponentCallbacks2.TRIM_MEMORY_MODERATE,
            ComponentCallbacks2.TRIM_MEMORY_COMPLETE,
            -> MemoryPressureTier.CRITICAL

            ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
            ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN,
            -> MemoryPressureTier.LOW_OR_UI_HIDDEN

            ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> MemoryPressureTier.MODERATE

            else -> if (trimLevel > ComponentCallbacks2.TRIM_MEMORY_COMPLETE) {
                MemoryPressureTier.CRITICAL
            } else {
                MemoryPressureTier.NONE
            }
        }

        /** Pure computation of memory-pressure-trimmed [BufferPolicy] for a `ComponentCallbacks2` trim level. */
        @Suppress("DEPRECATION")
        fun computeMemoryPressurePolicy(current: BufferPolicy, trimLevel: Int): BufferPolicy {
            // H44: Preserve backBufferDurationUs and retainBackBufferFromKeyframe because Media3 freezes them
            // at player construction; zeroing them here would break starvation headroom and deadlock VOD loading.
            return when (classifyTrimMemoryLevel(trimLevel)) {
                MemoryPressureTier.CRITICAL -> {
                    current.copy(
                        progressiveUhdStartUs = 0L,
                        minBufferUs = minOf(current.minBufferUs, 2_000_000L),
                        maxBufferUs = minOf(current.maxBufferUs, 6_000_000L),
                        targetBufferBytes = minOf(current.targetBufferBytes, maxOf(4 * MIB, current.targetBufferBytes / 3)),
                    )
                }
                MemoryPressureTier.LOW_OR_UI_HIDDEN -> {
                    current.copy(
                        progressiveUhdStartUs = 0L,
                        minBufferUs = minOf(current.minBufferUs, 3_000_000L),
                        maxBufferUs = minOf(current.maxBufferUs, 10_000_000L),
                        targetBufferBytes = minOf(current.targetBufferBytes, maxOf(6 * MIB, current.targetBufferBytes / 2)),
                    )
                }
                MemoryPressureTier.MODERATE -> {
                    current.copy(
                        progressiveUhdStartUs = 0L,
                        maxBufferUs = minOf(current.maxBufferUs, 18_000_000L),
                        targetBufferBytes = minOf(
                            current.targetBufferBytes,
                            maxOf(6 * MIB, (current.targetBufferBytes * 3) / 4),
                        ),
                    )
                }
                MemoryPressureTier.NONE -> current
            }
        }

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
            totalMemBytes: Long = -1L,
            isProgressiveTsLive: Boolean = false,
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
                        tier = BufferTier.MULTI_VIEW,
                    )
                }
                !isLiveContent -> computeVodHighBitratePolicy(
                    totalMemBytes = totalMemBytes,
                    forwardCapBytes = safeForwardCap,
                    backCapBytes = safeBackCap,
                )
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
                    val playUs = if (isProgressiveTsLive && liveBufferProfile.ordinal <= LiveBufferProfile.NORMAL.ordinal) {
                        minOf(liveBufferProfile.playMs * 1_000L, 450_000L)
                    } else {
                        liveBufferProfile.playMs * 1_000L
                    }
                    BufferPolicy(
                        minBufferUs = liveBufferProfile.minMs * 1_000L,
                        maxBufferUs = liveBufferProfile.maxMs * 1_000L,
                        bufferForPlaybackUs = playUs,
                        bufferForPlaybackAfterRebufferUs = liveBufferProfile.rebufferMs * 1_000L,
                        targetBufferBytes = totalTarget,
                        backBufferDurationUs = clampedBackMs * 1_000L,
                        retainBackBufferFromKeyframe = clampedBackMs > 0,
                        tier = BufferTier.LIVE,
                        // Progressive TS often omits its bitrate. Wait for the selected video
                        // dimensions before trading a slower UHD tune for more buffered time.
                        progressiveUhdStartUs = if (!isProgressiveTsLive) 0L else when (liveBufferProfile) {
                            LiveBufferProfile.FAST_ZAP -> 0L
                            LiveBufferProfile.NORMAL -> 3_000_000L
                            LiveBufferProfile.LARGE -> 4_000_000L
                            LiveBufferProfile.EXTRA_LARGE -> 5_000_000L
                        },
                    )
                }
            }
        }
    }
}
