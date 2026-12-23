package com.dialbird.app.player

import com.dialbird.app.data.config.runSuspendCatching
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.SurfaceView
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import com.dialbird.app.R
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.DoviProfile7Mode
import com.dialbird.app.data.config.PlexAudioPassthroughCodec
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.ingest.CredentialTransportException
import com.dialbird.app.data.playback.OriginBoundPlaybackProxy.ProxyFailureKind
import com.dialbird.app.data.ingest.SyncRequests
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
        val hue: Int = 0,
        val sharpen: Float = 0f,
    ) {
        fun clamped(): PictureControls = copy(
            contrast = contrast.coerceIn(-100, 100),
            brightness = brightness.coerceIn(-100, 100),
            saturation = saturation.coerceIn(-100, 100),
            gamma = gamma.coerceIn(-100, 100),
            hue = hue.coerceIn(-100, 100),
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

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val dohRouter = MpvDohRouter()

    private fun releaseDohSession(holder: MpvSlotHolder) {
        val session = synchronized(stateLock) {
            holder.dohSession.also { holder.dohSession = null }
        }
        if (session != null) cleanupScope.launch { session.close() }
    }
    private val caBundleExporter = AndroidCaBundleExporter(
        outputFile = File(File(appContext.noBackupFilesDir ?: appContext.filesDir, "mpv"), "cacerts.pem"),
    )
    private val stateLock = Any()
    private val lifecycleCoordinator = SlotLifecycleCoordinator()
    private val listeners = CopyOnWriteArrayList<PlaybackEngineListener>()
    private val handles = LinkedHashMap<Int, AndroidMpvSlotHandle>()
    private class PendingOpen(val token: SlotLifecycleCoordinator.OpenToken, var play: Boolean)
    private val pendingOpens = mutableMapOf<Int, PendingOpen>()
    private val slotHolders = LinkedHashMap<Int, MpvSlotHolder>()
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

    private var partialWakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val becomingNoisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                handleAudioBecomingNoisy()
            }
        }
    }

    private val playbackResourceGuard = MpvPlaybackSystemResourceGuard(
        onRegisterNoisyReceiver = {
            ContextCompat.registerReceiver(
                appContext,
                becomingNoisyReceiver,
                IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            true
        },
        onUnregisterNoisyReceiver = {
            appContext.unregisterReceiver(becomingNoisyReceiver)
        },
        onAcquireWakeAndWifiLocks = {
            runCatching {
                val wl = partialWakeLock ?: appContext.getSystemService(PowerManager::class.java)
                    ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Dialbird:MpvPlayback")
                    ?.apply { setReferenceCounted(false) }
                    ?.also { partialWakeLock = it }
                if (wl != null && !wl.isHeld) {
                    wl.acquire()
                }
            }
            runCatching {
                val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    else WifiManager.WIFI_MODE_FULL_HIGH_PERF
                val wifi = wifiLock ?: appContext.getSystemService(WifiManager::class.java)
                    ?.createWifiLock(mode, "Dialbird:MpvWifi")
                    ?.apply { setReferenceCounted(false) }
                    ?.also { wifiLock = it }
                if (wifi != null && !wifi.isHeld) {
                    wifi.acquire()
                }
            }
        },
        onReleaseWakeAndWifiLocks = {
            runCatching {
                partialWakeLock?.let { wl ->
                    if (wl.isHeld) wl.release()
                }
            }
            runCatching {
                wifiLock?.let { wifi ->
                    if (wifi.isHeld) wifi.release()
                }
            }
        },
    )

    private val _slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
    override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots.asStateFlow()

    init {
        registerEngineInstance(engineRef)
        scope.launch(Dispatchers.IO) {
            sweepOrphanTimeshiftDirs(appContext.cacheDir)
        }
        scope.launch(Dispatchers.IO) {
            runCatching { caBundleExporter.ensureCaBundlePem() }
        }
    }

    private class MpvSlotHolder(
        override val slotId: Int,
        val prepGen: Long,
        val openToken: SlotLifecycleCoordinator.OpenToken,
        val requiresLease: Boolean,
        val audioProbe: DirectAudioProbeResult,
        override val mpv: MPVLib,
        override val nativeExecutor: MpvSerialExecutor,
        var channelId: String = "",
        var streamUrl: String = "",
        var isLive: Boolean = true,
        override var isMultiView: Boolean = false,
        var playWhenReady: Boolean = true,
        // M121: Separate caller/user play intent from engine-made pause transitions (initial observe / resume-seek pause).
        var desiredPlayWhenReady: Boolean = playWhenReady,
        // M191: Hands the provider account over through a ViewerTransport external drain.
        val providerDrain: MpvProviderDrain = MpvProviderDrain(),
        override val cacheLimits: MpvCacheLimits,
        override var cacheShed: Boolean = false,
        var status: SlotPlaybackStatus = SlotPlaybackStatus.IDLE,
        var isPlaying: Boolean = false,
        var isBuffering: Boolean = false,
        var isSeekable: Boolean = false,
        var firstFrameRendered: Boolean = false,
        var lastFallbackFrameToken: Long? = null,
        var audioOnly: Boolean = false,
        var radioConfirmed: Boolean = false,
        val radioProgress: RadioProgress = RadioProgress(),
        var audioOutput: AudioOutput? = null,
        var playbackRestarted: Boolean = false,
        var outputEpoch: Long = 0L,
        @Volatile var voPassesSubPropUnsupported: Boolean = false,
        @Volatile var voPassesUnsupported: Boolean = false,
        @Volatile var videoPtsUnsupported: Boolean = false,
        @Volatile var dhdr10PlusUnsupported: Boolean = false,
        val videoOutputGuard: VideoOutputGuard = VideoOutputGuard(timingProbe = true),
        var hasMediaItem: Boolean = false,
        var videoWidth: Int = 0,
        var videoHeight: Int = 0,
        var videoFps: Int = 0,
        override var videoFpsFloat: Float = 0f,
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
        override var aspectMode: VideoAspectMode = VideoAspectMode.FIT,
        var decoderMode: VideoDecoderMode = VideoDecoderMode.HARDWARE,
        override var activeVo: String = "gpu",
        var voFallbackAttempted: Boolean = false,
        var engineConfig: PlayerEngineConfig = PlayerEngineConfig(),
        var validatedExternalSubtitles: List<com.dialbird.app.player.api.ExternalSubtitleConfig> = emptyList(),
        var activeSmbProxyUrl: String? = null,
        @Volatile var dohSession: MpvDohRouter.Session? = null,
        var audioStage: AudioPassthroughStage = AudioPassthroughStage.IEC_CARRIER_8CH_192K,
        var bluetoothAudioActive: Boolean = false,
        var memoryTier: DeviceMemoryTier = DeviceMemoryTier.STANDARD,
        var timeshiftDir: File? = null,
        var enableMediaSession: Boolean = false,
        var mediaSession: MediaSession? = null,
        var sessionPlayer: MpvSessionPlayer? = null,
        override var lastAppliedSurfaceFrameRate: Float = 0f,
        var openJob: Job? = null,
        var externalSubtitlesApplied: Boolean = false,
        var swFallbackJob: Job? = null,
        var telemetryJob: Job? = null,
        var swFallbackAttempted: Boolean = false,
        val smoothnessDetector: MpvSmoothnessDetector = MpvSmoothnessDetector(),
        @Volatile var stoppingIntentionally: Boolean = false,
        @Volatile var released: Boolean = false,
        override var attachedSurfaceView: SurfaceView? = null,
        override var surfaceAttachedToMpv: Boolean = false,
        override val nativeSurface: MpvNativeSurfaceState = MpvNativeSurfaceState(),
        var eventObserver: MPVLib.EventObserver? = null,
        var logObserver: MPVLib.LogObserver? = null,
        var audioTracks: List<MediaTrackOption> = emptyList(),
        var subtitleTracks: List<MediaTrackOption> = emptyList(),
        @Volatile var lastKnownPositionMs: Long = 0L,
        @Volatile var lastKnownTimePosSec: Double = Double.NaN,
        @Volatile var lastKnownDurationMs: Long = 0L,
        @Volatile var lastKnownBufferSec: Double = 0.0,
        @Volatile var lastKnownCacheEndSec: Double = Double.NaN,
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
        val audioFallbackGate: MpvAudioFallbackGate = MpvAudioFallbackGate(),
        var structuralReuseKey: MpvOptionsBuilder.MpvStructuralReuseKey? = null,
        val reusedHandle: Boolean = false,
        @Volatile var awaitingStartFile: Boolean = false,
        @Volatile var loadfileSubmitted: Boolean = false,
        val openStartElapsedMs: Long = 0L,
        @Volatile var handoffElapsedMs: Long = -1L,
        @Volatile var redirectElapsedMs: Long = -1L,
        @Volatile var loadfileElapsedMs: Long = -1L,
        @Volatile var zapPhaseLogged: Boolean = false,
    ) : MpvSurfaceTarget, MpvCacheTarget {
        override val afrMode: AfrMode
            get() = engineConfig.afrMode

        override fun isDisposedOrDestroying(): Boolean = released || nativeExecutor.isDisposedOrDestroying

        override fun applyCacheLimits(limits: MpvCacheLimits) {
            structuralReuseKey = null
            nativeExecutor.submit {
                runCatching { mpv.setPropertyString("demuxer-max-bytes", limits.maxBytes) }
                runCatching { mpv.setPropertyString("demuxer-max-back-bytes", limits.maxBackBytes) }
                runCatching { mpv.setPropertyInt("cache-secs", limits.cacheSecs) }
            }
        }

        override fun interruptOutputObservation() {
            audioOutput = null
            lastFallbackFrameToken = null
            radioProgress.sample(prepGen, "", false, null)
            outputEpoch++
            videoOutputGuard.suspendObservation()
        }

        fun toSessionSnapshot(): MpvSessionSnapshot = MpvSessionSnapshot(
            slotId = slotId,
            prepGen = prepGen,
            channelId = channelId,
            isLive = isLive,
            status = status,
            playWhenReady = playWhenReady,
            isBuffering = isBuffering,
            isSeekable = isSeekable,
            playbackSpeed = playbackSpeed,
            hasMediaItem = hasMediaItem,
            durationMs = lastKnownDurationMs,
            positionMsProvider = { lastKnownPositionMs },
            bufferedMsProvider = { (lastKnownBufferSec.coerceAtLeast(0.0) * 1000.0).toLong() },
        )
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
        playbackResourceGuard.releaseAll()
        abandonAudioFocusIfIdle()
        listeners.clear()
        val proxyToClose = synchronized(smbLoopbackProxyLock) {
            smbLoopbackProxyInstance.also { smbLoopbackProxyInstance = null }
        }
        scope.cancel()
        cleanupScope.launch {
            pendingHolders.forEach { it.nativeExecutor.awaitDestroy(timeoutMs = 2_000L) }
            runCatching { proxyToClose?.close() }
            runCatching { dohRouter.close() }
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

    override fun updatePictureAdjustments(slotId: Int, adjustments: com.dialbird.app.player.PictureAdjustments) {
        val norm = adjustments.normalized()
        setPictureControls(
            slotId = slotId,
            controls = PictureControls(
                contrast = norm.contrast,
                brightness = norm.brightness,
                saturation = norm.saturation,
                gamma = norm.gamma,
                hue = norm.hue,
                sharpen = norm.sharpen,
            ),
        )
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
            val prevConfig = holder.engineConfig
            val normalized = config.normalized()
            val delta = computeLiveMpvConfigDelta(prevConfig, normalized)
            if (delta.videoDecoderChanged || delta.doviModeChanged || delta.audioRoutingChanged) {
                holder.structuralReuseKey = null
            }
            holder.engineConfig = normalized
            holder.aspectMode = aspectMode
            holder.audioGainPercent = normalized.clampedAudioGainPercent
            holder.loudnessMode = normalized.broadcastLoudnessMode
            globalLoudnessMode = normalized.broadcastLoudnessMode
            val delayMs = normalized.audioSyncOffsetMs.coerceIn(-1000, 1000).toLong()
            holder.audioDelayMs = delayMs
            applyAspectMode(holder)
            applyPictureControlsNativeAsync(holder)
            applyVideoFiltersNativeAsync(holder)
            if (delta.audioRoutingChanged) {
                val btActive = holder.bluetoothAudioActive
                val spdif = buildAudioSpdifString(
                    codecs = normalized.plexAudioPassthroughCodecs,
                    forceTrueHd = normalized.forceTrueHdPassthrough,
                    bluetoothAudioActive = btActive,
                )
                val targetStage = selectInitialAudioPassthroughStage(
                    config = normalized,
                    bluetoothAudioActive = btActive,
                    supportsIec192k8ch = holder.audioProbe.supportsIec192k8ch,
                    supportsRawDirectBitstream = holder.audioProbe.supportsRawDirectBitstream,
                )
                synchronized(holder.aoFallbackLock) {
                    holder.audioFallbackGate.onRoutingReloadQueued()
                    holder.audioStage = targetStage
                }
                val (afChain, effectiveVol) = resolveAudioFiltersAndVolume(holder, targetStage)
                holder.nativeExecutor.submit {
                    runCatching {
                        when (targetStage) {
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
                                    if (normalized.stereoDownmix || btActive) "stereo" else "7.1,5.1,stereo",
                                )
                                holder.mpv.setPropertyString("audio-format", "s24")
                            }
                        }
                        holder.mpv.setPropertyString("af", afChain)
                        holder.mpv.setPropertyInt("volume", effectiveVol)
                    }
                    holder.audioFallbackGate.onReloadStarting()
                    runCatching { holder.mpv.command(arrayOf("ao-reload")) }
                }
            } else {
                applyAudioFiltersAndVolume(holder)
            }
            if (delta.videoDecoderChanged) holder.decoderMode = normalized.videoDecoderMode
            holder.nativeExecutor.submit {
                if (delta.videoDecoderChanged) {
                    val hwdecTarget = if (normalized.videoDecoderMode == VideoDecoderMode.SOFTWARE) "no" else "mediacodec-copy"
                    runCatching { holder.mpv.setPropertyString("hwdec", hwdecTarget) }
                }
                if (delta.doviModeChanged) {
                    val forceHdr10 = normalized.doviProfile7Mode == DoviProfile7Mode.FORCE_HDR10
                    runCatching { holder.mpv.setPropertyString("target-colorspace-hint", if (forceHdr10) "no" else "yes") }
                    runCatching { holder.mpv.setPropertyString("hdr-compute-peak", "no") }
                }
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
            surfaceCoordinator.attachSurfaceView(slotId, surfaceView) { id ->
                synchronized(stateLock) { slotHolders[id] }
            }
        }
    }

    fun detachSurfaceView(slotId: Int, surfaceView: SurfaceView? = null) {
        runOnMain {
            surfaceCoordinator.detachSurfaceView(slotId, surfaceView) { id ->
                synchronized(stateLock) { slotHolders[id] }
            }
        }
    }

    override fun releaseSlot(slotId: Int) {
        val token: Long
        val holder: MpvSlotHolder?
        synchronized(stateLock) {
            handles.remove(slotId)
            pendingOpens.remove(slotId)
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
            pendingOpens.clear()
            slotHolders.clear()
            surfacePairs = surfaceCoordinator.clearAttachedSurfacesLocked()
            token = lifecycleCoordinator.beginReleaseAll()
        }
        holders.forEach { it.openJob?.cancel() }
        val clearAllSync = synchronized(stateLock) {
            lifecycleCoordinator.shouldExecuteReleaseAll(token)
        }
        if (clearAllSync) {
            _slots.value = emptyMap()
            playbackResourceGuard.releaseAll()
        } else {
            val staleIds = synchronized(stateLock) {
                lifecycleCoordinator.staleSlotsAfterReleaseAll(_slots.value.keys, token)
            }
            if (staleIds.isNotEmpty()) {
                _slots.update { it - staleIds.toSet() }
            }
        }
        runOnMain {
            surfacePairs.forEach { (id, sv) -> surfaceCoordinator.removeSurfaceCallback(id, sv) }
            holders.forEach { disposeHolder(it) }
            val clearAll = synchronized(stateLock) {
                lifecycleCoordinator.shouldExecuteReleaseAll(token)
            }
            if (clearAll) {
                _slots.value = emptyMap()
                playbackResourceGuard.releaseAll()
            } else {
                val staleIds = synchronized(stateLock) {
                    lifecycleCoordinator.staleSlotsAfterReleaseAll(_slots.value.keys, token)
                }
                if (staleIds.isNotEmpty()) {
                    _slots.update { it - staleIds.toSet() }
                }
                syncPlaybackSystemResources()
            }
            listeners.forEach { it.onPoolChanged() }
            listeners.forEach { it.onPlaybackActivityChanged() }
        }
    }

    private fun attachSurfaceToHolder(holder: MpvSlotHolder, surfaceView: SurfaceView) {
        surfaceCoordinator.attachSurfaceToHolder(holder, surfaceView)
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
        // M191: Register ViewerTransport drain BEFORE releasing StreamCapacity lease so Media3 awaits mpv teardown.
        holder.providerDrain.begin()
        StreamCapacity.device.release(holder)
        releaseDohSession(holder)
        holder.activeSmbProxyUrl?.let { proxyUrl ->
            holder.activeSmbProxyUrl = null
            revokeSmbLoopbackRoute(proxyUrl)
        }
        releaseHolderMediaSession(holder)
        holder.attachedSurfaceView?.let { sv ->
            if (holder.lastAppliedSurfaceFrameRate > 0f) {
                surfaceCoordinator.resetSurfaceFrameRate(sv.holder?.surface)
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
        val disposedHere = holder.nativeExecutor.dispose(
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
                try {
                    runCatching { mpvToDestroy.destroy() }
                    if (timeshiftDir != null) {
                        runCatching { timeshiftDir.deleteRecursively() }
                    }
                } finally {
                    holder.providerDrain.complete()
                }
            },
        )
        if (!disposedHere) {
            holder.providerDrain.complete()
        }
        audioFocusTracker.clearTransientPause(holder.slotId)
        updateAudioFocusForActiveHolders()
        syncPlaybackSystemResources()
    }

    /**
     * Retires [holder] so a matching subsequent open can reuse its warm native `MPVLib` handle,
     * dedicated [MpvSerialExecutor], and attached `SurfaceView` without `awaitQuiesce` + `init()`.
     * All old observers are removed, per-stream network options/properties are cleared, and the
     * `StreamCapacity` lease / `ViewerTransport` drain handoff stay intact.
     */
    private fun retireHolderForReuse(holder: MpvSlotHolder) {
        if (holder.released) return
        holder.released = true
        holder.stoppingIntentionally = true
        holder.openJob?.cancel()
        holder.openJob = null
        holder.swFallbackJob?.cancel()
        holder.swFallbackJob = null
        holder.telemetryJob?.cancel()
        holder.telemetryJob = null
        holder.providerDrain.begin()
        StreamCapacity.device.release(holder)
        releaseDohSession(holder)
        holder.activeSmbProxyUrl?.let { proxyUrl ->
            holder.activeSmbProxyUrl = null
            revokeSmbLoopbackRoute(proxyUrl)
        }
        releaseHolderMediaSession(holder)
        val eventObs = holder.eventObserver
        holder.eventObserver = null
        val logObs = holder.logObserver
        holder.logObserver = null
        val mpv = holder.mpv
        val queued = holder.nativeExecutor.submit {
            try {
                eventObs?.let { obs -> runCatching { mpv.removeObserver(obs) } }
                logObs?.let { obs -> runCatching { mpv.removeLogObserver(obs) } }
                runCatching { mpv.command(arrayOf("stop")) }
                for (key in RUNTIME_NETWORK_OPTION_KEYS) {
                    runCatching { mpv.setOptionString(key, "") }
                }
                runCatching { mpv.setPropertyString("af", "") }
                runCatching { mpv.setPropertyDouble("audio-delay", 0.0) }
                runCatching { mpv.setPropertyDouble("sub-delay", 0.0) }
                runCatching { mpv.setPropertyDouble("speed", 1.0) }
                runCatching { mpv.setPropertyString("aid", "auto") }
                runCatching { mpv.setPropertyString("sid", "auto") }
            } finally {
                holder.providerDrain.complete()
            }
        }
        if (!queued) {
            holder.providerDrain.complete()
        }
        audioFocusTracker.clearTransientPause(holder.slotId)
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
            runCatching { holder.mpv.setPropertyInt("hue", c.hue) }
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
        surfaceCoordinator.applyAspectMode(holder)
    }

    private fun triggerAudioStageFallback(holder: MpvSlotHolder, failedAttempt: Int) {
        val nextStage = synchronized(holder.aoFallbackLock) {
            if (holder.isDisposedOrDestroying()) return
            val next = holder.audioFallbackGate.nextStage(
                failedAttempt = failedAttempt,
                current = holder.audioStage,
                bluetoothAudioActive = holder.bluetoothAudioActive,
            ) ?: return
            holder.audioStage = next
            holder.structuralReuseKey = null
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
            }
            holder.audioFallbackGate.onReloadStarting()
            runCatching { holder.mpv.command(arrayOf("ao-reload")) }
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

    private fun readVideoMetricsNative(holder: MpvSlotHolder): VideoMetricsSnapshot? {
        val mpv = holder.mpv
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
        val dhdr10Plus = if (!holder.dhdr10PlusUnsupported) {
            val raw = runCatching { mpv.getPropertyString("video-params/dhdr10-plus") }.getOrNull()
            if (raw == null) {
                holder.dhdr10PlusUnsupported = true
                ""
            } else {
                raw
            }
        } else {
            ""
        }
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
        // bwdif itself reports progressive output. Latch the input classification
        // until a new source gets its own MpvSlotHolder.
        val interlacedChanged = metrics.interlaced && !holder.streamInterlaced
        if (interlacedChanged) holder.streamInterlaced = true
        if (interlacedChanged && holder.deinterlaceOverride == null) {
            applyVideoFiltersNativeAsync(holder)
        }
        val changed = metrics.width != holder.videoWidth ||
            metrics.height != holder.videoHeight ||
            kotlin.math.abs(metrics.aspect - holder.displayAspectRatio) > 0.001f ||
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
        holder.sessionPlayer?.publishSnapshot(holder.toSessionSnapshot())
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
            val metrics = readVideoMetricsNative(holder) ?: return@submit
            runOnMain {
                applyVideoMetricsAndNotify(holder, metrics)
            }
        }
    }

    private fun maybeApplySeamlessSurfaceFrameRate(holder: MpvSlotHolder) {
        surfaceCoordinator.maybeApplySeamlessSurfaceFrameRate(holder)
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

    private fun syncPlaybackSystemResources() {
        val (hasPlaying, hasActive) = synchronized(stateLock) {
            var playing = false
            var active = false
            for (h in slotHolders.values) {
                if (h.released) continue
                if (h.isPlaying) {
                    playing = true
                    active = true
                    break
                }
                if (h.playWhenReady && h.isBuffering) {
                    active = true
                }
            }
            playing to active
        }
        playbackResourceGuard.sync(hasPlayingSlot = hasPlaying, hasActivePlayback = hasActive)
    }

    private fun handleAudioBecomingNoisy() {
        runOnMain {
            val activeSlotIds = synchronized(stateLock) {
                slotHolders.values
                    .filter { !it.released && (it.isPlaying || (it.playWhenReady && it.isBuffering)) }
                    .map { it.slotId }
            }
            for (slotId in activeSlotIds) {
                acquireSlot(slotId).pause()
                listeners.forEach { it.onExternalPlaybackCommand(slotId, false) }
            }
            syncPlaybackSystemResources()
        }
    }

    private fun publishSlotState(holder: MpvSlotHolder) {
        if (holder.isDisposedOrDestroying()) return
        val isActive = synchronized(stateLock) { slotHolders[holder.slotId] === holder && !holder.released }
        if (!isActive) return
        val state = holder.toSlotState()
        _slots.update { cur -> cur + (holder.slotId to state) }
        holder.sessionPlayer?.publishSnapshot(holder.toSessionSnapshot())
        syncPlaybackSystemResources()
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

    private fun attachMpvObservers(holder: MpvSlotHolder, observeProperties: Boolean = true) {
        val logObserver = object : MPVLib.LogObserver {
            override fun logMessage(prefix: String, level: Int, text: String) {
                if (holder.isDisposedOrDestroying() || (holder.reusedHandle && !holder.loadfileSubmitted)) return
                parseHttpStatusFromMpvLog(text)?.let { code ->
                    holder.lastObservedHttpStatus = code
                }
                MpvStreamSecurity.parseTlsErrorFromMpvLog(prefix, level, text)?.let { tlsErr ->
                    holder.lastObservedTlsError = tlsErr
                }
                if (isAudioOutputInitFailure(prefix, level, text)) {
                    val failedAttempt = holder.audioFallbackGate.currentAttempt()
                    runOnMain {
                        if (!holder.isDisposedOrDestroying()) triggerAudioStageFallback(holder, failedAttempt)
                    }
                }
            }
        }
        val eventObserver = object : MPVLib.EventObserver {
            override fun eventProperty(property: String) = Unit

            override fun eventProperty(property: String, value: Long) {
                if (holder.isDisposedOrDestroying() || holder.awaitingStartFile) return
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
                if (holder.isDisposedOrDestroying() || holder.awaitingStartFile) return
                when (property) {
                    "time-pos" -> if (value.isFinite() && value >= 0.0) {
                        holder.lastKnownTimePosSec = value
                        holder.lastKnownPositionMs = (value * 1000.0).toLong()
                    }
                    "duration" -> if (value.isFinite() && value > 0.0) {
                        holder.lastKnownDurationMs = (value * 1000.0).toLong()
                    }
                    "demuxer-cache-duration" -> if (value.isFinite() && value >= 0.0) {
                        holder.lastKnownBufferSec = value
                    }
                    "demuxer-cache-time" -> if (value.isFinite() && value >= 0.0) {
                        holder.lastKnownCacheEndSec = value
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
                if (holder.isDisposedOrDestroying() || holder.awaitingStartFile) return
                when (property) {
                    "pause" -> runOnMain {
                        if (holder.isDisposedOrDestroying()) return@runOnMain
                        // M121: Ignore engine-made pause events (initial observeProperty=false or pre-loadfile seek hold)
                        // before FILE_LOADED so they never overwrite desiredPlayWhenReady or emit spurious pause state.
                        val hasPendingResumeSeek = !holder.isLive &&
                            holder.pendingSeekMs > 0L &&
                            holder.pendingSeekMs != C.TIME_UNSET &&
                            holder.pendingSeekMs != PlaybackConstants.TIME_UNSET
                        if (!holder.hasMediaItem || hasPendingResumeSeek) return@runOnMain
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
                        if (value && !holder.streamInterlaced) {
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
                if (holder.isDisposedOrDestroying() || holder.awaitingStartFile) return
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
                    if (eventId == MPVLib.MpvEvent.MPV_EVENT_START_FILE) {
                        if (holder.reusedHandle && !holder.loadfileSubmitted) return@runOnMain
                        holder.awaitingStartFile = false
                    } else if (holder.awaitingStartFile && eventId != MPVLib.MpvEvent.MPV_EVENT_SHUTDOWN) {
                        return@runOnMain
                    }
                    when (eventId) {
                        MPVLib.MpvEvent.MPV_EVENT_START_FILE -> {
                            holder.interruptOutputObservation()
                            holder.playbackRestarted = false
                            holder.firstFrameRendered = false
                            holder.lastFallbackFrameToken = null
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
                            val wantPlayAfterLoad = holder.desiredPlayWhenReady
                            holder.playWhenReady = wantPlayAfterLoad
                            holder.isPlaying = wantPlayAfterLoad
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
                            val playWhenReady = holder.desiredPlayWhenReady
                            holder.nativeExecutor.submit {
                                runCatching { holder.mpv.setPropertyString("af", afChain) }
                                runCatching { holder.mpv.setPropertyInt("volume", effectiveVol) }
                                runCatching { holder.mpv.setPropertyInt("contrast", picControls.contrast) }
                                runCatching { holder.mpv.setPropertyInt("brightness", picControls.brightness) }
                                runCatching { holder.mpv.setPropertyInt("saturation", picControls.saturation) }
                                runCatching { holder.mpv.setPropertyInt("gamma", picControls.gamma) }
                                runCatching { holder.mpv.setPropertyInt("hue", picControls.hue) }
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
                                val metrics = readVideoMetricsNative(holder)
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
                                val metrics = readVideoMetricsNative(holder)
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
                                val session = holder.dohSession
                                val failure = session?.lastFailure()
                                val kind = failure?.proxyKind
                                val policyBlock = kind == ProxyFailureKind.BLOCKED_BY_POLICY
                                val transportBlock = policyBlock || kind == ProxyFailureKind.BLOCKED_HTTPS_DOWNGRADE
                                val httpCode = if (kind == null) failure?.httpStatus ?: holder.lastObservedHttpStatus else null
                                val errorCode = if (transportBlock) PlaybackErrorCode.TRANSPORT_BLOCKED else PlaybackErrorCode.UNAVAILABLE
                                holder.errorCode = errorCode
                                val localized = AppLocaleContext.wrap(appContext)
                                val generic = localized.getString(R.string.err_channel_could_not_play)
                                val msg = when {
                                    policyBlock -> localized.getString(R.string.err_stream_target_blocked)
                                    transportBlock -> localized.getString(R.string.err_provider_https_stream)
                                    httpCode != null -> "$generic (HTTP $httpCode)"
                                    !holder.lastObservedTlsError.isNullOrBlank() -> "$generic (TLS)"
                                    else -> generic
                                }
                                holder.errorMessage = msg
                                updateAudioFocusForActiveHolders()
                                publishSlotState(holder)
                                val errEvent = SlotErrorEvent(
                                    errorCode = errorCode,
                                    localizedMessage = msg,
                                    httpStatusCode = httpCode,
                                    retryAfterHeader = failure?.retryAfter,
                                    transportErrorMessage = if (transportBlock) "" else null,
                                    isBlockedByNetworkPolicy = policyBlock,
                                    isTransientTransportError = kind == ProxyFailureKind.UPSTREAM_UNREACHABLE,
                                    emptyHttpResponse = failure == null && httpCode == null && session?.emptyHttpResponse() == true,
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
            if (observeProperties) {
                holder.mpv.observeProperty("pause", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
                holder.mpv.observeProperty("paused-for-cache", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
                holder.mpv.observeProperty("time-pos", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
                holder.mpv.observeProperty("duration", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
                holder.mpv.observeProperty("demuxer-cache-duration", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
                holder.mpv.observeProperty("demuxer-cache-time", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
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
    }

    private fun refreshCachedMpvDiagnosticsProperties(holder: MpvSlotHolder) {
        val posSec = runCatching { holder.mpv.getPropertyDouble("time-pos") }.getOrNull()
        if (posSec != null && posSec.isFinite() && posSec >= 0.0) {
            holder.lastKnownTimePosSec = posSec
            holder.lastKnownPositionMs = (posSec * 1000.0).toLong()
        }
        val durSec = runCatching { holder.mpv.getPropertyDouble("duration") }.getOrNull()
        if (durSec != null && durSec.isFinite() && durSec > 0.0) {
            holder.lastKnownDurationMs = (durSec * 1000.0).toLong()
        }
        val cacheSec = runCatching { holder.mpv.getPropertyDouble("demuxer-cache-duration") }.getOrNull()
        if (cacheSec != null && cacheSec.isFinite() && cacheSec >= 0.0) {
            holder.lastKnownBufferSec = cacheSec
        }
        val cacheEndSec = runCatching { holder.mpv.getPropertyDouble("demuxer-cache-time") }.getOrNull()
        if (cacheEndSec != null && cacheEndSec.isFinite() && cacheEndSec >= 0.0) {
            holder.lastKnownCacheEndSec = cacheEndSec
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
        val sample = holder.nativeExecutor.executeSuspend {
            val mpv = holder.mpv
            if (mpv.getPropertyBoolean("vo-configured") != true || mpv.getPropertyBoolean("seeking") == true ||
                mpv.getPropertyBoolean("current-tracks/video/image") == true ||
                mpv.getPropertyBoolean("current-tracks/video/albumart") == true
            ) return@executeSuspend null
            // Fresh GPU passes exclude OSD redraws. Some builds expose only the structured property.
            // AND-07: Cache unsupported properties per engine instance so unavailable fields don't spam E mpv every second.
            val last = if (!holder.voPassesSubPropUnsupported) {
                mpv.getPropertyInt("vo-passes/fresh/0/last")?.takeIf { it > 0 }
                    ?: run { holder.voPassesSubPropUnsupported = true; null }
            } else null
            val token = if (last != null) {
                val avg = mpv.getPropertyInt("vo-passes/fresh/0/avg") ?: 0
                (last.toLong() shl 32) + avg
            } else if (!holder.voPassesUnsupported) {
                val raw = mpv.getPropertyString("vo-passes")
                if (raw == null) {
                    holder.voPassesUnsupported = true
                    null
                } else {
                    MpvRenderSample.freshToken(raw)
                }
            } else {
                null
            }
            val estFrame = if (token == null) {
                runCatching { mpv.getPropertyInt("estimated-frame-number") }.getOrNull()?.toLong()
            } else {
                null
            }
            val videoPtsMs = if (token == null && !holder.videoPtsUnsupported) {
                val pts = runCatching { mpv.getPropertyDouble("video-pts") }.getOrNull()
                if (pts == null) {
                    if (estFrame != null && estFrame > 0L) holder.videoPtsUnsupported = true
                    null
                } else {
                    pts.takeIf { it.isFinite() && it > 0.0 }?.let { (it * 1_000.0).toLong() }
                }
            } else {
                null
            }
            VideoOutputSample(
                token = token,
                estimatedFrameNumber = estFrame,
                videoPtsMs = videoPtsMs,
            )
        }
        if (holder.outputEpoch != epoch || !canWatchOutput(holder)) return
        if (sample == null) {
            holder.videoOutputGuard.suspendObservation()
            return
        }
        val (frameConfirmed, effectiveToken) = shouldLatchFirstFrameRendered(
            sample = sample,
            previousFallbackToken = holder.lastFallbackFrameToken,
        )
        holder.lastFallbackFrameToken = if (sample.token == null) effectiveToken else null
        if (frameConfirmed && !holder.firstFrameRendered && holder.streamUrl.isNotBlank()) {
            holder.firstFrameRendered = true
            if (holder.slotId == 0 && holder.isLive && !holder.zapPhaseLogged && holder.openStartElapsedMs > 0L) {
                holder.zapPhaseLogged = true
                val totalMs = SystemClock.elapsedRealtime() - holder.openStartElapsedMs
                runCatching {
                    android.util.Log.d(
                        "DialbirdZap",
                        "engine=libmpv slot=0 live reused=${holder.reusedHandle} " +
                            "handoffMs=${holder.handoffElapsedMs} redirectMs=${holder.redirectElapsedMs} " +
                            "loadMs=${holder.loadfileElapsedMs} firstFrameMs=$totalMs",
                    )
                }
            }
            publishSlotState(holder)
            listeners.forEach { it.onFirstVideoFrame(holder.slotId, holder.streamUrl) }
        }
        val action = holder.videoOutputGuard.sample(SystemClock.elapsedRealtime(), effectiveToken, true)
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
            holder.providerDrain.stopNative(holder.nativeExecutor) { holder.mpv.command(arrayOf("stop")) }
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
        } else {
            holder.desiredPlayWhenReady = false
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
                        holder.desiredPlayWhenReady = true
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

    private fun createAndPublishMediaSessionIfEligible(holder: MpvSlotHolder) {
        if (holder.slotId != 0 || holder.isMultiView || !holder.enableMediaSession || holder.isDisposedOrDestroying()) {
            return
        }
        if (holder.mediaSession != null) return
        val binding = sessionAdapter.createAndPublish(
            slotId = holder.slotId,
            prepGen = holder.prepGen,
            initialSnapshot = holder.toSessionSnapshot(),
        ) ?: return
        holder.sessionPlayer = binding.sessionPlayer
        holder.mediaSession = binding.mediaSession
    }

    private fun releaseHolderMediaSession(holder: MpvSlotHolder) {
        val session = holder.mediaSession
        val sessionPlayer = holder.sessionPlayer
        holder.mediaSession = null
        holder.sessionPlayer = null
        sessionAdapter.release(session, sessionPlayer, holder.slotId)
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
        retryable: Boolean = false,
    ) {
        holder.openJob?.cancel()
        holder.openJob = null
        holder.swFallbackJob?.cancel()
        holder.swFallbackJob = null
        holder.telemetryJob?.cancel()
        holder.telemetryJob = null
        audioFocusTracker.clearTransientPause(holder.slotId)
        StreamCapacity.device.release(holder)
        releaseDohSession(holder)
        holder.activeSmbProxyUrl?.let { proxyUrl ->
            holder.activeSmbProxyUrl = null
            revokeSmbLoopbackRoute(proxyUrl)
        }
        holder.status = SlotPlaybackStatus.ERROR
        if (!retryable) {
            holder.playWhenReady = false
        }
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
            if (!retryable) {
                it.onStreamUnavailable(holder.slotId, errorCode, message)
            }
        }
    }

    private inner class AndroidMpvSlotHandle(
        private val slotId: Int,
    ) : PlayerSlotHandle {

        override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {
            val pending = synchronized(stateLock) {
                PendingOpen(lifecycleCoordinator.beginOpen(slotId), config.playWhenReady).also { pendingOpens[slotId] = it }
            }
            try {
                openPending(request, config, pending.token)
            } finally {
                synchronized(stateLock) {
                    if (pendingOpens[slotId] === pending) pendingOpens.remove(slotId)
                }
            }
        }

        private suspend fun openPending(
            request: ResolvedPlaybackRequest,
            config: SlotPlaybackConfig,
            openToken: SlotLifecycleCoordinator.OpenToken,
        ) {
            val openStartMs = SystemClock.elapsedRealtime()
            val initialUrlBlank = request.url.isBlank()
            val hasPortalResolver = request.resolvePortalLinkSuspend != null || request.resolvePortalLink != null
            val initialVerifiedLocal = !initialUrlBlank && !hasPortalResolver && MpvStreamSecurity.isVerifiedLocalFileUrl(appContext, request.url)
            if (!hasPortalResolver && (initialUrlBlank ||
                    !MpvStreamSecurity.isAllowedPlaybackUrl(request.url, isVerifiedLocalFile = initialVerifiedLocal))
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
            if (!hasPortalResolver && MpvStreamSecurity.isHttpsUrl(request.url) && caBundlePath.isNullOrBlank()) {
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

            // Probe Bluetooth output sink, direct audio profiles, and DeviceProfile tier off the Main
            // thread before deciding whether the existing warm libmpv handle can be reused.
            val envSnapshot = withContext(Dispatchers.IO) {
                val audioProbe = probeDirectAudioCapabilities(appContext, config.engineConfig)
                val tier = DeviceProfile.tier(appContext)
                val hwCodecs = probeDeviceHwdecCodecs(appContext)
                OpenEnvSnapshot(
                    audioProbe = audioProbe,
                    memoryTier = tier,
                    hwdecCodecs = hwCodecs,
                    timeshiftDir = null,
                )
            }

            var pendingTimeshiftDir: File? = null
            try {
                withContext(Dispatchers.Main.immediate) {
                    val stillCurrent = synchronized(stateLock) {
                        lifecycleCoordinator.isOpenStillCurrent(slotId, openToken)
                    }
                    if (!stillCurrent) return@withContext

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
                    val requestedDecoder = config.videoDecoderOverride ?: normalizedEngineCfg.videoDecoderMode
                    val wantsTimeshift = config.isLive &&
                        normalizedEngineCfg.liveTimeshiftSec > 0 &&
                        !config.bypassVodDiskCache
                    val basePreInitOptions = buildRuntimeMpvOptions(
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
                        timeshiftCacheDir = null,
                    ).apply {
                        // Never install per-request network headers/referrer/user-agent/stream-lavf-o before redirect resolution.
                        keys.removeAll(RUNTIME_NETWORK_OPTION_KEYS_SET)
                    }
                    val candidateReuseKey = MpvOptionsBuilder.buildStructuralReuseKey(
                        preInitOptions = basePreInitOptions,
                        doviProfile7Mode = normalizedEngineCfg.doviProfile7Mode,
                        isLive = config.isLive,
                        isMultiView = config.isMultiView,
                        enableMediaSession = config.enableMediaSession,
                        memoryTier = envSnapshot.memoryTier,
                    )
                    val existingHolder = synchronized(stateLock) { slotHolders[slotId] }
                    val canReuse = existingHolder != null &&
                        !wantsTimeshift &&
                        canReuseWarmMpvHolder(
                            holderReleased = existingHolder.released,
                            executorDisposed = existingHolder.nativeExecutor.isDisposedOrDestroying,
                            existingKey = existingHolder.structuralReuseKey,
                            candidateKey = candidateReuseKey,
                            existingActiveVo = existingHolder.activeVo,
                            candidateVo = initialVo,
                            existingDecoderMode = existingHolder.decoderMode,
                            candidateDecoderMode = requestedDecoder,
                            voFallbackAttempted = existingHolder.voFallbackAttempted,
                            swFallbackAttempted = existingHolder.swFallbackAttempted,
                            hasTimeshiftDir = existingHolder.timeshiftDir != null,
                            loadfileSubmitted = existingHolder.loadfileSubmitted,
                            hasMediaItem = existingHolder.hasMediaItem,
                            firstFrameRendered = existingHolder.firstFrameRendered,
                            status = existingHolder.status,
                            stoppingIntentionally = existingHolder.stoppingIntentionally,
                        )
                    val audioOnly = backgroundAudioOnly

                    val gen: Long
                    val nativeExecutor: MpvSerialExecutor
                    val activeMpv: MPVLib
                    val reusedHandle: Boolean
                    val allocatedTimeshiftDir: File?
                    val inheritedSurfaceView: SurfaceView?
                    val inheritedSurfaceAttached: Boolean
                    val nativeSurface: MpvNativeSurfaceState
                    val cacheLimits: MpvCacheLimits
                    val inheritedSurfaceFrameRate: Float
                    val inheritedVoPassesSubPropUnsupported: Boolean
                    val inheritedVoPassesUnsupported: Boolean
                    val inheritedVideoPtsUnsupported: Boolean
                    val inheritedDhdr10PlusUnsupported: Boolean

                    if (canReuse) {
                        val removed = synchronized(stateLock) {
                            if (slotHolders[slotId] === existingHolder) slotHolders.remove(slotId) else null
                        }
                        if (removed === existingHolder) {
                            inheritedSurfaceView = existingHolder.attachedSurfaceView
                            inheritedSurfaceAttached = existingHolder.surfaceAttachedToMpv
                            nativeSurface = existingHolder.nativeSurface
                            cacheLimits = MpvCacheLimits.fromOptions(basePreInitOptions)
                            inheritedSurfaceFrameRate = existingHolder.lastAppliedSurfaceFrameRate
                            inheritedVoPassesSubPropUnsupported = existingHolder.voPassesSubPropUnsupported
                            inheritedVoPassesUnsupported = existingHolder.voPassesUnsupported
                            inheritedVideoPtsUnsupported = existingHolder.videoPtsUnsupported
                            inheritedDhdr10PlusUnsupported = existingHolder.dhdr10PlusUnsupported
                            retireHolderForReuse(existingHolder)
                            gen = nextPrepGen.getAndIncrement()
                            nativeExecutor = existingHolder.nativeExecutor
                            activeMpv = existingHolder.mpv
                            reusedHandle = true
                            allocatedTimeshiftDir = null
                        } else {
                            return@withContext
                        }
                    } else {
                        val previousHolder = synchronized(stateLock) { slotHolders.remove(slotId) }
                        previousHolder?.let { disposeHolder(it) }
                        if (previousHolder != null) {
                            withContext(Dispatchers.IO) {
                                previousHolder.nativeExecutor.awaitQuiesce(timeoutMs = 500L)
                            }
                        }
                        val createdTimeshiftDir = if (wantsTimeshift) {
                            withContext(Dispatchers.IO) {
                                if (DeviceProfile.isFdPressureHigh()) {
                                    null
                                } else {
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
                                }
                            }
                        } else {
                            null
                        }
                        pendingTimeshiftDir = createdTimeshiftDir
                        val stillCurrentBeforeInit = synchronized(stateLock) {
                            lifecycleCoordinator.isOpenStillCurrent(slotId, openToken)
                        }
                        if (!stillCurrentBeforeInit) {
                            createdTimeshiftDir?.let { dir ->
                                unregisterActiveTimeshiftDir(dir)
                                cleanupScope.launch { runCatching { dir.deleteRecursively() } }
                            }
                            return@withContext
                        }
                        val preInitOptions = if (createdTimeshiftDir != null) {
                            buildRuntimeMpvOptions(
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
                                timeshiftCacheDir = createdTimeshiftDir.absolutePath,
                            ).apply {
                                keys.removeAll(RUNTIME_NETWORK_OPTION_KEYS_SET)
                            }
                        } else {
                            basePreInitOptions
                        }
                        gen = nextPrepGen.getAndIncrement()
                        nativeExecutor = MpvSerialExecutor(slotId, gen)
                        val destroyedMpv = java.util.concurrent.atomic.AtomicBoolean(false)
                        fun cleanupTimeshiftDir() {
                            createdTimeshiftDir?.let { dir ->
                                unregisterActiveTimeshiftDir(dir)
                                runCatching { dir.deleteRecursively() }
                            }
                        }

                        // M164: Call nativeExecutor.executeSuspend directly (no extra withContext(IO) hop)
                        // and track the initialized instance in an AtomicReference so cancellation before Main
                        // resumption can never leak an initialized native MPVLib instance.
                        val createdInstanceRef = java.util.concurrent.atomic.AtomicReference<MPVLib?>(null)
                        val createdMpv = try {
                            nativeExecutor.executeSuspend(
                                onDropped = { droppedMpv ->
                                    val toDestroy = createdInstanceRef.getAndSet(null) ?: droppedMpv
                                    val disposedHere = nativeExecutor.dispose(
                                        quiesce = {},
                                        destroy = {
                                            if (toDestroy != null && destroyedMpv.compareAndSet(false, true)) {
                                                runCatching { toDestroy.destroy() }
                                            }
                                            cleanupTimeshiftDir()
                                        },
                                    )
                                    if (!disposedHere && toDestroy != null && destroyedMpv.compareAndSet(false, true)) {
                                        runCatching { toDestroy.destroy() }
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
                                    createdInstanceRef.set(instance)
                                    instance
                                }
                            }?.also { createdInstanceRef.set(null) }
                        } catch (c: CancellationException) {
                            val leaked = createdInstanceRef.getAndSet(null)
                            val disposedHere = nativeExecutor.dispose(
                                quiesce = {},
                                destroy = {
                                    if (leaked != null && destroyedMpv.compareAndSet(false, true)) {
                                        runCatching { leaked.destroy() }
                                    }
                                    cleanupTimeshiftDir()
                                },
                            )
                            if (!disposedHere && leaked != null && destroyedMpv.compareAndSet(false, true)) {
                                runCatching { leaked.destroy() }
                            }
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
                                    cleanupTimeshiftDir()
                                },
                            )
                            val msg = AppLocaleContext.wrap(appContext).getString(R.string.err_channel_could_not_play)
                            emitOpenFailure(slotId, config, PlaybackErrorCode.UNAVAILABLE, msg)
                            return@withContext
                        }
                        activeMpv = createdMpv
                        reusedHandle = false
                        allocatedTimeshiftDir = createdTimeshiftDir
                        inheritedSurfaceView = null
                        inheritedSurfaceAttached = false
                        nativeSurface = MpvNativeSurfaceState()
                        cacheLimits = MpvCacheLimits.fromOptions(preInitOptions)
                        inheritedSurfaceFrameRate = 0f
                        inheritedVoPassesSubPropUnsupported = false
                        inheritedVoPassesUnsupported = false
                        inheritedVideoPtsUnsupported = false
                        inheritedDhdr10PlusUnsupported = false
                    }

                    val startPos = config.startPositionMs?.takeIf {
                        it > 0L && it != C.TIME_UNSET && it != PlaybackConstants.TIME_UNSET
                    } ?: PlaybackConstants.TIME_UNSET

                    val holder = MpvSlotHolder(
                        slotId = slotId,
                        prepGen = gen,
                        openToken = openToken,
                        requiresLease = request.quota != null,
                        audioProbe = envSnapshot.audioProbe,
                        mpv = activeMpv,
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
                        timeshiftDir = allocatedTimeshiftDir,
                        enableMediaSession = config.enableMediaSession,
                        voPassesSubPropUnsupported = inheritedVoPassesSubPropUnsupported,
                        voPassesUnsupported = inheritedVoPassesUnsupported,
                        videoPtsUnsupported = inheritedVideoPtsUnsupported,
                        dhdr10PlusUnsupported = inheritedDhdr10PlusUnsupported,
                        attachedSurfaceView = inheritedSurfaceView,
                        surfaceAttachedToMpv = inheritedSurfaceAttached,
                        nativeSurface = nativeSurface,
                        cacheLimits = cacheLimits,
                        lastAppliedSurfaceFrameRate = inheritedSurfaceFrameRate,
                        structuralReuseKey = if (!wantsTimeshift && allocatedTimeshiftDir == null) candidateReuseKey else null,
                        reusedHandle = reusedHandle,
                        awaitingStartFile = reusedHandle,
                        loadfileSubmitted = false,
                        openStartElapsedMs = openStartMs,
                    )
                    var registered = false
                    var boundSurface: SurfaceView? = null
                    synchronized(stateLock) {
                        if (lifecycleCoordinator.isOpenStillCurrent(slotId, openToken)) {
                            pendingOpens.remove(slotId)?.let { intent ->
                                holder.playWhenReady = intent.play
                                holder.desiredPlayWhenReady = intent.play
                            }
                            slotHolders[slotId] = holder
                            boundSurface = surfaceCoordinator.boundSurfaceLocked(slotId)
                            registered = true
                        }
                    }
                    if (!registered) {
                        disposeHolder(holder)
                        return@withContext
                    }
                    val bgNow = backgroundAudioOnly
                    if (reusedHandle || bgNow != audioOnly) {
                        holder.nativeExecutor.submit {
                            resolveForegroundRestoreVo(bgNow, holder.nativeSurfaceAttached, holder.activeVo)?.let { vo ->
                                holder.mpv.setPropertyString("vo", vo)
                            }
                            holder.mpv.setPropertyString("vid", if (bgNow) "no" else "auto")
                        }
                    }
                    createAndPublishMediaSessionIfEligible(holder)
                    attachMpvObservers(holder, observeProperties = !reusedHandle)
                    applyAspectMode(holder)
                    applyAudioFiltersAndVolume(holder)
                    applyPictureControlsNativeAsync(holder)
                    applyVideoFiltersNativeAsync(holder)
                    updateAudioFocusForActiveHolders()

                    boundSurface?.let { sv ->
                        val alreadyAttached = reusedHandle &&
                            holder.surfaceAttachedToMpv &&
                            holder.attachedSurfaceView === sv &&
                            holder.nativeSurfaceAttached
                        if (!alreadyAttached) {
                            attachSurfaceToHolder(holder, sv)
                        }
                    }
                    publishSlotState(holder)
                    listeners.forEach { it.onPoolChanged() }

                    val quota = request.quota
                    if (quota != null) {
                        val acquired = StreamCapacity.device.watch(
                            holder,
                            quota,
                            isAudible = { holder.playWhenReady && holder.volumeFactor > 0f },
                        ) {
                            // The recorder may claim the account off Main, so register the drain before posting.
                            holder.providerDrain.begin()
                            runOnMain {
                                val isCurrent = synchronized(stateLock) { slotHolders[slotId] === holder }
                                if (isCurrent && !holder.isDisposedOrDestroying()) {
                                    holder.stoppingIntentionally = true
                                    holder.openJob?.cancel()
                                    holder.openJob = null
                                    releaseHolderMediaSession(holder)
                                    val dirToDelete = holder.timeshiftDir.also { holder.timeshiftDir = null }
                                    holder.providerDrain.stopNative(holder.nativeExecutor) {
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
                        holder.providerDrain.onLeaseAcquired(quota.account)
                    }

                    holder.openJob = scope.launch {
                        // M191: Wait for any retiring Media3/mpv socket on this account before opening a new stream.
                        if (quota != null && !ViewerTransport.awaitHandoffForQuota(quota.account, quota.limit)) {
                            val msg = AppLocaleContext.wrap(appContext).getString(R.string.err_prev_stream_closing)
                            failActiveHolder(holder, PlaybackErrorCode.UNAVAILABLE, msg, retryable = true)
                            return@launch
                        }
                        holder.handoffElapsedMs = SystemClock.elapsedRealtime() - openStartMs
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
                            val msg = localized.getString(
                                if (transportErr != null) R.string.err_provider_requires_https else R.string.err_portal_open_channel,
                            )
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
                            // Register and transfer ownership before withContext can discard a cancelled result.
                            val proxyUrl = withContext(Dispatchers.IO) {
                                val route = resolveSmbLoopbackUrlOffMain(resolved)
                                val adopted = synchronized(stateLock) {
                                    if (isActive && !holder.isDisposedOrDestroying() &&
                                        slotHolders[slotId] === holder && lifecycleCoordinator.isOpenStillCurrent(slotId, openToken)
                                    ) {
                                        holder.activeSmbProxyUrl = route
                                        true
                                    } else false
                                }
                                if (!adopted) revokeSmbLoopbackRoute(route)
                                route.takeIf { adopted }
                            }
                            if (!isActive || holder.isDisposedOrDestroying() || synchronized(stateLock) { slotHolders[slotId] !== holder }) return@launch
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
                            holder.redirectElapsedMs = SystemClock.elapsedRealtime() - openStartMs
                            val stillValidAfterRedirect = isActive && !holder.isDisposedOrDestroying() && synchronized(stateLock) {
                                slotHolders[slotId] === holder && lifecycleCoordinator.isOpenStillCurrent(slotId, openToken)
                            }
                            if (!stillValidAfterRedirect) return@launch

                            val resolvedFinal = when (redirectResult) {
                                is MpvStreamSecurity.RedirectResolutionResult.Success -> redirectResult.request
                                is MpvStreamSecurity.RedirectResolutionResult.NetworkFailure -> {
                                    // M230: Transient DNS/connect failures during redirect preflight are retryable
                                    // network errors; keep playWhenReady intact and let SinglePlaybackRecoveryDelegate
                                    // run backup DNS / feed failover instead of firing terminal onStreamUnavailable.
                                    val msg = AppLocaleContext.wrap(appContext).getString(R.string.err_channel_could_not_play)
                                    failActiveHolder(holder, PlaybackErrorCode.UNAVAILABLE, msg, retryable = true)
                                    return@launch
                                }
                                is MpvStreamSecurity.RedirectResolutionResult.Blocked -> {
                                    val transportErr = redirectResult.cause?.let { CredentialTransportException.find(it) }
                                    val code = if (transportErr != null) {
                                        PlaybackErrorCode.TRANSPORT_BLOCKED
                                    } else {
                                        PlaybackErrorCode.UNAVAILABLE
                                    }
                                    val msg = AppLocaleContext.wrap(appContext).getString(
                                        if (transportErr != null) R.string.err_provider_requires_https else R.string.err_channel_could_not_play,
                                    )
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
                        // Transfer ownership on IO before cancellation can discard a newly registered route.
                        // Keep the logical URL for playback state, and give native code only the routed URL.
                        val routed = withContext(Dispatchers.IO) {
                            com.dialbird.app.data.config.runSuspendCatching {
                                val session = dohRouter.register(finalRequest, validatedSubs)
                                if (session != null) {
                                    val adopted = synchronized(stateLock) {
                                        if (isActive && !holder.stoppingIntentionally && !holder.isDisposedOrDestroying() &&
                                            slotHolders[slotId] === holder && lifecycleCoordinator.isOpenStillCurrent(slotId, openToken)
                                        ) {
                                            holder.dohSession = session
                                            true
                                        } else false
                                    }
                                    if (!adopted) {
                                        session.close()
                                        throw CancellationException("Playback superseded")
                                    }
                                }
                                session
                            }
                        }
                        if (!isActive || holder.isDisposedOrDestroying() || holder.stoppingIntentionally ||
                            synchronized(stateLock) {
                                slotHolders[slotId] !== holder || !lifecycleCoordinator.isOpenStillCurrent(slotId, openToken)
                            }
                        ) return@launch
                        val session = routed.getOrElse { failure ->
                            val blocked = failure is IllegalArgumentException
                            val msg = AppLocaleContext.wrap(appContext).getString(
                                if (blocked) R.string.err_stream_target_blocked else R.string.err_channel_could_not_play,
                            )
                            failActiveHolder(
                                holder,
                                if (blocked) PlaybackErrorCode.TRANSPORT_BLOCKED else PlaybackErrorCode.UNAVAILABLE,
                                msg,
                                retryable = !blocked,
                            )
                            return@launch
                        }
                        val loadRequest = session?.request ?: finalRequest
                        holder.validatedExternalSubtitles = session?.subtitles ?: validatedSubs
                        holder.streamUrl = logicalStreamUrl
                        val (rewrittenUrl, _) = if (skipExternalRedirectValidation) {
                            loadRequest.url to null
                        } else {
                            rewritePlexDirectForMpv(loadRequest.url)
                        }
                        val resolvedOpts = buildRuntimeMpvOptions(
                            request = loadRequest,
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
                        val playWhenReady = holder.desiredPlayWhenReady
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
                            holder.loadfileSubmitted = true
                            runCatching { holder.mpv.command(arrayOf("loadfile", rewrittenUrl, "replace")) }
                        }
                        holder.loadfileElapsedMs = SystemClock.elapsedRealtime() - openStartMs
                        publishSlotState(holder)

                        val hwEnabled = holder.decoderMode != VideoDecoderMode.SOFTWARE
                        holder.swFallbackJob?.cancel()
                        if (hwEnabled && holder.playWhenReady && !holder.swFallbackAttempted) {
                            holder.swFallbackJob = scope.launch {
                                // Network startup is not a decoder failure. Require ten seconds of
                                // actual demux/clock progress after FILE_LOADED, with video expected.
                                var lastPosition = holder.lastKnownPositionMs
                                var lastBuffered = holder.lastKnownBufferSec
                                var advancingSeconds = 0
                                while (advancingSeconds < 10) {
                                    delay(1_000L)
                                    if (holder.isDisposedOrDestroying() || holder.firstFrameRendered ||
                                        holder.videoWidth > 0 || holder.audioOnly || holder.radioConfirmed ||
                                        holder.status == SlotPlaybackStatus.IDLE || holder.status == SlotPlaybackStatus.ERROR ||
                                        synchronized(stateLock) { slotHolders[slotId] !== holder }
                                    ) return@launch
                                    val progressed = holder.lastKnownPositionMs > lastPosition ||
                                        holder.lastKnownBufferSec > lastBuffered
                                    if (!holder.hasMediaItem || !holder.playWhenReady || backgroundAudioOnly) {
                                        advancingSeconds = 0
                                    } else if (progressed) {
                                        advancingSeconds++
                                    }
                                    lastPosition = holder.lastKnownPositionMs
                                    lastBuffered = holder.lastKnownBufferSec
                                }
                                val active = synchronized(stateLock) { slotHolders[slotId] === holder }
                                if (!active || holder.isDisposedOrDestroying() || holder.swFallbackAttempted) {
                                    return@launch
                                }
                                val metrics = withContext(Dispatchers.IO) {
                                    holder.nativeExecutor.executeSuspend { readVideoMetricsNative(holder) }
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
                                    !holder.playWhenReady || holder.audioOnly || backgroundAudioOnly ||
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
                pendingTimeshiftDir?.let { dir ->
                    if (synchronized(stateLock) { slotHolders[slotId]?.timeshiftDir !== dir }) {
                        unregisterActiveTimeshiftDir(dir)
                        cleanupScope.launch { runCatching { dir.deleteRecursively() } }
                    }
                }
                throw c
            }
        }

        override fun play() {
            runOnMain {
                val holder = synchronized(stateLock) {
                    pendingOpens[slotId]?.play = true
                    slotHolders[slotId]
                } ?: return@runOnMain
                if (holder.isDisposedOrDestroying()) return@runOnMain
                audioFocusTracker.clearTransientPause(slotId)
                holder.desiredPlayWhenReady = true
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
                val holder = synchronized(stateLock) {
                    pendingOpens[slotId]?.play = false
                    slotHolders[slotId]
                } ?: return@runOnMain
                if (holder.isDisposedOrDestroying()) return@runOnMain
                audioFocusTracker.clearTransientPause(slotId)
                holder.desiredPlayWhenReady = false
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
                val holder = synchronized(stateLock) {
                    if (pendingOpens.remove(slotId) != null) lifecycleCoordinator.beginReleaseSlot(slotId)
                    slotHolders[slotId]
                } ?: return@runOnMain
                if (holder.isDisposedOrDestroying()) return@runOnMain
                holder.stoppingIntentionally = true
                holder.desiredPlayWhenReady = false
                holder.openJob?.cancel()
                holder.openJob = null
                holder.swFallbackJob?.cancel()
                holder.swFallbackJob = null
                holder.telemetryJob?.cancel()
                holder.telemetryJob = null
                audioFocusTracker.clearTransientPause(slotId)
                holder.providerDrain.begin()
                StreamCapacity.device.release(holder)
                releaseDohSession(holder)
                holder.activeSmbProxyUrl?.let { proxyUrl ->
                    holder.activeSmbProxyUrl = null
                    revokeSmbLoopbackRoute(proxyUrl)
                }
                holder.playWhenReady = false
                holder.isPlaying = false
                holder.isBuffering = false
                holder.status = SlotPlaybackStatus.IDLE
                if (holder.lastAppliedSurfaceFrameRate > 0f) {
                    surfaceCoordinator.resetSurfaceFrameRate(holder.attachedSurfaceView?.holder?.surface)
                    holder.lastAppliedSurfaceFrameRate = 0f
                }
                val dirToDelete = if (clearItems) {
                    holder.hasMediaItem = false
                    releaseHolderMediaSession(holder)
                    holder.timeshiftDir.also { holder.timeshiftDir = null }
                } else {
                    null
                }
                holder.providerDrain.stopNative(holder.nativeExecutor) {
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
                if (holder.isDisposedOrDestroying()) return@runOnMain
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

        override fun currentLiveOffsetMs(): Long? {
            val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return null
            if (holder.isDisposedOrDestroying()) return null
            return com.dialbird.app.player.api.LibMpvLiveEdgeMath.computeLiveOffsetMs(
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
            val targetSec = com.dialbird.app.player.api.LibMpvLiveEdgeMath.computeLiveEdgeSeekSec(
                isLive = holder.isLive,
                isSeekable = holder.isSeekable,
                cacheEndSec = holder.lastKnownCacheEndSec,
            ) ?: return false
            val targetMs = (targetSec * 1000.0).toLong().coerceAtLeast(0L)
            val targetStr = String.format(Locale.US, "%.3f", targetSec)
            holder.lastKnownTimePosSec = targetSec
            holder.lastKnownPositionMs = targetMs
            holder.nativeExecutor.submit {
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
            val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return false
            return !holder.requiresLease || StreamCapacity.device.owns(holder)
        }

        override fun snapshotDiagnostics(): StreamDiagnosticsSnapshot {
            val holder = synchronized(stateLock) { slotHolders[slotId] } ?: return StreamDiagnosticsSnapshot.EMPTY
            if (holder.isDisposedOrDestroying()) return StreamDiagnosticsSnapshot.EMPTY
            val thermalStatus = IptvPlayerPool.queryThermalStatus(appContext)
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

    internal data class VideoOutputSample(
        val token: Long?,
        val estimatedFrameNumber: Long? = null,
        val videoPtsMs: Long? = null,
    )

    companion object {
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
            hasTimeshiftDir: Boolean,
            loadfileSubmitted: Boolean,
            hasMediaItem: Boolean,
            firstFrameRendered: Boolean,
            status: SlotPlaybackStatus,
            stoppingIntentionally: Boolean,
        ): Boolean {
            if (holderReleased || executorDisposed) return false
            if (existingKey == null || existingKey != candidateKey) return false
            if (existingKey.cacheOnDisk || candidateKey.cacheOnDisk || hasTimeshiftDir) return false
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

        const val BACKEND_NAME = "libmpv"

        private const val TIMESHIFT_DIR_NAME = "mpv_timeshift"
        private const val TELEMETRY_POLL_INTERVAL_MS = 1_000L

        private val RUNTIME_NETWORK_OPTION_KEYS = MpvOptionsBuilder.RUNTIME_NETWORK_OPTION_KEYS
        private val RUNTIME_NETWORK_OPTION_KEYS_SET = MpvOptionsBuilder.RUNTIME_NETWORK_OPTION_KEYS_SET

        /**
         * Determines whether libmpv has confirmed a real rendered video frame and returns the
         * effective liveness token for [VideoOutputGuard].
         *
         * When GPU `vo-passes` timer queries are unavailable (`sample.token == null`), requires
         * positive `estimated-frame-number` progression or advancing `video-pts` rather than
         * blindly latching `firstFrameRendered = true` on zero rendered frames.
         */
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
            subtitles: List<com.dialbird.app.player.api.ExternalSubtitleConfig>,
            mainRequest: ResolvedPlaybackRequest,
            mainIsVerifiedLocal: Boolean,
            isVerifiedLocalFile: (String) -> Boolean = { false },
            subtitleHttpClient: okhttp3.OkHttpClient = MpvStreamSecurity.defaultRedirectProbeClient,
        ): List<com.dialbird.app.player.api.ExternalSubtitleConfig> =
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

        /** Restores demuxer caches shed by [notifyTrimMemory] when the host returns to the foreground. */
        fun notifyHostForeground() {
            val targets = synchronized(activeInstancesLock) {
                activeInstances.removeAll { it.get() == null }
                activeInstances.mapNotNull { it.get() }
            }
            for (engine in targets) {
                engine.runOnMain { engine.cachePressure.restore() }
            }
        }

        internal fun buildScopedFfmpegCookies(cookieHeaderValues: List<String>, streamUrl: String): String? =
            MpvOptionsBuilder.buildScopedFfmpegCookies(cookieHeaderValues, streamUrl)

        internal fun ffmpegCookieDomain(streamUrl: String): String? =
            MpvOptionsBuilder.ffmpegCookieDomain(streamUrl)

        internal fun protocolWhitelistLavfOption(protocols: List<String>): String =
            MpvOptionsBuilder.protocolWhitelistLavfOption(protocols)

        internal fun encodeMpvKeyValueListValue(value: String): String =
            MpvOptionsBuilder.encodeMpvKeyValueListValue(value)

        fun sanitizeMpvOptionValue(raw: String): String =
            MpvOptionsBuilder.sanitizeMpvOptionValue(raw)

        internal fun isBluetoothOutputDeviceType(type: Int): Boolean =
            MpvOptionsBuilder.isBluetoothOutputDeviceType(type)

        internal fun isBluetoothAudioOutputActive(context: Context): Boolean =
            MpvOptionsBuilder.isBluetoothAudioOutputActive(context)

        fun probeDirectAudioCapabilities(
            context: Context,
            config: PlayerEngineConfig,
        ): DirectAudioProbeResult = MpvOptionsBuilder.probeDirectAudioCapabilities(context, config)

        internal fun selectInitialAudioPassthroughStage(
            config: PlayerEngineConfig,
            bluetoothAudioActive: Boolean,
            supportsIec192k8ch: Boolean,
            supportsRawDirectBitstream: Boolean,
        ): AudioPassthroughStage = MpvOptionsBuilder.selectInitialAudioPassthroughStage(
            config = config,
            bluetoothAudioActive = bluetoothAudioActive,
            supportsIec192k8ch = supportsIec192k8ch,
            supportsRawDirectBitstream = supportsRawDirectBitstream,
        )

        internal fun resolveEffectiveStatsAudioStage(
            configuredStage: AudioPassthroughStage,
            audioCodec: String,
            audioCodecFull: String,
            passthroughCodecs: Set<PlexAudioPassthroughCodec>,
            forceTrueHd: Boolean,
            bluetoothAudioActive: Boolean,
        ): AudioPassthroughStage = MpvOptionsBuilder.resolveEffectiveStatsAudioStage(
            configuredStage = configuredStage,
            audioCodec = audioCodec,
            audioCodecFull = audioCodecFull,
            passthroughCodecs = passthroughCodecs,
            forceTrueHd = forceTrueHd,
            bluetoothAudioActive = bluetoothAudioActive,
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

        internal fun hasBrokenMediaTekVc1Decoder(decoderNames: Iterable<String>): Boolean =
            MpvOptionsBuilder.hasBrokenMediaTekVc1Decoder(decoderNames)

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

        private fun probeDeviceHwdecCodecs(context: Context): String =
            MpvOptionsBuilder.probeDeviceHwdecCodecs(context)

        internal fun parseDolbyVisionProfile(vararg hints: String): Int =
            MpvOptionsBuilder.parseDolbyVisionProfile(*hints)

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

        fun rewritePlexDirectForMpv(url: String): Pair<String, String?> =
            MpvOptionsBuilder.rewritePlexDirectForMpv(url)

        internal fun demuxerMaxBytesForProfile(profile: LiveBufferProfile, isLive: Boolean): String =
            MpvOptionsBuilder.demuxerMaxBytesForProfile(profile, isLive)

        internal fun demuxerMaxBytesForProfile(
            profile: LiveBufferProfile,
            isLive: Boolean,
            memoryTier: DeviceMemoryTier,
        ): String = MpvOptionsBuilder.demuxerMaxBytesForProfile(profile, isLive, memoryTier)

        internal fun cacheSecsForProfile(profile: LiveBufferProfile, isLive: Boolean): Int =
            MpvOptionsBuilder.cacheSecsForProfile(profile, isLive)

        internal fun cacheSecsForProfile(
            profile: LiveBufferProfile,
            isLive: Boolean,
            memoryTier: DeviceMemoryTier,
        ): Int = MpvOptionsBuilder.cacheSecsForProfile(profile, isLive, memoryTier)

        internal data class LiveMpvConfigDelta(
            val videoDecoderChanged: Boolean,
            val doviModeChanged: Boolean,
            val audioRoutingChanged: Boolean,
        )

        internal fun computeLiveMpvConfigDelta(
            prev: PlayerEngineConfig,
            next: PlayerEngineConfig,
        ): LiveMpvConfigDelta = LiveMpvConfigDelta(
            videoDecoderChanged = prev.videoDecoderMode != next.videoDecoderMode,
            doviModeChanged = prev.doviProfile7Mode != next.doviProfile7Mode,
            audioRoutingChanged = prev.audioOutputMode != next.audioOutputMode ||
                prev.stereoDownmix != next.stereoDownmix ||
                prev.plexAudioPassthroughCodecs != next.plexAudioPassthroughCodecs ||
                prev.forceTrueHdPassthrough != next.forceTrueHdPassthrough,
        )

        internal fun parseHttpStatusFromMpvLog(text: String): Int? =
            MpvOptionsBuilder.parseHttpStatusFromMpvLog(text)

        internal fun isAudioOutputInitFailure(prefix: String, level: Int, text: String): Boolean =
            MpvOptionsBuilder.isAudioOutputInitFailure(prefix, level, text)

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
            timeshiftCacheDir = timeshiftCacheDir,
            enableOpenSlesFallback = enableOpenSlesFallback,
        )

        fun buildMpvOptions(
            request: ResolvedPlaybackRequest,
            config: SlotPlaybackConfig,
            audioAttemptStage: AudioPassthroughStage = AudioPassthroughStage.IEC_CARRIER_8CH_192K,
            caBundlePath: String? = null,
        ): LinkedHashMap<String, String> = MpvOptionsBuilder.buildMpvOptions(
            request = request,
            config = config,
            audioAttemptStage = audioAttemptStage,
            caBundlePath = caBundlePath,
        )
    }
}
