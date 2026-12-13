package com.dialbird.app.player

import com.dialbird.app.data.config.runSuspendCatching
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.dialbird.app.R
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.DoviProfile7Mode
import com.dialbird.app.data.config.PlexAudioPassthroughCodec
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.ingest.CredentialTransportException
import com.dialbird.app.data.ingest.SyncRequests
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotErrorEvent
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.recording.PlexSmbUri
import com.dialbird.app.recording.SmbLoopbackHttpProxy
import com.dialbird.app.recording.StreamCapacity
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import dev.jdtech.mpv.MPVLib
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * LGPL-2.1+ `libmpv 0.41.0` + FFmpeg `9.0.1` + `libplacebo` + `libass` secondary / compatibility
 * [PlaybackEngine] for Android (phones, tablets, and 32-bit/64-bit Google TV).
 *
 * Features:
 * - Zero GPL components (pure LGPL `libmpv-lgpl` AAR).
 * - Native `libass` & PGS subtitle rendering with `sub-font-provider=none` (avoids Android 14 SELinux
 *   Fontconfig `link()` scan stall) and `osd-level=0` (Dialbird renders its own Compose OSD).
 * - Plex-validated stability guards (`audio-fallback-to-null=yes`, `ad-lavc-downmix=no`,
 *   `demuxer-mkv-probe-start-time=no`, `af-defaults=lavrresample:o=[surround_mix_level=1]`).
 * - 3-stage TCL eARC `ao_audiotrack` passthrough progression (`IEC_CARRIER_8CH_192K` ->
 *   `RAW_DIRECT_FORMAT` -> `LPCM_7_1_FALLBACK`) with corrected `audio-spdif` ordering
 *   (omitting `dts` whenever `dts-hd` is enabled so receivers never lock to lossy DTS core).
 * - DNS-rebinding-safe `*.plex.direct` IP literal rewriting paired with FFmpeg `verifyhost`.
 * - Off-main-thread native `stop` / `destroy` teardown to guarantee zero Main-thread ANRs.
 */
@OptIn(UnstableApi::class)
class AndroidMpvPlaybackEngine @JvmOverloads constructor(
    context: Context,
    smbLoopbackResolverOverride: (suspend (ResolvedPlaybackRequest) -> String?)? = null,
    smbLoopbackRevokerOverride: ((String?) -> Unit)? = null,
) : PlaybackEngine {

    enum class AudioPassthroughStage(val statsLabel: String) {
        IEC_CARRIER_8CH_192K("IEC61937"),
        RAW_DIRECT_FORMAT("Raw Bitstream"),
        LPCM_7_1_FALLBACK("FFmpeg 7.1 LPCM"),
        ;

        fun nextFallback(): AudioPassthroughStage? = when (this) {
            IEC_CARRIER_8CH_192K -> RAW_DIRECT_FORMAT
            RAW_DIRECT_FORMAT -> LPCM_7_1_FALLBACK
            LPCM_7_1_FALLBACK -> null
        }
    }

    /** Live video picture controls applied directly to libmpv properties. */
    data class PictureControls(
        val contrast: Int = 0,
        val brightness: Int = 0,
        val saturation: Int = 0,
        val gamma: Int = 0,
        val sharpen: Float = 0f,
    ) {
        fun clamped(): PictureControls = copy(
            contrast = contrast.coerceIn(-100, 100),
            brightness = brightness.coerceIn(-100, 100),
            saturation = saturation.coerceIn(-100, 100),
            gamma = gamma.coerceIn(-100, 100),
            sharpen = if (sharpen.isFinite()) sharpen.coerceIn(0f, 2f) else 0f,
        )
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

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val caBundleExporter = AndroidCaBundleExporter(
        outputFile = File(File(appContext.noBackupFilesDir ?: appContext.filesDir, "mpv"), "cacerts.pem"),
    )
    private val stateLock = Any()
    private val lifecycleCoordinator = SlotLifecycleCoordinator()
    private val listeners = CopyOnWriteArrayList<PlaybackEngineListener>()
    private val handles = LinkedHashMap<Int, AndroidMpvSlotHandle>()
    private val slotHolders = LinkedHashMap<Int, MpvSlotHolder>()
    private val attachedSurfaces = LinkedHashMap<Int, SurfaceView>()
    private val surfaceCallbacks = LinkedHashMap<Int, SurfaceHolder.Callback>()
    private val nextPrepGen = AtomicLong(1L)
    private val engineRef = WeakReference(this)

    @Volatile
    private var smbLoopbackResolver: (suspend (ResolvedPlaybackRequest) -> String?)? = smbLoopbackResolverOverride

    @Volatile
    private var smbLoopbackRevoker: ((String?) -> Unit)? = smbLoopbackRevokerOverride

    private val smbLoopbackProxyLock = Any()

    @Volatile
    private var smbLoopbackProxyInstance: SmbLoopbackHttpProxy? = null

    internal fun configureSmbLoopback(
        resolver: (suspend (ResolvedPlaybackRequest) -> String?)?,
        revoker: ((String?) -> Unit)?,
    ) {
        if (resolver != null) smbLoopbackResolver = resolver
        if (revoker != null) smbLoopbackRevoker = revoker
    }

    private fun getOrCreateSmbLoopbackProxy(): SmbLoopbackHttpProxy {
        smbLoopbackProxyInstance?.let { return it }
        return synchronized(smbLoopbackProxyLock) {
            smbLoopbackProxyInstance ?: SmbLoopbackHttpProxy().also { smbLoopbackProxyInstance = it }
        }
    }

    private suspend fun resolveSmbLoopbackUrlOffMain(request: ResolvedPlaybackRequest): String? {
        val customResolver = smbLoopbackResolver
        if (customResolver != null) {
            return runSuspendCatching { customResolver(request) }.getOrNull()
        }
        return getOrCreateSmbLoopbackProxy().registerAnySmbUriOffMain(
            smbUri = request.url,
            plexConfigProvider = { runCatching { CredentialStore.getInstance(appContext).getPlexConfig() }.getOrNull() },
            fallbackSmbDvrConfigProvider = { runCatching { CredentialStore.getInstance(appContext).getSmbDvrConfig() }.getOrNull() },
        )
    }

    private fun revokeSmbLoopbackRoute(proxyUrl: String?) {
        if (proxyUrl.isNullOrBlank()) return
        val customRevoker = smbLoopbackRevoker
        if (customRevoker != null) {
            runCatching { customRevoker(proxyUrl) }
        } else {
            runCatching { smbLoopbackProxyInstance?.revokeUrl(proxyUrl) }
        }
    }

    @Volatile
    private var globalCaptionOffsetMs: Long = 0L

    @Volatile
    private var globalLoudnessMode: BroadcastLoudnessMode = BroadcastLoudnessMode.OFF

    @Volatile
    private var globalPictureControls: PictureControls = PictureControls()

    @Volatile
    private var backgroundAudioOnly: Boolean = false

    private val audioFocusTracker = MpvAudioFocusTracker()

    private val audioDuckFactor: Float
        get() = audioFocusTracker.audioDuckFactor

    private val hasAudioFocus: Boolean
        get() = audioFocusTracker.hasAudioFocus

    private val audioFocusRegistered: Boolean
        get() = audioFocusTracker.audioFocusRegistered

    private var activeAudioFocusRequest: AudioFocusRequest? = null

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        runOnMain {
            handleAudioFocusChange(focusChange)
        }
    }

    private val _slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
    override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots.asStateFlow()

    init {
        registerEngineInstance(engineRef)
        scope.launch(Dispatchers.IO) {
            sweepOrphanTimeshiftDirs(appContext.cacheDir)
        }
    }

    private class MpvSlotHolder(
        val slotId: Int,
        val prepGen: Long,
        val openToken: SlotLifecycleCoordinator.OpenToken,
        val requiresLease: Boolean,
        val mpv: MPVLib,
        val nativeExecutor: MpvSerialExecutor,
        var channelId: String = "",
        var streamUrl: String = "",
        var isLive: Boolean = true,
        var isMultiView: Boolean = false,
        var playWhenReady: Boolean = true,
        var status: SlotPlaybackStatus = SlotPlaybackStatus.IDLE,
        var isPlaying: Boolean = false,
        var isBuffering: Boolean = false,
        var isSeekable: Boolean = false,
        var firstFrameRendered: Boolean = false,
        var audioOnly: Boolean = false,
        var radioConfirmed: Boolean = false,
        val radioProgress: RadioProgress = RadioProgress(),
        var audioOutput: AudioOutput? = null,
        var playbackRestarted: Boolean = false,
        var outputEpoch: Long = 0L,
        val videoOutputGuard: VideoOutputGuard = VideoOutputGuard(timingProbe = true),
        var hasMediaItem: Boolean = false,
        var videoWidth: Int = 0,
        var videoHeight: Int = 0,
        var videoFps: Int = 0,
        var videoFpsFloat: Float = 0f,
        var displayAspectRatio: Float = 16f / 9f,
        var hdrFormat: String = "SDR",
        var dolbyVisionProfile: Int = 0,
        var hdr10PlusPresent: Boolean = false,
        var audioObjectFormat: String = "",
        var isImaxEnhanced: Boolean = false,
        var rebufferCount: Int = 0,
        var errorCode: PlaybackErrorCode = PlaybackErrorCode.NONE,
        var errorMessage: String? = null,
        var audioGainPercent: Int = PlaybackConstants.MIN_AUDIO_GAIN_PERCENT,
        var loudnessMode: BroadcastLoudnessMode = BroadcastLoudnessMode.OFF,
        var pictureControls: PictureControls = PictureControls(),
        var deinterlaceOverride: Boolean? = null,
        var streamInterlaced: Boolean = false,
        var volumeFactor: Float = 1f,
        var playbackSpeed: Float = 1f,
        var audioDelayMs: Long = 0L,
        var captionOffsetMs: Long = 0L,
        var pendingSeekMs: Long = PlaybackConstants.TIME_UNSET,
        var aspectMode: VideoAspectMode = VideoAspectMode.FIT,
        var decoderMode: VideoDecoderMode = VideoDecoderMode.HARDWARE,
        var activeVo: String = "gpu",
        var voFallbackAttempted: Boolean = false,
        var engineConfig: PlayerEngineConfig = PlayerEngineConfig(),
        var validatedExternalSubtitles: List<com.dialbird.app.player.api.ExternalSubtitleConfig> = emptyList(),
        var activeSmbProxyUrl: String? = null,
        var audioStage: AudioPassthroughStage = AudioPassthroughStage.IEC_CARRIER_8CH_192K,
        var bluetoothAudioActive: Boolean = false,
        var memoryTier: DeviceMemoryTier = DeviceMemoryTier.STANDARD,
        var timeshiftDir: File? = null,
        var enableMediaSession: Boolean = false,
        var mediaSession: MediaSession? = null,
        var sessionPlayer: MpvSessionPlayer? = null,
        var lastAppliedSurfaceFrameRate: Float = 0f,
        var openJob: Job? = null,
        var externalSubtitlesApplied: Boolean = false,
        var swFallbackJob: Job? = null,
        var telemetryJob: Job? = null,
        var swFallbackAttempted: Boolean = false,
        val smoothnessDetector: MpvSmoothnessDetector = MpvSmoothnessDetector(),
        @Volatile var stoppingIntentionally: Boolean = false,
        @Volatile var released: Boolean = false,
        var attachedSurfaceView: SurfaceView? = null,
        var surfaceAttachedToMpv: Boolean = false,
        @Volatile var nativeSurfaceAttached: Boolean = false,
        var eventObserver: MPVLib.EventObserver? = null,
        var logObserver: MPVLib.LogObserver? = null,
        var audioTracks: List<MediaTrackOption> = emptyList(),
        var subtitleTracks: List<MediaTrackOption> = emptyList(),
        @Volatile var lastKnownPositionMs: Long = 0L,
        @Volatile var lastKnownDurationMs: Long = 0L,
        @Volatile var lastKnownBufferSec: Double = 0.0,
        @Volatile var lastObservedVfFps: Double = 0.0,
        @Volatile var lastObservedHttpStatus: Int? = null,
        @Volatile var lastObservedTlsError: String? = null,
        @Volatile var eofReached: Boolean = false,
        @Volatile var cachedVideoCodec: String = "",
        @Volatile var cachedVideoBitrateKbps: Int = 0,
        @Volatile var cachedAudioCodec: String = "",
        @Volatile var cachedAudioCodecFull: String = "",
        @Volatile var cachedAudioChannels: Int = 0,
        @Volatile var cachedAudioSampleRateHz: Int = 0,
        @Volatile var cachedDroppedFrames: Int = 0,
        @Volatile var cachedFrameDropCount: Int = 0,
        @Volatile var cachedDecoderFrameDropCount: Int = 0,
        @Volatile var cachedHwdecCurrent: String = "",
        @Volatile var cachedMediaTitle: String = "",
        val aoFallbackLock: Any = Any(),
        val aoReloadAttempts: AtomicInteger = AtomicInteger(0),
    ) {
        fun isDisposedOrDestroying(): Boolean = released || nativeExecutor.isDisposedOrDestroying

        fun interruptOutputObservation() {
            audioOutput = null
            radioProgress.sample(prepGen, "", false, null)
            outputEpoch++
            videoOutputGuard.suspendObservation()
        }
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
        abandonAudioFocusIfIdle()
        listeners.clear()
        val proxyToClose = synchronized(smbLoopbackProxyLock) {
            smbLoopbackProxyInstance.also { smbLoopbackProxyInstance = null }
        }
        scope.cancel()
        cleanupScope.launch {
            pendingHolders.forEach { it.nativeExecutor.awaitDestroy(timeoutMs = 2_000L) }
            runCatching { proxyToClose?.close() }
            sweepOrphanTimeshiftDirs(appContext.cacheDir)
        }
    }

    fun activeAudioPathLabel(slotId: Int): String = synchronized(stateLock) {
        slotHolders[slotId]?.takeIf { !it.released && it.isPlaying }?.audioOutput?.label ?: "—"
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
        slotHolders[slotId]?.let { !it.released } == true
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
                applyEffectiveVolume(holder)
            }
            updateAudioFocusForActiveHolders()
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
                holder.loudnessMode = mode
                applyAudioFiltersAndVolume(holder)
            }
        }
    }

    fun setPictureControls(slotId: Int, controls: PictureControls) {
        val clamped = controls.clamped()
        globalPictureControls = clamped
        runOnMain {
            val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return@runOnMain
            if (holder.isDisposedOrDestroying()) return@runOnMain
            holder.pictureControls = clamped
            applyPictureControlsNativeAsync(holder)
        }
    }

    fun getPictureControls(slotId: Int): PictureControls = synchronized(stateLock) {
        slotHolders[slotId]?.takeUnless { it.released }?.pictureControls ?: globalPictureControls
    }

    fun setDeinterlaceEnabled(slotId: Int, enabled: Boolean?) {
        runOnMain {
            val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return@runOnMain
            if (holder.isDisposedOrDestroying()) return@runOnMain
            holder.deinterlaceOverride = enabled
            applyVideoFiltersNativeAsync(holder)
        }
    }

    override fun applyLiveSettings(slotId: Int, config: PlayerEngineConfig, aspectMode: VideoAspectMode) {
        runOnMain {
            val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return@runOnMain
            if (holder.isDisposedOrDestroying()) return@runOnMain
            val normalized = config.normalized()
            holder.engineConfig = normalized
            holder.aspectMode = aspectMode
            holder.audioGainPercent = normalized.clampedAudioGainPercent
            holder.loudnessMode = normalized.broadcastLoudnessMode
            globalLoudnessMode = normalized.broadcastLoudnessMode
            val delayMs = normalized.audioSyncOffsetMs.coerceIn(-1000, 1000).toLong()
            holder.audioDelayMs = delayMs
            applyAudioFiltersAndVolume(holder)
            applyAspectMode(holder)
            applyPictureControlsNativeAsync(holder)
            applyVideoFiltersNativeAsync(holder)
            holder.nativeExecutor.submit {
                holder.mpv.setPropertyDouble("audio-delay", delayMs / 1000.0)
            }
            maybeApplySeamlessSurfaceFrameRate(holder)
            publishSlotState(holder)
        }
    }

    fun setAspectMode(slotId: Int, aspectMode: VideoAspectMode) {
        runOnMain {
            val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return@runOnMain
            if (holder.released) return@runOnMain
            holder.aspectMode = aspectMode
            applyAspectMode(holder)
        }
    }

    fun attachSurfaceView(slotId: Int, surfaceView: SurfaceView) {
        runOnMain {
            val previousSurface = synchronized(stateLock) {
                val prev = attachedSurfaces[slotId]
                attachedSurfaces[slotId] = surfaceView
                prev
            }
            if (previousSurface != null && previousSurface !== surfaceView) {
                removeSurfaceCallback(slotId, previousSurface)
            }
            installSurfaceCallback(slotId, surfaceView)
            val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return@runOnMain
            if (!holder.released) {
                attachSurfaceToHolder(holder, surfaceView)
            }
        }
    }

    fun detachSurfaceView(slotId: Int, surfaceView: SurfaceView? = null) {
        runOnMain {
            val removedSurface = synchronized(stateLock) {
                val current = attachedSurfaces[slotId]
                if (surfaceView == null || current === surfaceView) {
                    attachedSurfaces.remove(slotId)
                } else {
                    null
                }
            } ?: return@runOnMain
            removeSurfaceCallback(slotId, removedSurface)
            val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return@runOnMain
            if (!holder.released && (surfaceView == null || holder.attachedSurfaceView === surfaceView)) {
                detachSurfaceFromHolder(holder)
            }
        }
    }

    override fun releaseSlot(slotId: Int) {
        val token: Long
        val holder: MpvSlotHolder?
        synchronized(stateLock) {
            handles.remove(slotId)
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
                disposeHolder(holder)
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
        val holders: List<MpvSlotHolder>
        val surfacePairs: List<Pair<Int, SurfaceView>>
        synchronized(stateLock) {
            handles.clear()
            holders = slotHolders.values.toList()
            slotHolders.clear()
            surfacePairs = attachedSurfaces.entries.map { it.key to it.value }
            attachedSurfaces.clear()
            token = lifecycleCoordinator.beginReleaseAll()
        }
        holders.forEach { it.openJob?.cancel() }
        val clearAllSync = synchronized(stateLock) {
            lifecycleCoordinator.shouldExecuteReleaseAll(token)
        }
        if (clearAllSync) {
            _slots.value = emptyMap()
        } else {
            val staleIds = synchronized(stateLock) {
                lifecycleCoordinator.staleSlotsAfterReleaseAll(_slots.value.keys, token)
            }
            if (staleIds.isNotEmpty()) {
                _slots.update { it - staleIds.toSet() }
            }
        }
        runOnMain {
            surfacePairs.forEach { (id, sv) -> removeSurfaceCallback(id, sv) }
            holders.forEach { disposeHolder(it) }
            val clearAll = synchronized(stateLock) {
                lifecycleCoordinator.shouldExecuteReleaseAll(token)
            }
            if (clearAll) {
                _slots.value = emptyMap()
            } else {
                val staleIds = synchronized(stateLock) {
                    lifecycleCoordinator.staleSlotsAfterReleaseAll(_slots.value.keys, token)
                }
                if (staleIds.isNotEmpty()) {
                    _slots.update { it - staleIds.toSet() }
                }
            }
            listeners.forEach { it.onPoolChanged() }
            listeners.forEach { it.onPlaybackActivityChanged() }
        }
    }

    private fun installSurfaceCallback(slotId: Int, surfaceView: SurfaceView) {
        val existingForSlot = synchronized(stateLock) { surfaceCallbacks[slotId] }
        if (existingForSlot != null) {
            runCatching { surfaceView.holder.removeCallback(existingForSlot) }
        }
        val callback = object : SurfaceHolder.Callback {
            override fun surfaceCreated(surfaceHolder: SurfaceHolder) {
                val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return
                if (holder.isDisposedOrDestroying()) return
                val surface = surfaceHolder.surface ?: return
                if (!surface.isValid) return
                holder.attachedSurfaceView = surfaceView
                holder.surfaceAttachedToMpv = true
                val w = surfaceView.width
                val h = surfaceView.height
                val audioOnly = backgroundAudioOnly
                val targetVo = holder.activeVo
                holder.nativeExecutor.submit {
                    if (!surface.isValid) return@submit
                    holder.mpv.attachSurface(surface)
                    holder.nativeSurfaceAttached = true
                    if (w > 0 && h > 0) {
                        holder.mpv.setOptionString("android-surface-size", "${w}x${h}")
                    }
                    if (!audioOnly) {
                        holder.mpv.setPropertyString("vo", targetVo)
                    }
                }
                maybeApplySeamlessSurfaceFrameRate(holder)
            }

            override fun surfaceChanged(surfaceHolder: SurfaceHolder, format: Int, width: Int, height: Int) {
                val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return
                val surface = surfaceHolder.surface
                if (holder.isDisposedOrDestroying() || width <= 0 || height <= 0 || surface == null || !surface.isValid) return
                val audioOnly = backgroundAudioOnly
                val targetVo = holder.activeVo
                holder.surfaceAttachedToMpv = true
                holder.nativeExecutor.submit {
                    if (!holder.nativeSurfaceAttached && surface.isValid) {
                        holder.mpv.attachSurface(surface)
                        holder.nativeSurfaceAttached = true
                        if (!audioOnly) {
                            holder.mpv.setPropertyString("vo", targetVo)
                        }
                    }
                    if (holder.nativeSurfaceAttached) {
                        holder.mpv.setOptionString("android-surface-size", "${width}x${height}")
                    }
                }
            }

            override fun surfaceDestroyed(surfaceHolder: SurfaceHolder) {
                val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return
                if (holder.isDisposedOrDestroying()) return
                if (holder.attachedSurfaceView === surfaceView) {
                    detachSurfaceFromHolder(holder, awaitDetach = true)
                }
            }
        }
        synchronized(stateLock) {
            surfaceCallbacks[slotId] = callback
        }
        surfaceView.holder.addCallback(callback)
    }

    private fun removeSurfaceCallback(slotId: Int, surfaceView: SurfaceView) {
        val existing = synchronized(stateLock) { surfaceCallbacks.remove(slotId) }
        if (existing != null) {
            runCatching { surfaceView.holder.removeCallback(existing) }
        }
    }

    private fun attachSurfaceToHolder(holder: MpvSlotHolder, surfaceView: SurfaceView) {
        if (holder.isDisposedOrDestroying()) return
        val surface = surfaceView.holder?.surface
        val w = surfaceView.width
        val h = surfaceView.height
        if (holder.attachedSurfaceView === surfaceView && holder.surfaceAttachedToMpv) {
            if (w > 0 && h > 0) {
                holder.nativeExecutor.submit {
                    holder.mpv.setOptionString("android-surface-size", "${w}x${h}")
                }
            }
            maybeApplySeamlessSurfaceFrameRate(holder)
            return
        }
        if (holder.surfaceAttachedToMpv && holder.attachedSurfaceView !== surfaceView) {
            detachSurfaceFromHolder(holder, awaitDetach = false)
        }
        holder.attachedSurfaceView = surfaceView
        if (surface != null && surface.isValid) {
            holder.surfaceAttachedToMpv = true
            val audioOnly = backgroundAudioOnly
            val targetVo = holder.activeVo
            holder.nativeExecutor.submit {
                if (!surface.isValid) return@submit
                holder.mpv.attachSurface(surface)
                holder.nativeSurfaceAttached = true
                if (w > 0 && h > 0) {
                    holder.mpv.setOptionString("android-surface-size", "${w}x${h}")
                }
                if (!audioOnly) {
                    holder.mpv.setPropertyString("vo", targetVo)
                }
            }
            maybeApplySeamlessSurfaceFrameRate(holder)
        }
    }

    private fun detachSurfaceFromHolder(holder: MpvSlotHolder, awaitDetach: Boolean = false) {
        holder.interruptOutputObservation()
        val prevView = holder.attachedSurfaceView
        if (prevView != null && holder.lastAppliedSurfaceFrameRate > 0f) {
            resetSurfaceFrameRate(prevView.holder?.surface)
            holder.lastAppliedSurfaceFrameRate = 0f
        }
        val wasAttached = holder.surfaceAttachedToMpv
        holder.surfaceAttachedToMpv = false
        holder.attachedSurfaceView = null
        if (!wasAttached || holder.isDisposedOrDestroying()) return
        val detachBlock: () -> Unit = {
            if (holder.nativeSurfaceAttached) {
                runCatching { holder.mpv.setPropertyString("vo", "null") }
                runCatching { holder.mpv.detachSurface() }
                holder.nativeSurfaceAttached = false
            }
        }
        if (awaitDetach) {
            holder.nativeExecutor.submitAndAwaitQuietly(block = detachBlock)
        } else {
            holder.nativeExecutor.submit(detachBlock)
        }
    }

    private fun disposeHolder(holder: MpvSlotHolder) {
        if (holder.released) return
        holder.released = true
        holder.stoppingIntentionally = true
        holder.openJob?.cancel()
        holder.openJob = null
        holder.swFallbackJob?.cancel()
        holder.swFallbackJob = null
        holder.telemetryJob?.cancel()
        holder.telemetryJob = null
        StreamCapacity.device.release(holder)
        holder.activeSmbProxyUrl?.let { proxyUrl ->
            holder.activeSmbProxyUrl = null
            revokeSmbLoopbackRoute(proxyUrl)
        }
        releaseHolderMediaSession(holder)
        holder.attachedSurfaceView?.let { sv ->
            if (holder.lastAppliedSurfaceFrameRate > 0f) {
                resetSurfaceFrameRate(sv.holder?.surface)
                holder.lastAppliedSurfaceFrameRate = 0f
            }
        }
        val eventObs = holder.eventObserver
        holder.eventObserver = null
        val logObs = holder.logObserver
        holder.logObserver = null
        holder.surfaceAttachedToMpv = false
        holder.attachedSurfaceView = null
        val mpvToDestroy = holder.mpv
        val timeshiftDir = holder.timeshiftDir
        holder.timeshiftDir = null
        timeshiftDir?.let { unregisterActiveTimeshiftDir(it) }
        // All native observer removal, stop, surface detach, and destroy run serialized on the
        // holder's dedicated single-thread executor AFTER draining pending tasks, gated atomically.
        holder.nativeExecutor.dispose(
            quiesce = {
                eventObs?.let { obs -> runCatching { mpvToDestroy.removeObserver(obs) } }
                logObs?.let { obs -> runCatching { mpvToDestroy.removeLogObserver(obs) } }
                runCatching { mpvToDestroy.command(arrayOf("stop")) }
                if (holder.nativeSurfaceAttached) {
                    runCatching { mpvToDestroy.setPropertyString("vo", "null") }
                    runCatching { mpvToDestroy.detachSurface() }
                    holder.nativeSurfaceAttached = false
                }
            },
            destroy = {
                runCatching { mpvToDestroy.destroy() }
                if (timeshiftDir != null) {
                    runCatching { timeshiftDir.deleteRecursively() }
                }
            },
        )
        audioFocusTracker.clearTransientPause(holder.slotId)
        updateAudioFocusForActiveHolders()
    }

    private fun isPcmAudioFilterEligible(
        holder: MpvSlotHolder,
        audioStage: AudioPassthroughStage = synchronized(holder.aoFallbackLock) { holder.audioStage },
    ): Boolean {
        if (holder.bluetoothAudioActive ||
            audioStage == AudioPassthroughStage.LPCM_7_1_FALLBACK ||
            holder.engineConfig.audioOutputMode == AudioOutputMode.SOFTWARE_PCM ||
            holder.engineConfig.stereoDownmix
        ) {
            return true
        }
        val spdif = buildAudioSpdifString(
            codecs = holder.engineConfig.plexAudioPassthroughCodecs,
            forceTrueHd = holder.engineConfig.forceTrueHdPassthrough,
            bluetoothAudioActive = holder.bluetoothAudioActive,
        )
        return spdif.isEmpty()
    }

    private fun resolveAudioFiltersAndVolume(
        holder: MpvSlotHolder,
        audioStage: AudioPassthroughStage = synchronized(holder.aoFallbackLock) { holder.audioStage },
    ): Pair<String, Int> {
        val clampedGain = PlaybackConstants.clampAudioGainPercent(holder.audioGainPercent)
        val pcmEligible = isPcmAudioFilterEligible(holder, audioStage)
        val afChain = if (pcmEligible) {
            buildMpvAudioFilterChain(holder.loudnessMode, clampedGain)
        } else {
            ""
        }
        val useLavfiGain = afChain.isNotEmpty() && clampedGain > PlaybackConstants.MIN_AUDIO_GAIN_PERCENT
        val volumeBase = if (useLavfiGain) 100f else clampedGain.toFloat()
        val effectiveVol = (holder.volumeFactor.coerceIn(0f, 1f) * audioDuckFactor.coerceIn(0f, 1f) * volumeBase)
            .roundToInt()
            .coerceIn(0, 200)
        return afChain to effectiveVol
    }

    private fun applyAudioFiltersAndVolume(holder: MpvSlotHolder) {
        if (holder.isDisposedOrDestroying()) return
        val (afChain, effectiveVol) = resolveAudioFiltersAndVolume(holder)
        holder.nativeExecutor.submit {
            runCatching { holder.mpv.setPropertyString("af", afChain) }
            runCatching { holder.mpv.setPropertyInt("volume", effectiveVol) }
        }
    }

    private fun applyEffectiveVolume(holder: MpvSlotHolder) {
        applyAudioFiltersAndVolume(holder)
    }

    private fun applyPictureControlsNativeAsync(holder: MpvSlotHolder) {
        if (holder.isDisposedOrDestroying()) return
        val c = holder.pictureControls.clamped()
        holder.nativeExecutor.submit {
            runCatching { holder.mpv.setPropertyInt("contrast", c.contrast) }
            runCatching { holder.mpv.setPropertyInt("brightness", c.brightness) }
            runCatching { holder.mpv.setPropertyInt("saturation", c.saturation) }
            runCatching { holder.mpv.setPropertyInt("gamma", c.gamma) }
            runCatching { holder.mpv.setPropertyDouble("sharpen", c.sharpen.toDouble()) }
        }
    }

    private fun applyVideoFiltersNativeAsync(holder: MpvSlotHolder) {
        if (holder.isDisposedOrDestroying()) return
        val deinterlaceActive = holder.deinterlaceOverride ?: holder.streamInterlaced
        val vf = buildVideoFilterString(deinterlaceActive)
        holder.nativeExecutor.submit {
            runCatching { holder.mpv.setPropertyString("vf", vf) }
        }
    }

    private fun applyAspectMode(holder: MpvSlotHolder) {
        if (holder.isDisposedOrDestroying()) return
        val mode = holder.aspectMode
        holder.nativeExecutor.submit {
            applyAspectModeNative(holder.mpv, mode)
        }
    }

    private fun applyAspectModeNative(mpv: MPVLib, mode: VideoAspectMode) {
        runCatching {
            when (mode) {
                VideoAspectMode.RATIO_16_9 -> {
                    mpv.setPropertyDouble("panscan", 0.0)
                    mpv.setPropertyString("video-aspect-override", "16:9")
                }
                VideoAspectMode.RATIO_4_3 -> {
                    mpv.setPropertyDouble("panscan", 0.0)
                    mpv.setPropertyString("video-aspect-override", "4:3")
                }
                VideoAspectMode.FILL -> {
                    mpv.setPropertyString("video-aspect-override", "-1")
                    mpv.setPropertyDouble("panscan", 1.0)
                }
                VideoAspectMode.FIT -> {
                    mpv.setPropertyString("video-aspect-override", "-1")
                    mpv.setPropertyDouble("panscan", 0.0)
                }
            }
        }
    }

    private fun triggerAudioStageFallback(holder: MpvSlotHolder) {
        val nextStage = synchronized(holder.aoFallbackLock) {
            if (holder.isDisposedOrDestroying() || holder.aoReloadAttempts.get() >= 2) return
            val next = if (holder.bluetoothAudioActive) {
                if (holder.audioStage == AudioPassthroughStage.LPCM_7_1_FALLBACK) return
                AudioPassthroughStage.LPCM_7_1_FALLBACK
            } else {
                holder.audioStage.nextFallback() ?: return
            }
            holder.aoReloadAttempts.incrementAndGet()
            holder.audioStage = next
            next
        }
        val engineConfig = holder.engineConfig
        val btActive = holder.bluetoothAudioActive
        val (afChain, effectiveVol) = resolveAudioFiltersAndVolume(holder, nextStage)
        holder.nativeExecutor.submit {
            val spdif = buildAudioSpdifString(
                codecs = engineConfig.plexAudioPassthroughCodecs,
                forceTrueHd = engineConfig.forceTrueHdPassthrough,
                bluetoothAudioActive = btActive,
            )
            runCatching {
                when (nextStage) {
                    AudioPassthroughStage.IEC_CARRIER_8CH_192K -> {
                        holder.mpv.setPropertyString("audio-spdif", spdif)
                        holder.mpv.setPropertyString("audio-channels", "7.1,5.1,stereo")
                        holder.mpv.setPropertyInt("audio-samplerate", 192_000)
                    }
                    AudioPassthroughStage.RAW_DIRECT_FORMAT -> {
                        holder.mpv.setPropertyString("audio-spdif", spdif)
                        holder.mpv.setPropertyString("audio-channels", "7.1,5.1,stereo")
                        holder.mpv.setPropertyInt("audio-samplerate", 0)
                    }
                    AudioPassthroughStage.LPCM_7_1_FALLBACK -> {
                        holder.mpv.setPropertyString("audio-spdif", "")
                        holder.mpv.setPropertyInt("audio-samplerate", 0)
                        holder.mpv.setPropertyString(
                            "audio-channels",
                            if (engineConfig.stereoDownmix || btActive) "stereo" else "7.1,5.1,stereo",
                        )
                        holder.mpv.setPropertyString("audio-format", "s24")
                    }
                }
                holder.mpv.setPropertyString("af", afChain)
                holder.mpv.setPropertyInt("volume", effectiveVol)
                holder.mpv.command(arrayOf("ao-reload"))
            }
        }
    }

    private data class VideoMetricsSnapshot(
        val width: Int,
        val height: Int,
        val snappedFps: Float,
        val aspect: Float,
        val hdrFormat: String,
        val dolbyVisionProfile: Int,
        val hdr10PlusPresent: Boolean,
        val interlaced: Boolean,
    )

    private fun readVideoMetricsNative(mpv: MPVLib): VideoMetricsSnapshot? {
        val w = runCatching { mpv.getPropertyInt("video-params/w") }.getOrNull()
            ?: runCatching { mpv.getPropertyInt("width") }.getOrNull()
            ?: 0
        val h = runCatching { mpv.getPropertyInt("video-params/h") }.getOrNull()
            ?: runCatching { mpv.getPropertyInt("height") }.getOrNull()
            ?: 0
        if (w <= 0 || h <= 0) return null
        val rawFps = (runCatching { mpv.getPropertyDouble("estimated-vf-fps") }.getOrNull()
            ?: runCatching { mpv.getPropertyDouble("container-fps") }.getOrNull()
            ?: 0.0).toFloat()
        val snappedFps = IptvPlayerPool.snapStandardRefreshRate(rawFps).takeIf { it > 0f } ?: rawFps
        val aspect = runCatching { mpv.getPropertyDouble("video-params/aspect") }.getOrNull()?.toFloat()
            ?.takeIf { it in 0.4f..3.2f }
            ?: (w.toFloat() / h.toFloat()).coerceIn(0.4f, 3.2f)
        val colormatrix = runCatching { mpv.getPropertyString("video-params/colormatrix") }.getOrNull().orEmpty()
        val primaries = runCatching { mpv.getPropertyString("video-params/primaries") }.getOrNull().orEmpty()
        val gamma = runCatching { mpv.getPropertyString("video-params/gamma") }.getOrNull().orEmpty()
        val vCodec = runCatching { mpv.getPropertyString("video-codec") }.getOrNull().orEmpty()
        val vFormat = runCatching { mpv.getPropertyString("video-format") }.getOrNull().orEmpty()
        val dhdr10Plus = runCatching { mpv.getPropertyString("video-params/dhdr10-plus") }.getOrNull().orEmpty()
        val maxCll = runCatching { mpv.getPropertyString("video-params/max-cll") }.getOrNull().orEmpty()
        val interlaced = runCatching { mpv.getPropertyBoolean("video-frame-info/interlaced") }.getOrNull()
            ?: runCatching { mpv.getPropertyBoolean("video-params/interlaced") }.getOrNull()
            ?: false
        val hdrInfo = classifyMpvHdrInfo(
            colormatrix = colormatrix,
            primaries = primaries,
            gamma = gamma,
            videoCodec = vCodec,
            videoFormat = vFormat,
            dynamicHdr10Plus = dhdr10Plus,
            maxCllHint = maxCll,
        )
        return VideoMetricsSnapshot(
            width = w,
            height = h,
            snappedFps = snappedFps,
            aspect = aspect,
            hdrFormat = hdrInfo.hdrFormat,
            dolbyVisionProfile = hdrInfo.dolbyVisionProfile,
            hdr10PlusPresent = hdrInfo.hdr10PlusPresent,
            interlaced = interlaced,
        )
    }

    private fun applyVideoMetricsAndNotify(holder: MpvSlotHolder, metrics: VideoMetricsSnapshot): Boolean {
        if (holder.isDisposedOrDestroying()) return false
        val interlacedChanged = metrics.interlaced != holder.streamInterlaced
        holder.streamInterlaced = metrics.interlaced
        if (interlacedChanged && holder.deinterlaceOverride == null) {
            applyVideoFiltersNativeAsync(holder)
        }
        val changed = metrics.width != holder.videoWidth ||
            metrics.height != holder.videoHeight ||
            metrics.snappedFps.roundToInt() != holder.videoFps ||
            metrics.hdrFormat != holder.hdrFormat ||
            metrics.dolbyVisionProfile != holder.dolbyVisionProfile ||
            metrics.hdr10PlusPresent != holder.hdr10PlusPresent
        holder.videoWidth = metrics.width
        holder.videoHeight = metrics.height
        holder.videoFpsFloat = metrics.snappedFps
        holder.videoFps = metrics.snappedFps.roundToInt()
        holder.displayAspectRatio = metrics.aspect
        holder.hdrFormat = metrics.hdrFormat
        holder.dolbyVisionProfile = metrics.dolbyVisionProfile
        holder.hdr10PlusPresent = metrics.hdr10PlusPresent

        // Upgrade to gpu-next dynamically for Dolby Vision P5 / P10 if not already active or fallen back.
        if ((metrics.dolbyVisionProfile == 5 || metrics.dolbyVisionProfile == 10) &&
            holder.engineConfig.doviProfile7Mode != DoviProfile7Mode.FORCE_HDR10 &&
            holder.activeVo != "gpu-next" &&
            !holder.voFallbackAttempted &&
            !backgroundAudioOnly
        ) {
            holder.activeVo = "gpu-next"
            holder.nativeExecutor.submit {
                if (holder.nativeSurfaceAttached && !backgroundAudioOnly) {
                    runCatching { holder.mpv.setPropertyString("vo", "gpu-next") }
                }
                runCatching { holder.mpv.setPropertyString("target-colorspace-hint", "yes") }
            }
        }

        maybeApplySeamlessSurfaceFrameRate(holder)

        if (!changed) return false

        if (holder.status == SlotPlaybackStatus.BUFFERING && holder.isPlaying) {
            holder.status = SlotPlaybackStatus.READY
            holder.isBuffering = false
        }
        holder.sessionPlayer?.refreshSessionState()
        publishSlotState(holder)
        listeners.forEach {
            it.onVideoFormatChanged(
                holder.slotId,
                holder.videoWidth,
                holder.videoHeight,
                holder.videoFps,
                holder.videoFpsFloat,
                holder.displayAspectRatio,
                holder.hdrFormat,
            )
        }
        return true
    }

    private fun refreshVideoMetricsAsync(holder: MpvSlotHolder) {
        if (holder.isDisposedOrDestroying()) return
        holder.nativeExecutor.submit {
            val metrics = readVideoMetricsNative(holder.mpv) ?: return@submit
            runOnMain {
                applyVideoMetricsAndNotify(holder, metrics)
            }
        }
    }

    private fun maybeApplySeamlessSurfaceFrameRate(holder: MpvSlotHolder) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        if (holder.isMultiView || holder.isDisposedOrDestroying()) return
        val afrMode = holder.engineConfig.afrMode
        val fps = holder.videoFpsFloat
        val surface = holder.attachedSurfaceView?.holder?.surface
        if (afrMode != AfrMode.SEAMLESS_ONLY || fps <= 1f || !fps.isFinite()) {
            if (holder.lastAppliedSurfaceFrameRate > 0f && surface != null && surface.isValid) {
                resetSurfaceFrameRate(surface)
                holder.lastAppliedSurfaceFrameRate = 0f
            }
            return
        }
        if (surface == null || !surface.isValid) return
        if (abs(fps - holder.lastAppliedSurfaceFrameRate) < 0.01f) return
        runCatching {
            surface.setFrameRate(
                fps,
                Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS,
            )
            holder.lastAppliedSurfaceFrameRate = fps
        }
    }

    private fun resetSurfaceFrameRate(surface: Surface?) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || surface == null || !surface.isValid) return
        runCatching {
            surface.setFrameRate(
                0f,
                Surface.FRAME_RATE_COMPATIBILITY_DEFAULT,
                Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS,
            )
        }
    }

    private data class ParsedTrackSnapshot(
        val audioOnly: Boolean,
        val audioTracks: List<MediaTrackOption>,
        val subtitleTracks: List<MediaTrackOption>,
        val audioObjectFormat: String,
        val isImaxEnhanced: Boolean,
    )

    private fun parseTracksFromMpvNative(mpv: MPVLib, aspectRatio: Float = 0f): ParsedTrackSnapshot? {
        val arr = MpvTrackList.read { name -> runCatching { mpv.getPropertyString(name) }.getOrNull() }
            ?: return null
        val audioOpts = ArrayList<MediaTrackOption>()
        val subOpts = ArrayList<MediaTrackOption>()
        var selectedAudioCodec = ""
        var selectedAudioTitle = ""
        var selectedAudioDesc = ""
        var selectedAudioLang = ""
        for ((idx, el) in arr.withIndex()) {
            val obj = runCatching { el.jsonObject }.getOrNull() ?: continue
            val type = obj["type"]?.jsonPrimitive?.content.orEmpty()
            val id = obj["id"]?.jsonPrimitive?.intOrNull ?: continue
            val selected = obj["selected"]?.jsonPrimitive?.booleanOrNull ?: false
            val lang = obj["lang"]?.jsonPrimitive?.content.orEmpty()
            val title = obj["title"]?.jsonPrimitive?.content.orEmpty()
            val codec = obj["codec"]?.jsonPrimitive?.content.orEmpty()
            val decoderDesc = obj["decoder-desc"]?.jsonPrimitive?.content.orEmpty()
            val ch = obj["demux-channel-count"]?.jsonPrimitive?.intOrNull ?: 0
            val isDefault = obj["default"]?.jsonPrimitive?.booleanOrNull ?: false
            val localizedTrackContext = AppLocaleContext.wrap(appContext)
            val label = listOfNotNull(
                title.takeIf { it.isNotBlank() },
                lang.takeIf { it.isNotBlank() }?.uppercase(Locale.US),
                codec.takeIf { it.isNotBlank() }?.uppercase(Locale.US),
            ).joinToString(" · ").ifBlank {
                if (type == "audio") {
                    localizedTrackContext.getString(R.string.player_audio_track_fallback, audioOpts.size + 1)
                } else {
                    localizedTrackContext.getString(R.string.player_subtitle_track_fallback, subOpts.size + 1)
                }
            }
            when (type) {
                "audio" -> {
                    if (selected) {
                        selectedAudioCodec = codec
                        selectedAudioTitle = title
                        selectedAudioDesc = decoderDesc
                        selectedAudioLang = lang
                    }
                    audioOpts.add(
                        MediaTrackOption(
                            groupIndex = 0,
                            trackIndex = idx,
                            label = label,
                            language = lang,
                            isSelected = selected,
                            trackType = C.TRACK_TYPE_AUDIO,
                            rawLabel = title,
                            channelCount = ch,
                            mimeType = codec,
                            isDefault = isDefault,
                            trackId = id.toString(),
                            streamIndex = obj["ff-index"]?.jsonPrimitive?.intOrNull,
                        ),
                    )
                }
                "sub" -> subOpts.add(
                    MediaTrackOption(
                        groupIndex = 1,
                        trackIndex = idx,
                        label = label,
                        language = lang,
                        isSelected = selected,
                        trackType = C.TRACK_TYPE_TEXT,
                        rawLabel = title,
                        channelCount = 0,
                        mimeType = codec,
                        isDefault = isDefault,
                        trackId = id.toString(),
                        isForced = obj["forced"]?.jsonPrimitive?.booleanOrNull == true,
                        isHearingImpaired = obj["hearing-impaired"]?.jsonPrimitive?.booleanOrNull == true,
                        isExternal = obj["external"]?.jsonPrimitive?.booleanOrNull == true,
                        streamIndex = obj["ff-index"]?.jsonPrimitive?.intOrNull,
                    ),
                )
            }
        }
        if (selectedAudioCodec.isBlank()) {
            selectedAudioCodec = runCatching { mpv.getPropertyString("audio-codec-name") }.getOrNull().orEmpty()
        }
        val audioCodecFull = runCatching { mpv.getPropertyString("audio-codec") }.getOrNull().orEmpty()
        val mediaTitle = runCatching { mpv.getPropertyString("media-title") }.getOrNull().orEmpty()
        val (objFormat, isImax) = classifyMpvAudioObjectAndImax(
            audioCodec = selectedAudioCodec,
            audioCodecDesc = listOf(selectedAudioDesc, audioCodecFull, selectedAudioLang).joinToString(" "),
            trackTitle = selectedAudioTitle,
            mediaTitle = mediaTitle,
            aspectRatio = aspectRatio,
        )
        return ParsedTrackSnapshot(
            audioOnly = MpvTrackList.audioOnly(arr),
            audioTracks = audioOpts,
            subtitleTracks = subOpts,
            audioObjectFormat = objFormat,
            isImaxEnhanced = isImax,
        )
    }

    private fun refreshTracksAsync(holder: MpvSlotHolder, notifyListeners: Boolean = true) {
        if (holder.isDisposedOrDestroying()) return
        val ar = holder.displayAspectRatio
        holder.nativeExecutor.submit {
            val parsed = parseTracksFromMpvNative(holder.mpv, ar) ?: return@submit
            runOnMain {
                if (holder.isDisposedOrDestroying()) return@runOnMain
                holder.audioTracks = parsed.audioTracks
                holder.audioOnly = parsed.audioOnly
                if (!holder.audioOnly) holder.radioConfirmed = false
                holder.audioOutput = null
                holder.subtitleTracks = MpvTrackList.attachSidecarRoles(parsed.subtitleTracks, holder.validatedExternalSubtitles)
                holder.audioObjectFormat = parsed.audioObjectFormat
                holder.isImaxEnhanced = parsed.isImaxEnhanced
                publishSlotState(holder)
                if (notifyListeners) {
                    listeners.forEach { it.onTracksChanged(holder.slotId) }
                }
            }
        }
    }

    private fun publishSlotState(holder: MpvSlotHolder) {
        if (holder.isDisposedOrDestroying()) return
        val isActive = synchronized(stateLock) { slotHolders[holder.slotId] === holder && !holder.released }
        if (!isActive) return
        val state = holder.toSlotState()
        _slots.update { cur -> cur + (holder.slotId to state) }
        holder.sessionPlayer?.refreshSessionState()
    }

    private fun MpvSlotHolder.toSlotState(): PlayerSlotState = PlayerSlotState(
        slotId = slotId,
        channelId = channelId,
        isLive = isLive,
        isMultiView = isMultiView,
        format = StreamFormat.AUTO,
        status = status,
        playWhenReady = playWhenReady,
        isPlaying = isPlaying,
        isBuffering = isBuffering,
        isSeekable = isSeekable,
        firstFrameRendered = firstFrameRendered,
        isRadio = radioConfirmed && audioOnly && !firstFrameRendered,
        videoWidth = videoWidth,
        videoHeight = videoHeight,
        videoFps = videoFps,
        videoFpsFloat = videoFpsFloat,
        displayAspectRatio = displayAspectRatio,
        audioTracks = audioTracks,
        subtitleTracks = subtitleTracks,
        errorCode = errorCode,
        errorMessage = errorMessage,
        prepGen = prepGen,
        currentStreamUrl = streamUrl,
        hasMediaItem = hasMediaItem,
        hasMediaSession = mediaSession != null,
        hdrFormat = hdrFormat,
        audioGainPercent = PlaybackConstants.clampAudioGainPercent(audioGainPercent),
        activeEngineBackend = BACKEND_NAME,
        dolbyVisionProfile = dolbyVisionProfile,
        audioObjectFormat = audioObjectFormat,
        isImaxEnhanced = isImaxEnhanced,
    )

    private fun attachMpvObservers(holder: MpvSlotHolder) {
        val logObserver = object : MPVLib.LogObserver {
            override fun logMessage(prefix: String, level: Int, text: String) {
                if (holder.isDisposedOrDestroying()) return
                parseHttpStatusFromMpvLog(text)?.let { code ->
                    holder.lastObservedHttpStatus = code
                }
                MpvStreamSecurity.parseTlsErrorFromMpvLog(prefix, level, text)?.let { tlsErr ->
                    holder.lastObservedTlsError = tlsErr
                }
                if (isAudioOutputInitFailure(prefix, level, text)) {
                    runOnMain {
                        if (!holder.isDisposedOrDestroying()) triggerAudioStageFallback(holder)
                    }
                }
            }
        }
        val eventObserver = object : MPVLib.EventObserver {
            override fun eventProperty(property: String) = Unit

            override fun eventProperty(property: String, value: Long) {
                if (holder.isDisposedOrDestroying()) return
                when (property) {
                    "video-params/w", "video-params/h" -> runOnMain {
                        if (!holder.isDisposedOrDestroying()) refreshVideoMetricsAsync(holder)
                    }
                    "track-list/count" -> runOnMain {
                        if (!holder.isDisposedOrDestroying()) {
                            refreshTracksAsync(holder, notifyListeners = true)
                        }
                    }
                    "audio-params/channel-count" -> {
                        holder.cachedAudioChannels = value.toInt().coerceAtLeast(0)
                    }
                    "audio-params/samplerate" -> {
                        holder.cachedAudioSampleRateHz = value.toInt().coerceAtLeast(0)
                    }
                    "frame-drop-count" -> {
                        holder.cachedFrameDropCount = value.toInt().coerceAtLeast(0)
                        holder.cachedDroppedFrames = holder.cachedFrameDropCount + holder.cachedDecoderFrameDropCount
                    }
                    "decoder-frame-drop-count" -> {
                        holder.cachedDecoderFrameDropCount = value.toInt().coerceAtLeast(0)
                        holder.cachedDroppedFrames = holder.cachedFrameDropCount + holder.cachedDecoderFrameDropCount
                    }
                }
            }

            override fun eventProperty(property: String, value: Double) {
                if (holder.isDisposedOrDestroying()) return
                when (property) {
                    "time-pos" -> if (value.isFinite() && value >= 0.0) {
                        holder.lastKnownPositionMs = (value * 1000.0).toLong()
                    }
                    "duration" -> if (value.isFinite() && value > 0.0) {
                        holder.lastKnownDurationMs = (value * 1000.0).toLong()
                    }
                    "demuxer-cache-duration" -> if (value.isFinite() && value >= 0.0) {
                        holder.lastKnownBufferSec = value
                    }
                    "video-bitrate" -> if (value.isFinite() && value > 0.0) {
                        holder.cachedVideoBitrateKbps = (value / 1000.0).roundToInt()
                    }
                    "estimated-vf-fps" -> {
                        if (value.isFinite() && value > 0.0 && abs(value - holder.lastObservedVfFps) >= 0.25) {
                            holder.lastObservedVfFps = value
                            runOnMain {
                                if (!holder.isDisposedOrDestroying()) refreshVideoMetricsAsync(holder)
                            }
                        }
                    }
                }
            }

            override fun eventProperty(property: String, value: Boolean) {
                if (holder.isDisposedOrDestroying()) return
                when (property) {
                    "pause" -> runOnMain {
                        if (holder.isDisposedOrDestroying()) return@runOnMain
                        if (value) holder.interruptOutputObservation()
                        val wantPlay = !value
                        holder.playWhenReady = wantPlay
                        holder.isPlaying = wantPlay && !holder.isBuffering && holder.hasMediaItem
                        if (holder.isPlaying) {
                            startTelemetryJob(holder)
                        } else {
                            holder.telemetryJob?.cancel()
                            holder.telemetryJob = null
                            holder.smoothnessDetector.reset(nowMs = SystemClock.elapsedRealtime())
                        }
                        updateAudioFocusForActiveHolders()
                        publishSlotState(holder)
                        listeners.forEach {
                            it.onPlayWhenReadyChanged(holder.slotId, wantPlay)
                            it.onPlaybackActivityChanged()
                        }
                    }
                    "paused-for-cache" -> runOnMain {
                        if (holder.isDisposedOrDestroying()) return@runOnMain
                        if (value) holder.interruptOutputObservation()
                        val wasBuffering = holder.isBuffering
                        if (value && !wasBuffering && holder.firstFrameRendered) {
                            holder.rebufferCount++
                        }
                        holder.isBuffering = value
                        holder.isPlaying = holder.playWhenReady && !value && holder.hasMediaItem
                        holder.status = when {
                            value -> SlotPlaybackStatus.BUFFERING
                            holder.hasMediaItem -> SlotPlaybackStatus.READY
                            else -> holder.status
                        }
                        if (holder.isPlaying) {
                            startTelemetryJob(holder)
                        } else if (value) {
                            holder.smoothnessDetector.reset(nowMs = SystemClock.elapsedRealtime())
                        }
                        publishSlotState(holder)
                        listeners.forEach { it.onPlaybackStatusChanged(holder.slotId, holder.status) }
                    }
                    "seekable" -> runOnMain {
                        if (holder.isDisposedOrDestroying()) return@runOnMain
                        holder.isSeekable = value
                        publishSlotState(holder)
                        listeners.forEach { it.onSeekableChanged(holder.slotId, value) }
                    }
                    "video-frame-info/interlaced", "video-params/interlaced" -> runOnMain {
                        if (holder.isDisposedOrDestroying()) return@runOnMain
                        if (holder.streamInterlaced != value) {
                            holder.streamInterlaced = value
                            if (holder.deinterlaceOverride == null) {
                                applyVideoFiltersNativeAsync(holder)
                            }
                        }
                    }
                    "eof-reached" -> {
                        holder.eofReached = value
                    }
                }
            }

            override fun eventProperty(property: String, value: String) {
                if (holder.isDisposedOrDestroying()) return
                when (property) {
                    "video-codec" -> {
                        val codec = value.substringBefore(' ').trim()
                        if (codec.isNotEmpty()) holder.cachedVideoCodec = codec
                    }
                    "video-format" -> {
                        if (holder.cachedVideoCodec.isBlank()) {
                            holder.cachedVideoCodec = value.trim()
                        }
                    }
                    "audio-codec-name" -> holder.cachedAudioCodec = value.trim()
                    "audio-codec" -> holder.cachedAudioCodecFull = value.trim()
                    "hwdec-current" -> holder.cachedHwdecCurrent = value.trim()
                    "media-title" -> holder.cachedMediaTitle = value
                }
            }

            override fun event(eventId: Int) {
                runOnMain {
                    if (holder.isDisposedOrDestroying()) return@runOnMain
                    when (eventId) {
                        MPVLib.MpvEvent.MPV_EVENT_START_FILE -> {
                            holder.interruptOutputObservation()
                            holder.playbackRestarted = false
                            holder.firstFrameRendered = false
                            holder.eofReached = false
                            holder.stoppingIntentionally = false
                            holder.lastObservedHttpStatus = null
                            holder.lastObservedTlsError = null
                            holder.lastKnownDurationMs = 0L
                            holder.lastKnownBufferSec = 0.0
                            holder.lastObservedVfFps = 0.0
                            holder.cachedVideoCodec = ""
                            holder.cachedVideoBitrateKbps = 0
                            holder.audioOnly = false
                            holder.radioConfirmed = false
                            holder.audioOutput = null
                            holder.cachedAudioCodec = ""
                            holder.cachedAudioCodecFull = ""
                            holder.cachedAudioChannels = 0
                            holder.cachedAudioSampleRateHz = 0
                            holder.cachedDroppedFrames = 0
                            holder.cachedFrameDropCount = 0
                            holder.cachedDecoderFrameDropCount = 0
                            holder.cachedHwdecCurrent = ""
                            holder.cachedMediaTitle = ""
                            holder.status = SlotPlaybackStatus.BUFFERING
                            holder.isBuffering = true
                            holder.isPlaying = false
                            holder.errorCode = PlaybackErrorCode.NONE
                            holder.errorMessage = null
                            holder.smoothnessDetector.reset(nowMs = SystemClock.elapsedRealtime())
                            publishSlotState(holder)
                            listeners.forEach { it.onPlaybackStatusChanged(holder.slotId, SlotPlaybackStatus.BUFFERING) }
                        }
                        MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED -> {
                            holder.hasMediaItem = true
                            holder.isBuffering = false
                            holder.isPlaying = holder.playWhenReady
                            holder.status = SlotPlaybackStatus.READY
                            holder.errorCode = PlaybackErrorCode.NONE
                            holder.errorMessage = null
                            val clampedGain = PlaybackConstants.clampAudioGainPercent(holder.audioGainPercent)
                            val pcmEligible = isPcmAudioFilterEligible(holder)
                            val afChain = if (pcmEligible) {
                                buildMpvAudioFilterChain(holder.loudnessMode, clampedGain)
                            } else {
                                ""
                            }
                            val useLavfiGain = afChain.isNotEmpty() && clampedGain > PlaybackConstants.MIN_AUDIO_GAIN_PERCENT
                            val volumeBase = if (useLavfiGain) 100f else clampedGain.toFloat()
                            val effectiveVol = (holder.volumeFactor.coerceIn(0f, 1f) * audioDuckFactor.coerceIn(0f, 1f) * volumeBase)
                                .roundToInt()
                                .coerceIn(0, 200)
                            val audioDelayMs = holder.audioDelayMs
                            val captionOffsetMs = holder.captionOffsetMs
                            val playbackSpeed = holder.playbackSpeed
                            val extSubs = if (!holder.externalSubtitlesApplied) {
                                holder.externalSubtitlesApplied = true
                                holder.validatedExternalSubtitles
                            } else {
                                emptyList()
                            }
                            val picControls = holder.pictureControls.clamped()
                            val pendingSeek = if (!holder.isLive && holder.pendingSeekMs > 0L &&
                                holder.pendingSeekMs != C.TIME_UNSET &&
                                holder.pendingSeekMs != PlaybackConstants.TIME_UNSET
                            ) {
                                holder.pendingSeekMs.also { holder.pendingSeekMs = PlaybackConstants.TIME_UNSET }
                            } else {
                                PlaybackConstants.TIME_UNSET
                            }
                            updateAudioFocusForActiveHolders()
                            val playWhenReady = holder.playWhenReady
                            holder.nativeExecutor.submit {
                                runCatching { holder.mpv.setPropertyString("af", afChain) }
                                runCatching { holder.mpv.setPropertyInt("volume", effectiveVol) }
                                runCatching { holder.mpv.setPropertyInt("contrast", picControls.contrast) }
                                runCatching { holder.mpv.setPropertyInt("brightness", picControls.brightness) }
                                runCatching { holder.mpv.setPropertyInt("saturation", picControls.saturation) }
                                runCatching { holder.mpv.setPropertyInt("gamma", picControls.gamma) }
                                runCatching { holder.mpv.setPropertyDouble("sharpen", picControls.sharpen.toDouble()) }
                                if (audioDelayMs != 0L) {
                                    runCatching { holder.mpv.setPropertyDouble("audio-delay", audioDelayMs / 1000.0) }
                                }
                                if (captionOffsetMs != 0L) {
                                    runCatching { holder.mpv.setPropertyDouble("sub-delay", captionOffsetMs / 1000.0) }
                                }
                                if (playbackSpeed != 1f) {
                                    runCatching { holder.mpv.setPropertyDouble("speed", playbackSpeed.toDouble()) }
                                }
                                for (sub in extSubs) {
                                    val isVerifiedLocalSub = MpvStreamSecurity.isVerifiedLocalFileUrl(appContext, holder.streamUrl) &&
                                        MpvStreamSecurity.isVerifiedLocalFileUrl(appContext, sub.url)
                                    if (!MpvStreamSecurity.isAllowedPlaybackUrl(sub.url, isVerifiedLocalFile = isVerifiedLocalSub)) {
                                        continue
                                    }
                                    val subUrlForMpv = if (MpvStreamSecurity.isHttpOrHttpsUrl(sub.url)) {
                                        rewritePlexDirectForMpv(sub.url).first
                                    } else {
                                        sub.url
                                    }
                                    val flag = if (sub.isDefault) "select" else "auto"
                                    runCatching {
                                        holder.mpv.command(
                                            arrayOf(
                                                "sub-add",
                                                sanitizeMpvOptionValue(subUrlForMpv),
                                                flag,
                                                sanitizeMpvOptionValue(sub.label),
                                                sanitizeMpvOptionValue(sub.language),
                                            ),
                                        )
                                    }
                                }
                                if (pendingSeek > 0L && pendingSeek != PlaybackConstants.TIME_UNSET) {
                                    val targetSec = String.format(Locale.US, "%.3f", pendingSeek / 1000.0)
                                    runCatching { holder.mpv.command(arrayOf("seek", targetSec, "absolute+exact")) }
                                }
                                val shouldPause = !playWhenReady || ((!holder.isMultiView || holder.volumeFactor > 0f) && !hasAudioFocus)
                                runCatching { holder.mpv.setPropertyBoolean("pause", shouldPause) }
                                refreshCachedMpvDiagnosticsProperties(holder)
                                val metrics = readVideoMetricsNative(holder.mpv)
                                val parsedTracks = parseTracksFromMpvNative(holder.mpv, metrics?.aspect ?: holder.displayAspectRatio)
                                val seekable = runCatching { holder.mpv.getPropertyBoolean("seekable") }.getOrNull()
                                runOnMain {
                                    if (holder.isDisposedOrDestroying()) return@runOnMain
                                    if (parsedTracks != null) {
                                        holder.audioTracks = parsedTracks.audioTracks
                                        holder.audioOnly = parsedTracks.audioOnly
                                        if (!holder.audioOnly) holder.radioConfirmed = false
                                        holder.audioOutput = null
                                        holder.subtitleTracks = MpvTrackList.attachSidecarRoles(parsedTracks.subtitleTracks, holder.validatedExternalSubtitles)
                                        holder.audioObjectFormat = parsedTracks.audioObjectFormat
                                        holder.isImaxEnhanced = parsedTracks.isImaxEnhanced
                                    }
                                    if (seekable != null) {
                                        holder.isSeekable = seekable
                                    }
                                    if (metrics != null) {
                                        applyVideoMetricsAndNotify(holder, metrics)
                                    } else {
                                        publishSlotState(holder)
                                    }
                                    if (holder.isPlaying) {
                                        startTelemetryJob(holder)
                                    }
                                    listeners.forEach {
                                        it.onPlayWhenReadyChanged(holder.slotId, holder.playWhenReady)
                                        it.onPlaybackStatusChanged(holder.slotId, SlotPlaybackStatus.READY)
                                        it.onTracksChanged(holder.slotId)
                                        it.onPlaybackActivityChanged()
                                    }
                                }
                            }
                        }
                        MPVLib.MpvEvent.MPV_EVENT_VIDEO_RECONFIG -> {
                            refreshVideoMetricsAsync(holder)
                        }
                        MPVLib.MpvEvent.MPV_EVENT_AUDIO_RECONFIG -> {
                            holder.audioOutput = null
                            holder.outputEpoch++
                            refreshTracksAsync(holder, notifyListeners = true)
                        }
                        MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART -> {
                            holder.interruptOutputObservation()
                            holder.playbackRestarted = true
                            holder.isBuffering = false
                            holder.isPlaying = holder.playWhenReady && holder.hasMediaItem
                            if (holder.hasMediaItem) {
                                holder.status = SlotPlaybackStatus.READY
                            }
                            if (holder.isPlaying) {
                                startTelemetryJob(holder)
                            }
                            updateAudioFocusForActiveHolders()
                            publishSlotState(holder)
                            holder.nativeExecutor.submit {
                                val metrics = readVideoMetricsNative(holder.mpv)
                                runOnMain {
                                    if (holder.isDisposedOrDestroying()) return@runOnMain
                                    if (metrics != null) {
                                        applyVideoMetricsAndNotify(holder, metrics)
                                    }
                                    listeners.forEach {
                                        it.onPlaybackStatusChanged(holder.slotId, holder.status)
                                        it.onPlaybackActivityChanged()
                                    }
                                }
                            }
                        }
                        MPVLib.MpvEvent.MPV_EVENT_END_FILE -> {
                            holder.telemetryJob?.cancel()
                            holder.telemetryJob = null
                            if (holder.stoppingIntentionally) {
                                holder.isPlaying = false
                                holder.isBuffering = false
                                holder.status = SlotPlaybackStatus.IDLE
                                updateAudioFocusForActiveHolders()
                                publishSlotState(holder)
                                listeners.forEach { it.onPlaybackActivityChanged() }
                                return@runOnMain
                            }
                            val endedCleanly = holder.eofReached || (
                                !holder.isLive &&
                                    holder.hasMediaItem &&
                                    holder.lastKnownDurationMs > 0L &&
                                    holder.lastKnownPositionMs >= (holder.lastKnownDurationMs - 3_000L)
                                )
                            if (endedCleanly) {
                                holder.isPlaying = false
                                holder.isBuffering = false
                                holder.status = SlotPlaybackStatus.ENDED
                                updateAudioFocusForActiveHolders()
                                publishSlotState(holder)
                                listeners.forEach {
                                    it.onPlaybackStatusChanged(holder.slotId, SlotPlaybackStatus.ENDED)
                                    it.onStreamEnded(holder.slotId)
                                    it.onPlaybackActivityChanged()
                                }
                            } else {
                                holder.isPlaying = false
                                holder.isBuffering = false
                                holder.status = SlotPlaybackStatus.ERROR
                                holder.errorCode = PlaybackErrorCode.UNAVAILABLE
                                val httpCode = holder.lastObservedHttpStatus
                                val tlsErr = holder.lastObservedTlsError
                                val localized = AppLocaleContext.wrap(appContext).getString(R.string.err_channel_could_not_play)
                                val msg = when {
                                    httpCode != null -> "$localized (HTTP $httpCode)"
                                    !tlsErr.isNullOrBlank() -> "$localized (TLS verification failed)"
                                    else -> localized
                                }
                                holder.errorMessage = msg
                                updateAudioFocusForActiveHolders()
                                publishSlotState(holder)
                                val errEvent = SlotErrorEvent(
                                    errorCode = PlaybackErrorCode.UNAVAILABLE,
                                    localizedMessage = msg,
                                    httpStatusCode = httpCode,
                                )
                                listeners.forEach {
                                    it.onPlaybackStatusChanged(holder.slotId, SlotPlaybackStatus.ERROR)
                                    it.onSlotError(holder.slotId, errEvent)
                                    it.onPlaybackActivityChanged()
                                }
                            }
                        }
                        MPVLib.MpvEvent.MPV_EVENT_SHUTDOWN -> {
                            holder.telemetryJob?.cancel()
                            holder.telemetryJob = null
                            holder.isPlaying = false
                            holder.isBuffering = false
                            holder.status = SlotPlaybackStatus.IDLE
                            updateAudioFocusForActiveHolders()
                            publishSlotState(holder)
                        }
                    }
                }
            }
        }
        holder.logObserver = logObserver
        holder.eventObserver = eventObserver
        holder.nativeExecutor.submit {
            holder.mpv.addLogObserver(logObserver)
            holder.mpv.addObserver(eventObserver)
            holder.mpv.observeProperty("pause", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
            holder.mpv.observeProperty("paused-for-cache", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
            holder.mpv.observeProperty("time-pos", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
            holder.mpv.observeProperty("duration", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
            holder.mpv.observeProperty("demuxer-cache-duration", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
            holder.mpv.observeProperty("seekable", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
            holder.mpv.observeProperty("video-params/w", MPVLib.MpvFormat.MPV_FORMAT_INT64)
            holder.mpv.observeProperty("video-params/h", MPVLib.MpvFormat.MPV_FORMAT_INT64)
            holder.mpv.observeProperty("estimated-vf-fps", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
            holder.mpv.observeProperty("video-frame-info/interlaced", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
            holder.mpv.observeProperty("track-list/count", MPVLib.MpvFormat.MPV_FORMAT_INT64)
            holder.mpv.observeProperty("eof-reached", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
            holder.mpv.observeProperty("video-codec", MPVLib.MpvFormat.MPV_FORMAT_STRING)
            holder.mpv.observeProperty("video-format", MPVLib.MpvFormat.MPV_FORMAT_STRING)
            holder.mpv.observeProperty("video-bitrate", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
            holder.mpv.observeProperty("audio-codec-name", MPVLib.MpvFormat.MPV_FORMAT_STRING)
            holder.mpv.observeProperty("audio-codec", MPVLib.MpvFormat.MPV_FORMAT_STRING)
            holder.mpv.observeProperty("audio-params/channel-count", MPVLib.MpvFormat.MPV_FORMAT_INT64)
            holder.mpv.observeProperty("audio-params/samplerate", MPVLib.MpvFormat.MPV_FORMAT_INT64)
            holder.mpv.observeProperty("frame-drop-count", MPVLib.MpvFormat.MPV_FORMAT_INT64)
            holder.mpv.observeProperty("decoder-frame-drop-count", MPVLib.MpvFormat.MPV_FORMAT_INT64)
            holder.mpv.observeProperty("hwdec-current", MPVLib.MpvFormat.MPV_FORMAT_STRING)
            holder.mpv.observeProperty("media-title", MPVLib.MpvFormat.MPV_FORMAT_STRING)
        }
    }

    private fun refreshCachedMpvDiagnosticsProperties(holder: MpvSlotHolder) {
        val durSec = runCatching { holder.mpv.getPropertyDouble("duration") }.getOrNull()
        if (durSec != null && durSec.isFinite() && durSec > 0.0) {
            holder.lastKnownDurationMs = (durSec * 1000.0).toLong()
        }
        val cacheSec = runCatching { holder.mpv.getPropertyDouble("demuxer-cache-duration") }.getOrNull()
        if (cacheSec != null && cacheSec.isFinite() && cacheSec >= 0.0) {
            holder.lastKnownBufferSec = cacheSec
        }
        val vCodec = runCatching { holder.mpv.getPropertyString("video-codec") }.getOrNull()
            ?.substringBefore(' ')?.trim().orEmpty()
            .ifBlank { runCatching { holder.mpv.getPropertyString("video-format") }.getOrNull().orEmpty().trim() }
        if (vCodec.isNotEmpty()) holder.cachedVideoCodec = vCodec
        val vBitrate = runCatching { holder.mpv.getPropertyDouble("video-bitrate") }.getOrNull()
        if (vBitrate != null && vBitrate.isFinite() && vBitrate > 0.0) {
            holder.cachedVideoBitrateKbps = (vBitrate / 1000.0).roundToInt()
        }
        runCatching { holder.mpv.getPropertyString("audio-codec-name") }.getOrNull()?.trim()?.let {
            if (it.isNotEmpty()) holder.cachedAudioCodec = it
        }
        runCatching { holder.mpv.getPropertyString("audio-codec") }.getOrNull()?.trim()?.let {
            if (it.isNotEmpty()) holder.cachedAudioCodecFull = it
        }
        runCatching { holder.mpv.getPropertyInt("audio-params/channel-count") }.getOrNull()?.let {
            if (it > 0) holder.cachedAudioChannels = it
        }
        runCatching { holder.mpv.getPropertyInt("audio-params/samplerate") }.getOrNull()?.let {
            if (it > 0) holder.cachedAudioSampleRateHz = it
        }
        runCatching { holder.mpv.getPropertyString("hwdec-current") }.getOrNull()?.trim()?.let {
            holder.cachedHwdecCurrent = it
        }
        runCatching { holder.mpv.getPropertyString("media-title") }.getOrNull()?.let {
            holder.cachedMediaTitle = it
        }
        val frameDrops = runCatching { holder.mpv.getPropertyInt("frame-drop-count") }.getOrNull() ?: 0
        val decDrops = runCatching { holder.mpv.getPropertyInt("decoder-frame-drop-count") }.getOrNull() ?: 0
        holder.cachedFrameDropCount = frameDrops.coerceAtLeast(0)
        holder.cachedDecoderFrameDropCount = decDrops.coerceAtLeast(0)
        holder.cachedDroppedFrames = holder.cachedFrameDropCount + holder.cachedDecoderFrameDropCount
    }

    private fun isCurrentOutput(holder: MpvSlotHolder): Boolean =
        !holder.isDisposedOrDestroying() && !holder.stoppingIntentionally && synchronized(stateLock) {
            slotHolders[holder.slotId] === holder &&
                lifecycleCoordinator.isOpenStillCurrent(holder.slotId, holder.openToken)
        }

    private fun canWatchOutput(holder: MpvSlotHolder): Boolean =
        isCurrentOutput(holder) && !backgroundAudioOnly && holder.hasMediaItem && holder.playbackRestarted &&
            holder.isPlaying && holder.playWhenReady && !holder.isBuffering && holder.status == SlotPlaybackStatus.READY &&
            holder.videoWidth > 0 && holder.videoHeight > 0 && holder.surfaceAttachedToMpv &&
            holder.nativeSurfaceAttached && holder.attachedSurfaceView?.holder?.surface?.isValid == true &&
            (!holder.requiresLease || StreamCapacity.device.owns(holder))

    /** Use the existing telemetry coroutine and serialized native executor, never the render thread. */
    private suspend fun sampleAudioOutput(holder: MpvSlotHolder) {
        if (!isCurrentOutput(holder) || !holder.playbackRestarted || holder.isBuffering) return
        val epoch = holder.outputEpoch
        val station = holder.isLive && holder.audioOnly && !holder.firstFrameRendered && !holder.radioConfirmed
        val sample = holder.nativeExecutor.executeSuspend {
            val mpv = holder.mpv
            if (mpv.getPropertyString("current-ao").let { it.isNullOrBlank() || it == "null" } || mpv.getPropertyBoolean("seeking") == true) {
                return@executeSuspend null
            }
            val output = AudioOutput.mpv(
                mpv.getPropertyString("audio-out-params/format"),
                mpv.getPropertyInt("audio-out-params/channel-count"),
                mpv.getPropertyInt("audio-out-params/samplerate"),
            )
            output to if (station) mpv.getPropertyDouble("audio-pts") else null
        }
        if (epoch != holder.outputEpoch || !isCurrentOutput(holder) || !holder.isPlaying) return
        holder.audioOutput = sample?.first
        if (station && holder.audioOnly && holder.radioProgress.sample(
                holder.prepGen, holder.audioTracks.firstOrNull { it.isSelected }?.trackId.orEmpty(), true, sample?.second,
            )
        ) {
            holder.radioConfirmed = true
            publishSlotState(holder)
        }
    }

    private suspend fun sampleVideoOutput(holder: MpvSlotHolder) {
        if (!canWatchOutput(holder)) {
            holder.videoOutputGuard.suspendObservation()
            return
        }
        val epoch = holder.outputEpoch
        val output = holder.nativeExecutor.executeSuspend {
            val mpv = holder.mpv
            if (mpv.getPropertyBoolean("vo-configured") != true || mpv.getPropertyBoolean("seeking") == true ||
                mpv.getPropertyBoolean("current-tracks/video/image") == true ||
                mpv.getPropertyBoolean("current-tracks/video/albumart") == true
            ) return@executeSuspend null
            // Fresh GPU passes exclude OSD redraws. Some builds expose only the structured property.
            val last = mpv.getPropertyInt("vo-passes/fresh/0/last")?.takeIf { it > 0 }
            val token = if (last != null) {
                val avg = mpv.getPropertyInt("vo-passes/fresh/0/avg") ?: 0
                (last.toLong() shl 32) + avg
            } else {
                MpvRenderSample.freshToken(mpv.getPropertyString("vo-passes"))
            }
            MpvRenderSample(token)
        }
        if (holder.outputEpoch != epoch || !canWatchOutput(holder)) return
        if (output == null) {
            holder.videoOutputGuard.suspendObservation()
            return
        }
        // PLAYBACK_RESTART plus a configured video output on a live surface is the fallback
        // on drivers without GPU timer queries. Resolution metadata alone is never a frame.
        if (!holder.firstFrameRendered && holder.streamUrl.isNotBlank()) {
            holder.firstFrameRendered = true
            publishSlotState(holder)
            listeners.forEach { it.onFirstVideoFrame(holder.slotId, holder.streamUrl) }
        }
        val action = holder.videoOutputGuard.sample(SystemClock.elapsedRealtime(), output.token, true)
        if (action == VideoOutputGuard.Action.NONE) return
        listeners.forEach { it.onVideoStall(holder.slotId, holder.channelId) }
        if (!canWatchOutput(holder) || holder.outputEpoch != epoch) return
        if (action == VideoOutputGuard.Action.RESTART) {
            // Recreate only the affected video output. Keep audio, position and the existing lease.
            val vo = holder.activeVo
            holder.nativeExecutor.submit {
                if (!isCurrentOutput(holder) || !holder.nativeSurfaceAttached || backgroundAudioOnly) return@submit
                holder.mpv.setPropertyString("vo", "null")
                holder.mpv.setPropertyString("vo", vo)
            }
        } else {
            holder.stoppingIntentionally = true
            holder.nativeExecutor.submit { holder.mpv.command(arrayOf("stop")) }
            val message = AppLocaleContext.wrap(appContext).getString(R.string.err_channel_could_not_play)
            failActiveHolder(holder, PlaybackErrorCode.UNAVAILABLE, message)
        }
    }

    private fun startTelemetryJob(holder: MpvSlotHolder) {
        if (holder.isDisposedOrDestroying()) return
        if (holder.telemetryJob?.isActive == true) return
        holder.interruptOutputObservation()
        holder.telemetryJob = scope.launch {
            while (isActive && !holder.isDisposedOrDestroying() && holder.isPlaying) {
                delay(TELEMETRY_POLL_INTERVAL_MS)
                if (holder.isDisposedOrDestroying() || !holder.isPlaying) break
                sampleAudioOutput(holder)
                sampleVideoOutput(holder)
                if (!isActive || !isCurrentOutput(holder) || !holder.isPlaying) break
                val drops = holder.cachedDroppedFrames
                val nowMs = SystemClock.elapsedRealtime()
                val escalation = holder.smoothnessDetector.evaluate(
                    totalDroppedFrames = drops,
                    expectedFps = holder.videoFpsFloat,
                    nowMs = nowMs,
                    isPlaying = holder.isPlaying,
                    isBuffering = holder.isBuffering,
                    firstFrameRendered = holder.firstFrameRendered,
                    activeVo = holder.activeVo,
                    decoderMode = holder.decoderMode,
                    swFallbackAttempted = holder.swFallbackAttempted,
                )
                when (escalation) {
                    SmoothnessEscalation.FALLBACK_VO_TO_GPU -> {
                        holder.voFallbackAttempted = true
                        holder.activeVo = "gpu"
                        holder.nativeExecutor.submit {
                            if (holder.nativeSurfaceAttached && !backgroundAudioOnly) {
                                runCatching { holder.mpv.setPropertyString("vo", "gpu") }
                            }
                        }
                        publishSlotState(holder)
                    }
                    SmoothnessEscalation.FALLBACK_HWDEC_TO_SW -> {
                        holder.swFallbackAttempted = true
                        holder.decoderMode = VideoDecoderMode.SOFTWARE
                        holder.nativeExecutor.submit {
                            runCatching { holder.mpv.setPropertyString("hwdec", "no") }
                        }
                        publishSlotState(holder)
                    }
                    SmoothnessEscalation.NONE -> Unit
                }
            }
        }
    }

    private fun shouldHoldAudioFocus(): Boolean = synchronized(stateLock) {
        slotHolders.values.any { holder ->
            !holder.released &&
                holder.playWhenReady &&
                (holder.isPlaying || holder.isBuffering) &&
                (!holder.isMultiView || holder.volumeFactor > 0f)
        }
    }

    private fun pauseHolderForAudioFocus(holder: MpvSlotHolder, markTransient: Boolean) {
        if (markTransient) {
            audioFocusTracker.markTransientPaused(holder.slotId)
        }
        holder.playWhenReady = false
        holder.isPlaying = false
        holder.telemetryJob?.cancel()
        holder.telemetryJob = null
        holder.smoothnessDetector.reset(nowMs = SystemClock.elapsedRealtime())
        holder.nativeExecutor.submit {
            runCatching { holder.mpv.setPropertyBoolean("pause", true) }
        }
        publishSlotState(holder)
    }

    private fun updateAudioFocusForActiveHolders() {
        val am = runCatching { appContext.getSystemService(AudioManager::class.java) }.getOrNull() ?: return
        if (shouldHoldAudioFocus()) {
            if (hasAudioFocus) return
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build()
            val req = activeAudioFocusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(true)
                .setWillPauseWhenDucked(false)
                .setOnAudioFocusChangeListener(audioFocusListener, mainHandler)
                .build()
                .also { activeAudioFocusRequest = it }
            val result = runCatching { am.requestAudioFocus(req) }.getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
            audioFocusTracker.onRequestResult(result)
            if (result == AudioManager.AUDIOFOCUS_REQUEST_DELAYED || !hasAudioFocus) {
                val transient = result == AudioManager.AUDIOFOCUS_REQUEST_DELAYED
                val holders = synchronized(stateLock) { slotHolders.values.toList() }
                for (holder in holders) {
                    if (holder.isDisposedOrDestroying()) continue
                    if (holder.playWhenReady && (!holder.isMultiView || holder.volumeFactor > 0f)) {
                        pauseHolderForAudioFocus(holder, markTransient = transient)
                    }
                }
            }
        } else if (synchronized(stateLock) {
                audioFocusTracker.shouldAbandonOnIdle(shouldHoldFocus = false) { id -> slotHolders[id]?.released == false }
            }
        ) {
            abandonAudioFocusIfIdle(am)
        }
    }

    private fun abandonAudioFocusIfIdle(audioManager: AudioManager? = null) {
        val req = activeAudioFocusRequest
        if (audioFocusRegistered && req != null) {
            val am = audioManager ?: runCatching { appContext.getSystemService(AudioManager::class.java) }.getOrNull()
            if (am != null) {
                runCatching { am.abandonAudioFocusRequest(req) }
            }
        }
        audioFocusTracker.onAbandoned()
    }

    private fun handleAudioFocusChange(focusChange: Int) {
        when (focusChange) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                val pausedSlots = audioFocusTracker.onFocusGain()
                val holders = synchronized(stateLock) { slotHolders.values.toList() }
                for (holder in holders) {
                    if (holder.isDisposedOrDestroying()) continue
                    applyAudioFiltersAndVolume(holder)
                    if (holder.slotId in pausedSlots) {
                        holder.playWhenReady = true
                        if (holder.hasMediaItem && !holder.isBuffering) {
                            holder.isPlaying = true
                            startTelemetryJob(holder)
                        }
                        holder.nativeExecutor.submit {
                            runCatching { holder.mpv.setPropertyBoolean("pause", false) }
                        }
                        publishSlotState(holder)
                        listeners.forEach {
                            it.onPlayWhenReadyChanged(holder.slotId, true)
                            it.onPlaybackActivityChanged()
                        }
                    }
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                audioFocusTracker.onDuck()
                val holders = synchronized(stateLock) { slotHolders.values.toList() }
                for (holder in holders) {
                    if (!holder.isDisposedOrDestroying()) {
                        applyAudioFiltersAndVolume(holder)
                    }
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                audioFocusTracker.onTransientLoss()
                val holders = synchronized(stateLock) { slotHolders.values.toList() }
                for (holder in holders) {
                    if (holder.isDisposedOrDestroying()) continue
                    if (holder.playWhenReady && (holder.isPlaying || holder.isBuffering)) {
                        pauseHolderForAudioFocus(holder, markTransient = true)
                    }
                }
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                audioFocusTracker.onPermanentLoss()
                val holders = synchronized(stateLock) { slotHolders.values.toList() }
                for (holder in holders) {
                    if (holder.isDisposedOrDestroying()) continue
                    if (holder.playWhenReady || holder.isPlaying) {
                        pauseHolderForAudioFocus(holder, markTransient = false)
                    }
                }
                abandonAudioFocusIfIdle()
            }
        }
    }

    private inner class MpvSessionPlayer(
        private val slotId: Int,
        looper: Looper,
    ) : SimpleBasePlayer(looper), BackgroundSessionRegistry.DisplayMetadataSink {

        @Volatile
        private var displayTitle: String = ""

        @Volatile
        private var displaySubtitle: String = ""

        override fun setDisplayMetadata(title: String, subtitle: String) {
            if (title == displayTitle && subtitle == displaySubtitle) return
            displayTitle = title
            displaySubtitle = subtitle
            refreshSessionState()
        }

        fun refreshSessionState() {
            runOnMain { invalidateState() }
        }

        override fun getState(): State {
            val holder = synchronized(stateLock) { slotHolders[slotId] }?.takeUnless { it.released }
            val pbState = when (holder?.status) {
                SlotPlaybackStatus.BUFFERING -> Player.STATE_BUFFERING
                SlotPlaybackStatus.READY -> Player.STATE_READY
                SlotPlaybackStatus.ENDED -> Player.STATE_ENDED
                else -> Player.STATE_IDLE
            }
            val commands = Player.Commands.Builder()
                .addAll(
                    Player.COMMAND_PLAY_PAUSE,
                    Player.COMMAND_PREPARE,
                    Player.COMMAND_STOP,
                    Player.COMMAND_SET_SPEED_AND_PITCH,
                    Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                    Player.COMMAND_GET_TIMELINE,
                    Player.COMMAND_GET_METADATA,
                )
                .apply {
                    if (holder?.isSeekable == true) {
                        add(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
                    }
                }
                .build()
            val builder = State.Builder()
                .setAvailableCommands(commands)
                .setPlayWhenReady(
                    holder?.playWhenReady == true,
                    Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST,
                )
                .setPlaybackState(pbState)
                .setIsLoading(holder?.isBuffering == true)
                .setPlaybackParameters(PlaybackParameters(holder?.playbackSpeed ?: 1f))
            if (holder != null && holder.hasMediaItem) {
                val metadata = MediaMetadata.Builder()
                    .apply {
                        if (displayTitle.isNotBlank()) {
                            setTitle(displayTitle)
                            setDisplayTitle(displayTitle)
                        }
                        if (displaySubtitle.isNotBlank()) {
                            setSubtitle(displaySubtitle)
                            setArtist(displaySubtitle)
                        }
                    }
                    .build()
                val mediaItem = MediaItem.Builder()
                    .setMediaId(holder.channelId.ifBlank { "slot-$slotId" })
                    .setMediaMetadata(metadata)
                    .build()
                val durUs = holder.lastKnownDurationMs
                    .takeIf { it > 0L && !holder.isLive }
                    ?.times(1000L)
                    ?: C.TIME_UNSET
                val itemData = MediaItemData.Builder(holder.prepGen)
                    .setMediaItem(mediaItem)
                    .setMediaMetadata(metadata)
                    .setIsSeekable(holder.isSeekable)
                    .setIsDynamic(holder.isLive)
                    .setDurationUs(durUs)
                    .build()
                builder.setPlaylist(listOf(itemData))
                builder.setCurrentMediaItemIndex(0)
                builder.setContentPositionMs {
                    synchronized(stateLock) { slotHolders[slotId] }?.lastKnownPositionMs ?: 0L
                }
                builder.setTotalBufferedDurationMs {
                    val h = synchronized(stateLock) { slotHolders[slotId] }
                    ((h?.lastKnownBufferSec ?: 0.0).coerceAtLeast(0.0) * 1000.0).toLong()
                }
            } else {
                builder.setPlaylist(emptyList())
                builder.setCurrentMediaItemIndex(C.INDEX_UNSET)
            }
            return builder.build()
        }

        override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
            val hasListeners = listeners.isNotEmpty()
            if (hasListeners) {
                listeners.forEach { it.onExternalPlaybackCommand(slotId, playWhenReady) }
            } else {
                acquireSlot(slotId).setPlayWhenReady(playWhenReady)
            }
            return Futures.immediateVoidFuture()
        }

        override fun handleStop(): ListenableFuture<*> {
            val hasListeners = listeners.isNotEmpty()
            if (hasListeners) {
                listeners.forEach { it.onExternalStopCommand(slotId) }
            } else {
                acquireSlot(slotId).stop()
            }
            return Futures.immediateVoidFuture()
        }

        override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
            if (positionMs != C.TIME_UNSET && positionMs >= 0L) {
                acquireSlot(slotId).seekTo(positionMs)
            }
            return Futures.immediateVoidFuture()
        }

        override fun handleSetPlaybackParameters(playbackParameters: PlaybackParameters): ListenableFuture<*> {
            acquireSlot(slotId).setPlaybackSpeed(playbackParameters.speed)
            return Futures.immediateVoidFuture()
        }
    }

    private inner class MpvSessionCallback(
        private val slotId: Int,
    ) : MediaSession.Callback {
        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): MediaSession.ConnectionResult {
            val stopButton = CommandButton.Builder(CommandButton.ICON_STOP)
                .setDisplayName(AppLocaleContext.wrap(appContext).getString(R.string.common_stop))
                .setSessionCommand(SessionCommand(IptvPlayerPool.SESSION_COMMAND_STOP, Bundle.EMPTY))
                .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(
                    MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                        .add(SessionCommand(IptvPlayerPool.SESSION_COMMAND_STOP, Bundle.EMPTY))
                        .build(),
                )
                .setAvailablePlayerCommands(
                    MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS.buildUpon()
                        .removeAll(*BackgroundPlaybackPolicy.SESSION_BLOCKED_PLAYER_COMMANDS)
                        .build(),
                )
                .setMediaButtonPreferences(listOf(stopButton))
                .build()
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            if (customCommand.customAction == IptvPlayerPool.SESSION_COMMAND_STOP) {
                if (listeners.isNotEmpty()) {
                    listeners.forEach { it.onExternalStopCommand(slotId) }
                } else {
                    acquireSlot(slotId).stop()
                }
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            return super.onCustomCommand(session, controller, customCommand, args)
        }
    }

    private fun createAndPublishMediaSessionIfEligible(holder: MpvSlotHolder) {
        if (holder.slotId != 0 || holder.isMultiView || !holder.enableMediaSession || holder.isDisposedOrDestroying()) {
            return
        }
        if (holder.mediaSession != null) return
        val sessionPlayer = MpvSessionPlayer(holder.slotId, Looper.getMainLooper())
        val session = runCatching {
            MediaSession.Builder(appContext, sessionPlayer)
                .setId("dialbird-mpv-${holder.slotId}-${holder.prepGen}")
                .setSessionActivity(MediaPlaybackService.openPlayerPendingIntent(appContext))
                .setCallback(MpvSessionCallback(holder.slotId))
                .build()
        }.getOrNull() ?: return
        holder.sessionPlayer = sessionPlayer
        holder.mediaSession = session
        runCatching { BackgroundSessionRegistry.publish(session) }
    }

    private fun releaseHolderMediaSession(holder: MpvSlotHolder) {
        val session = holder.mediaSession
        holder.mediaSession = null
        holder.sessionPlayer = null
        if (session != null) {
            runOnMain {
                runCatching { BackgroundSessionRegistry.withdraw(session) }
                runCatching { session.release() }
            }
        }
    }

    private fun onTrimMemory(level: Int) {
        val tier = DynamicAdaptiveLoadControl.classifyTrimMemoryLevel(level)
        if (tier != DynamicAdaptiveLoadControl.Companion.MemoryPressureTier.LOW_OR_UI_HIDDEN &&
            tier != DynamicAdaptiveLoadControl.Companion.MemoryPressureTier.CRITICAL
        ) {
            return
        }
        val isCritical = tier == DynamicAdaptiveLoadControl.Companion.MemoryPressureTier.CRITICAL
        val shedBytes = if (isCritical) "4MiB" else "8MiB"
        val shedBackBytes = if (isCritical) "2MiB" else "4MiB"
        val shedCacheSecs = if (isCritical) 3 else 5
        val holders = synchronized(stateLock) { slotHolders.values.toList() }
        for (holder in holders) {
            if (holder.isDisposedOrDestroying()) continue
            holder.nativeExecutor.submit {
                runCatching { holder.mpv.setPropertyString("demuxer-max-bytes", shedBytes) }
                runCatching { holder.mpv.setPropertyString("demuxer-max-back-bytes", shedBackBytes) }
                runCatching { holder.mpv.setPropertyInt("cache-secs", shedCacheSecs) }
            }
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun emitOpenFailure(
        slotId: Int,
        config: SlotPlaybackConfig,
        errorCode: PlaybackErrorCode,
        message: String,
    ) {
        val errState = PlayerSlotState(
            slotId = slotId,
            channelId = config.channelId.ifBlank { "slot-$slotId" },
            isLive = config.isLive,
            isMultiView = config.isMultiView,
            status = SlotPlaybackStatus.ERROR,
            errorCode = errorCode,
            errorMessage = message,
            activeEngineBackend = BACKEND_NAME,
        )
        _slots.update { it + (slotId to errState) }
        val errEvent = SlotErrorEvent(
            errorCode = errorCode,
            localizedMessage = message,
        )
        listeners.forEach {
            it.onPlaybackStatusChanged(slotId, SlotPlaybackStatus.ERROR)
            it.onSlotError(slotId, errEvent)
            it.onStreamUnavailable(slotId, errorCode, message)
        }
    }

    private fun failActiveHolder(
        holder: MpvSlotHolder,
        errorCode: PlaybackErrorCode,
        message: String,
    ) {
        holder.openJob?.cancel()
        holder.openJob = null
        holder.swFallbackJob?.cancel()
        holder.swFallbackJob = null
        holder.telemetryJob?.cancel()
        holder.telemetryJob = null
        audioFocusTracker.clearTransientPause(holder.slotId)
        StreamCapacity.device.release(holder)
        holder.activeSmbProxyUrl?.let { proxyUrl ->
            holder.activeSmbProxyUrl = null
            revokeSmbLoopbackRoute(proxyUrl)
        }
        holder.status = SlotPlaybackStatus.ERROR
        holder.playWhenReady = false
        holder.isBuffering = false
        holder.isPlaying = false
        holder.errorCode = errorCode
        holder.errorMessage = message
        updateAudioFocusForActiveHolders()
        publishSlotState(holder)
        val errEvent = SlotErrorEvent(
            errorCode = errorCode,
            localizedMessage = message,
        )
        listeners.forEach {
            it.onPlaybackStatusChanged(holder.slotId, SlotPlaybackStatus.ERROR)
            it.onSlotError(holder.slotId, errEvent)
            it.onStreamUnavailable(holder.slotId, errorCode, message)
        }
    }

    private inner class AndroidMpvSlotHandle(
        private val slotId: Int,
    ) : PlayerSlotHandle {

        override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {
            val openToken = synchronized(stateLock) {
                lifecycleCoordinator.beginOpen(slotId)
            }
            val initialUrlBlank = request.url.isBlank()
            val hasPortalResolver = request.resolvePortalLinkSuspend != null || request.resolvePortalLink != null
            val initialVerifiedLocal = !initialUrlBlank && !hasPortalResolver && MpvStreamSecurity.isVerifiedLocalFileUrl(appContext, request.url)
            if ((!initialUrlBlank && !MpvStreamSecurity.isAllowedPlaybackUrl(request.url, isVerifiedLocalFile = initialVerifiedLocal)) ||
                (initialUrlBlank && !hasPortalResolver)
            ) {
                withContext(Dispatchers.Main.immediate) {
                    val stillCurrent = synchronized(stateLock) {
                        lifecycleCoordinator.isOpenStillCurrent(slotId, openToken)
                    }
                    if (!stillCurrent) return@withContext
                    val previousHolder = synchronized(stateLock) { slotHolders.remove(slotId) }
                    previousHolder?.let { disposeHolder(it) }
                    val msg = AppLocaleContext.wrap(appContext).getString(R.string.err_channel_could_not_play)
                    emitOpenFailure(slotId, config, PlaybackErrorCode.UNAVAILABLE, msg)
                }
                return
            }

            // Export pure PEM CA bundle ONCE off the main thread before initializing libmpv.
            val caResult = withContext(Dispatchers.IO) { caBundleExporter.ensureCaBundlePem() }
            val caBundlePath = (caResult as? AndroidCaBundleExporter.CaBundleResult.Success)?.pemFile?.absolutePath
            if (MpvStreamSecurity.isHttpsUrl(request.url) && caBundlePath.isNullOrBlank()) {
                withContext(Dispatchers.Main.immediate) {
                    val stillCurrent = synchronized(stateLock) {
                        lifecycleCoordinator.isOpenStillCurrent(slotId, openToken)
                    }
                    if (!stillCurrent) return@withContext
                    val previousHolder = synchronized(stateLock) { slotHolders.remove(slotId) }
                    previousHolder?.let { disposeHolder(it) }
                    val msg = AppLocaleContext.wrap(appContext).getString(R.string.err_channel_could_not_play)
                    emitOpenFailure(slotId, config, PlaybackErrorCode.UNAVAILABLE, msg)
                }
                return
            }

            val previousHolder = withContext(Dispatchers.Main.immediate) {
                val stillCurrent = synchronized(stateLock) {
                    lifecycleCoordinator.isOpenStillCurrent(slotId, openToken)
                }
                if (!stillCurrent) return@withContext null
                val prev = synchronized(stateLock) {
                    slotHolders.remove(slotId)
                }
                prev?.also { disposeHolder(it) }
            }
            if (previousHolder != null) {
                withContext(Dispatchers.IO) {
                    previousHolder.nativeExecutor.awaitQuiesce(timeoutMs = 500L)
                }
            }

            // Probe Bluetooth output sink, direct audio profiles, DeviceProfile tier, and timeshift
            // cache directory off the Main thread before creating libmpv.
            val envSnapshot = withContext(Dispatchers.IO) {
                val audioProbe = probeDirectAudioCapabilities(appContext, config.engineConfig)
                val tier = DeviceProfile.tier(appContext)
                val hwCodecs = probeDeviceHwdecCodecs(appContext)
                val timeshiftDir = if (config.isLive &&
                    config.engineConfig.liveTimeshiftSec > 0 &&
                    !config.bypassVodDiskCache &&
                    !DeviceProfile.isFdPressureHigh()
                ) {
                    val budget = DeviceProfile.budgetedDiskCacheBytes(
                        cacheDir = appContext.cacheDir,
                        maxCapBytes = 256L * 1024L * 1024L,
                    )
                    if (budget >= 32L * 1024L * 1024L) {
                        File(appContext.cacheDir, "$TIMESHIFT_DIR_NAME/slot_${slotId}_${System.nanoTime()}").apply {
                            runCatching { mkdirs() }
                        }.takeIf { it.isDirectory }?.also { registerActiveTimeshiftDir(it) }
                    } else {
                        null
                    }
                } else {
                    null
                }
                OpenEnvSnapshot(
                    audioProbe = audioProbe,
                    memoryTier = tier,
                    hwdecCodecs = hwCodecs,
                    timeshiftDir = timeshiftDir,
                )
            }

            try {
                withContext(Dispatchers.Main.immediate) {
                    val stillCurrent = synchronized(stateLock) {
                        lifecycleCoordinator.isOpenStillCurrent(slotId, openToken)
                    }
                    if (!stillCurrent) {
                        envSnapshot.timeshiftDir?.let { dir ->
                            unregisterActiveTimeshiftDir(dir)
                            cleanupScope.launch { runCatching { dir.deleteRecursively() } }
                        }
                        return@withContext
                    }

                    val normalizedEngineCfg = config.engineConfig.normalized()
                    val initialStage = selectInitialAudioPassthroughStage(
                        config = normalizedEngineCfg,
                        bluetoothAudioActive = envSnapshot.audioProbe.bluetoothAudioActive,
                        supportsIec192k8ch = envSnapshot.audioProbe.supportsIec192k8ch,
                        supportsRawDirectBitstream = envSnapshot.audioProbe.supportsRawDirectBitstream,
                    )
                    val initialVo = if (normalizedEngineCfg.doviProfile7Mode != DoviProfile7Mode.FORCE_HDR10 &&
                        envSnapshot.memoryTier != DeviceMemoryTier.LOW
                    ) {
                        "gpu-next"
                    } else {
                        "gpu"
                    }
                    val initialPicture = globalPictureControls.clamped()
                    val initialLoudness = if (config.loudnessMode != BroadcastLoudnessMode.OFF) {
                        config.loudnessMode
                    } else if (normalizedEngineCfg.broadcastLoudnessMode != BroadcastLoudnessMode.OFF) {
                        normalizedEngineCfg.broadcastLoudnessMode
                    } else {
                        globalLoudnessMode
                    }

                    val gen = nextPrepGen.getAndIncrement()
                    val nativeExecutor = MpvSerialExecutor(slotId, gen)
                    val preInitOptions = buildRuntimeMpvOptions(
                        request = request,
                        config = config,
                        audioAttemptStage = initialStage,
                        caBundlePath = caBundlePath,
                        bluetoothAudioActive = envSnapshot.audioProbe.bluetoothAudioActive,
                        memoryTier = envSnapshot.memoryTier,
                        useGpuNext = initialVo == "gpu-next",
                        hwdecCodecs = envSnapshot.hwdecCodecs,
                        pictureControls = initialPicture,
                        loudnessMode = initialLoudness,
                        timeshiftCacheDir = envSnapshot.timeshiftDir?.absolutePath,
                    ).apply {
                        // Never install per-request network headers/referrer/user-agent/stream-lavf-o before redirect resolution.
                        keys.removeAll(RUNTIME_NETWORK_OPTION_KEYS_SET)
                    }
                    val audioOnly = backgroundAudioOnly
                    val destroyedMpv = java.util.concurrent.atomic.AtomicBoolean(false)
                    fun cleanupTimeshiftDir() {
                        envSnapshot.timeshiftDir?.let { dir ->
                            unregisterActiveTimeshiftDir(dir)
                            runCatching { dir.deleteRecursively() }
                        }
                    }

                    val createdMpv = try {
                        withContext(Dispatchers.IO) {
                            nativeExecutor.executeSuspend(
                                onDropped = { droppedMpv ->
                                    val disposedHere = nativeExecutor.dispose(
                                        quiesce = {},
                                        destroy = {
                                            if (droppedMpv != null && destroyedMpv.compareAndSet(false, true)) {
                                                runCatching { droppedMpv.destroy() }
                                            }
                                            cleanupTimeshiftDir()
                                        },
                                    )
                                    if (!disposedHere && droppedMpv != null && destroyedMpv.compareAndSet(false, true)) {
                                        runCatching { droppedMpv.destroy() }
                                    }
                                },
                            ) {
                                val instance = MPVLib.create(appContext) ?: return@executeSuspend null
                                for ((k, v) in preInitOptions) {
                                    instance.setOptionString(k, v)
                                }
                                if (audioOnly) {
                                    instance.setOptionString("vid", "no")
                                }
                                val ok = runCatching {
                                    instance.init()
                                    true
                                }.getOrDefault(false)
                                if (!ok) {
                                    runCatching { instance.destroy() }
                                    null
                                } else {
                                    instance
                                }
                            }
                        }
                    } catch (c: CancellationException) {
                        nativeExecutor.dispose(
                            quiesce = {},
                            destroy = {
                                cleanupTimeshiftDir()
                            },
                        )
                        throw c
                    }

                    val stillCurrentAfterInit = synchronized(stateLock) {
                        lifecycleCoordinator.isOpenStillCurrent(slotId, openToken)
                    }
                    if (!stillCurrentAfterInit) {
                        nativeExecutor.dispose(
                            quiesce = {},
                            destroy = {
                                if (createdMpv != null && destroyedMpv.compareAndSet(false, true)) {
                                    runCatching { createdMpv.destroy() }
                                }
                                cleanupTimeshiftDir()
                            },
                        )
                        return@withContext
                    }

                    if (createdMpv == null) {
                        nativeExecutor.dispose(
                            quiesce = {},
                            destroy = {
                                envSnapshot.timeshiftDir?.let { dir ->
                                    unregisterActiveTimeshiftDir(dir)
                                    runCatching { dir.deleteRecursively() }
                                }
                            },
                        )
                        val msg = AppLocaleContext.wrap(appContext).getString(R.string.err_channel_could_not_play)
                        emitOpenFailure(slotId, config, PlaybackErrorCode.UNAVAILABLE, msg)
                        return@withContext
                    }

                    val requestedDecoder = config.videoDecoderOverride ?: normalizedEngineCfg.videoDecoderMode
                    val startPos = config.startPositionMs?.takeIf {
                        it > 0L && it != C.TIME_UNSET && it != PlaybackConstants.TIME_UNSET
                    } ?: PlaybackConstants.TIME_UNSET

                    val holder = MpvSlotHolder(
                        slotId = slotId,
                        prepGen = gen,
                        openToken = openToken,
                        requiresLease = request.quota != null,
                        mpv = createdMpv,
                        nativeExecutor = nativeExecutor,
                        channelId = config.channelId.ifBlank { "slot-$slotId" },
                        streamUrl = request.url,
                        isLive = config.isLive,
                        isMultiView = config.isMultiView,
                        playWhenReady = config.playWhenReady,
                        status = SlotPlaybackStatus.BUFFERING,
                        isBuffering = true,
                        audioGainPercent = normalizedEngineCfg.clampedAudioGainPercent,
                        loudnessMode = initialLoudness,
                        pictureControls = initialPicture,
                        audioDelayMs = normalizedEngineCfg.audioSyncOffsetMs.coerceIn(-1000, 1000).toLong(),
                        captionOffsetMs = globalCaptionOffsetMs,
                        pendingSeekMs = startPos,
                        aspectMode = config.aspectMode,
                        decoderMode = requestedDecoder,
                        activeVo = initialVo,
                        engineConfig = normalizedEngineCfg,
                        audioStage = initialStage,
                        bluetoothAudioActive = envSnapshot.audioProbe.bluetoothAudioActive,
                        memoryTier = envSnapshot.memoryTier,
                        timeshiftDir = envSnapshot.timeshiftDir,
                        enableMediaSession = config.enableMediaSession,
                    )
                    var registered = false
                    var boundSurface: SurfaceView? = null
                    synchronized(stateLock) {
                        if (lifecycleCoordinator.isOpenStillCurrent(slotId, openToken)) {
                            slotHolders[slotId] = holder
                            boundSurface = attachedSurfaces[slotId]
                            registered = true
                        }
                    }
                    if (!registered) {
                        disposeHolder(holder)
                        return@withContext
                    }
                    val bgNow = backgroundAudioOnly
                    if (bgNow != audioOnly) {
                        holder.nativeExecutor.submit {
                            resolveForegroundRestoreVo(bgNow, holder.nativeSurfaceAttached, holder.activeVo)?.let { vo ->
                                holder.mpv.setPropertyString("vo", vo)
                            }
                            holder.mpv.setPropertyString("vid", if (bgNow) "no" else "auto")
                        }
                    }
                    createAndPublishMediaSessionIfEligible(holder)
                    attachMpvObservers(holder)
                    applyAspectMode(holder)
                    applyAudioFiltersAndVolume(holder)
                    applyPictureControlsNativeAsync(holder)
                    applyVideoFiltersNativeAsync(holder)
                    updateAudioFocusForActiveHolders()

                    boundSurface?.let { attachSurfaceToHolder(holder, it) }
                    publishSlotState(holder)
                    listeners.forEach { it.onPoolChanged() }

                    val quota = request.quota
                    if (quota != null) {
                        val acquired = StreamCapacity.device.watch(
                            holder,
                            quota,
                            isAudible = { holder.playWhenReady && holder.volumeFactor > 0f },
                        ) {
                            runOnMain {
                                val isCurrent = synchronized(stateLock) { slotHolders[slotId] === holder }
                                if (isCurrent && !holder.isDisposedOrDestroying()) {
                                    holder.stoppingIntentionally = true
                                    holder.openJob?.cancel()
                                    holder.openJob = null
                                    releaseHolderMediaSession(holder)
                                    val dirToDelete = holder.timeshiftDir.also { holder.timeshiftDir = null }
                                    holder.nativeExecutor.submit {
                                        runCatching { holder.mpv.command(arrayOf("stop")) }
                                        if (dirToDelete != null) {
                                            runCatching { holder.mpv.setOptionString("demuxer-cache-dir", "") }
                                            runCatching { holder.mpv.setOptionString("cache-on-disk", "no") }
                                            cleanupScope.launch {
                                                unregisterActiveTimeshiftDir(dirToDelete)
                                                runCatching { dirToDelete.deleteRecursively() }
                                            }
                                        }
                                    }
                                    val msg = AppLocaleContext.wrap(appContext).getString(R.string.err_recording_handoff)
                                    failActiveHolder(holder, PlaybackErrorCode.RECORDING_HANDOFF, msg)
                                }
                            }
                        }
                        if (!acquired) {
                            val msg = AppLocaleContext.wrap(appContext).getString(R.string.err_provider_conn_limit)
                            failActiveHolder(holder, PlaybackErrorCode.UNAVAILABLE, msg)
                            return@withContext
                        }
                    }

                    holder.openJob = scope.launch {
                        val resolvedResult = if (!hasPortalResolver) {
                            Result.success(request)
                        } else {
                            withContext(Dispatchers.IO) {
                                com.dialbird.app.data.config.runSuspendCatching {
                                    SyncRequests.run { request.materializeAsync() }
                                }
                            }
                        }
                        val stillValid = isActive && !holder.isDisposedOrDestroying() && synchronized(stateLock) {
                            slotHolders[slotId] === holder && lifecycleCoordinator.isOpenStillCurrent(slotId, openToken)
                        }
                        if (!stillValid) return@launch

                        val resolved = resolvedResult.getOrElse { err ->
                            val transportErr = CredentialTransportException.find(err)
                            val localized = AppLocaleContext.wrap(appContext)
                            val code = if (transportErr != null) {
                                PlaybackErrorCode.TRANSPORT_BLOCKED
                            } else {
                                PlaybackErrorCode.UNAVAILABLE
                            }
                            val msg = transportErr?.message?.takeIf { it.isNotBlank() }
                                ?: localized.getString(R.string.err_portal_open_channel)
                            failActiveHolder(holder, code, msg)
                            return@launch
                        }

                        val resolvedIsVerifiedLocal = !hasPortalResolver &&
                            MpvStreamSecurity.isVerifiedLocalFileUrl(appContext, resolved.url)
                        if (!MpvStreamSecurity.isAllowedPlaybackUrl(resolved.url, isVerifiedLocalFile = resolvedIsVerifiedLocal)) {
                            val msg = AppLocaleContext.wrap(appContext).getString(R.string.err_channel_could_not_play)
                            failActiveHolder(holder, PlaybackErrorCode.UNAVAILABLE, msg)
                            return@launch
                        }

                        var activeSmbProxyUrl: String? = null
                        var logicalStreamUrl = resolved.url
                        var playbackRequestForLoad = resolved
                        var skipExternalRedirectValidation = false

                        if (PlexSmbUri.isAnySmbUri(resolved.url)) {
                            val proxyUrl = withContext(Dispatchers.IO) {
                                resolveSmbLoopbackUrlOffMain(resolved)
                            }
                            val stillValidAfterSmb = isActive && !holder.isDisposedOrDestroying() && synchronized(stateLock) {
                                slotHolders[slotId] === holder && lifecycleCoordinator.isOpenStillCurrent(slotId, openToken)
                            }
                            if (!stillValidAfterSmb) {
                                revokeSmbLoopbackRoute(proxyUrl)
                                return@launch
                            }
                            if (!proxyUrl.isNullOrBlank()) {
                                activeSmbProxyUrl = proxyUrl
                                skipExternalRedirectValidation = true
                                playbackRequestForLoad = resolved.copy(
                                    url = proxyUrl,
                                    headers = emptyMap(),
                                )
                            } else {
                                val fallbackHttpUrl = resolved.headers[IptvPlayerPool.PLEX_SMB_FALLBACK_URL_HEADER]
                                    ?.trim()
                                    ?.takeIf { it.isNotEmpty() && MpvStreamSecurity.isHttpOrHttpsUrl(it) }
                                if (fallbackHttpUrl != null) {
                                    playbackRequestForLoad = resolved.copy(
                                        url = fallbackHttpUrl,
                                        headers = resolved.headers - IptvPlayerPool.PLEX_SMB_FALLBACK_URL_HEADER,
                                        resolvePortalLink = null,
                                        resolvePortalLinkSuspend = null,
                                    )
                                    logicalStreamUrl = fallbackHttpUrl
                                } else {
                                    val msg = AppLocaleContext.wrap(appContext).getString(R.string.err_channel_could_not_play)
                                    failActiveHolder(holder, PlaybackErrorCode.UNAVAILABLE, msg)
                                    return@launch
                                }
                            }
                        }

                        val (finalRequest, validatedSubs) = if (skipExternalRedirectValidation) {
                            val subMainRequest = resolveSubtitleValidationRequest(
                                resolved = resolved,
                                playbackRequestForLoad = playbackRequestForLoad,
                            )
                            val subs = withContext(Dispatchers.IO) {
                                validateExternalSubtitlesOffMain(
                                    subtitles = config.activeSubtitles,
                                    mainRequest = subMainRequest,
                                    mainIsVerifiedLocal = false,
                                )
                            }
                            playbackRequestForLoad to subs
                        } else {
                            // Guard all HTTP/HTTPS streams against SSRF and cross-origin redirect credential disclosure.
                            val redirectResult = withContext(Dispatchers.IO) {
                                MpvStreamSecurity.resolveAuthenticatedRedirects(
                                    request = playbackRequestForLoad,
                                    isLive = config.isLive,
                                    isVerifiedLocalFile = resolvedIsVerifiedLocal,
                                )
                            }
                            val stillValidAfterRedirect = isActive && !holder.isDisposedOrDestroying() && synchronized(stateLock) {
                                slotHolders[slotId] === holder && lifecycleCoordinator.isOpenStillCurrent(slotId, openToken)
                            }
                            if (!stillValidAfterRedirect) return@launch

                            val resolvedFinal = when (redirectResult) {
                                is MpvStreamSecurity.RedirectResolutionResult.Success -> redirectResult.request
                                is MpvStreamSecurity.RedirectResolutionResult.Blocked -> {
                                    val transportErr = redirectResult.cause?.let { CredentialTransportException.find(it) }
                                    val code = if (transportErr != null) {
                                        PlaybackErrorCode.TRANSPORT_BLOCKED
                                    } else {
                                        PlaybackErrorCode.UNAVAILABLE
                                    }
                                    val msg = transportErr?.message?.takeIf { it.isNotBlank() }
                                        ?: AppLocaleContext.wrap(appContext).getString(R.string.err_channel_could_not_play)
                                    failActiveHolder(holder, code, msg)
                                    return@launch
                                }
                            }
                            val subs = withContext(Dispatchers.IO) {
                                validateExternalSubtitlesOffMain(
                                    subtitles = config.activeSubtitles,
                                    mainRequest = resolvedFinal,
                                    mainIsVerifiedLocal = resolvedIsVerifiedLocal,
                                )
                            }
                            logicalStreamUrl = resolvedFinal.url
                            resolvedFinal to subs
                        }

                        val stillValidAfterSubValidation = isActive && !holder.isDisposedOrDestroying() && synchronized(stateLock) {
                            slotHolders[slotId] === holder && lifecycleCoordinator.isOpenStillCurrent(slotId, openToken)
                        }
                        if (!stillValidAfterSubValidation) {
                            revokeSmbLoopbackRoute(activeSmbProxyUrl)
                            return@launch
                        }

                        if (!skipExternalRedirectValidation &&
                            MpvStreamSecurity.isHttpsUrl(finalRequest.url) &&
                            caBundlePath.isNullOrBlank()
                        ) {
                            val msg = AppLocaleContext.wrap(appContext).getString(R.string.err_channel_could_not_play)
                            failActiveHolder(holder, PlaybackErrorCode.UNAVAILABLE, msg)
                            return@launch
                        }

                        holder.activeSmbProxyUrl?.takeIf { it != activeSmbProxyUrl }?.let(::revokeSmbLoopbackRoute)
                        holder.activeSmbProxyUrl = activeSmbProxyUrl
                        holder.validatedExternalSubtitles = validatedSubs
                        holder.streamUrl = logicalStreamUrl
                        val (rewrittenUrl, _) = if (skipExternalRedirectValidation) {
                            finalRequest.url to null
                        } else {
                            rewritePlexDirectForMpv(finalRequest.url)
                        }
                        val resolvedOpts = buildRuntimeMpvOptions(
                            request = finalRequest,
                            config = config,
                            audioAttemptStage = holder.audioStage,
                            caBundlePath = caBundlePath,
                            bluetoothAudioActive = holder.bluetoothAudioActive,
                            memoryTier = holder.memoryTier,
                            useGpuNext = holder.activeVo == "gpu-next",
                            hwdecCodecs = envSnapshot.hwdecCodecs,
                            pictureControls = holder.pictureControls,
                            loudnessMode = holder.loudnessMode,
                            timeshiftCacheDir = holder.timeshiftDir?.absolutePath,
                        )
                        val playWhenReady = holder.playWhenReady
                        val hasPendingResumeSeek = !holder.isLive &&
                            holder.pendingSeekMs > 0L &&
                            holder.pendingSeekMs != C.TIME_UNSET &&
                            holder.pendingSeekMs != PlaybackConstants.TIME_UNSET
                        holder.nativeExecutor.submit {
                            // Apply (and reset any stale) per-request runtime network/header/TLS options after resolution.
                            for (key in RUNTIME_NETWORK_OPTION_KEYS) {
                                runCatching { holder.mpv.setOptionString(key, resolvedOpts[key] ?: "") }
                            }
                            val shouldPauseAtLoad = !playWhenReady ||
                                hasPendingResumeSeek ||
                                ((!holder.isMultiView || holder.volumeFactor > 0f) && !hasAudioFocus)
                            runCatching { holder.mpv.setPropertyBoolean("pause", shouldPauseAtLoad) }
                            config.mpvSubtitleSelection?.let { sid ->
                                runCatching { holder.mpv.setPropertyString("sid", sid) }
                            }
                            runCatching { holder.mpv.command(arrayOf("loadfile", rewrittenUrl, "replace")) }
                        }
                        publishSlotState(holder)

                        val hwEnabled = holder.decoderMode != VideoDecoderMode.SOFTWARE
                        holder.swFallbackJob?.cancel()
                        if (hwEnabled && holder.playWhenReady && !holder.swFallbackAttempted) {
                            holder.swFallbackJob = scope.launch {
                                delay(10_000L)
                                val active = synchronized(stateLock) { slotHolders[slotId] === holder }
                                if (!active || holder.isDisposedOrDestroying() || holder.swFallbackAttempted) {
                                    return@launch
                                }
                                val metrics = withContext(Dispatchers.IO) {
                                    holder.nativeExecutor.executeSuspend { readVideoMetricsNative(holder.mpv) }
                                }
                                val stillActive = synchronized(stateLock) { slotHolders[slotId] === holder }
                                if (!stillActive || holder.isDisposedOrDestroying() || holder.swFallbackAttempted) {
                                    return@launch
                                }
                                if (metrics != null) {
                                    applyVideoMetricsAndNotify(holder, metrics)
                                }
                                if (holder.videoWidth > 0 ||
                                    holder.firstFrameRendered ||
                                    (holder.status == SlotPlaybackStatus.READY && holder.isPlaying && holder.lastKnownPositionMs > 0L) ||
                                    holder.status == SlotPlaybackStatus.ERROR ||
                                    holder.status == SlotPlaybackStatus.IDLE
                                ) {
                                    return@launch
                                }
                                holder.swFallbackAttempted = true
                                holder.decoderMode = VideoDecoderMode.SOFTWARE
                                holder.nativeExecutor.submit {
                                    holder.mpv.setPropertyString("hwdec", "no")
                                }
                                publishSlotState(holder)
                            }
                        }
                    }
                }
            } catch (c: CancellationException) {
                if (synchronized(stateLock) { slotHolders[slotId]?.timeshiftDir !== envSnapshot.timeshiftDir }) {
                    envSnapshot.timeshiftDir?.let { dir ->
                        unregisterActiveTimeshiftDir(dir)
                        cleanupScope.launch { runCatching { dir.deleteRecursively() } }
                    }
                }
                throw c
            }
        }

        override fun play() {
            runOnMain {
                val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return@runOnMain
                if (holder.isDisposedOrDestroying()) return@runOnMain
                audioFocusTracker.clearTransientPause(slotId)
                holder.playWhenReady = true
                updateAudioFocusForActiveHolders()
                if (holder.playWhenReady) {
                    holder.nativeExecutor.submit {
                        holder.mpv.setPropertyBoolean("pause", false)
                    }
                    if (holder.hasMediaItem && !holder.isBuffering) {
                        holder.isPlaying = true
                        startTelemetryJob(holder)
                    }
                }
                publishSlotState(holder)
            }
        }

        override fun pause() {
            runOnMain {
                val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return@runOnMain
                if (holder.isDisposedOrDestroying()) return@runOnMain
                audioFocusTracker.clearTransientPause(slotId)
                holder.playWhenReady = false
                holder.isPlaying = false
                holder.telemetryJob?.cancel()
                holder.telemetryJob = null
                holder.smoothnessDetector.reset(nowMs = SystemClock.elapsedRealtime())
                holder.nativeExecutor.submit {
                    holder.mpv.setPropertyBoolean("pause", true)
                }
                updateAudioFocusForActiveHolders()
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
                holder.lastKnownPositionMs = targetMs
                holder.interruptOutputObservation()
                holder.smoothnessDetector.reset(nowMs = SystemClock.elapsedRealtime())
                val targetSec = String.format(Locale.US, "%.3f", targetMs / 1000.0)
                holder.nativeExecutor.submit {
                    holder.mpv.command(arrayOf("seek", targetSec, "absolute+exact"))
                }
                publishSlotState(holder)
            }
        }

        override fun stop() {
            stop(clearItems = true)
        }

        override fun stop(clearItems: Boolean) {
            runOnMain {
                val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return@runOnMain
                if (holder.isDisposedOrDestroying()) return@runOnMain
                holder.stoppingIntentionally = true
                holder.openJob?.cancel()
                holder.openJob = null
                holder.swFallbackJob?.cancel()
                holder.swFallbackJob = null
                holder.telemetryJob?.cancel()
                holder.telemetryJob = null
                audioFocusTracker.clearTransientPause(slotId)
                StreamCapacity.device.release(holder)
                holder.activeSmbProxyUrl?.let { proxyUrl ->
                    holder.activeSmbProxyUrl = null
                    revokeSmbLoopbackRoute(proxyUrl)
                }
                holder.playWhenReady = false
                holder.isPlaying = false
                holder.isBuffering = false
                holder.status = SlotPlaybackStatus.IDLE
                if (holder.lastAppliedSurfaceFrameRate > 0f) {
                    resetSurfaceFrameRate(holder.attachedSurfaceView?.holder?.surface)
                    holder.lastAppliedSurfaceFrameRate = 0f
                }
                val dirToDelete = if (clearItems) {
                    holder.hasMediaItem = false
                    releaseHolderMediaSession(holder)
                    holder.timeshiftDir.also { holder.timeshiftDir = null }
                } else {
                    null
                }
                holder.nativeExecutor.submit {
                    runCatching { holder.mpv.command(arrayOf("stop")) }
                    if (dirToDelete != null) {
                        runCatching { holder.mpv.setOptionString("demuxer-cache-dir", "") }
                        runCatching { holder.mpv.setOptionString("cache-on-disk", "no") }
                        cleanupScope.launch {
                            unregisterActiveTimeshiftDir(dirToDelete)
                            runCatching { dirToDelete.deleteRecursively() }
                        }
                    }
                }
                updateAudioFocusForActiveHolders()
                publishSlotState(holder)
            }
        }

        override fun setVolume(volume: Float) {
            val clamped = volume.coerceIn(0f, 1f)
            runOnMain {
                val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return@runOnMain
                holder.volumeFactor = clamped
                applyEffectiveVolume(holder)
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
                holder.sessionPlayer?.refreshSessionState()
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
                holder.loudnessMode = mode
                applyAudioFiltersAndVolume(holder)
            }
        }

        override fun setAudioGainPercent(percent: Int) {
            val clamped = PlaybackConstants.clampAudioGainPercent(percent)
            runOnMain {
                val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return@runOnMain
                if (holder.isDisposedOrDestroying()) return@runOnMain
                holder.audioGainPercent = clamped
                applyAudioFiltersAndVolume(holder)
                publishSlotState(holder)
            }
        }

        override fun selectTrack(type: TrackType, trackId: String?) {
            runOnMain {
                val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return@runOnMain
                if (holder.isDisposedOrDestroying()) return@runOnMain
                val ar = holder.displayAspectRatio
                holder.nativeExecutor.submit {
                    when (type) {
                        TrackType.AUDIO -> {
                            val id = trackId?.toIntOrNull()
                            runCatching {
                                if (id != null && id > 0) {
                                    holder.mpv.setPropertyInt("aid", id)
                                } else {
                                    holder.mpv.setPropertyString("aid", "auto")
                                }
                            }
                        }
                        TrackType.TEXT -> {
                            val id = trackId?.toIntOrNull()
                            runCatching {
                                if (id != null && id > 0) {
                                    holder.mpv.setPropertyInt("sid", id)
                                } else {
                                    holder.mpv.setPropertyString("sid", "no")
                                }
                            }
                        }
                        TrackType.VIDEO -> Unit
                    }
                    val parsed = parseTracksFromMpvNative(holder.mpv, ar)
                    runOnMain {
                        if (holder.isDisposedOrDestroying()) return@runOnMain
                        if (parsed != null) {
                            holder.audioTracks = parsed.audioTracks
                            holder.audioOnly = parsed.audioOnly
                            if (!holder.audioOnly) holder.radioConfirmed = false
                            holder.audioOutput = null
                            holder.subtitleTracks = MpvTrackList.attachSidecarRoles(parsed.subtitleTracks, holder.validatedExternalSubtitles)
                            holder.audioObjectFormat = parsed.audioObjectFormat
                            holder.isImaxEnhanced = parsed.isImaxEnhanced
                        }
                        publishSlotState(holder)
                    }
                }
            }
        }

        override fun setVideoDecoderOverride(mode: VideoDecoderMode?) {
            runOnMain {
                val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return@runOnMain
                if (holder.isDisposedOrDestroying()) return@runOnMain
                val resolvedMode = mode ?: VideoDecoderMode.HARDWARE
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
            return holder.lastKnownPositionMs.takeIf { it >= 0L }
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

        override fun ownsCapacityLease(): Boolean {
            val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return false
            return StreamCapacity.device.owns(holder)
        }

        override fun snapshotDiagnostics(): StreamDiagnosticsSnapshot {
            val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return StreamDiagnosticsSnapshot.EMPTY
            if (holder.isDisposedOrDestroying()) return StreamDiagnosticsSnapshot.EMPTY
            val thermalStatus = runCatching {
                appContext.getSystemService(PowerManager::class.java)?.currentThermalStatus ?: 0
            }.getOrDefault(0)
            val vCodec = holder.cachedVideoCodec
            val vBitrateKbps = holder.cachedVideoBitrateKbps
            val aCodec = holder.cachedAudioCodec
            val aCodecFull = holder.cachedAudioCodecFull
            val aChannels = holder.cachedAudioChannels
            val aRate = holder.cachedAudioSampleRateHz
            val dropFrame = holder.cachedDroppedFrames
            val cacheSec = holder.lastKnownBufferSec
            val hwdecCurrent = holder.cachedHwdecCurrent
            val decoder = when {
                hwdecCurrent.equals("no", ignoreCase = true) -> "SW"
                hwdecCurrent.isBlank() -> "—"
                else -> hwdecCurrent
            }
            val decLabel = "$BACKEND_NAME ($decoder · ${holder.activeVo})"
            val (objFmt, imax) = if (holder.audioObjectFormat.isNotBlank() || holder.isImaxEnhanced) {
                holder.audioObjectFormat to holder.isImaxEnhanced
            } else {
                classifyMpvAudioObjectAndImax(
                    audioCodec = aCodec,
                    audioCodecDesc = aCodecFull,
                    trackTitle = "",
                    mediaTitle = holder.cachedMediaTitle,
                    aspectRatio = holder.displayAspectRatio,
                )
            }
            return StreamDiagnosticsSnapshot(
                videoWidth = holder.videoWidth,
                videoHeight = holder.videoHeight,
                frameRate = holder.videoFpsFloat,
                videoMime = if (vCodec.isNotEmpty()) "video/$vCodec" else "",
                videoCodec = vCodec,
                videoBitrateKbps = vBitrateKbps,
                bitrateEstimated = false,
                audioMime = if (aCodec.isNotEmpty()) "audio/$aCodec" else "",
                audioChannels = aChannels,
                audioOutput = holder.audioOutput.takeIf { holder.isPlaying && holder.playbackRestarted },
                audioSampleRateHz = aRate,
                bufferedDurationMs = (cacheSec.coerceAtLeast(0.0) * 1000.0).toLong(),
                droppedFrames = dropFrame.coerceAtLeast(0),
                decoderMode = decLabel,
                isLive = holder.isLive,
                playbackSpeed = holder.playbackSpeed,
                hdrFormat = holder.hdrFormat,
                rebufferCount = holder.rebufferCount,
                hdr10PlusPresent = holder.hdr10PlusPresent,
                dolbyVisionProfile = holder.dolbyVisionProfile,
                audioObjectFormat = objFmt,
                isImaxEnhanced = imax,
                thermalStatus = thermalStatus,
            )
        }
    }

    private fun validateExternalSubtitlesOffMain(
        subtitles: List<com.dialbird.app.player.api.ExternalSubtitleConfig>,
        mainRequest: ResolvedPlaybackRequest,
        mainIsVerifiedLocal: Boolean,
    ): List<com.dialbird.app.player.api.ExternalSubtitleConfig> = validateExternalSubtitles(
        subtitles = subtitles,
        mainRequest = mainRequest,
        mainIsVerifiedLocal = mainIsVerifiedLocal,
        isVerifiedLocalFile = { url -> MpvStreamSecurity.isVerifiedLocalFileUrl(appContext, url) },
    )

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

        fun isTransientPaused(slotId: Int): Boolean = slotId in pausedByTransientAudioFocus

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

    private data class OpenEnvSnapshot(
        val audioProbe: DirectAudioProbeResult,
        val memoryTier: DeviceMemoryTier,
        val hwdecCodecs: String,
        val timeshiftDir: File?,
    )

    internal data class MpvHdrInfo(
        val hdrFormat: String,
        val dolbyVisionProfile: Int,
        val hdr10PlusPresent: Boolean,
    )

    companion object {
        const val BACKEND_NAME = "libmpv"

        internal fun resolveForegroundRestoreVo(
            backgroundAudioOnly: Boolean,
            nativeSurfaceAttached: Boolean,
            activeVo: String,
        ): String? = if (!backgroundAudioOnly && nativeSurfaceAttached) activeVo else null

        internal fun resolveSubtitleValidationRequest(
            resolved: ResolvedPlaybackRequest,
            playbackRequestForLoad: ResolvedPlaybackRequest,
        ): ResolvedPlaybackRequest {
            val subOriginUrl = resolved.headers[IptvPlayerPool.PLEX_SMB_FALLBACK_URL_HEADER]
                ?.trim()
                ?.takeIf { it.isNotEmpty() && MpvStreamSecurity.isHttpOrHttpsUrl(it) }
            return if (subOriginUrl != null) {
                resolved.copy(url = subOriginUrl, headers = emptyMap())
            } else {
                playbackRequestForLoad
            }
        }

        internal fun validateExternalSubtitles(
            subtitles: List<com.dialbird.app.player.api.ExternalSubtitleConfig>,
            mainRequest: ResolvedPlaybackRequest,
            mainIsVerifiedLocal: Boolean,
            isVerifiedLocalFile: (String) -> Boolean = { false },
            subtitleHttpClient: okhttp3.OkHttpClient = MpvStreamSecurity.defaultRedirectProbeClient,
        ): List<com.dialbird.app.player.api.ExternalSubtitleConfig> {
            if (subtitles.isEmpty()) return emptyList()
            val result = ArrayList<com.dialbird.app.player.api.ExternalSubtitleConfig>(subtitles.size)
            val mainOrigin = mainRequest.url.toHttpUrlOrNull()
            fun sharesOrigin(url: String): Boolean = mainOrigin != null &&
                url.toHttpUrlOrNull()?.let { MpvStreamSecurity.isSameOrigin(mainOrigin, it) } == true
            val privateHeaders = StreamUrlResolver.hasPrivateHeaders(mainRequest.headers) ||
                MpvStreamSecurity.hasSensitiveAuthHeaders(mainRequest.headers)
            val mainVerifyHost = rewritePlexDirectForMpv(mainRequest.url).second
            val hasGlobalRequestHeaders = mainRequest.headers.any { (k, _) ->
                !k.equals("User-Agent", ignoreCase = true) &&
                    !k.equals(IptvPlayerPool.PLEX_SMB_FALLBACK_URL_HEADER, ignoreCase = true)
            }
            val requireSameOrigin = privateHeaders || hasGlobalRequestHeaders || !mainVerifyHost.isNullOrBlank()
            for (sub in subtitles) {
                val sameOrigin = sharesOrigin(sub.url)
                val isVerifiedLocalSub = mainIsVerifiedLocal && isVerifiedLocalFile(sub.url)
                val validation = MpvStreamSecurity.validateExternalSubtitleUrl(
                    rawUrl = sub.url,
                    allowPrivateLan = mainRequest.allowPrivateLan && sameOrigin,
                    isVerifiedLocalSubtitle = isVerifiedLocalSub,
                    userAgent = mainRequest.userAgent,
                    headers = if (sameOrigin) mainRequest.headers else emptyMap(),
                    httpClient = subtitleHttpClient,
                )
                if (validation is MpvStreamSecurity.RedirectResolutionResult.Success) {
                    if (!requireSameOrigin || isVerifiedLocalSub || sharesOrigin(validation.request.url)) {
                        result.add(sub.copy(url = validation.request.url))
                    }
                }
            }
            return result
        }
        private const val TIMESHIFT_DIR_NAME = "mpv_timeshift"
        private const val TELEMETRY_POLL_INTERVAL_MS = 1_000L
        private const val DEFAULT_SUB_MARGIN_Y = 58
        private const val DEFAULT_HWDEC_CODECS = "h264,hevc,vp9,av1,mpeg2video"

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

        /**
         * Sheds live libmpv demuxer cache across all active [AndroidMpvPlaybackEngine] instances
         * when Android signals memory pressure (`TRIM_MEMORY_RUNNING_LOW` / `CRITICAL` / higher).
         */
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

        private val RUNTIME_NETWORK_OPTION_KEYS = listOf(
            "user-agent",
            "referrer",
            "http-header-fields",
            "stream-lavf-o",
            "demuxer-lavf-o",
            "tls-verify",
            "tls-ca-file",
        )
        private val RUNTIME_NETWORK_OPTION_KEYS_SET = RUNTIME_NETWORK_OPTION_KEYS.toSet()

        private val MPV_HTTP_STATUS_PATTERNS = listOf(
            Regex("""\bHTTP\s+error\s+(\d{3})\b""", RegexOption.IGNORE_CASE),
            Regex("""\bServer\s+returned\s+(\d{3})\b""", RegexOption.IGNORE_CASE),
            Regex("""\bHTTP/\d(?:\.\d)?\s+(\d{3})\b""", RegexOption.IGNORE_CASE),
            Regex("""\bhttp[_ ]?(?:status|code)\s*[:= ]\s*(\d{3})\b""", RegexOption.IGNORE_CASE),
        )

        private val DV_PROFILE_REGEX = Regex(
            """(?:dv(?:he|h1|av|a1)|dav1)\.(\d{2})|\bp(?:rofile)?[\s._-]*(\d{1,2})(?:\.\d+)?\b""",
            RegexOption.IGNORE_CASE,
        )

        private val COOKIE_NAME_RE = Regex("""^[!#$%&'*+\-.^_`|~0-9A-Za-z]+$""")

        /**
         * FFmpeg `cookies` AVOption value (Set-Cookie lines separated by newlines) for the playlist `Cookie`
         * header(s), each scoped with `path=/; domain=<stream host>`. FFmpeg's http protocol only sends a cookie
         * whose domain matches the request host, and the hls/dash demuxers propagate `cookies` to nested opens
         * while honouring that match, so a master playlist that points at another CDN host never receives the
         * playlist session cookie (parity with Media3 `withOriginHeaders` and the Desktop origin-bound proxy).
         * Returns null when there is nothing to send or [streamUrl] is not an HTTP(S) URL.
         */
        internal fun buildScopedFfmpegCookies(cookieHeaderValues: List<String>, streamUrl: String): String? {
            val domain = ffmpegCookieDomain(streamUrl) ?: return null
            val lines = LinkedHashMap<String, String>()
            for (raw in cookieHeaderValues) {
                for (part in sanitizeMpvOptionValue(raw).split(';')) {
                    val pair = part.trim()
                    val eq = pair.indexOf('=')
                    if (eq <= 0) continue
                    val name = pair.substring(0, eq).trim()
                    val value = pair.substring(eq + 1).trim()
                    if (!COOKIE_NAME_RE.matches(name)) continue
                    lines[name] = "$name=$value; path=/; domain=$domain"
                }
            }
            return lines.values.takeIf { it.isNotEmpty() }?.joinToString("\n")
        }

        /**
         * The `domain=` value FFmpeg's http protocol matches a cookie against: `get_cookies()` is given the
         * request's `hoststr`, which `ff_url_join(hostname, port)` renders as the host (bracketed when it is an
         * IPv6 literal) plus `:port` whenever the URL spells out a port, and the match is a case-insensitive
         * suffix compare. So the domain must carry the same `[...]` and `:port`, taken from the raw authority
         * (OkHttp drops an explicit default port), or the cookie is never sent. Null for non-HTTP(S) URLs.
         */
        internal fun ffmpegCookieDomain(streamUrl: String): String? {
            val trimmed = streamUrl.trim()
            if (trimmed.toHttpUrlOrNull() == null) return null
            val afterScheme = trimmed.substringAfter("://", "")
            val authorityEnd = afterScheme.indexOfAny(charArrayOf('/', '?', '#')).let { if (it < 0) afterScheme.length else it }
            val hostPort = afterScheme.substring(0, authorityEnd).substringAfterLast('@')
            val rawHost: String
            val portText: String?
            if (hostPort.startsWith("[")) {
                val close = hostPort.indexOf(']')
                if (close <= 1) return null
                rawHost = hostPort.substring(1, close)
                val rest = hostPort.substring(close + 1)
                if (rest.isNotEmpty() && !rest.startsWith(":")) return null
                portText = if (rest.isEmpty()) null else rest.substring(1)
            } else {
                if (hostPort.count { it == ':' } > 1) return null
                rawHost = hostPort.substringBefore(':')
                portText = if (':' in hostPort) hostPort.substringAfter(':') else null
            }
            if (rawHost.isBlank()) return null
            val host = if (':' in rawHost) "[$rawHost]" else rawHost
            if (portText == null) return host
            // FFmpeg prints the parsed port with %d (so `:080` becomes `:80`); an empty port cannot connect anyway.
            val port = portText.takeIf { it.isNotEmpty() && it.length <= 5 && it.all { c -> c in '0'..'9' } }
                ?.toInt()?.takeIf { it in 0..65535 } ?: return null
            return "$host:$port"
        }

        /**
         * FFmpeg protocols an HTTP(S) stream's demuxer may open: HLS/DASH playlists and segments over
         * `http`/`https` (+`tls`/`tcp`), AES-128 HLS (`crypto`) and inline `data:` URIs, never `file`/`smb`/`ftp`.
         * Same set as the Desktop engine's direct HTTPS whitelist.
         */
        private val HTTP_DEMUXER_PROTOCOLS = listOf("http", "https", "tls", "tcp", "crypto", "data")

        /**
         * `protocol_whitelist=[a,b]`: mpv key/value lists split on `,`, so a value containing commas must be
         * `[...]`-quoted (as on Desktop) or mpv either rejects the whole option or splits it into junk keys.
         */
        internal fun protocolWhitelistLavfOption(protocols: List<String>): String =
            "protocol_whitelist=[${protocols.joinToString(",")}]"

        /** Length-prefixed (`%n%value`) mpv key/value-list value, safe for any `,`, `=`, `;` or newline inside. */
        internal fun encodeMpvKeyValueListValue(value: String): String =
            "%${value.encodeToByteArray().size}%$value"

        /** Strips CR/LF/NUL from libmpv option values to prevent header or option injection. */
        fun sanitizeMpvOptionValue(raw: String): String =
            raw.replace("\r", "")
                .replace("\n", "")
                .replace("\u0000", "")
                .trim()

        internal fun isBluetoothOutputDeviceType(type: Int): Boolean =
            DialbirdAudioCapabilities.isBluetoothAudioDeviceType(type)

        internal fun isBluetoothAudioOutputActive(context: Context): Boolean =
            DialbirdAudioCapabilities.isBluetoothAudioOutputActive(context)

        /**
         * Probes direct bitstream capabilities using `AudioManager.getDirectProfilesForAttributes`
         * (API 33+) or `AudioTrack.isDirectPlaybackSupported` (API 29–32) to pick the initial
         * `ao_audiotrack` stage without a failed-open audio stall.
         */
        fun probeDirectAudioCapabilities(
            context: Context,
            config: PlayerEngineConfig,
        ): DirectAudioProbeResult {
            val btActive = isBluetoothAudioOutputActive(context)
            if (btActive || config.audioOutputMode == AudioOutputMode.SOFTWARE_PCM || config.stereoDownmix) {
                return DirectAudioProbeResult(
                    bluetoothAudioActive = btActive,
                    supportsIec192k8ch = false,
                    supportsRawDirectBitstream = false,
                )
            }
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build()
            val configuredEncodings = buildList {
                if (PlexAudioPassthroughCodec.AC3 in config.plexAudioPassthroughCodecs) add(AudioFormat.ENCODING_AC3)
                if (PlexAudioPassthroughCodec.EAC3 in config.plexAudioPassthroughCodecs) add(AudioFormat.ENCODING_E_AC3)
                if (PlexAudioPassthroughCodec.EAC3_JOC in config.plexAudioPassthroughCodecs) add(AudioFormat.ENCODING_E_AC3_JOC)
                if (PlexAudioPassthroughCodec.DTS in config.plexAudioPassthroughCodecs) add(AudioFormat.ENCODING_DTS)
                if (PlexAudioPassthroughCodec.DTS_HD in config.plexAudioPassthroughCodecs) add(AudioFormat.ENCODING_DTS_HD)
                if (PlexAudioPassthroughCodec.TRUEHD in config.plexAudioPassthroughCodecs || config.forceTrueHdPassthrough) {
                    add(AudioFormat.ENCODING_DOLBY_TRUEHD)
                }
            }
            if (configuredEncodings.isEmpty()) {
                return DirectAudioProbeResult(bluetoothAudioActive = false)
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val am = runCatching { context.applicationContext.getSystemService(AudioManager::class.java) }.getOrNull()
                val profiles = runCatching { am?.getDirectProfilesForAttributes(attrs) }.getOrNull().orEmpty()
                val hasIec192k8ch = profiles.any { profile ->
                    profile.format == AudioFormat.ENCODING_IEC61937 &&
                        (profile.sampleRates.isEmpty() || 192_000 in profile.sampleRates) &&
                        (profile.channelMasks.isEmpty() ||
                            AudioFormat.CHANNEL_OUT_7POINT1_SURROUND in profile.channelMasks)
                } || runCatching {
                    val fmt = AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_IEC61937)
                        .setSampleRate(192_000)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_7POINT1_SURROUND)
                        .build()
                    AudioManager.getDirectPlaybackSupport(fmt, attrs) != AudioManager.DIRECT_PLAYBACK_NOT_SUPPORTED
                }.getOrDefault(false)

                val hasRawDirect = profiles.any { it.format in configuredEncodings } ||
                    configuredEncodings.any { enc ->
                        runCatching {
                            val fmt = AudioFormat.Builder()
                                .setEncoding(enc)
                                .setSampleRate(48_000)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_5POINT1)
                                .build()
                            AudioManager.getDirectPlaybackSupport(fmt, attrs) != AudioManager.DIRECT_PLAYBACK_NOT_SUPPORTED
                        }.getOrDefault(false)
                    }

                return DirectAudioProbeResult(
                    bluetoothAudioActive = false,
                    supportsIec192k8ch = hasIec192k8ch,
                    supportsRawDirectBitstream = hasRawDirect,
                )
            }

            val hasIec192k8ch = runCatching {
                val iecFmt = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_IEC61937)
                    .setSampleRate(192_000)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_7POINT1_SURROUND)
                    .build()
                @Suppress("DEPRECATION")
                AudioTrack.isDirectPlaybackSupported(iecFmt, attrs)
            }.getOrDefault(false)

            val hasRawDirect = configuredEncodings.any { enc ->
                runCatching {
                    val fmt = AudioFormat.Builder()
                        .setEncoding(enc)
                        .setSampleRate(48_000)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_5POINT1)
                        .build()
                    @Suppress("DEPRECATION")
                    AudioTrack.isDirectPlaybackSupported(fmt, attrs)
                }.getOrDefault(false)
            }

            return DirectAudioProbeResult(
                bluetoothAudioActive = false,
                supportsIec192k8ch = hasIec192k8ch,
                supportsRawDirectBitstream = hasRawDirect,
            )
        }

        internal fun selectInitialAudioPassthroughStage(
            config: PlayerEngineConfig,
            bluetoothAudioActive: Boolean,
            supportsIec192k8ch: Boolean,
            supportsRawDirectBitstream: Boolean,
        ): AudioPassthroughStage = when {
            bluetoothAudioActive -> AudioPassthroughStage.LPCM_7_1_FALLBACK
            config.audioOutputMode == AudioOutputMode.SOFTWARE_PCM || config.stereoDownmix ->
                AudioPassthroughStage.LPCM_7_1_FALLBACK
            config.plexAudioPassthroughCodecs.isEmpty() && !config.forceTrueHdPassthrough ->
                AudioPassthroughStage.LPCM_7_1_FALLBACK
            supportsIec192k8ch -> AudioPassthroughStage.IEC_CARRIER_8CH_192K
            supportsRawDirectBitstream || config.forceTrueHdPassthrough ->
                AudioPassthroughStage.RAW_DIRECT_FORMAT
            else -> AudioPassthroughStage.LPCM_7_1_FALLBACK
        }

        /**
         * Avoids reporting `IEC61937` in stats HUD when the active audio stream (e.g., AAC/Opus/PCM)
         * is decoded locally as LPCM rather than passed through via `audio-spdif`.
         */
        internal fun resolveEffectiveStatsAudioStage(
            configuredStage: AudioPassthroughStage,
            audioCodec: String,
            audioCodecFull: String,
            passthroughCodecs: Set<PlexAudioPassthroughCodec>,
            forceTrueHd: Boolean,
            bluetoothAudioActive: Boolean,
        ): AudioPassthroughStage {
            if (bluetoothAudioActive || configuredStage == AudioPassthroughStage.LPCM_7_1_FALLBACK) {
                return AudioPassthroughStage.LPCM_7_1_FALLBACK
            }
            val fullLower = audioCodecFull.lowercase(Locale.US)
            if ("spdif" in fullLower) {
                return configuredStage
            }
            val codecLower = audioCodec.trim().lowercase(Locale.US)
            if (codecLower.isEmpty() && fullLower.isEmpty()) {
                return configuredStage
            }
            val eligible = when {
                codecLower == "ac3" -> PlexAudioPassthroughCodec.AC3 in passthroughCodecs
                codecLower == "eac3" -> PlexAudioPassthroughCodec.EAC3 in passthroughCodecs ||
                    PlexAudioPassthroughCodec.EAC3_JOC in passthroughCodecs
                codecLower == "dts" || codecLower == "dca" || codecLower == "dts-hd" ->
                    PlexAudioPassthroughCodec.DTS in passthroughCodecs ||
                        PlexAudioPassthroughCodec.DTS_HD in passthroughCodecs
                codecLower == "truehd" || codecLower == "mlp" ->
                    PlexAudioPassthroughCodec.TRUEHD in passthroughCodecs || forceTrueHd
                else -> false
            }
            return if (eligible) configuredStage else AudioPassthroughStage.LPCM_7_1_FALLBACK
        }

        /**
         * Builds the `audio-spdif` codec list for `ao_audiotrack`.
         *
         * CRITICAL ordering rule (from `plexinc/plex-media-player` audit): NEVER include `dts`
         * alongside or before `dts-hd`, or libmpv/FFmpeg will match lossy DTS core instead of
         * lossless DTS-HD MA. Whenever [PlexAudioPassthroughCodec.DTS_HD] is enabled, `dts` is
         * omitted so `dts-hd` handles both DTS-HD MA/HRA and legacy DTS streams cleanly.
         *
         * When [bluetoothAudioActive] is `true`, returns `""` so compressed passthrough and
         * forced TrueHD are never sent to Bluetooth sinks.
         */
        @JvmOverloads
        fun buildAudioSpdifString(
            codecs: Set<PlexAudioPassthroughCodec>,
            forceTrueHd: Boolean = false,
            bluetoothAudioActive: Boolean = false,
        ): String {
            if (bluetoothAudioActive) return ""
            val ordered = ArrayList<String>(4)
            if (PlexAudioPassthroughCodec.AC3 in codecs) {
                ordered.add("ac3")
            }
            if (PlexAudioPassthroughCodec.EAC3 in codecs || PlexAudioPassthroughCodec.EAC3_JOC in codecs) {
                ordered.add("eac3")
            }
            if (PlexAudioPassthroughCodec.DTS_HD in codecs) {
                ordered.add("dts-hd")
            } else if (PlexAudioPassthroughCodec.DTS in codecs) {
                ordered.add("dts")
            }
            if (PlexAudioPassthroughCodec.TRUEHD in codecs || forceTrueHd) {
                ordered.add("truehd")
            }
            return ordered.joinToString(",")
        }

        /**
         * Builds the FFmpeg `lavfi` audio filter chain for broadcast loudness leveling and
         * `>100%` gain soft-limiting in libmpv.
         */
        internal fun buildMpvAudioFilterChain(
            loudnessMode: BroadcastLoudnessMode,
            audioGainPercent: Int,
        ): String {
            val clampedGain = PlaybackConstants.clampAudioGainPercent(audioGainPercent)
            val gainBoost = clampedGain > PlaybackConstants.MIN_AUDIO_GAIN_PERCENT
            if (loudnessMode == BroadcastLoudnessMode.OFF && !gainBoost) {
                return ""
            }
            val filters = ArrayList<String>(3)
            if (gainBoost) {
                val gainLinear = String.format(Locale.US, "%.2f", clampedGain / 100.0)
                filters.add("volume=$gainLinear")
            }
            when (loudnessMode) {
                BroadcastLoudnessMode.OFF -> {
                    filters.add("alimiter=limit=0.95")
                }
                BroadcastLoudnessMode.STANDARD -> {
                    filters.add("acompressor=threshold=0.1585:ratio=2.6:attack=8:release=180:makeup=2.0")
                    filters.add("alimiter=limit=0.891")
                }
                BroadcastLoudnessMode.SPEECH -> {
                    filters.add("highpass=f=220")
                    filters.add("acompressor=threshold=0.1259:ratio=3.0:attack=8:release=180:makeup=2.24")
                    filters.add("alimiter=limit=0.891")
                }
                BroadcastLoudnessMode.NIGHT -> {
                    filters.add("acompressor=threshold=0.0794:ratio=6.0:attack=8:release=180:makeup=2.82")
                    filters.add("alimiter=limit=0.668")
                }
            }
            return "lavfi=[${filters.joinToString(",")}]"
        }

        internal fun buildVideoFilterString(deinterlaceActive: Boolean): String =
            if (deinterlaceActive) "bwdif=mode=send_field" else ""

        internal fun isMediaTekSoc(
            hardware: String = Build.HARDWARE.orEmpty(),
            board: String = Build.BOARD.orEmpty(),
            socManufacturer: String = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Build.SOC_MANUFACTURER.orEmpty()
            } else {
                ""
            },
        ): Boolean {
            val combined = "$hardware $board $socManufacturer".lowercase(Locale.US)
            return "mt" in combined && (
                "mediatek" in combined ||
                    hardware.lowercase(Locale.US).startsWith("mt") ||
                    board.lowercase(Locale.US).startsWith("mt")
                ) || "mediatek" in combined
        }

        internal fun hasBrokenMediaTekVc1Decoder(decoderNames: Iterable<String>): Boolean =
            decoderNames.any { raw ->
                val n = raw.lowercase(Locale.US)
                ("mtk" in n || "mediatek" in n) && ("vc1" in n || "wvc1" in n)
            }

        internal fun buildHwdecCodecs(
            supportsVvcHardware: Boolean = false,
            supportsVc1Hardware: Boolean = false,
            hasBrokenMediaTekVc1: Boolean = false,
            isMediaTekDevice: Boolean = false,
        ): String {
            val codecs = ArrayList<String>(7).apply {
                add("h264")
                add("hevc")
                add("vp9")
                add("av1")
                add("mpeg2video")
            }
            if (supportsVvcHardware) {
                codecs.add("vvc")
            }
            // Broken MediaTek VC-1 hardware decoders corrupt interlaced/progressive VC-1; keep on SW.
            if (supportsVc1Hardware && !hasBrokenMediaTekVc1 && !isMediaTekDevice) {
                codecs.add("vc1")
            }
            return codecs.joinToString(",")
        }

        private fun probeDeviceHwdecCodecs(context: Context): String {
            val report = runCatching { DeviceMediaCapabilities.probeStaticCodecReport(context.applicationContext) }
                .getOrNull()
            return buildHwdecCodecs(
                supportsVvcHardware = report?.supportsVvcHardware == true,
                supportsVc1Hardware = report?.supportsVc1Hardware == true,
                hasBrokenMediaTekVc1 = report?.hasMediaTekVc1Quirk == true,
                isMediaTekDevice = isMediaTekSoc(),
            )
        }

        internal fun parseDolbyVisionProfile(vararg hints: String): Int {
            for (raw in hints) {
                if (raw.isBlank()) continue
                val match = DV_PROFILE_REGEX.find(raw)
                val token = match?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() }
                val parsed = token?.toIntOrNull()
                if (parsed != null && parsed in 1..20) {
                    return parsed
                }
                val lower = raw.lowercase(Locale.US)
                if ("dolby" in lower || "dovi" in lower) {
                    if ("av1" in lower || "dav1" in lower) return 10
                }
            }
            return 0
        }

        internal fun classifyMpvHdrInfo(
            colormatrix: String,
            primaries: String,
            gamma: String,
            videoCodec: String = "",
            videoFormat: String = "",
            dynamicHdr10Plus: String = "",
            maxCllHint: String = "",
        ): MpvHdrInfo {
            val cm = colormatrix.lowercase(Locale.US)
            val pr = primaries.lowercase(Locale.US)
            val gm = gamma.lowercase(Locale.US)
            val vc = videoCodec.lowercase(Locale.US)
            val vf = videoFormat.lowercase(Locale.US)
            val dyn = "$dynamicHdr10Plus $maxCllHint".lowercase(Locale.US)

            val isDv = "dolbyvision" in cm ||
                "dovi" in cm ||
                "dvhe" in vc ||
                "dvh1" in vc ||
                "dvav" in vc ||
                "dva1" in vc ||
                "dav1" in vc ||
                "dolby" in vc ||
                "dovi" in vf
            if (isDv) {
                val profile = parseDolbyVisionProfile(vc, vf, cm)
                return MpvHdrInfo(
                    hdrFormat = "Dolby Vision",
                    dolbyVisionProfile = profile,
                    hdr10PlusPresent = false,
                )
            }

            val isHdr10Plus = "hdr10+" in dyn ||
                "hdr10plus" in dyn ||
                "2094" in dyn ||
                "yes" in dynamicHdr10Plus.lowercase(Locale.US) ||
                "true" in dynamicHdr10Plus.lowercase(Locale.US) ||
                "hdr10+" in vc ||
                "hdr10plus" in vc
            if (isHdr10Plus) {
                return MpvHdrInfo(
                    hdrFormat = "HDR10+",
                    dolbyVisionProfile = 0,
                    hdr10PlusPresent = true,
                )
            }

            return when {
                "pq" in gm || "st2084" in gm -> MpvHdrInfo("HDR10", 0, false)
                "hlg" in gm -> MpvHdrInfo("HLG", 0, false)
                "bt.2020" in pr -> MpvHdrInfo("HDR", 0, false)
                else -> MpvHdrInfo("SDR", 0, false)
            }
        }

        internal fun classifyMpvAudioObjectAndImax(
            audioCodec: String,
            audioCodecDesc: String = "",
            trackTitle: String = "",
            mediaTitle: String = "",
            aspectRatio: Float = 0f,
        ): Pair<String, Boolean> {
            val combined = "$audioCodec $audioCodecDesc $trackTitle".lowercase(Locale.US)
            val objectFormat = when {
                "atmos" in combined || "joc" in combined || "ec+3" in combined -> "Dolby Atmos"
                "dtsx-p2" in combined || "dtsx_p2" in combined || "dts-uhd" in combined ||
                    ("dts" in combined && "p2" in combined) -> "DTS:X P2"
                "dtsx" in combined || "dts-x" in combined || "dts:x" in combined -> "DTS:X"
                "iamf" in combined || "eclipsa" in combined -> "Eclipsa Audio (IAMF)"
                else -> ""
            }
            val imax = PremiumFormatFormatter.detectImaxEnhanced(
                audioCodec = audioCodec,
                audioObjectFormat = objectFormat,
                title = mediaTitle,
                editionTitle = trackTitle,
                aspectRatio = aspectRatio,
            )
            return objectFormat to imax
        }

        private val activeTimeshiftLock = Any()
        private val activeTimeshiftDirs = HashSet<String>()

        private fun timeshiftDirKey(dir: File): String =
            runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)

        private fun registerActiveTimeshiftDir(dir: File) {
            synchronized(activeTimeshiftLock) {
                activeTimeshiftDirs.add(timeshiftDirKey(dir))
            }
        }

        private fun unregisterActiveTimeshiftDir(dir: File) {
            synchronized(activeTimeshiftLock) {
                activeTimeshiftDirs.remove(timeshiftDirKey(dir))
            }
        }

        private fun sweepOrphanTimeshiftDirs(cacheRoot: File) {
            val root = File(cacheRoot, TIMESHIFT_DIR_NAME)
            if (!root.exists() || !root.isDirectory) return
            val pinned = synchronized(activeTimeshiftLock) { activeTimeshiftDirs.toSet() }
            root.listFiles()?.forEach { child ->
                val key = timeshiftDirKey(child)
                if (key !in pinned) {
                    runCatching { child.deleteRecursively() }
                }
            }
            if (root.listFiles().isNullOrEmpty()) {
                runCatching { root.delete() }
            }
        }

        /**
         * DNS-rebinding-safe `*.plex.direct` URL rewriter for libmpv/FFmpeg (P0-10).
         *
         * Routers with DNS rebinding protection often drop `A`/`AAAA` answers for
         * `192-168-0-50.<hash>.plex.direct`. Rewriting the authority host to the encoded IP
         * literal while returning the original hostname lets libmpv set
         * `stream-lavf-o = "verifyhost=<originalHost>"` so strict TLS verification succeeds
         * without DNS resolution. Non-`plex.direct` URLs are returned unchanged with `null`.
         */
        fun rewritePlexDirectForMpv(url: String): Pair<String, String?> {
            val trimmed = url.trim()
            val schemeSep = trimmed.indexOf("://")
            if (schemeSep <= 0) return url to null
            val scheme = trimmed.substring(0, schemeSep)
            if (!scheme.equals("https", ignoreCase = true) && !scheme.equals("http", ignoreCase = true)) {
                return url to null
            }
            val afterScheme = trimmed.substring(schemeSep + 3)
            val pathIdx = afterScheme.indexOfAny(charArrayOf('/', '?', '#'))
            val authority = if (pathIdx >= 0) afterScheme.substring(0, pathIdx) else afterScheme
            val tail = if (pathIdx >= 0) afterScheme.substring(pathIdx) else ""
            if (authority.isEmpty() || '@' in authority) return url to null

            val host: String
            val portSuffix: String
            if (authority.startsWith("[")) {
                val close = authority.indexOf(']')
                if (close <= 1) return url to null
                host = authority.substring(1, close)
                portSuffix = authority.substring(close + 1)
            } else {
                val colon = authority.lastIndexOf(':')
                if (colon > 0 && authority.indexOf(':') == colon) {
                    host = authority.substring(0, colon)
                    portSuffix = authority.substring(colon)
                } else {
                    host = authority
                    portSuffix = ""
                }
            }

            val ipBytes = LanHostAddressPolicy.parsePlexDirectIpBytes(host) ?: return url to null
            val ipLiteral = formatIpBytesLiteral(ipBytes) ?: return url to null
            val rewritten = "$scheme://$ipLiteral$portSuffix$tail"
            val verifyHost = if (scheme.equals("https", ignoreCase = true)) host else null
            return rewritten to verifyHost
        }

        private fun formatIpBytesLiteral(bytes: ByteArray): String? = when (bytes.size) {
            4 -> "${bytes[0].toInt() and 0xFF}.${bytes[1].toInt() and 0xFF}.${bytes[2].toInt() and 0xFF}.${bytes[3].toInt() and 0xFF}"
            16 -> {
                val groups = (0 until 16 step 2).joinToString(":") { idx ->
                    val v = ((bytes[idx].toInt() and 0xFF) shl 8) or (bytes[idx + 1].toInt() and 0xFF)
                    v.toString(16)
                }
                "[$groups]"
            }
            else -> null
        }

        internal fun demuxerMaxBytesForProfile(profile: LiveBufferProfile, isLive: Boolean): String =
            demuxerMaxBytesForProfile(profile, isLive, DeviceMemoryTier.HIGH)

        internal fun demuxerMaxBytesForProfile(
            profile: LiveBufferProfile,
            isLive: Boolean,
            memoryTier: DeviceMemoryTier,
        ): String = when (memoryTier) {
            DeviceMemoryTier.LOW -> when {
                !isLive -> "20MiB"
                profile == LiveBufferProfile.FAST_ZAP -> "8MiB"
                profile == LiveBufferProfile.NORMAL -> "12MiB"
                else -> "16MiB"
            }
            DeviceMemoryTier.STANDARD -> when {
                !isLive -> "40MiB"
                profile == LiveBufferProfile.FAST_ZAP -> "12MiB"
                profile == LiveBufferProfile.NORMAL -> "24MiB"
                profile == LiveBufferProfile.LARGE -> "32MiB"
                else -> "40MiB"
            }
            DeviceMemoryTier.HIGH -> when {
                !isLive -> "64MiB"
                profile == LiveBufferProfile.FAST_ZAP -> "16MiB"
                profile == LiveBufferProfile.NORMAL -> "32MiB"
                profile == LiveBufferProfile.LARGE -> "48MiB"
                else -> "64MiB"
            }
        }

        internal fun cacheSecsForProfile(profile: LiveBufferProfile, isLive: Boolean): Int =
            cacheSecsForProfile(profile, isLive, DeviceMemoryTier.HIGH)

        internal fun cacheSecsForProfile(
            profile: LiveBufferProfile,
            isLive: Boolean,
            memoryTier: DeviceMemoryTier,
        ): Int = when (memoryTier) {
            DeviceMemoryTier.LOW -> when {
                !isLive -> 15
                profile == LiveBufferProfile.FAST_ZAP -> 4
                profile == LiveBufferProfile.NORMAL -> 8
                else -> 12
            }
            DeviceMemoryTier.STANDARD -> when {
                !isLive -> 24
                profile == LiveBufferProfile.FAST_ZAP -> 5
                profile == LiveBufferProfile.NORMAL -> 10
                profile == LiveBufferProfile.LARGE -> 16
                else -> 20
            }
            DeviceMemoryTier.HIGH -> when {
                !isLive -> 30
                profile == LiveBufferProfile.FAST_ZAP -> 6
                profile == LiveBufferProfile.NORMAL -> 12
                profile == LiveBufferProfile.LARGE -> 20
                else -> 30
            }
        }

        internal fun parseHttpStatusFromMpvLog(text: String): Int? {
            for (pattern in MPV_HTTP_STATUS_PATTERNS) {
                val code = pattern.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
                if (code != null && code in 400..599) return code
            }
            return null
        }

        internal fun isAudioOutputInitFailure(prefix: String, level: Int, text: String): Boolean {
            val lowerPrefix = prefix.lowercase(Locale.US)
            val lowerText = text.lowercase(Locale.US)
            val isAoPrefix = lowerPrefix == "ao" || lowerPrefix.startsWith("ao/")
            if (isAoPrefix && level <= MPVLib.MpvLogLevel.MPV_LOG_LEVEL_ERROR) {
                return true
            }
            return "could not open/initialize audio device" in lowerText ||
                ("audiotrack" in lowerText && ("failed" in lowerText || "error" in lowerText || "init" in lowerText))
        }

        /**
         * Wave 5 runtime option builder adding `ao=audiotrack,opensles`, Bluetooth passthrough
         * guard, `DeviceProfile`-aware cache caps, `gpu-next` DV P5/P10 support, BWDIF
         * deinterlacing, live picture controls, `lavfi` loudness, and disk-backed timeshift.
         */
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
            pictureControls: PictureControls = PictureControls(),
            loudnessMode: BroadcastLoudnessMode = config.loudnessMode,
            timeshiftCacheDir: String? = null,
            enableOpenSlesFallback: Boolean = true,
        ): LinkedHashMap<String, String> = buildMpvOptionsInternal(
            request = request,
            config = config,
            audioAttemptStage = audioAttemptStage,
            caBundlePath = caBundlePath,
            enableOpenSlesFallback = enableOpenSlesFallback,
            bluetoothAudioActive = bluetoothAudioActive,
            memoryTier = memoryTier,
            useGpuNext = useGpuNext,
            hwdecCodecs = hwdecCodecs,
            deinterlaceActive = deinterlaceActive,
            pictureControls = pictureControls,
            loudnessMode = loudnessMode,
            timeshiftCacheDir = timeshiftCacheDir,
        )

        /**
         * Pure option builder for LGPL `libmpv 0.41.0` on Android / Google TV.
         * Covers hardware/software decode, Dolby Vision / HDR10 handling, native `libass`/PGS
         * rendering, Plex-validated stability guards, 3-stage TCL eARC passthrough -> 7.1 LPCM
         * fallback, DNS-rebinding-safe `*.plex.direct` TLS `verifyhost`, and sanitized HTTP headers.
         */
        fun buildMpvOptions(
            request: ResolvedPlaybackRequest,
            config: SlotPlaybackConfig,
            audioAttemptStage: AudioPassthroughStage = AudioPassthroughStage.IEC_CARRIER_8CH_192K,
            caBundlePath: String? = null,
        ): LinkedHashMap<String, String> = buildMpvOptionsInternal(
            request = request,
            config = config,
            audioAttemptStage = audioAttemptStage,
            caBundlePath = caBundlePath,
            enableOpenSlesFallback = false,
            bluetoothAudioActive = false,
            memoryTier = DeviceMemoryTier.HIGH,
            useGpuNext = false,
            hwdecCodecs = DEFAULT_HWDEC_CODECS,
            deinterlaceActive = false,
            pictureControls = PictureControls(),
            loudnessMode = config.loudnessMode,
            timeshiftCacheDir = null,
        )

        private fun buildMpvOptionsInternal(
            request: ResolvedPlaybackRequest,
            config: SlotPlaybackConfig,
            audioAttemptStage: AudioPassthroughStage,
            caBundlePath: String?,
            enableOpenSlesFallback: Boolean,
            bluetoothAudioActive: Boolean,
            memoryTier: DeviceMemoryTier,
            useGpuNext: Boolean,
            hwdecCodecs: String,
            deinterlaceActive: Boolean,
            pictureControls: PictureControls,
            loudnessMode: BroadcastLoudnessMode,
            timeshiftCacheDir: String?,
        ): LinkedHashMap<String, String> {
            val opts = LinkedHashMap<String, String>(40)
            val engineCfg = config.engineConfig.normalized()
            val requestedDecoder = config.videoDecoderOverride ?: engineCfg.videoDecoderMode
            val softwareOnly = requestedDecoder == VideoDecoderMode.SOFTWARE

            // Video output & Android MediaCodec hardware acceleration
            opts["vo"] = if (useGpuNext && engineCfg.doviProfile7Mode != DoviProfile7Mode.FORCE_HDR10) {
                "gpu-next"
            } else {
                "gpu"
            }
            opts["gpu-context"] = "android"
            opts["opengl-es"] = "yes"
            opts["hwdec"] = if (softwareOnly) "no" else "mediacodec-copy"
            opts["hwdec-codecs"] = hwdecCodecs

            // Dolby Vision & HDR (libplacebo / FFmpeg) + optional BWDIF deinterlacing
            val vfChain = buildVideoFilterString(deinterlaceActive)
            when (engineCfg.doviProfile7Mode) {
                DoviProfile7Mode.FORCE_HDR10 -> {
                    opts["vf"] = vfChain
                    opts["target-colorspace-hint"] = "no"
                    opts["tone-mapping"] = "bt.2446a"
                    opts["hdr-compute-peak"] = "no"
                }
                DoviProfile7Mode.CONVERT_TO_8_1,
                DoviProfile7Mode.PASS_RAW,
                -> {
                    opts["target-colorspace-hint"] = "yes"
                    opts["hdr-compute-peak"] = "no"
                    if (vfChain.isNotEmpty()) {
                        opts["vf"] = vfChain
                    }
                }
            }

            // Live video picture controls when non-default
            val pic = pictureControls.clamped()
            if (pic.contrast != 0) opts["contrast"] = pic.contrast.toString()
            if (pic.brightness != 0) opts["brightness"] = pic.brightness.toString()
            if (pic.saturation != 0) opts["saturation"] = pic.saturation.toString()
            if (pic.gamma != 0) opts["gamma"] = pic.gamma.toString()
            if (pic.sharpen > 0f) opts["sharpen"] = String.format(Locale.US, "%.2f", pic.sharpen)

            // Native libass / PGS subtitle rendering (zero Android 14 SELinux Fontconfig stall)
            opts["sub-ass"] = "yes"
            opts["sub-ass-override"] = "no"
            opts["sub-font-provider"] = "none"
            opts["sub-visibility"] = "yes"
            opts["sub-margin-y"] = DEFAULT_SUB_MARGIN_Y.toString()
            opts["osd-level"] = "0"

            // Plex-validated libmpv stability guards (plexinc/plex-media-player audit)
            opts["audio-fallback-to-null"] = "yes"
            opts["ad-lavc-downmix"] = "no"
            opts["demuxer-mkv-probe-start-time"] = "no"
            opts["af-defaults"] = "lavrresample:o=[surround_mix_level=1]"
            opts["audio-swresample-o"] = "surround_mix_level=1"

            // TCL eARC carrier-then-raw ao_audiotrack passthrough + Bluetooth guard + LPCM fallback
            opts["ao"] = if (enableOpenSlesFallback) "audiotrack,opensles" else "audiotrack"
            val effectiveStage = if (bluetoothAudioActive ||
                engineCfg.audioOutputMode == AudioOutputMode.SOFTWARE_PCM ||
                engineCfg.stereoDownmix
            ) {
                AudioPassthroughStage.LPCM_7_1_FALLBACK
            } else {
                audioAttemptStage
            }
            val spdif = buildAudioSpdifString(
                codecs = engineCfg.plexAudioPassthroughCodecs,
                forceTrueHd = engineCfg.forceTrueHdPassthrough,
                bluetoothAudioActive = bluetoothAudioActive,
            )
            if (effectiveStage != AudioPassthroughStage.LPCM_7_1_FALLBACK && spdif.isNotEmpty()) {
                opts["audio-spdif"] = spdif
                opts["audio-channels"] = "7.1,5.1,stereo"
                opts["audio-samplerate"] = when (effectiveStage) {
                    AudioPassthroughStage.IEC_CARRIER_8CH_192K -> "192000"
                    AudioPassthroughStage.RAW_DIRECT_FORMAT -> "0"
                    AudioPassthroughStage.LPCM_7_1_FALLBACK -> "0"
                }
            } else {
                opts["audio-spdif"] = ""
                opts["audio-channels"] = if (engineCfg.stereoDownmix || bluetoothAudioActive) {
                    "stereo"
                } else {
                    "7.1,5.1,stereo"
                }
                opts["audio-format"] = "s24"
                val afChain = buildMpvAudioFilterChain(loudnessMode, engineCfg.clampedAudioGainPercent)
                if (afChain.isNotEmpty()) {
                    opts["af"] = afChain
                }
            }

            // Volume gain ceiling, lifecycle, buffering, security hardening, and TLS
            opts["volume-max"] = PlaybackConstants.MAX_AUDIO_GAIN_PERCENT.toString()
            opts["keep-open"] = "no"
            opts["idle"] = "yes"
            opts["terminal"] = "no"
            opts["msg-level"] = "all=warn"
            opts["ytdl"] = "no"
            opts["load-unsafe-playlists"] = "no"
            opts["input-default-bindings"] = "no"
            opts["tls-verify"] = "yes"
            if (!caBundlePath.isNullOrBlank()) {
                opts["tls-ca-file"] = sanitizeMpvOptionValue(caBundlePath)
            }
            opts["network-timeout"] = "15"
            opts["cache"] = "yes"
            val baseCacheSecs = cacheSecsForProfile(engineCfg.liveBufferProfile, config.isLive, memoryTier)
            opts["demuxer-max-bytes"] = demuxerMaxBytesForProfile(engineCfg.liveBufferProfile, config.isLive, memoryTier)
            if (config.isLive && engineCfg.liveTimeshiftSec > 0 && !timeshiftCacheDir.isNullOrBlank()) {
                opts["cache-on-disk"] = "yes"
                opts["demuxer-cache-dir"] = sanitizeMpvOptionValue(timeshiftCacheDir)
                opts["cache-secs"] = maxOf(baseCacheSecs, engineCfg.liveTimeshiftSec).toString()
                opts["demuxer-max-back-bytes"] = when (memoryTier) {
                    DeviceMemoryTier.LOW -> "16MiB"
                    DeviceMemoryTier.STANDARD -> "32MiB"
                    DeviceMemoryTier.HIGH -> "64MiB"
                }
            } else {
                opts["cache-secs"] = baseCacheSecs.toString()
            }

            if (engineCfg.audioSyncOffsetMs != 0) {
                val clampedMs = engineCfg.audioSyncOffsetMs.coerceIn(-1000, 1000)
                opts["audio-delay"] = String.format(Locale.US, "%.3f", clampedMs / 1000.0)
            }

            val (mpvUrl, verifyHost) = rewritePlexDirectForMpv(request.url)
            // Playlist session cookies never go into `http-header-fields`: FFmpeg's HLS/DASH demuxers copy that
            // option into every nested open (variant playlists, segments, EXT-X-KEY) whatever its host. The
            // domain-matched `cookies` AVOption keeps them on the stream host instead (see buildScopedFfmpegCookies).
            val scopedCookiesOption = buildScopedFfmpegCookies(
                cookieHeaderValues = request.headers.entries
                    .filter { it.key.equals("Cookie", ignoreCase = true) }
                    .map { it.value },
                streamUrl = mpvUrl,
            )?.let { "cookies=${encodeMpvKeyValueListValue(it)}" }

            // Restrict FFmpeg demuxer sub-requests on HTTP(S) streams (e.g. nested HLS playlists)
            // so a remote manifest can never invoke file://, smb://, or ftp:// protocols.
            if (MpvStreamSecurity.isHttpOrHttpsUrl(request.url)) {
                opts["demuxer-lavf-o"] = listOfNotNull(
                    protocolWhitelistLavfOption(HTTP_DEMUXER_PROTOCOLS),
                    scopedCookiesOption,
                ).joinToString(",")
            }

            // DNS-rebinding-safe *.plex.direct TLS hostname verification (+ the scoped cookies for the
            // non-demuxer stream open of progressive/TS URLs).
            val streamLavfOptions = listOfNotNull(
                verifyHost?.takeIf { it.isNotBlank() }?.let { "verifyhost=${sanitizeMpvOptionValue(it)}" },
                scopedCookiesOption?.takeIf { MpvStreamSecurity.isHttpOrHttpsUrl(request.url) },
            )
            if (streamLavfOptions.isNotEmpty()) {
                opts["stream-lavf-o"] = streamLavfOptions.joinToString(",")
            }

            // Sanitized HTTP User-Agent, Referer, and custom header fields
            val resolvedUa = sanitizeMpvOptionValue(
                request.headers.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value
                    ?: request.userAgent.ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT },
            )
            if (resolvedUa.isNotEmpty()) {
                opts["user-agent"] = resolvedUa
            }
            val referer = request.headers.entries
                .firstOrNull { it.key.equals("Referer", ignoreCase = true) || it.key.equals("Referrer", ignoreCase = true) }
                ?.value
                ?.let(::sanitizeMpvOptionValue)
                .orEmpty()
            if (referer.isNotEmpty()) {
                opts["referrer"] = referer
            }
            val extraHeaderPairs = request.headers.entries
                .filterNot {
                    it.key.equals("User-Agent", ignoreCase = true) ||
                        it.key.equals("Referer", ignoreCase = true) ||
                        it.key.equals("Referrer", ignoreCase = true) ||
                        it.key.equals("Cookie", ignoreCase = true) ||
                        it.key.equals(IptvPlayerPool.PLEX_SMB_FALLBACK_URL_HEADER, ignoreCase = true)
                }
                .mapNotNull { (rawKey, rawValue) ->
                    val k = sanitizeMpvOptionValue(rawKey)
                    val v = sanitizeMpvOptionValue(rawValue)
                    if (k.isEmpty() || v.isEmpty()) null else (k to v)
                }
            val formattedHeaders = StreamUrlResolver.formatMpvHttpHeaderFields(extraHeaderPairs)
            if (formattedHeaders.isNotEmpty()) {
                opts["http-header-fields"] = formattedHeaders
            }

            return opts
        }
    }
}
