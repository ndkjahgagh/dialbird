package com.dialbird.app.player

import android.content.Context
import android.os.Handler
import android.os.SystemClock
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.ExoPlaybackException
import com.dialbird.app.R
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.recording.StreamCapacity

/** Count only consecutive samples with a selected video track and enough buffered media. */
internal class TileStartupWindow(private var startedMs: Long, private val timeoutMs: Long) {
    enum class Action { RECHECK, STOP, ESCALATE }
    private var readySinceMs: Long? = null

    fun poll(nowMs: Long, ready: Boolean, visible: Boolean = true): Action {
        if (!visible) {
            readySinceMs = null
            startedMs = nowMs
            return Action.RECHECK
        }
        if (!ready) readySinceMs = null
        if (ready && readySinceMs == null) readySinceMs = nowMs
        if (ready && nowMs - checkNotNull(readySinceMs) >= timeoutMs) return Action.ESCALATE
        if (!ready && nowMs - startedMs >= 60_000L + timeoutMs) return Action.STOP
        return Action.RECHECK
    }
}

/** Estimates encoded frame cadence when the decoder omits the declared format rate. */
internal class PresentationFrameRateEstimator {
    private val intervalsUs = LongArray(48)
    private var previousUs: Long? = null
    private var count = 0

    fun sample(presentationUs: Long): Float {
        val previous = previousUs
        previousUs = presentationUs
        if (previous == null) return 0f
        val interval = presentationUs - previous
        if (interval !in 4_000L..100_000L) {
            // Seeks, timestamp resets, and large gaps begin a new sampling window.
            count = 0
            return 0f
        }
        intervalsUs[count++] = interval
        if (count < intervalsUs.size) return 0f
        count = 0
        intervalsUs.sort()
        val middle = intervalsUs.size / 2
        val medianUs = (intervalsUs[middle - 1] + intervalsUs[middle]) / 2f
        return 1_000_000f / medianUs
    }
}

/**
 * Pure coalescing scheduler for rapid D-pad/scrubber seeks: dispatches an isolated first seek
 * immediately, then coalesces rapid subsequent seeks inside [coalesceWindowMs] to the final target.
 */
internal class SeekCoalescer(
    private val coalesceWindowMs: Long = 100L,
) {
    sealed class Plan {
        data class Immediate(val positionMs: Long) : Plan()
        data class Deferred(val positionMs: Long, val delayMs: Long) : Plan()
    }

    private var lastDispatchElapsedMs: Long = Long.MIN_VALUE
    var pendingPositionMs: Long? = null
        private set

    fun enqueueSeek(positionMs: Long, nowElapsedMs: Long): Plan {
        val safePos = positionMs.coerceAtLeast(0L)
        val elapsedSinceLast = if (lastDispatchElapsedMs == Long.MIN_VALUE) {
            Long.MAX_VALUE
        } else {
            nowElapsedMs - lastDispatchElapsedMs
        }
        return if (pendingPositionMs == null && elapsedSinceLast >= coalesceWindowMs) {
            lastDispatchElapsedMs = nowElapsedMs
            Plan.Immediate(safePos)
        } else {
            pendingPositionMs = safePos
            val delay = (coalesceWindowMs - elapsedSinceLast.coerceAtLeast(0L)).coerceIn(20L, coalesceWindowMs)
            Plan.Deferred(safePos, delay)
        }
    }

    fun consumePending(nowElapsedMs: Long): Long? {
        val pos = pendingPositionMs ?: return null
        pendingPositionMs = null
        lastDispatchElapsedMs = nowElapsedMs
        return pos
    }

    fun reset() {
        pendingPositionMs = null
        lastDispatchElapsedMs = Long.MIN_VALUE
    }
}

/**
 * Sliding-window detector for HFR (>=48fps) dropped-frame bursts inside [windowMs].
 */
internal class HfrDropBurstDetector(
    private val windowMs: Long = 3_000L,
    private val burstThresholdFrames: Int = 15,
    private val cooldownMs: Long = 6_000L,
) {
    private data class Sample(val atElapsedMs: Long, val dropped: Int)

    private val samples = ArrayDeque<Sample>()
    private var lastTriggerElapsedMs: Long = Long.MIN_VALUE

    fun recordDrops(nowElapsedMs: Long, droppedFrames: Int, streamFps: Float): Boolean {
        if (droppedFrames <= 0 || streamFps < 48f) return false
        samples.addLast(Sample(nowElapsedMs, droppedFrames))
        while (samples.isNotEmpty() && nowElapsedMs - samples.first().atElapsedMs > windowMs) {
            samples.removeFirst()
        }
        val total = samples.sumOf { it.dropped }
        if (total < burstThresholdFrames) return false
        if (lastTriggerElapsedMs != Long.MIN_VALUE && nowElapsedMs - lastTriggerElapsedMs < cooldownMs) {
            return false
        }
        lastTriggerElapsedMs = nowElapsedMs
        samples.clear()
        return true
    }

    fun reset() {
        samples.clear()
        lastTriggerElapsedMs = Long.MIN_VALUE
    }
}

/**
 * `PL-P1-00a`: Combines `MediaCodec` `renderedOutputBufferCount` with `TextureView.surfaceTexture?.timestamp`
 * so `VideoOutputGuard` detects GPU/HWUI BufferQueue stalls where `MediaCodec.releaseOutputBuffer()`
 * keeps ticking into an unconsumed `SurfaceTexture`.
 */
internal class TileLivenessTracker {
    private var lastRendered: Long = Long.MIN_VALUE
    private var lastTextureTimestampNs: Long = Long.MIN_VALUE
    private var progressEpoch: Long = 0L

    fun reset() {
        lastRendered = Long.MIN_VALUE
        lastTextureTimestampNs = Long.MIN_VALUE
        progressEpoch = 0L
    }

    fun sampleToken(
        renderedCount: Long?,
        isTextureView: Boolean,
        surfaceTextureTimestampNs: Long?,
    ): Long? {
        if (renderedCount == null) return null
        if (!isTextureView) return renderedCount
        val ts = surfaceTextureTimestampNs ?: return 0L
        if (lastRendered == Long.MIN_VALUE) {
            lastRendered = renderedCount
            lastTextureTimestampNs = ts
            progressEpoch = renderedCount.coerceAtLeast(1L)
            return progressEpoch
        }
        val decoderAdvanced = renderedCount > lastRendered
        val textureAdvanced = ts != lastTextureTimestampNs && ts > 0L
        if (decoderAdvanced && textureAdvanced) {
            lastRendered = renderedCount
            lastTextureTimestampNs = ts
            progressEpoch++
        }
        return progressEpoch
    }
}

private const val HFR_RETRY_WINDOWS = 3

/** Per-tile retry history survives observation gaps and same-stream player rebuilds. */
internal class MultiViewHfrRecovery {
    private var requiredWindows = HFR_RETRY_WINDOWS

    fun shouldRetry(dropBursts: Int, measurement: SustainedFpsCollapseDetector.Measurement): Boolean {
        if (dropBursts == 0) {
            // A selector or the renderer can still hold the tile at 30 after we lift our cap.
            if (measurement.sustainedHfr) requiredWindows = HFR_RETRY_WINDOWS
            return false
        }
        if (measurement.stableWindows < requiredWindows) return false
        // A new burst before sustained HFR means the previous trial failed. Require
        // 24, 48, 96, 192, then at most 240 seconds of stable playback between trials.
        requiredWindows = minOf(requiredWindows * 2, 30)
        return true
    }
}

/**
 * Measure disjoint intervals so a single burst of dropped frames cannot count as repeated
 * evidence. A stopped renderer belongs to VideoOutputGuard, not the low-cadence fallback.
 */
internal class SustainedFpsCollapseDetector(
    private val minWindowMs: Long = 8_000L,
    private val minNominalFps: Float = 24f,
    private val minAbsoluteFps: Float = 10f,
    private val minNominalFraction: Float = 0.30f,
) {
    data class Measurement(
        val measuredFps: Float = 0f,
        val isDegradedCollapse: Boolean = false,
        val isRecovered: Boolean = false,
        val stableWindows: Int = 0,
        val sustainedHfr: Boolean = false,
    ) {
        val canRetryFullRate: Boolean get() = stableWindows >= HFR_RETRY_WINDOWS
    }

    private var windowStartElapsedMs: Long = Long.MIN_VALUE
    private var windowStartRendered: Long = -1L
    private var windowStartDropped: Long = -1L
    private var lastRendered = -1L
    private var lastDropped = -1L
    private var degradedMs = 0L
    private var healthyMs = 0L
    private var stableMs = 0L
    private var stableHfrMs = 0L

    fun onDropBurst() {
        healthyMs = 0L
        stableMs = 0L
        stableHfrMs = 0L
    }

    fun reset() {
        windowStartElapsedMs = Long.MIN_VALUE
        degradedMs = 0L
        onDropBurst()
    }

    fun sample(
        nowElapsedMs: Long,
        renderedCount: Long?,
        declaredFps: Float,
        eligible: Boolean,
        droppedCount: Long = 0L,
    ): Measurement {
        if (!eligible || renderedCount == null || renderedCount < 0L || droppedCount < 0L) {
            reset()
            return Measurement()
        }
        val restarted = renderedCount < lastRendered || droppedCount < lastDropped
        lastRendered = renderedCount
        lastDropped = droppedCount
        if (restarted || windowStartElapsedMs == Long.MIN_VALUE || nowElapsedMs < windowStartElapsedMs) {
            reset()
            windowStartElapsedMs = nowElapsedMs
            windowStartRendered = renderedCount
            windowStartDropped = droppedCount
            return Measurement()
        }
        val elapsedMs = nowElapsedMs - windowStartElapsedMs
        if (elapsedMs < 1_500L) return Measurement()
        val measuredFps = (renderedCount - windowStartRendered) * 1_000f / elapsedMs
        val droppedFps = (droppedCount - windowStartDropped) * 1_000f / elapsedMs
        windowStartElapsedMs = nowElapsedMs
        windowStartRendered = renderedCount
        windowStartDropped = droppedCount

        // TS often omits frameRate. After heavy loss the presentation estimator observes only
        // the surviving frames. Count decoder drops independently, excluding intentional skips.
        val nominal = declaredFps.takeIf { it >= minNominalFps } ?: 0f
        val observed = if (droppedFps >= minAbsoluteFps) measuredFps + droppedFps else 0f
        val floor = minOf(minAbsoluteFps, maxOf(nominal, observed) * minNominalFraction)
        val collapsed = measuredFps > 0f && measuredFps < floor
        val healthy = measuredFps >= 15f && droppedFps <= measuredFps * minNominalFraction
        // A delayed main-thread tick alone must not arm or clear the mitigation.
        val evidenceMs = minOf(elapsedMs, minWindowMs / 2L)
        degradedMs = if (collapsed) degradedMs + evidenceMs else 0L
        healthyMs = if (healthy) healthyMs + evidenceMs else 0L
        val stable = healthy && droppedFps <= measuredFps * 0.02f
        stableMs = if (stable) stableMs + evidenceMs else 0L
        // Allow sampling jitter on 48 Hz sources while excluding decimated output.
        stableHfrMs = if (stable && measuredFps >= 45f) stableHfrMs + evidenceMs else 0L
        return Measurement(
            measuredFps = measuredFps,
            isDegradedCollapse = degradedMs >= minWindowMs,
            isRecovered = healthyMs >= minWindowMs,
            stableWindows = (stableMs / minWindowMs).toInt(),
            sustainedHfr = stableHfrMs >= HFR_RETRY_WINDOWS * minWindowMs,
        )
    }
}

/**
 * Extracted black-screen watchdog, video-output stall monitor (`PL-P1-00a`), sustained FPS collapse
 * telemetry (`PL-P2-3`), and soft codec re-init recovery (`P0-08`) (decomposed from `IptvPlayerPool.kt`,
 * `PL-P3-1`).
 */
@OptIn(UnstableApi::class)
internal object SlotWatchdogController {

    fun planBlackScreenWatchdogAction(
        hasVideoTrack: Boolean,
        videoSelected: Boolean,
        firstFrameRendered: Boolean,
        isBackgroundAudioOnly: Boolean,
        playWhenReady: Boolean,
        isMultiView: Boolean,
        tunnelingActive: Boolean,
        tunnelingAlreadyFailed: Boolean,
        hdrFallbackAttempted: Boolean,
        isDolbyVisionOrHdr10Plus: Boolean,
    ): IptvPlayerPool.Companion.BlackScreenWatchdogAction {
        if (!playWhenReady || isBackgroundAudioOnly || firstFrameRendered || !hasVideoTrack || !videoSelected) {
            return IptvPlayerPool.Companion.BlackScreenWatchdogAction.NONE
        }
        if (tunnelingActive && !tunnelingAlreadyFailed) {
            return IptvPlayerPool.Companion.BlackScreenWatchdogAction.DISABLE_TUNNELING_AND_RETRY
        }
        if (!isMultiView && isDolbyVisionOrHdr10Plus && !hdrFallbackAttempted) {
            return IptvPlayerPool.Companion.BlackScreenWatchdogAction.HDR_FALLBACK_AND_RETRY
        }
        return if (!isMultiView) {
            IptvPlayerPool.Companion.BlackScreenWatchdogAction.DECODER_FAILURE_FOR_MPV
        } else {
            IptvPlayerPool.Companion.BlackScreenWatchdogAction.NONE
        }
    }

    fun validTileView(slot: IptvPlayerPool.ManagedSlot): View? {
        val view = slot.tileView?.get() ?: return null
        if (!view.isAttachedToWindow || !view.isShown) return null
        return when (view) {
            is SurfaceView -> view.takeIf { it.holder.surface?.isValid == true }
            is TextureView -> view.takeIf { it.isAvailable }
            else -> null
        }
    }

    /**
     * `P0-08`: Escalates Multi-View tile output recovery beyond bare clear/set view rebind to a
     * soft codec re-init (`stop(); seekToDefaultPosition(); prepare()`), un-wedging stuck HW
     * codecs (such as `c2.goldfish.h264.decoder` after surface transitions) while retaining the
     * media item, credentials, track overrides, and `StreamCapacity` lease.
     */
    fun rebindTileOutput(
        slot: IptvPlayerPool.ManagedSlot,
        view: View,
        onRewatch: (IptvPlayerPool.ManagedSlot) -> Unit,
    ): Boolean = runCatching {
        val player = slot.player
        slot.tileLivenessTracker.reset()
        slot.fpsCollapseDetector.reset()
        slot.tileOutput.reset(slot.videoOutputGuard)
        slot.renderedSurface = null
        slot.firstFrameRendered = false
        slot.renderedChannel.value = null
        slot.audioConfirmed = false
        player.volume = 0f
        // VP1-06: Stop the wedged codec BEFORE clearing/rebinding the output surface so ExoPlayer
        // never performs an extra live setOutputSurface hop onto a stalled HW decoder.
        player.stop()
        when (view) {
            is SurfaceView -> {
                player.clearVideoSurfaceView(view)
                player.setVideoSurfaceView(view)
            }
            is TextureView -> {
                player.clearVideoTextureView(view)
                player.setVideoTextureView(view)
            }
            else -> return@runCatching false
        }
        if (slot.isLiveStream && slot.liveTimeshiftSec == 0) {
            player.seekToDefaultPosition()
        }
        player.prepare()
        onRewatch(slot)
        true
    }.getOrDefault(false)

    fun cancelBlackScreenWatchdog(mainHandler: Handler, slot: IptvPlayerPool.ManagedSlot) {
        slot.blackScreenWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        slot.blackScreenWatchdogRunnable = null
    }

    fun cancelFrameWatchdog(mainHandler: Handler, slot: IptvPlayerPool.ManagedSlot) {
        slot.frameWatchdog?.let { mainHandler.removeCallbacks(it) }
        slot.frameWatchdog = null
        slot.videoOutputGuard.suspendObservation()
        slot.tileLivenessTracker.reset()
        slot.fpsCollapseDetector.reset()
    }

    /** `M128`: Cancels the Multi-View no-first-frame watchdog (isolated from `onIsPlayingChanged(false)`). */
    fun cancelTileNoFirstFrameWatchdog(mainHandler: Handler, slot: IptvPlayerPool.ManagedSlot) {
        slot.tileNoFrameRunnable?.let { mainHandler.removeCallbacks(it) }
        slot.tileNoFrameRunnable = null
    }

    /**
     * `M128`: Bounded watchdog for Multi-View tiles in BUFFERING or READY with buffered
     * video data and no rendered first frame (e.g., a silently wedged HW decoder after `prepare()`
     * or `rebindTileOutput()`), escalating to software decoding instead of spinning for 10 minutes.
     */
    fun scheduleTileNoFirstFrameWatchdog(
        context: Context,
        mainHandler: Handler,
        slot: IptvPlayerPool.ManagedSlot,
        isPoolReleased: () -> Boolean,
        isSlotCurrent: (Int, IptvPlayerPool.ManagedSlot) -> Boolean,
        onEscalateTileToSoftwareDecoder: (IptvPlayerPool.ManagedSlot) -> Boolean,
        onStopStreamPreserveItems: (IptvPlayerPool.ManagedSlot) -> Unit,
        onStreamUnavailable: (Int, PlaybackErrorCode, String) -> Unit,
        timeoutMs: Long = 8_000L,
    ) {
        if (!slot.isMultiViewMode || slot.released) return
        slot.tileNoFrameRunnable?.let { mainHandler.removeCallbacks(it) }
        val index = slot.slotIndex
        val gen = slot.prepGen
        val interval = timeoutMs.coerceIn(1L, 1_000L)
        val window = TileStartupWindow(SystemClock.elapsedRealtime(), timeoutMs)
        val check = object : Runnable {
            override fun run() {
                if (slot.tileNoFrameRunnable !== this) return
                slot.tileNoFrameRunnable = null
                if (isPoolReleased() || !isSlotCurrent(index, slot) || slot.released ||
                    !slot.isMultiViewMode || slot.prepGen != gen || slot.firstFrameRendered) return
                val player = slot.player
                if (player.playbackState != Player.STATE_BUFFERING && player.playbackState != Player.STATE_READY) return
                val view = validTileView(slot)
                val visible = view != null && view.width > 0 && view.height > 0 && player.playWhenReady &&
                    player.surfaceSize.width != 0 && player.surfaceSize.height != 0
                val ready = player.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO) &&
                    player.totalBufferedDuration >= 1_000L
                when (window.poll(SystemClock.elapsedRealtime(), ready, visible)) {
                    TileStartupWindow.Action.STOP -> return
                    TileStartupWindow.Action.RECHECK -> {
                        slot.tileNoFrameRunnable = this
                        mainHandler.postDelayed(this, interval)
                    }
                    TileStartupWindow.Action.ESCALATE -> if (!onEscalateTileToSoftwareDecoder(slot)) {
                        val message = AppLocaleContext.wrap(context).getString(R.string.err_channel_could_not_play)
                        onStopStreamPreserveItems(slot)
                        onStreamUnavailable(index, PlaybackErrorCode.UNAVAILABLE, message)
                    }
                }
            }
        }
        slot.tileNoFrameRunnable = check
        mainHandler.postDelayed(check, interval)
    }

    fun scheduleBlackScreenWatchdog(
        mainHandler: Handler,
        slot: IptvPlayerPool.ManagedSlot,
        isPoolReleased: () -> Boolean,
        isSlotCurrent: (Int, IptvPlayerPool.ManagedSlot) -> Boolean,
        isBackgroundAudioOnly: () -> Boolean,
        isTunnelingAlreadyFailed: (Int) -> Boolean,
        isHdrFallbackAttempted: (Int) -> Boolean,
        onDisableTunnelingAndRetry: (IptvPlayerPool.ManagedSlot) -> Unit,
        onHdrFallbackAndRetry: (IptvPlayerPool.ManagedSlot) -> Unit,
        onDecoderFailureForMpv: (IptvPlayerPool.ManagedSlot, ExoPlaybackException) -> Unit,
    ) {
        cancelBlackScreenWatchdog(mainHandler, slot)
        if (slot.released || slot.firstFrameRendered || isBackgroundAudioOnly()) return
        if (!slot.player.playWhenReady) return
        val gen = slot.prepGen
        val runnable = Runnable {
            slot.blackScreenWatchdogRunnable = null
            if (isPoolReleased() || !isSlotCurrent(slot.slotIndex, slot) || slot.prepGen != gen || slot.released) return@Runnable
            if (slot.firstFrameRendered || isBackgroundAudioOnly() || !slot.player.playWhenReady) return@Runnable
            val tracks = slot.player.currentTracks
            val hasVideo = tracks.containsType(C.TRACK_TYPE_VIDEO)
            val videoSelected = tracks.isTypeSelected(C.TRACK_TYPE_VIDEO)
            val action = planBlackScreenWatchdogAction(
                hasVideoTrack = hasVideo,
                videoSelected = videoSelected,
                firstFrameRendered = slot.firstFrameRendered,
                isBackgroundAudioOnly = isBackgroundAudioOnly(),
                playWhenReady = slot.player.playWhenReady,
                isMultiView = slot.isMultiViewMode,
                tunnelingActive = slot.tunnelingActive,
                tunnelingAlreadyFailed = isTunnelingAlreadyFailed(slot.slotIndex),
                hdrFallbackAttempted = isHdrFallbackAttempted(slot.slotIndex),
                isDolbyVisionOrHdr10Plus = slot.player.videoFormat.let { format ->
                    HdrBitstreamRewriters.hdr10RetryCanChange(format, slot.hasFrameHdr10Plus(format))
                },
            )
            when (action) {
                IptvPlayerPool.Companion.BlackScreenWatchdogAction.NONE -> Unit
                IptvPlayerPool.Companion.BlackScreenWatchdogAction.DISABLE_TUNNELING_AND_RETRY -> {
                    onDisableTunnelingAndRetry(slot)
                }
                IptvPlayerPool.Companion.BlackScreenWatchdogAction.HDR_FALLBACK_AND_RETRY -> {
                    onHdrFallbackAndRetry(slot)
                }
                IptvPlayerPool.Companion.BlackScreenWatchdogAction.DECODER_FAILURE_FOR_MPV -> {
                    val ex = ExoPlaybackException.createForRenderer(
                        IllegalStateException("Black-screen watchdog triggered after ${IptvPlayerPool.BLACK_SCREEN_WATCHDOG_MS}ms without first video frame"),
                        "MediaCodecVideoRenderer",
                        0,
                        slot.player.videoFormat,
                        C.FORMAT_HANDLED,
                        false,
                        PlaybackException.ERROR_CODE_DECODING_FAILED,
                    )
                    onDecoderFailureForMpv(slot, ex)
                }
            }
        }
        slot.blackScreenWatchdogRunnable = runnable
        mainHandler.postDelayed(runnable, IptvPlayerPool.BLACK_SCREEN_WATCHDOG_MS)
    }

    /**
     * Watches rendered video output (`renderedOutputBufferCount` + `TextureView.surfaceTexture?.timestamp`
     * + sustained rendered-FPS collapse detection, `PL-P1-00a` & `PL-P2-3`).
     */
    fun watchVideoOutput(
        context: Context,
        mainHandler: Handler,
        slot: IptvPlayerPool.ManagedSlot,
        isPoolReleased: () -> Boolean,
        isSlotCurrent: (Int, IptvPlayerPool.ManagedSlot) -> Boolean,
        isBackgroundAudioOnly: () -> Boolean,
        onVideoStall: (Int, String) -> Unit,
        onRestoreFrameRateCap: () -> Unit,
        onEscalateTileToSoftwareDecoder: (IptvPlayerPool.ManagedSlot) -> Boolean = { false },
        onStopStreamPreserveItems: (IptvPlayerPool.ManagedSlot) -> Unit,
        onStreamUnavailable: (Int, PlaybackErrorCode, String) -> Unit,
    ) {
        if (slot.frameWatchdog != null || slot.released || !slot.player.isPlaying ||
            (!slot.isMultiViewMode && slot.renderedSurface == null) ||
            (!slot.isMultiViewMode && !slot.firstFrameRendered && !slot.videoOutputGuard.attemptedRestart)
        ) return
        val gen = slot.prepGen
        val player = slot.player
        val index = slot.slotIndex
        val tick = object : Runnable {
            private var previousCounters: DecoderCounters? = null

            override fun run() {
                if (isPoolReleased() || !isSlotCurrent(index, slot) || slot.released || slot.prepGen != gen ||
                    slot.frameWatchdog !== this
                ) return
                val tileView = if (slot.isMultiViewMode) validTileView(slot) else null
                val hasOutput = if (slot.isMultiViewMode && slot.tileView != null) tileView != null
                else slot.renderedSurface?.isValid == true
                val eligible = player.isPlaying && player.playbackState == Player.STATE_READY &&
                    player.playerError == null && player.currentMediaItem?.localConfiguration?.tag == gen &&
                    !isBackgroundAudioOnly() && hasOutput &&
                    player.surfaceSize.width != 0 && player.surfaceSize.height != 0 &&
                    slot.pendingSeekRunnable == null && slot.scrubbingOffRunnable == null &&
                    player.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO) &&
                    (slot.lastPlaybackRequest?.quota == null || StreamCapacity.device.owns(slot))
                val counters = if (eligible) player.videoDecoderCounters else null
                if (counters !== previousCounters) slot.fpsCollapseDetector.reset()
                previousCounters = counters
                counters?.ensureUpdated()
                val rendered = counters?.renderedOutputBufferCount?.toLong()
                val nowMs = SystemClock.elapsedRealtime()
                val declaredFps = slot.videoFpsFloat.takeIf { it > 0f }
                    ?: player.videoFormat?.frameRate?.takeIf { it > 0f }
                    ?: 0f
                val fpsMeasurement = slot.fpsCollapseDetector.sample(
                    nowElapsedMs = nowMs,
                    renderedCount = rendered,
                    declaredFps = declaredFps,
                    eligible = eligible && slot.firstFrameRendered,
                    droppedCount = if (slot.isMultiViewMode || slot.uhdFrameRateRecovery.limited) {
                        counters?.droppedBufferCount?.toLong() ?: 0L
                    } else 0L,
                )
                if (fpsMeasurement.measuredFps > 0f) {
                    slot.measuredPresentedFpsFloat = fpsMeasurement.measuredFps
                }
                if (fpsMeasurement.isDegradedCollapse && !slot.degradedCompositionDetected) {
                    slot.degradedCompositionDetected = true
                    if (slot.isMultiViewMode && !slot.isPrimaryOrFocusedMultiViewTile) {
                        slot.dropBurstForceDecimation = true
                    }
                    runCatching {
                        android.util.Log.w(
                            "IptvPlayerPool",
                            "DEGRADED_COMPOSITION/VDEC_STARVED on slot=$index: presented=${fpsMeasurement.measuredFps}fps vs declared=${declaredFps}fps",
                        )
                    }
                } else if (fpsMeasurement.isRecovered) {
                    slot.degradedCompositionDetected = false
                    if (slot.isMultiViewMode) {
                        val liftCap = slot.multiViewHfrRecovery.shouldRetry(slot.hfrDropBurstCount, fpsMeasurement)
                        if (liftCap) {
                            slot.hfrDropBurstCount = 0
                            slot.hfrDropBurstDetector.reset()
                            // Only observations after the trial starts can prove it succeeded.
                            slot.fpsCollapseDetector.reset()
                        }
                        slot.dropBurstForceDecimation = multiViewDropDecimation(
                            isPrimary = slot.isPrimaryOrFocusedMultiViewTile,
                            tileCount = slot.lastEngineConfig.multiViewTileCount,
                            dropBursts = slot.hfrDropBurstCount,
                            degradedComposition = false,
                        )
                        if (liftCap) onRestoreFrameRateCap()
                    } else if (slot.uhdFrameRateRecovery.limited) {
                        val params = slot.trackSelector.parameters
                        slot.uhdFrameRateRecovery.retry(
                            nowMs, fpsMeasurement.canRetryFullRate, params.maxVideoFrameRate,
                            slot.currentResolutionTier?.maxFps,
                        )?.let { limit ->
                            slot.hfrDropBurstDetector.reset()
                            slot.trackSelector.parameters = params.buildUpon().setMaxVideoFrameRate(limit).build()
                        }
                    }
                }

                // PL-P1-00a: For TextureView tiles, require BOTH renderedOutputBufferCount AND
                // TextureView.surfaceTexture?.timestamp to advance.
                val isTexture = tileView is TextureView
                val textureTsNs = if (isTexture) {
                    runCatching { (tileView as TextureView).surfaceTexture?.timestamp }.getOrNull()
                } else {
                    null
                }
                val combinedToken = slot.tileLivenessTracker.sampleToken(
                    renderedCount = rendered,
                    isTextureView = isTexture,
                    surfaceTextureTimestampNs = textureTsNs,
                )
                val count = if (slot.isMultiViewMode) {
                    slot.tileOutput.counter(combinedToken, slot.videoOutputGuard)
                } else {
                    combinedToken?.takeIf { it > 0 || slot.videoOutputGuard.attemptedRestart }
                }
                val action = slot.videoOutputGuard.sample(
                    nowMs, count, eligible,
                    isLive = slot.isLiveStream || slot.isMultiViewMode, positionMs = player.currentPosition,
                    durationMs = player.duration,
                )
                if (action == VideoOutputGuard.Action.NONE) {
                    val pollDelayMs = if (slot.isMultiViewMode) 1_000L else 2_000L
                    mainHandler.postDelayed(this, pollDelayMs)
                    return
                }
                cancelFrameWatchdog(mainHandler, slot)
                // A local output stall on a READY tile is not evidence of a bad provider.
                if (!slot.isMultiViewMode) onVideoStall(index, slot.currentChannelId)
                if (!isSlotCurrent(index, slot) || slot.prepGen != gen || slot.released || !player.isPlaying) return
                if (action == VideoOutputGuard.Action.RESTART && tileView != null &&
                    rebindTileOutput(slot, tileView) {
                        watchVideoOutput(
                            context = context,
                            mainHandler = mainHandler,
                            slot = it,
                            isPoolReleased = isPoolReleased,
                            isSlotCurrent = isSlotCurrent,
                            isBackgroundAudioOnly = isBackgroundAudioOnly,
                            onVideoStall = onVideoStall,
                            onRestoreFrameRateCap = onRestoreFrameRateCap,
                            onEscalateTileToSoftwareDecoder = onEscalateTileToSoftwareDecoder,
                            onStopStreamPreserveItems = onStopStreamPreserveItems,
                            onStreamUnavailable = onStreamUnavailable,
                        )
                        scheduleTileNoFirstFrameWatchdog(
                            context = context,
                            mainHandler = mainHandler,
                            slot = it,
                            isPoolReleased = isPoolReleased,
                            isSlotCurrent = isSlotCurrent,
                            onEscalateTileToSoftwareDecoder = onEscalateTileToSoftwareDecoder,
                            onStopStreamPreserveItems = onStopStreamPreserveItems,
                            onStreamUnavailable = onStreamUnavailable,
                        )
                    }
                ) return
                if (action == VideoOutputGuard.Action.FAIL && slot.isMultiViewMode &&
                    onEscalateTileToSoftwareDecoder(slot)
                ) return
                if (action == VideoOutputGuard.Action.RESTART && !slot.isMultiViewMode) {
                    // Flush only this decoder. Retain its media item, credentials, tracks and capacity lease.
                    slot.firstFrameRendered = false
                    slot.renderedChannel.value = null
                    slot.audioConfirmed = false
                    player.volume = 0f
                    slot.zapDecoders.end()
                    player.stop()
                    if (slot.isLiveStream && slot.liveTimeshiftSec == 0) player.seekToDefaultPosition()
                    player.prepare()
                } else {
                    val message = AppLocaleContext.wrap(context).getString(R.string.err_channel_could_not_play)
                    onStopStreamPreserveItems(slot)
                    onStreamUnavailable(index, PlaybackErrorCode.UNAVAILABLE, message)
                }
            }
        }
        slot.frameWatchdog = tick
        mainHandler.postDelayed(tick, if (slot.isMultiViewMode) 1_000L else 2_000L)
    }
}
