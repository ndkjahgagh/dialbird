package com.dialbird.app.player

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.SurfaceView
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import com.dialbird.app.data.config.DoviProfile7Mode
import com.dialbird.app.data.config.PlexAudioPassthroughCodec
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.player.api.ExternalSubtitleConfig
import com.dialbird.app.player.api.LibMpvLiveEdgeMath
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.SeekableRangeMs
import com.dialbird.app.player.api.SlotLeaseState
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.recording.StreamCapacity
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.lang.ref.WeakReference
import java.util.IdentityHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * LGPL-2.1+ `libmpv 0.41.0` + FFmpeg `9.0.1` + `libplacebo` + `libass` secondary / compatibility
 * [PlaybackEngine] for Android (phones, tablets, and 32-bit/64-bit Google TV).
 *
 * Delegates focused responsibilities to sibling collaborators:
 * - [AndroidMpvAudioDelegate]: audio passthrough routing/fallback, `lavfi` loudness, AudioFocus, wake/Wi-Fi locks
 * - [AndroidMpvSubtitleDelegate]: track parsing/selection, external subtitles, HDR/video metrics, picture/video filters
 * - [AndroidMpvObserverDelegate]: `MPVLib` event/log observers, output liveness guard, telemetry/smoothness escalation
 * - [AndroidMpvLifecycleDelegate]: slot open/reuse pipeline, SMB loopback & DoH routing, holder disposal, MediaSession
 * - [MpvSurfaceCoordinator] / [MpvSessionAdapter] / [MpvOptionsBuilder] / [MpvStreamSecurity]
 */
@OptIn(UnstableApi::class)
class AndroidMpvPlaybackEngine @JvmOverloads constructor(
    context: Context,
    smbLoopbackResolverOverride: (suspend (ResolvedPlaybackRequest) -> String?)? = null,
    smbLoopbackRevokerOverride: ((String?) -> Unit)? = null,
) : PlaybackEngine {

    enum class AudioPassthroughStage {
        IEC_CARRIER_8CH_192K,
        RAW_DIRECT_FORMAT,
        LPCM_7_1_FALLBACK,
        ;

        fun nextFallback(): AudioPassthroughStage? = when (this) {
            IEC_CARRIER_8CH_192K -> RAW_DIRECT_FORMAT
            RAW_DIRECT_FORMAT -> LPCM_7_1_FALLBACK
            LPCM_7_1_FALLBACK -> null
        }
    }

    data class DirectAudioProbeResult(
        val bluetoothAudioActive: Boolean = false,
        val supportsIec192k8ch: Boolean = false,
        val supportsRawDirectBitstream: Boolean = false,
    )

    internal enum class SmoothnessEscalation {
        NONE,
        FALLBACK_VO_TO_GPU,
        FALLBACK_HWDEC_TO_SW,
    }

    /**
     * Monitors dropped frames across consecutive playback windows and escalates smoothly
     * (`gpu-next` -> `gpu` -> SW decode) only during sustained stutter, ignoring seeks/startup.
     */
    internal class MpvSmoothnessDetector(
        private val severeDropsPerWindow: Int = 15,
        private val consecutiveWindowsRequired: Int = 2,
    ) {
        private var lastDropBaseline: Int = -1
        private var lastEvalElapsedMs: Long = 0L
        private var consecutiveSevereWindows: Int = 0

        fun reset(currentDrops: Int = -1, nowMs: Long = 0L) {
            lastDropBaseline = currentDrops
            lastEvalElapsedMs = nowMs
            consecutiveSevereWindows = 0
        }

        fun evaluate(
            totalDroppedFrames: Int,
            expectedFps: Float,
            nowMs: Long,
            isPlaying: Boolean,
            isBuffering: Boolean,
            firstFrameRendered: Boolean,
            activeVo: String,
            decoderMode: VideoDecoderMode,
            swFallbackAttempted: Boolean,
        ): SmoothnessEscalation {
            if (!isPlaying || isBuffering || !firstFrameRendered) {
                reset(totalDroppedFrames, nowMs)
                return SmoothnessEscalation.NONE
            }
            if (lastDropBaseline < 0 || totalDroppedFrames < lastDropBaseline) {
                lastDropBaseline = totalDroppedFrames
                lastEvalElapsedMs = nowMs
                consecutiveSevereWindows = 0
                return SmoothnessEscalation.NONE
            }
            val elapsedMs = nowMs - lastEvalElapsedMs
            if (elapsedMs < 1_500L) {
                return SmoothnessEscalation.NONE
            }
            val deltaDrops = totalDroppedFrames - lastDropBaseline
            lastDropBaseline = totalDroppedFrames
            lastEvalElapsedMs = nowMs

            val windowSec = (elapsedMs / 1000f).coerceAtLeast(1f)
            val expectedFrames = if (expectedFps > 1f) expectedFps * windowSec else 30f * windowSec
            val dropRatio = deltaDrops.toFloat() / expectedFrames.coerceAtLeast(1f)
            val isSevere = deltaDrops >= severeDropsPerWindow || (deltaDrops >= 8 && dropRatio >= 0.25f)

            if (!isSevere) {
                consecutiveSevereWindows = 0
                return SmoothnessEscalation.NONE
            }

            consecutiveSevereWindows++
            if (consecutiveSevereWindows < consecutiveWindowsRequired) {
                return SmoothnessEscalation.NONE
            }

            consecutiveSevereWindows = 0
            return when {
                activeVo == "gpu-next" -> SmoothnessEscalation.FALLBACK_VO_TO_GPU
                decoderMode == VideoDecoderMode.HARDWARE && !swFallbackAttempted ->
                    SmoothnessEscalation.FALLBACK_HWDEC_TO_SW
                else -> SmoothnessEscalation.NONE
            }
        }
    }

    /**
     * Manages `ACTION_AUDIO_BECOMING_NOISY` registration and non-ref-counted partial CPU/Wi-Fi
     * wake-lock acquisition for active MPV playback slots, releasing deterministically when idle
     * or torn down (`APP-06`).
     */
    internal class MpvPlaybackSystemResourceGuard(
        private val onRegisterNoisyReceiver: () -> Boolean,
        private val onUnregisterNoisyReceiver: () -> Unit,
        private val onAcquireWakeAndWifiLocks: () -> Unit,
        private val onReleaseWakeAndWifiLocks: () -> Unit,
    ) {
        private val lock = Any()
        var noisyReceiverRegistered: Boolean = false
            private set
        var wakeLocksAcquired: Boolean = false
            private set

        fun sync(hasPlayingSlot: Boolean, hasActivePlayback: Boolean) {
            synchronized(lock) {
                if (hasPlayingSlot || hasActivePlayback) {
                    if (!noisyReceiverRegistered) {
                        noisyReceiverRegistered = runCatching { onRegisterNoisyReceiver() }.getOrDefault(false)
                    }
                } else if (noisyReceiverRegistered) {
                    noisyReceiverRegistered = false
                    runCatching { onUnregisterNoisyReceiver() }
                }
                if (hasActivePlayback) {
                    if (!wakeLocksAcquired) {
                        runCatching { onAcquireWakeAndWifiLocks() }
                        wakeLocksAcquired = true
                    }
                } else if (wakeLocksAcquired) {
                    wakeLocksAcquired = false
                    runCatching { onReleaseWakeAndWifiLocks() }
                }
            }
        }

        fun releaseAll() {
            synchronized(lock) {
                if (noisyReceiverRegistered) {
                    noisyReceiverRegistered = false
                    runCatching { onUnregisterNoisyReceiver() }
                }
                wakeLocksAcquired = false
                runCatching { onReleaseWakeAndWifiLocks() }
            }
        }
    }

    internal class MpvAudioFocusTracker {
        @Volatile
        var audioDuckFactor: Float = 1.0f
            private set

        @Volatile
        var hasAudioFocus: Boolean = false
            private set

        @Volatile
        var audioFocusRegistered: Boolean = false
            private set

        private val pausedByTransientAudioFocus = HashSet<Int>()

        fun hasPausedTransientFocusHolders(isSlotAlive: (Int) -> Boolean): Boolean =
            pausedByTransientAudioFocus.any(isSlotAlive)

        fun markTransientPaused(slotId: Int) {
            pausedByTransientAudioFocus.add(slotId)
        }

        fun clearTransientPause(slotId: Int): Boolean = pausedByTransientAudioFocus.remove(slotId)

        fun shouldAbandonOnIdle(shouldHoldFocus: Boolean, isSlotAlive: (Int) -> Boolean): Boolean =
            !shouldHoldFocus && !hasPausedTransientFocusHolders(isSlotAlive)

        fun onRequestResult(result: Int) {
            audioFocusRegistered = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED ||
                result == AudioManager.AUDIOFOCUS_REQUEST_DELAYED
            hasAudioFocus = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }

        fun onFocusGain(): Set<Int> {
            audioFocusRegistered = true
            hasAudioFocus = true
            audioDuckFactor = 1.0f
            val restored = pausedByTransientAudioFocus.toSet()
            pausedByTransientAudioFocus.clear()
            return restored
        }

        fun onDuck(): Float {
            audioDuckFactor = 0.2f
            return audioDuckFactor
        }

        fun onTransientLoss() {
            hasAudioFocus = false
        }

        fun onPermanentLoss() {
            pausedByTransientAudioFocus.clear()
        }

        fun onAbandoned() {
            audioFocusRegistered = false
            hasAudioFocus = false
            audioDuckFactor = 1.0f
        }
    }

    internal data class MpvHdrInfo(
        val hdrFormat: String,
        val dolbyVisionProfile: Int,
        val hdr10PlusPresent: Boolean,
    )

    internal data class VideoOutputSample(
        val token: Long?,
        val estimatedFrameNumber: Long? = null,
        val videoPtsMs: Long? = null,
    )

    internal data class PendingSeek(
        val openGen: Long,
        val seekSeq: Long,
        val targetMs: Long,
        val requestedAtMs: Long,
        val restartObserved: Boolean = false,
    )

    internal data class SeekCompleted(
        val openGen: Long,
        val confirmedPositionMs: Long,
    )

    /**
     * Pure confirmed-vs-pending seek and seekable-range state machine (P06, T04).
     * Never mutates [confirmedPositionMs] optimistically on `seekTo`; only updates it on real
     * decoder progress or post-seek confirmation for matching `(openGen, seekSeq)`.
     */
    internal class SeekRangeStateMachine(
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
        private var lastRangePollMs: Long = 0L

        fun resetForOpen(newOpenGen: Long) {
            openGen = newOpenGen
            confirmedPositionMs = 0L
            confirmedTimePosSec = Double.NaN
            pendingSeek = null
            dispatchedSeekSeq = 0L
            seekableRangeMs = null
            lastRangePollMs = 0L
        }

        fun clearPendingAndRange() {
            pendingSeek = null
            dispatchedSeekSeq = 0L
            seekableRangeMs = null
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
                // Restart belongs to an earlier seek superseded by a newer queued seek.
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
            if (!force && lastRangePollMs > 0L && nowMs - lastRangePollMs < rangePollIntervalMs) {
                return false
            }
            lastRangePollMs = nowMs
            return true
        }

        companion object {
            const val PENDING_SEEK_TIMEOUT_MS: Long = 10_000L
            const val SEEKABLE_RANGE_POLL_INTERVAL_MS: Long = 1_000L
        }
    }

    internal class AndroidMpvSeekAndRangeTracker(
        private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
    ) {
        private val lock = Any()
        private val states = IdentityHashMap<AndroidMpvSlotHolder, SeekRangeStateMachine>()

        private fun stateLocked(holder: AndroidMpvSlotHolder): SeekRangeStateMachine =
            states.getOrPut(holder) { SeekRangeStateMachine().apply { resetForOpen(holder.prepGen) } }

        fun resetForOpen(holder: AndroidMpvSlotHolder) = synchronized(lock) {
            stateLocked(holder).resetForOpen(holder.prepGen)
        }

        fun clearPendingAndRange(holder: AndroidMpvSlotHolder) = synchronized(lock) {
            states[holder]?.clearPendingAndRange()
        }

        fun remove(holder: AndroidMpvSlotHolder) = synchronized(lock) {
            states.remove(holder)
        }

        fun beginSeek(holder: AndroidMpvSlotHolder, targetMs: Long): PendingSeek? = synchronized(lock) {
            stateLocked(holder).beginSeek(
                currentOpenGen = holder.prepGen,
                targetMs = targetMs,
                status = holder.status,
                hasMediaItem = holder.hasMediaItem,
                nowMs = clockMs(),
            )
        }

        fun markSeekDispatched(holder: AndroidMpvSlotHolder, openGen: Long, seekSeq: Long) = synchronized(lock) {
            states[holder]?.markSeekDispatched(openGen, seekSeq)
        }

        fun onTimePosSample(holder: AndroidMpvSlotHolder, timePosSec: Double): SeekCompleted? = synchronized(lock) {
            stateLocked(holder).onTimePosSample(holder.prepGen, timePosSec, clockMs())
        }

        fun dispatchedSeekSeq(holder: AndroidMpvSlotHolder): Long = synchronized(lock) {
            states[holder]?.dispatchedSeekSeq ?: 0L
        }

        fun onPlaybackRestart(
            holder: AndroidMpvSlotHolder,
            liveTimePosSec: Double?,
            observedSeekSeq: Long,
        ): SeekCompleted? = synchronized(lock) {
            states[holder]?.onPlaybackRestart(holder.prepGen, liveTimePosSec, observedSeekSeq)
        }

        fun currentPositionMs(holder: AndroidMpvSlotHolder): Long = synchronized(lock) {
            stateLocked(holder).currentPositionMs(holder.prepGen, clockMs())
        }

        fun confirmedPositionMs(holder: AndroidMpvSlotHolder): Long = synchronized(lock) {
            stateLocked(holder).confirmedPositionMs
        }

        fun confirmedTimePosSec(holder: AndroidMpvSlotHolder): Double = synchronized(lock) {
            stateLocked(holder).confirmedTimePosSec
        }

        fun pendingSeekPositionMs(holder: AndroidMpvSlotHolder): Long? = synchronized(lock) {
            stateLocked(holder).pendingSeekPositionMs(holder.prepGen, clockMs())
        }

        fun seekableRangeMs(holder: AndroidMpvSlotHolder): SeekableRangeMs? = synchronized(lock) {
            states[holder]?.seekableRangeMs
        }

        fun shouldPollSeekableRange(holder: AndroidMpvSlotHolder, force: Boolean = false): Boolean = synchronized(lock) {
            stateLocked(holder).shouldPollSeekableRange(clockMs(), force = force)
        }

        fun updateSeekableRange(holder: AndroidMpvSlotHolder, cacheStateJson: String?, currentTimeSec: Double?) = synchronized(lock) {
            stateLocked(holder).updateSeekableRangeFromJson(cacheStateJson, currentTimeSec)
        }
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stateLock = Any()
    private val lifecycleCoordinator = SlotLifecycleCoordinator()
    private val listeners = CopyOnWriteArrayList<PlaybackEngineListener>()
    private val handles = LinkedHashMap<Int, AndroidMpvSlotHandle>()
    private val pendingOpens = mutableMapOf<Int, AndroidMpvPendingOpen>()
    private val slotHolders = LinkedHashMap<Int, AndroidMpvSlotHolder>()
    private val tuneTimingTracker = TuneTimingTracker()
    private val activeTuneOpenTokens = LinkedHashMap<Int, Long>()
    private val tuneAwaitReset = HashSet<Int>()
    private val nextPrepGen = AtomicLong(1L)
    private val engineRef = WeakReference(this)

    @Volatile
    private var globalCaptionOffsetMs: Long = 0L

    @Volatile
    private var globalLoudnessMode: BroadcastLoudnessMode = BroadcastLoudnessMode.OFF

    @Volatile
    private var globalPictureControls: PictureAdjustments = PictureAdjustments.DEFAULT

    @Volatile
    private var backgroundAudioOnly: Boolean = false

    private val _slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
    override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots.asStateFlow()

    private val surfaceCoordinator = MpvSurfaceCoordinator(
        stateLock = stateLock,
        isBackgroundAudioOnly = { backgroundAudioOnly },
    )
    private val sessionAdapter = MpvSessionAdapter(
        appContext = appContext,
        runOnMain = ::runOnMain,
        listeners = listeners,
        slotHandleProvider = ::acquireSlot,
    )
    private val cachePressure = MpvCachePressureController(
        postDelayed = { runnable, delayMs -> mainHandler.postDelayed(runnable, delayMs) },
        removeCallbacks = { runnable -> mainHandler.removeCallbacks(runnable) },
        targets = { synchronized(stateLock) { slotHolders.values.toList() } },
    )
    private val seekAndRangeTracker = AndroidMpvSeekAndRangeTracker()

    private lateinit var observerDelegate: AndroidMpvObserverDelegate
    private lateinit var lifecycleDelegate: AndroidMpvLifecycleDelegate

    private val audioDelegate = AndroidMpvAudioDelegate(
        appContext = appContext,
        mainHandler = mainHandler,
        stateLock = stateLock,
        slotHolders = slotHolders,
        listeners = listeners,
        runOnMain = ::runOnMain,
        publishSlotState = ::publishSlotState,
        startTelemetryJob = { holder -> observerDelegate.startTelemetryJob(holder) },
        pauseSlot = { slotId -> acquireSlot(slotId).pause() },
        resumeAudioRoute = ::resumePendingAudioRoute,
    )

    private val subtitleDelegate = AndroidMpvSubtitleDelegate(
        appContext = appContext,
        listeners = listeners,
        isBackgroundAudioOnly = { backgroundAudioOnly },
        runOnMain = ::runOnMain,
        publishSlotState = ::publishSlotState,
    )

    init {
        observerDelegate = AndroidMpvObserverDelegate(
            appContext = appContext,
            scope = scope,
            stateLock = stateLock,
            slotHolders = slotHolders,
            lifecycleCoordinator = lifecycleCoordinator,
            listeners = listeners,
            audioDelegate = audioDelegate,
            subtitleDelegate = subtitleDelegate,
            seekAndRangeTracker = seekAndRangeTracker,
            isBackgroundAudioOnly = { backgroundAudioOnly },
            runOnMain = ::runOnMain,
            publishSlotState = ::publishSlotState,
            releaseDohSession = { holder -> lifecycleDelegate.releaseDohSession(holder) },
            revokeSmbLoopbackRoute = { url -> lifecycleDelegate.revokeSmbLoopbackRoute(url) },
            failActiveHolder = { holder, code, msg, retryable ->
                lifecycleDelegate.failActiveHolder(holder, code, msg, retryable)
            },
            reopenSlot = { slotId, req, cfg -> acquireSlot(slotId).open(req, cfg) },
        )
        lifecycleDelegate = AndroidMpvLifecycleDelegate(
            appContext = appContext,
            scope = scope,
            cleanupScope = cleanupScope,
            stateLock = stateLock,
            lifecycleCoordinator = lifecycleCoordinator,
            listeners = listeners,
            pendingOpens = pendingOpens,
            slotHolders = slotHolders,
            slotsFlow = _slots,
            surfaceCoordinator = surfaceCoordinator,
            sessionAdapter = sessionAdapter,
            audioDelegate = audioDelegate,
            subtitleDelegate = subtitleDelegate,
            seekAndRangeTracker = seekAndRangeTracker,
            nextPrepGen = nextPrepGen,
            isBackgroundAudioOnly = { backgroundAudioOnly },
            globalCaptionOffsetMsProvider = { globalCaptionOffsetMs },
            globalLoudnessModeProvider = { globalLoudnessMode },
            globalPictureControlsProvider = { globalPictureControls },
            runOnMain = ::runOnMain,
            publishSlotState = ::publishSlotState,
            attachMpvObservers = { holder, observeProps ->
                observerDelegate.attachMpvObservers(holder, observeProps)
            },
            smbLoopbackResolverOverride = smbLoopbackResolverOverride,
            smbLoopbackRevokerOverride = smbLoopbackRevokerOverride,
        )
        registerEngineInstance(engineRef)
        LiveTimeshiftCache.releaseAndClear(appContext)
        lifecycleDelegate.prewarmCaBundle()
    }

    internal fun configureSmbLoopback(
        resolver: (suspend (ResolvedPlaybackRequest) -> String?)?,
        revoker: ((String?) -> Unit)?,
    ) {
        lifecycleDelegate.configureSmbLoopback(resolver, revoker)
    }

    override fun addListener(listener: PlaybackEngineListener) {
        listeners.addIfAbsent(listener)
    }

    override fun removeListener(listener: PlaybackEngineListener) {
        listeners.remove(listener)
    }

    fun detach() {
        unregisterEngineInstance(engineRef)
        val pendingHolders = synchronized(stateLock) { slotHolders.values.toList() }
        releaseAll()
        cachePressure.cancel()
        audioDelegate.releaseSystemResources()
        audioDelegate.abandonAudioFocusIfIdle()
        listeners.clear()
        val proxyToClose = lifecycleDelegate.takeSmbLoopbackProxyForClose()
        scope.cancel()
        cleanupScope.launch {
            pendingHolders.forEach { it.nativeExecutor.awaitDestroy(timeoutMs = 2_000L) }
            runCatching { proxyToClose?.close() }
            lifecycleDelegate.closeDohRouter()
        }
    }

    override fun acquireSlot(slotId: Int): PlayerSlotHandle = synchronized(stateLock) {
        val handle = handles.getOrPut(slotId) { AndroidMpvSlotHandle(slotId) }
        if (slotId !in _slots.value) {
            val initial = slotHolders[slotId]?.toSlotState() ?: PlayerSlotState(
                slotId = slotId,
                activeEngineBackend = BACKEND_NAME,
            )
            _slots.update { it + (slotId to initial) }
        }
        handle
    }

    override fun hasSlot(slotId: Int): Boolean = synchronized(stateLock) {
        slotId in pendingOpens || slotHolders[slotId]?.let { !it.released } == true
    }

    override fun hasActivePlayback(): Boolean = synchronized(stateLock) {
        slotHolders.values.any { !it.released && (it.isPlaying || (it.playWhenReady && it.isBuffering)) }
    }

    override fun supportsSoftwareVideoDecoder(): Boolean = true

    override fun supportsSoftwareVideoOrAudioDecoding(): Boolean = true

    override fun supportsJellyfinFfmpegAudio(): Boolean = true

    override fun recommendedMaxMultiViewSlots(): Int = 1

    override fun setBackgroundAudioOnly(enabled: Boolean) {
        backgroundAudioOnly = enabled
        runOnMain {
            val holders = synchronized(stateLock) { slotHolders.values.toList() }
            for (holder in holders) {
                if (holder.isDisposedOrDestroying()) continue
                holder.interruptOutputObservation()
                val targetVo = holder.activeVo
                holder.nativeExecutor.submit {
                    resolveForegroundRestoreVo(enabled, holder.nativeSurfaceAttached, targetVo)?.let { vo ->
                        holder.mpv.setPropertyString("vo", vo)
                    }
                    holder.mpv.setPropertyString("vid", if (enabled) "no" else "auto")
                }
            }
        }
    }

    override fun setFocusedAudioSlot(slotId: Int) {
        runOnMain {
            val ids = synchronized(stateLock) { slotHolders.keys.toList() }
            for (id in ids) {
                val holder = synchronized(stateLock) { slotHolders[id] } ?: continue
                if (holder.isDisposedOrDestroying()) continue
                holder.volumeFactor = if (id == slotId) 1f else 0f
                audioDelegate.applyEffectiveVolume(holder)
            }
            audioDelegate.updateAudioFocusForActiveHolders()
        }
    }

    override fun updateCaptionOffsetMs(offsetMs: Long) {
        val clamped = offsetMs.coerceIn(-10_000L, 10_000L)
        globalCaptionOffsetMs = clamped
        runOnMain {
            val holders = synchronized(stateLock) { slotHolders.values.toList() }
            for (holder in holders) {
                if (holder.isDisposedOrDestroying()) continue
                holder.captionOffsetMs = clamped
                holder.nativeExecutor.submit {
                    holder.mpv.setPropertyDouble("sub-delay", clamped / 1000.0)
                }
            }
        }
    }

    override fun updateAudioSyncOffsetMs(offsetMs: Int) {
        val clampedMs = offsetMs.coerceIn(-1000, 1000).toLong()
        runOnMain {
            val holders = synchronized(stateLock) { slotHolders.values.toList() }
            for (holder in holders) {
                if (holder.isDisposedOrDestroying()) continue
                holder.audioDelayMs = clampedMs
                holder.nativeExecutor.submit {
                    holder.mpv.setPropertyDouble("audio-delay", clampedMs / 1000.0)
                }
            }
        }
    }

    override fun updateBroadcastLoudnessMode(mode: BroadcastLoudnessMode) {
        globalLoudnessMode = mode
        runOnMain {
            val holders = synchronized(stateLock) { slotHolders.values.toList() }
            for (holder in holders) {
                if (holder.isDisposedOrDestroying()) continue
                val prevDspPcm = MpvOptionsBuilder.requiresLocalPcmForDsp(holder.loudnessMode, holder.audioGainPercent)
                holder.loudnessMode = mode
                reconcileAudioDspRouting(holder, prevDspPcm)
            }
        }
    }

    fun setPictureControls(slotId: Int, controls: PictureAdjustments) {
        val clamped = controls.clamped()
        globalPictureControls = clamped
        runOnMain {
            val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return@runOnMain
            if (holder.isDisposedOrDestroying()) return@runOnMain
            holder.pictureControls = clamped
            subtitleDelegate.applyPictureControlsNativeAsync(holder)
        }
    }

    override fun updatePictureAdjustments(slotId: Int, adjustments: PictureAdjustments) {
        setPictureControls(slotId = slotId, controls = adjustments)
    }

    private fun resumePendingAudioRoute(holder: AndroidMpvSlotHolder) {
        if (holder.pendingAudioRouting && holder.audioRoutingUpdateJob?.isActive != true) {
            applyLiveSettings(holder.slotId, holder.engineConfig, holder.aspectMode)
        }
    }

    private fun dispatchAudioRoutingUpdate(holder: AndroidMpvSlotHolder) {
        val slotId = holder.slotId
        val normalized = holder.engineConfig
        holder.audioRoutingUpdateJob?.cancel()
        holder.audioRoutingUpdateJob = null
        if (shouldReprobeAudioCapabilitiesOnLiveRoutingChange(
                config = normalized,
                currentProbe = holder.audioProbe,
                currentBluetoothActive = holder.bluetoothAudioActive,
            )
        ) {
            val expectedPrepGen = holder.prepGen
            holder.audioRoutingUpdateJob = launchAudioRoutingReprobe(
                scope = scope,
                probe = { probeDirectAudioCapabilities(appContext, normalized) },
                canApply = {
                    synchronized(stateLock) {
                        canApplyAudioRoutingReprobe(
                            slotHolderMatches = slotHolders[slotId] === holder,
                            prepGenMatches = holder.prepGen == expectedPrepGen,
                            isDisposedOrDestroying = holder.isDisposedOrDestroying(),
                            stoppingIntentionally = holder.stoppingIntentionally,
                            hasMediaItem = holder.hasMediaItem,
                            desiredPlayWhenReady = holder.desiredPlayWhenReady && holder.playWhenReady,
                        )
                    }
                },
                onApply = { freshProbe ->
                    holder.pendingAudioRouting = false
                    holder.audioProbe = freshProbe
                    holder.bluetoothAudioActive = freshProbe.bluetoothAudioActive
                    audioDelegate.applyResolvedAudioRoutingNativeAsync(holder, holder.engineConfig, freshProbe)
                },
            )
        } else {
            holder.pendingAudioRouting = false
            audioDelegate.applyResolvedAudioRoutingNativeAsync(holder, normalized, holder.audioProbe)
        }
    }

    private fun reconcileAudioDspRouting(holder: AndroidMpvSlotHolder, prevDspPcm: Boolean) {
        val nextDspPcm = MpvOptionsBuilder.requiresLocalPcmForDsp(holder.loudnessMode, holder.audioGainPercent)
        holder.engineConfig = holder.engineConfig.copy(
            broadcastLoudnessMode = holder.loudnessMode,
            audioGainPercent = holder.audioGainPercent,
        )
        val currentStage = synchronized(holder.aoFallbackLock) { holder.audioStage }
        val crossedBoundary = prevDspPcm != nextDspPcm ||
            (nextDspPcm && currentStage != AudioPassthroughStage.LPCM_7_1_FALLBACK)
        if (!crossedBoundary) {
            audioDelegate.applyAudioFiltersAndVolume(holder)
            return
        }
        holder.structuralReuseKey = null
        holder.pendingAudioRouting = true
        if (holder.desiredPlayWhenReady && holder.playWhenReady) {
            dispatchAudioRoutingUpdate(holder)
        } else {
            audioDelegate.applyAudioFiltersAndVolume(holder)
        }
    }

    override fun applyLiveSettings(slotId: Int, config: PlayerEngineConfig, aspectMode: VideoAspectMode) {
        runOnMain {
            val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return@runOnMain
            if (holder.isDisposedOrDestroying()) return@runOnMain
            val prevConfig = holder.engineConfig
            val normalized = config.normalized()
            val delta = computeLiveMpvConfigDelta(prevConfig, normalized)
            val prevDspPcm = MpvOptionsBuilder.requiresLocalPcmForDsp(holder.loudnessMode, holder.audioGainPercent)
            val nextDspPcm = MpvOptionsBuilder.requiresLocalPcmForDsp(
                normalized.broadcastLoudnessMode,
                normalized.clampedAudioGainPercent,
            )
            val audioRoutingChanged = delta.audioRoutingChanged ||
                prevDspPcm != nextDspPcm ||
                (nextDspPcm && synchronized(holder.aoFallbackLock) { holder.audioStage != AudioPassthroughStage.LPCM_7_1_FALLBACK })
            if (delta.videoDecoderChanged || delta.doviModeChanged || audioRoutingChanged) {
                holder.structuralReuseKey = null
            }
            holder.engineConfig = normalized
            holder.aspectMode = aspectMode
            holder.audioGainPercent = normalized.clampedAudioGainPercent
            holder.loudnessMode = normalized.broadcastLoudnessMode
            globalLoudnessMode = normalized.broadcastLoudnessMode
            val delayMs = normalized.audioSyncOffsetMs.coerceIn(-1000, 1000).toLong()
            holder.audioDelayMs = delayMs
            surfaceCoordinator.applyAspectMode(holder)
            subtitleDelegate.applyPictureControlsNativeAsync(holder)
            subtitleDelegate.applyVideoFiltersNativeAsync(holder)
            if (audioRoutingChanged) holder.pendingAudioRouting = true
            if (holder.pendingAudioRouting && holder.desiredPlayWhenReady && holder.playWhenReady) {
                dispatchAudioRoutingUpdate(holder)
            } else {
                audioDelegate.applyAudioFiltersAndVolume(holder)
            }
            if (delta.videoDecoderChanged) holder.decoderMode = normalized.videoDecoderMode
            holder.nativeExecutor.submit {
                if (delta.videoDecoderChanged) {
                    val hwdecTarget = if (normalized.videoDecoderMode == VideoDecoderMode.SOFTWARE) "no" else "mediacodec-copy"
                    runCatching { holder.mpv.setPropertyString("hwdec", hwdecTarget) }
                }
                if (delta.doviModeChanged) {
                    liveHdrOptions(normalized.doviProfile7Mode).forEach { (key, value) ->
                        runCatching { holder.mpv.setPropertyString(key, value) }
                    }
                }
                holder.mpv.setPropertyDouble("audio-delay", delayMs / 1000.0)
            }
            publishSlotState(holder)
        }
    }

    fun setAspectMode(slotId: Int, aspectMode: VideoAspectMode, useSubtitleMargins: Boolean = false) {
        runOnMain {
            surfaceCoordinator.useSubtitleMargins = useSubtitleMargins
            val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return@runOnMain
            if (holder.released) return@runOnMain
            holder.aspectMode = aspectMode
            surfaceCoordinator.applyAspectMode(holder)
        }
    }

    fun attachSurfaceView(slotId: Int, surfaceView: SurfaceView) {
        runOnMain {
            surfaceCoordinator.attachSurfaceView(slotId, surfaceView) { id ->
                synchronized(stateLock) { slotHolders[id] }
            }
        }
    }

    fun detachSurfaceView(slotId: Int, surfaceView: SurfaceView? = null) {
        runOnMain {
            surfaceCoordinator.detachSurfaceView(slotId, surfaceView)
        }
    }

    override fun releaseSlot(slotId: Int) {
        val token: Long
        val holder: AndroidMpvSlotHolder?
        synchronized(stateLock) {
            handles.remove(slotId)
            pendingOpens.remove(slotId)
            val clearedToken = activeTuneOpenTokens.remove(slotId)
            tuneAwaitReset.remove(slotId)
            tuneTimingTracker.clear(slotId, clearedToken)
            holder = slotHolders.remove(slotId)
            token = lifecycleCoordinator.beginReleaseSlot(slotId)
        }
        holder?.openJob?.cancel()
        val shouldCleanupSync = synchronized(stateLock) {
            lifecycleCoordinator.shouldExecuteReleaseSlot(slotId, token)
        }
        if (shouldCleanupSync) {
            _slots.update { it - slotId }
        }
        runOnMain {
            val shouldCleanup = synchronized(stateLock) {
                lifecycleCoordinator.shouldExecuteReleaseSlot(slotId, token)
            }
            if (holder != null) {
                lifecycleDelegate.disposeHolder(holder)
            }
            if (shouldCleanup) {
                _slots.update { it - slotId }
                listeners.forEach { it.onPoolChanged() }
                listeners.forEach { it.onPlaybackActivityChanged() }
            }
        }
    }

    override fun releaseAll() {
        val token: SlotLifecycleCoordinator.ReleaseAllToken
        val holders: List<AndroidMpvSlotHolder>
        val releaseSurfaceBindings: List<() -> Unit>
        synchronized(stateLock) {
            handles.clear()
            holders = slotHolders.values.toList()
            pendingOpens.clear()
            for ((id, token) in activeTuneOpenTokens) {
                tuneTimingTracker.clear(id, token)
            }
            activeTuneOpenTokens.clear()
            tuneAwaitReset.clear()
            slotHolders.clear()
            releaseSurfaceBindings = surfaceCoordinator.clearAttachedSurfacesLocked()
            token = lifecycleCoordinator.beginReleaseAll()
        }
        holders.forEach { it.openJob?.cancel() }
        val clearAllSync = synchronized(stateLock) {
            lifecycleCoordinator.shouldExecuteReleaseAll(token)
        }
        if (clearAllSync) {
            _slots.value = emptyMap()
            audioDelegate.releaseSystemResources()
        } else {
            val staleIds = synchronized(stateLock) {
                lifecycleCoordinator.staleSlotsAfterReleaseAll(_slots.value.keys, token)
            }
            if (staleIds.isNotEmpty()) {
                _slots.update { it - staleIds.toSet() }
            }
        }
        runOnMain {
            releaseSurfaceBindings.forEach { it() }
            holders.forEach { lifecycleDelegate.disposeHolder(it) }
            val clearAll = synchronized(stateLock) {
                lifecycleCoordinator.shouldExecuteReleaseAll(token)
            }
            if (clearAll) {
                _slots.value = emptyMap()
                audioDelegate.releaseSystemResources()
            } else {
                val staleIds = synchronized(stateLock) {
                    lifecycleCoordinator.staleSlotsAfterReleaseAll(_slots.value.keys, token)
                }
                if (staleIds.isNotEmpty()) {
                    _slots.update { it - staleIds.toSet() }
                }
                audioDelegate.syncPlaybackSystemResources()
            }
            listeners.forEach { it.onPoolChanged() }
            listeners.forEach { it.onPlaybackActivityChanged() }
        }
    }

    private fun publishSlotState(holder: AndroidMpvSlotHolder) {
        if (holder.isDisposedOrDestroying()) return
        val isActive = synchronized(stateLock) { slotHolders[holder.slotId] === holder && !holder.released }
        if (!isActive) return
        val openToken = synchronized(stateLock) {
            if (holder.slotId in tuneAwaitReset) {
                // Wait for the reused holder to leave the outgoing READY item before recording stages.
                if (holder.status == SlotPlaybackStatus.BUFFERING ||
                    holder.status == SlotPlaybackStatus.IDLE ||
                    !holder.hasMediaItem
                ) {
                    tuneAwaitReset.remove(holder.slotId)
                } else {
                    return@synchronized null
                }
            }
            activeTuneOpenTokens[holder.slotId]
        }
        if (openToken != null) {
            val hasHeaders = holder.lastObservedHttpStatus != null ||
                holder.lastKnownBufferSec > 0.0 ||
                holder.hasMediaItem
            val hasPacket = holder.lastKnownBufferSec > 0.0 ||
                holder.hasMediaItem
            val hasVideoDims = holder.videoWidth > 0 && holder.videoHeight > 0
            if (hasHeaders) {
                tuneTimingTracker.mark(holder.slotId, openToken, TuneTimingStage.RESPONSE_HEADERS)
            }
            if (hasPacket) {
                tuneTimingTracker.mark(holder.slotId, openToken, TuneTimingStage.FIRST_PACKET)
            }
            if (hasVideoDims) {
                tuneTimingTracker.mark(holder.slotId, openToken, TuneTimingStage.FIRST_KEYFRAME, hasConfirmedVideoDims = true)
                tuneTimingTracker.mark(holder.slotId, openToken, TuneTimingStage.FIRST_DECODED_FRAME, hasConfirmedVideoDims = true)
            }
            if (holder.firstFrameRendered) {
                tuneTimingTracker.mark(
                    holder.slotId,
                    openToken,
                    TuneTimingStage.FIRST_RENDERED_FRAME,
                    hasConfirmedVideoDims = hasVideoDims,
                )
            }
        }
        val state = holder.toSlotState()
        _slots.update { cur -> cur + (holder.slotId to state) }
        holder.sessionPlayer?.publishSnapshot(holder.toSessionSnapshot())
        audioDelegate.syncPlaybackSystemResources()
    }

    private fun onTrimMemory(level: Int) {
        val tier = DynamicAdaptiveLoadControl.classifyTrimMemoryLevel(level)
        if (tier != DynamicAdaptiveLoadControl.Companion.MemoryPressureTier.LOW_OR_UI_HIDDEN &&
            tier != DynamicAdaptiveLoadControl.Companion.MemoryPressureTier.CRITICAL
        ) {
            return
        }
        val isCritical = tier == DynamicAdaptiveLoadControl.Companion.MemoryPressureTier.CRITICAL
        runOnMain { cachePressure.shed(isCritical) }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private inner class AndroidMpvSlotHandle(
        private val slotId: Int,
    ) : PlayerSlotHandle {

        override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {
            val pending = synchronized(stateLock) {
                val openToken = lifecycleCoordinator.beginOpen(slotId)
                activeTuneOpenTokens[slotId] = openToken.slotEpoch
                val existing = slotHolders[slotId]
                if (existing != null && (existing.hasMediaItem || existing.status == SlotPlaybackStatus.READY || existing.firstFrameRendered)) {
                    tuneAwaitReset.add(slotId)
                } else {
                    tuneAwaitReset.remove(slotId)
                }
                tuneTimingTracker.start(slotId, openToken.slotEpoch)
                AndroidMpvPendingOpen(openToken, config.playWhenReady)
                    .also { pendingOpens[slotId] = it }
            }
            try {
                lifecycleDelegate.openPending(slotId, request, config, pending.token)
            } finally {
                synchronized(stateLock) {
                    if (pendingOpens[slotId] === pending) pendingOpens.remove(slotId)
                }
            }
        }

        override fun play() {
            runOnMain {
                val holder = synchronized(stateLock) {
                    pendingOpens[slotId]?.play = true
                    slotHolders[slotId]
                } ?: return@runOnMain
                if (holder.isDisposedOrDestroying()) return@runOnMain
                audioDelegate.clearTransientPause(slotId)
                holder.desiredPlayWhenReady = true
                holder.playWhenReady = true
                audioDelegate.updateAudioFocusForActiveHolders()
                if (holder.playWhenReady) {
                    resumePendingAudioRoute(holder)
                    holder.nativeExecutor.submit {
                        holder.mpv.setPropertyBoolean("pause", false)
                    }
                    if (holder.hasMediaItem && !holder.isBuffering) {
                        holder.isPlaying = true
                        observerDelegate.startTelemetryJob(holder)
                    }
                }
                publishSlotState(holder)
            }
        }

        override fun pause() {
            runOnMain {
                val holder = synchronized(stateLock) {
                    pendingOpens[slotId]?.play = false
                    slotHolders[slotId]
                } ?: return@runOnMain
                if (holder.isDisposedOrDestroying()) return@runOnMain
                audioDelegate.clearTransientPause(slotId)
                holder.desiredPlayWhenReady = false
                holder.playWhenReady = false
                holder.isPlaying = false
                holder.telemetryJob?.cancel()
                holder.telemetryJob = null
                holder.audioRoutingUpdateJob?.cancel()
                holder.audioRoutingUpdateJob = null
                holder.smoothnessDetector.reset(nowMs = SystemClock.elapsedRealtime())
                holder.nativeExecutor.submit {
                    holder.mpv.setPropertyBoolean("pause", true)
                }
                audioDelegate.updateAudioFocusForActiveHolders()
                publishSlotState(holder)
            }
        }

        override fun setPlayWhenReady(playWhenReady: Boolean) {
            if (playWhenReady) play() else pause()
        }

        override fun seekTo(positionMs: Long) {
            val targetMs = positionMs.coerceAtLeast(0L)
            runOnMain {
                val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return@runOnMain
                if (holder.isDisposedOrDestroying()) return@runOnMain
                val pending = seekAndRangeTracker.beginSeek(holder, targetMs) ?: return@runOnMain
                holder.interruptOutputObservation()
                holder.smoothnessDetector.reset(nowMs = SystemClock.elapsedRealtime())
                val targetSec = SharedMpvOptions.formatSecondsMillis(targetMs)
                val seekMode = if (holder.isLive) "absolute" else "absolute+exact"
                holder.nativeExecutor.submit {
                    seekAndRangeTracker.markSeekDispatched(holder, pending.openGen, pending.seekSeq)
                    holder.mpv.command(arrayOf("seek", targetSec, seekMode))
                }
                publishSlotState(holder)
            }
        }

        override fun stop() = stop(clearItems = true)

        override fun stop(clearItems: Boolean) {
            synchronized(stateLock) {
                val token = activeTuneOpenTokens.remove(slotId)
                tuneAwaitReset.remove(slotId)
                tuneTimingTracker.clear(slotId, token)
            }
            lifecycleDelegate.stopSlot(slotId, clearItems)
        }

        override fun setVolume(volume: Float) {
            val clamped = volume.coerceIn(0f, 1f)
            runOnMain {
                val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return@runOnMain
                if (holder.isDisposedOrDestroying()) return@runOnMain
                holder.volumeFactor = clamped
                audioDelegate.applyEffectiveVolume(holder)
            }
        }

        override fun setPlaybackSpeed(speed: Float) {
            val clamped = if (speed.isFinite()) {
                speed.coerceIn(PlaybackConstants.MIN_PLAYBACK_SPEED, PlaybackConstants.MAX_PLAYBACK_SPEED)
            } else {
                1.0f
            }
            runOnMain {
                val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return@runOnMain
                if (holder.isDisposedOrDestroying()) return@runOnMain
                holder.playbackSpeed = clamped
                holder.nativeExecutor.submit {
                    holder.mpv.setPropertyDouble("speed", clamped.toDouble())
                }
                holder.sessionPlayer?.publishSnapshot(holder.toSessionSnapshot())
            }
        }

        override fun setAudioDelayMs(delayMs: Long) {
            val clamped = delayMs.coerceIn(-1000L, 1000L)
            runOnMain {
                val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return@runOnMain
                if (holder.isDisposedOrDestroying()) return@runOnMain
                holder.audioDelayMs = clamped
                holder.nativeExecutor.submit {
                    holder.mpv.setPropertyDouble("audio-delay", clamped / 1000.0)
                }
            }
        }

        override fun setLoudnessMode(mode: BroadcastLoudnessMode) {
            runOnMain {
                val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return@runOnMain
                if (holder.isDisposedOrDestroying()) return@runOnMain
                val prevDspPcm = MpvOptionsBuilder.requiresLocalPcmForDsp(holder.loudnessMode, holder.audioGainPercent)
                holder.loudnessMode = mode
                reconcileAudioDspRouting(holder, prevDspPcm)
            }
        }

        override fun setAudioGainPercent(percent: Int) {
            val clamped = PlaybackConstants.clampAudioGainPercent(percent)
            runOnMain {
                val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return@runOnMain
                if (holder.isDisposedOrDestroying()) return@runOnMain
                val prevDspPcm = MpvOptionsBuilder.requiresLocalPcmForDsp(holder.loudnessMode, holder.audioGainPercent)
                holder.audioGainPercent = clamped
                reconcileAudioDspRouting(holder, prevDspPcm)
                publishSlotState(holder)
            }
        }

        override fun selectTrack(type: TrackType, trackId: String?) {
            runOnMain {
                val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return@runOnMain
                subtitleDelegate.selectTrackOnHolder(holder, type, trackId)
            }
        }

        override fun setVideoDecoderOverride(mode: VideoDecoderMode?) {
            runOnMain {
                val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return@runOnMain
                if (holder.isDisposedOrDestroying()) return@runOnMain
                val resolvedMode = mode ?: VideoDecoderMode.HARDWARE
                if (holder.decoderMode != resolvedMode) {
                    holder.structuralReuseKey = null
                }
                holder.decoderMode = resolvedMode
                holder.nativeExecutor.submit {
                    holder.mpv.setPropertyString(
                        "hwdec",
                        if (resolvedMode == VideoDecoderMode.SOFTWARE) "no" else "mediacodec-copy",
                    )
                }
            }
        }

        override fun currentPositionMs(): Long? {
            val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return null
            if (holder.isDisposedOrDestroying()) return null
            return seekAndRangeTracker.currentPositionMs(holder).takeIf { it >= 0L }
        }

        override fun confirmedPositionMs(): Long? {
            val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return null
            if (holder.isDisposedOrDestroying()) return null
            return seekAndRangeTracker.confirmedPositionMs(holder).takeIf { it >= 0L }
        }

        override fun pendingSeekPositionMs(): Long? {
            val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return null
            if (holder.isDisposedOrDestroying()) return null
            return seekAndRangeTracker.pendingSeekPositionMs(holder)
        }

        override fun seekableRangeMs(): SeekableRangeMs? {
            val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return null
            if (holder.isDisposedOrDestroying()) return null
            return seekAndRangeTracker.seekableRangeMs(holder)
        }

        override fun durationMs(): Long? {
            val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return null
            if (holder.isDisposedOrDestroying()) return null
            return holder.lastKnownDurationMs.takeIf { it > 0L }
        }

        override fun bufferedPositionMs(): Long {
            val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return 0L
            if (holder.isDisposedOrDestroying()) return 0L
            val pos = currentPositionMs() ?: 0L
            val cacheMs = (holder.lastKnownBufferSec.coerceAtLeast(0.0) * 1000.0).toLong()
            return pos + cacheMs
        }

        override fun currentLiveOffsetMs(): Long? {
            val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return null
            if (holder.isDisposedOrDestroying()) return null
            return LibMpvLiveEdgeMath.computeLiveOffsetMs(
                isLive = holder.isLive,
                isSeekable = holder.isSeekable,
                timePosSec = holder.lastKnownTimePosSec,
                cacheEndSec = holder.lastKnownCacheEndSec,
            )
        }

        override fun liveBehindOffsetMs(): Long = currentLiveOffsetMs() ?: 0L

        override fun jumpToLiveEdge(): Boolean {
            val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return false
            if (holder.isDisposedOrDestroying()) return false
            val targetSec = LibMpvLiveEdgeMath.computeLiveEdgeSeekSec(
                isLive = holder.isLive,
                isSeekable = holder.isSeekable,
                cacheEndSec = holder.lastKnownCacheEndSec,
            ) ?: return false
            val targetMs = (targetSec * 1000.0).toLong().coerceAtLeast(0L)
            val pending = seekAndRangeTracker.beginSeek(holder, targetMs) ?: return false
            val targetStr = SharedMpvOptions.formatSecondsDouble(targetSec)
            holder.nativeExecutor.submit {
                seekAndRangeTracker.markSeekDispatched(holder, pending.openGen, pending.seekSeq)
                holder.mpv.command(arrayOf("seek", targetStr, "absolute"))
            }
            runOnMain {
                if (!holder.isDisposedOrDestroying()) {
                    holder.interruptOutputObservation()
                    holder.smoothnessDetector.reset(nowMs = SystemClock.elapsedRealtime())
                    publishSlotState(holder)
                }
            }
            return true
        }

        override fun ownsCapacityLease(): Boolean {
            val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return true
            return !holder.requiresLease || StreamCapacity.device.owns(holder)
        }

        override fun capacityLeaseState(): SlotLeaseState {
            val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return SlotLeaseState.UNMETERED
            if (!holder.requiresLease) return SlotLeaseState.UNMETERED
            return if (StreamCapacity.device.owns(holder)) SlotLeaseState.HELD else SlotLeaseState.LOST
        }

        override fun tuneTimingBreakdown(): TuneTimingBreakdown? = tuneTimingTracker.snapshot(slotId)

        override fun snapshotDiagnostics(): StreamDiagnosticsSnapshot {
            val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return StreamDiagnosticsSnapshot.EMPTY
            if (holder.isDisposedOrDestroying()) return StreamDiagnosticsSnapshot.EMPTY
            return subtitleDelegate.buildDiagnosticsSnapshot(holder)
        }
    }

    companion object {
        const val BACKEND_NAME = "libmpv"

        // A live player retains the previous tone curve. Reset it explicitly without touching vf.
        internal fun liveHdrOptions(mode: DoviProfile7Mode): Map<String, String> =
            SharedMpvHdrUtils.buildHdrToneMappingOptions(
                doviProfile7Mode = mode,
                includeAutoToneMapping = true,
                includeEmptyVfForForceHdr10 = false,
            )

        internal fun canReuseWarmMpvHolder(
            holderReleased: Boolean,
            executorDisposed: Boolean,
            existingKey: MpvOptionsBuilder.MpvStructuralReuseKey?,
            candidateKey: MpvOptionsBuilder.MpvStructuralReuseKey,
            existingActiveVo: String,
            candidateVo: String,
            existingDecoderMode: VideoDecoderMode,
            candidateDecoderMode: VideoDecoderMode,
            voFallbackAttempted: Boolean,
            swFallbackAttempted: Boolean,
            loadfileSubmitted: Boolean,
            hasMediaItem: Boolean,
            firstFrameRendered: Boolean,
            status: SlotPlaybackStatus,
            stoppingIntentionally: Boolean,
        ): Boolean {
            if (holderReleased || executorDisposed) return false
            if (existingKey == null || existingKey != candidateKey) return false
            if (existingActiveVo != candidateVo) return false
            if (existingDecoderMode != candidateDecoderMode) return false
            if (voFallbackAttempted || swFallbackAttempted) return false
            val inFlightUnloaded = loadfileSubmitted &&
                !hasMediaItem &&
                !firstFrameRendered &&
                status != SlotPlaybackStatus.ERROR &&
                status != SlotPlaybackStatus.ENDED &&
                status != SlotPlaybackStatus.IDLE &&
                !stoppingIntentionally
            return !inFlightUnloaded
        }

        internal fun shouldLatchFirstFrameRendered(
            sample: VideoOutputSample,
            previousFallbackToken: Long?,
        ): Pair<Boolean, Long?> {
            if (sample.token != null) {
                return true to sample.token
            }
            val estFrame = sample.estimatedFrameNumber?.takeIf { it > 0L }
            if (estFrame != null) {
                return true to estFrame
            }
            val pts = sample.videoPtsMs?.takeIf { it > 0L }
            if (pts != null) {
                val progressed = previousFallbackToken != null && pts != previousFallbackToken
                return progressed to pts
            }
            return false to null
        }

        internal fun resolveForegroundRestoreVo(
            backgroundAudioOnly: Boolean,
            nativeSurfaceAttached: Boolean,
            activeVo: String,
        ): String? = MpvSurfaceCoordinator.resolveForegroundRestoreVo(
            backgroundAudioOnly = backgroundAudioOnly,
            nativeSurfaceAttached = nativeSurfaceAttached,
            activeVo = activeVo,
        )

        internal fun resolveSubtitleValidationRequest(
            resolved: ResolvedPlaybackRequest,
            playbackRequestForLoad: ResolvedPlaybackRequest,
        ): ResolvedPlaybackRequest = MpvOptionsBuilder.resolveSubtitleValidationRequest(
            resolved = resolved,
            playbackRequestForLoad = playbackRequestForLoad,
        )

        internal fun validateExternalSubtitles(
            subtitles: List<ExternalSubtitleConfig>,
            mainRequest: ResolvedPlaybackRequest,
            mainIsVerifiedLocal: Boolean,
            isVerifiedLocalFile: (String) -> Boolean = { false },
            subtitleHttpClient: OkHttpClient = MpvStreamSecurity.defaultRedirectProbeClient,
        ): List<ExternalSubtitleConfig> =
            MpvOptionsBuilder.validateExternalSubtitles(
                subtitles = subtitles,
                mainRequest = mainRequest,
                mainIsVerifiedLocal = mainIsVerifiedLocal,
                isVerifiedLocalFile = isVerifiedLocalFile,
                subtitleHttpClient = subtitleHttpClient,
            )

        private val activeInstancesLock = Any()
        private val activeInstances = ArrayList<WeakReference<AndroidMpvPlaybackEngine>>()

        private fun registerEngineInstance(ref: WeakReference<AndroidMpvPlaybackEngine>) {
            synchronized(activeInstancesLock) {
                activeInstances.removeAll { it.get() == null }
                activeInstances.add(ref)
            }
        }

        private fun unregisterEngineInstance(ref: WeakReference<AndroidMpvPlaybackEngine>) {
            synchronized(activeInstancesLock) {
                activeInstances.removeAll { it.get() == null || it === ref }
            }
        }

        fun notifyTrimMemory(level: Int) {
            val tier = DynamicAdaptiveLoadControl.classifyTrimMemoryLevel(level)
            if (tier != DynamicAdaptiveLoadControl.Companion.MemoryPressureTier.LOW_OR_UI_HIDDEN &&
                tier != DynamicAdaptiveLoadControl.Companion.MemoryPressureTier.CRITICAL
            ) {
                return
            }
            val targets = synchronized(activeInstancesLock) {
                activeInstances.removeAll { it.get() == null }
                activeInstances.mapNotNull { it.get() }
            }
            for (engine in targets) {
                engine.onTrimMemory(level)
            }
        }

        fun notifyHostForeground() {
            val targets = synchronized(activeInstancesLock) {
                activeInstances.removeAll { it.get() == null }
                activeInstances.mapNotNull { it.get() }
            }
            for (engine in targets) {
                engine.runOnMain { engine.cachePressure.restore() }
            }
        }

        fun sanitizeMpvOptionValue(raw: String): String =
            MpvOptionsBuilder.sanitizeMpvOptionValue(raw)

        fun probeDirectAudioCapabilities(
            context: Context,
            config: PlayerEngineConfig,
        ): DirectAudioProbeResult = MpvOptionsBuilder.probeDirectAudioCapabilities(context, config)

        internal fun selectInitialAudioPassthroughStage(
            config: PlayerEngineConfig,
            bluetoothAudioActive: Boolean,
            supportsIec192k8ch: Boolean,
            supportsRawDirectBitstream: Boolean,
            loudnessMode: BroadcastLoudnessMode = config.broadcastLoudnessMode,
        ): AudioPassthroughStage = MpvOptionsBuilder.selectInitialAudioPassthroughStage(
            config = config,
            bluetoothAudioActive = bluetoothAudioActive,
            supportsIec192k8ch = supportsIec192k8ch,
            supportsRawDirectBitstream = supportsRawDirectBitstream,
            loudnessMode = loudnessMode,
        )

        @JvmOverloads
        fun buildAudioSpdifString(
            codecs: Set<PlexAudioPassthroughCodec>,
            forceTrueHd: Boolean = false,
            bluetoothAudioActive: Boolean = false,
        ): String = MpvOptionsBuilder.buildAudioSpdifString(codecs, forceTrueHd, bluetoothAudioActive)

        internal fun buildMpvAudioFilterChain(
            loudnessMode: BroadcastLoudnessMode,
            audioGainPercent: Int,
        ): String = MpvOptionsBuilder.buildMpvAudioFilterChain(loudnessMode, audioGainPercent)

        internal fun buildVideoFilterString(deinterlaceActive: Boolean): String =
            MpvOptionsBuilder.buildVideoFilterString(deinterlaceActive)

        internal fun isMediaTekSoc(
            hardware: String = Build.HARDWARE.orEmpty(),
            board: String = Build.BOARD.orEmpty(),
            socManufacturer: String = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Build.SOC_MANUFACTURER.orEmpty()
            } else {
                ""
            },
        ): Boolean = MpvOptionsBuilder.isMediaTekSoc(hardware, board, socManufacturer)

        internal fun buildHwdecCodecs(
            supportsVvcHardware: Boolean = false,
            supportsVc1Hardware: Boolean = false,
            hasBrokenMediaTekVc1: Boolean = false,
            isMediaTekDevice: Boolean = false,
        ): String = MpvOptionsBuilder.buildHwdecCodecs(
            supportsVvcHardware = supportsVvcHardware,
            supportsVc1Hardware = supportsVc1Hardware,
            hasBrokenMediaTekVc1 = hasBrokenMediaTekVc1,
            isMediaTekDevice = isMediaTekDevice,
        )

        internal fun classifyMpvHdrInfo(
            colormatrix: String,
            primaries: String,
            gamma: String,
            videoCodec: String = "",
            videoFormat: String = "",
            dynamicHdr10Plus: String = "",
            maxCllHint: String = "",
        ): MpvHdrInfo = MpvOptionsBuilder.classifyMpvHdrInfo(
            colormatrix = colormatrix,
            primaries = primaries,
            gamma = gamma,
            videoCodec = videoCodec,
            videoFormat = videoFormat,
            dynamicHdr10Plus = dynamicHdr10Plus,
            maxCllHint = maxCllHint,
        )

        internal fun classifyMpvAudioObjectAndImax(
            audioCodec: String,
            audioCodecDesc: String = "",
            trackTitle: String = "",
            mediaTitle: String = "",
            aspectRatio: Float = 0f,
        ): Pair<String, Boolean> = MpvOptionsBuilder.classifyMpvAudioObjectAndImax(
            audioCodec = audioCodec,
            audioCodecDesc = audioCodecDesc,
            trackTitle = trackTitle,
            mediaTitle = mediaTitle,
            aspectRatio = aspectRatio,
        )

        fun rewritePlexDirectForMpv(url: String): Pair<String, String?> =
            LanHostAddressPolicy.rewritePlexDirectForMpv(url)

        internal data class LiveMpvConfigDelta(
            val videoDecoderChanged: Boolean,
            val doviModeChanged: Boolean,
            val audioRoutingChanged: Boolean,
        )

        internal fun shouldReprobeAudioCapabilitiesOnLiveRoutingChange(
            config: PlayerEngineConfig,
            currentProbe: DirectAudioProbeResult,
            currentBluetoothActive: Boolean,
        ): Boolean {
            val wantsPassthrough = config.audioOutputMode != AudioOutputMode.SOFTWARE_PCM &&
                !config.stereoDownmix &&
                !MpvOptionsBuilder.requiresLocalPcmForDsp(config.broadcastLoudnessMode, config.clampedAudioGainPercent) &&
                (config.plexAudioPassthroughCodecs.isNotEmpty() || config.forceTrueHdPassthrough)
            return wantsPassthrough || currentBluetoothActive || currentProbe.bluetoothAudioActive
        }

        internal fun canApplyAudioRoutingReprobe(
            slotHolderMatches: Boolean,
            prepGenMatches: Boolean,
            isDisposedOrDestroying: Boolean,
            stoppingIntentionally: Boolean,
            hasMediaItem: Boolean,
            desiredPlayWhenReady: Boolean,
        ): Boolean = !isDisposedOrDestroying &&
            slotHolderMatches &&
            prepGenMatches &&
            !stoppingIntentionally &&
            hasMediaItem &&
            desiredPlayWhenReady

        internal fun launchAudioRoutingReprobe(
            scope: CoroutineScope,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
            mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
            probe: suspend () -> DirectAudioProbeResult,
            canApply: () -> Boolean,
            onApply: (DirectAudioProbeResult) -> Unit,
        ): Job = scope.launch(ioDispatcher) {
            val freshProbe = probe()
            withContext(mainDispatcher) {
                if (!canApply()) return@withContext
                onApply(freshProbe)
            }
        }

        internal fun computeLiveMpvConfigDelta(
            prev: PlayerEngineConfig,
            next: PlayerEngineConfig,
        ): LiveMpvConfigDelta {
            val prevDspPcm = MpvOptionsBuilder.requiresLocalPcmForDsp(prev.broadcastLoudnessMode, prev.clampedAudioGainPercent)
            val nextDspPcm = MpvOptionsBuilder.requiresLocalPcmForDsp(next.broadcastLoudnessMode, next.clampedAudioGainPercent)
            return LiveMpvConfigDelta(
                videoDecoderChanged = prev.videoDecoderMode != next.videoDecoderMode,
                doviModeChanged = prev.doviProfile7Mode != next.doviProfile7Mode,
                audioRoutingChanged = prev.audioOutputMode != next.audioOutputMode ||
                    prev.stereoDownmix != next.stereoDownmix ||
                    prev.plexAudioPassthroughCodecs != next.plexAudioPassthroughCodecs ||
                    prev.forceTrueHdPassthrough != next.forceTrueHdPassthrough ||
                    prevDspPcm != nextDspPcm,
            )
        }

        fun buildRuntimeMpvOptions(
            request: ResolvedPlaybackRequest,
            config: SlotPlaybackConfig,
            audioAttemptStage: AudioPassthroughStage = AudioPassthroughStage.IEC_CARRIER_8CH_192K,
            caBundlePath: String? = null,
            bluetoothAudioActive: Boolean = false,
            memoryTier: DeviceMemoryTier = DeviceMemoryTier.STANDARD,
            useGpuNext: Boolean = false,
            hwdecCodecs: String = buildHwdecCodecs(isMediaTekDevice = isMediaTekSoc()),
            deinterlaceActive: Boolean = false,
            pictureControls: PictureAdjustments = PictureAdjustments.DEFAULT,
            loudnessMode: BroadcastLoudnessMode = config.loudnessMode,
            enableOpenSlesFallback: Boolean = true,
        ): LinkedHashMap<String, String> = MpvOptionsBuilder.buildRuntimeMpvOptions(
            request = request,
            config = config,
            audioAttemptStage = audioAttemptStage,
            caBundlePath = caBundlePath,
            bluetoothAudioActive = bluetoothAudioActive,
            memoryTier = memoryTier,
            useGpuNext = useGpuNext,
            hwdecCodecs = hwdecCodecs,
            deinterlaceActive = deinterlaceActive,
            pictureControls = pictureControls,
            loudnessMode = loudnessMode,
            enableOpenSlesFallback = enableOpenSlesFallback,
        )
    }
}
